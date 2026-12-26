package app.ocam.mark

import java.nio.ByteBuffer
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvException
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.features.BFMatcher
import org.opencv.features.SIFT
import org.opencv.geometry.Geometry
import org.opencv.imgproc.Imgproc

/**
 * 裁剪定位（A6）：一张裁剪过、缩小过的图，是不是图库里某一张照片裁出来的。
 * 先用 RootSIFT 加 MAGSAC++ 找到它在原图里的位置，再把它放回去，用完整露出的块读水印，和那张照片的编码比。
 * 做法和数字都照 tools/ocam_ref.py 的 locate、visible_cells、same_photo；OpenCV 也是同一个版本。
 */
object Locate {
    const val LONG_SIDE = 1600              // 找特征点之前，长边缩到这么大
    const val MAX_FEATURES = 6000
    const val RATIO = .8                    // 比值检验
    const val MIN_INLIERS = 15
    const val BACK_SIDE = 2048              // 放回原图时，原图的长边最多这么大
    const val SEEN = .97                    // 一块露出这么多才算“完整露出”
    const val MAX_ERRORS = 75               // 256 位里错这么多以内算同一张；随便一张图撞上的概率约 1.4e-11

    private val ready: Boolean by lazy { OpenCVLoader.initLocal() }

    /** 一张图的特征点。原图的可以先算好留着，和很多张裁剪图比；用完要 close。 */
    class Features internal constructor(internal val points: Array<Point>, internal val descriptors: Mat, internal val scale: Double, val width: Int, val height: Int) : AutoCloseable {
        val count: Int get() = points.size
        override fun close() = descriptors.release()
    }

    /** 比对的结果：h 是裁剪图 -> 原图的单应矩阵（3x3，按行）；cells 是完整露出的块；errors 是和编码不一样的位数。 */
    class Match(val h: DoubleArray, val cells: Set<Int>, val errors: Int) {
        val same: Boolean get() = errors <= MAX_ERRORS
    }

    /** 记下用过的 Mat，最后一起放掉：它们占的是 native 内存，不能等垃圾回收。 */
    private class Mats : AutoCloseable {
        private val all = ArrayList<Mat>()
        fun <T : Mat> own(m: T): T = m.also { all += it }
        override fun close() = all.forEach { it.release() }
    }

    private fun mat(p: Jpg.Pixels): Mat {
        p.requireValid()
        require(p.data.isDirect && (p.channels == 1 || p.channels == 3) && p.width > 0 && p.height > 0) { "要 1 个或 3 个通道的图" }
        require(p.data.capacity().toLong() >= p.width.toLong() * p.height * p.channels) { "图像数据不够长" }
        return Mat(p.height, p.width, if (p.channels == 3) CvType.CV_8UC3 else CvType.CV_8UC1, p.data)
    }

    /** 取特征点。图太小、没有纹理时也会返回，只是 count 很少。p 的数据在这个函数返回之前不能放掉（开头会查它有没有失效）。 */
    fun features(p: Jpg.Pixels): Features {
        check(ready) { "OpenCV 没有装载上" }
        Mats().use { m ->
            val src = m.own(mat(p))
            val gray = if (p.channels == 3) m.own(Mat()).also { Imgproc.cvtColor(src, it, Imgproc.COLOR_RGB2GRAY) } else src
            val f = minOf(1.0, LONG_SIDE.toDouble() / maxOf(p.width, p.height))
            val small = m.own(Mat())
            Imgproc.resize(gray, small, Size(0.0, 0.0), f, f, Imgproc.INTER_AREA)
            val keys = m.own(MatOfKeyPoint())
            val desc = Mat()
            try {
                val sift = SIFT.create(MAX_FEATURES, 3, .01)
                sift.detectAndCompute(small, Mat().also { m.own(it) }, keys, desc)
                val n = desc.rows()
                if (n > 0) {                                            // RootSIFT：每一行除以它的和，再开方
                    check(desc.cols() == 128 && desc.type() == CvType.CV_32F) { "特征的格式不对" }
                    val d = FloatArray(n * 128)
                    desc.get(0, 0, d)
                    for (r in 0 until n) {
                        var sum = 0f
                        for (i in 0 until 128) sum += d[r * 128 + i]
                        sum += 1e-9f
                        for (i in 0 until 128) d[r * 128 + i] = kotlin.math.sqrt(d[r * 128 + i] / sum)
                    }
                    desc.put(0, 0, d)
                }
                val points = if (n > 0) keys.toArray().map { it.pt }.toTypedArray() else emptyArray()
                check(points.size == n) { "特征点和特征的个数对不上" }
                return Features(points, desc, f, p.width, p.height)
            } catch (e: Throwable) {
                desc.release()
                throw e
            }
        }
    }

    /** 裁剪图在原图的哪里。找不到返回 null。返回 3x3 的单应矩阵（按行），把裁剪图的坐标变成原图的坐标。 */
    fun homography(query: Features, original: Features): DoubleArray? {
        if (query.count < 2 || original.count < 2) return null
        Mats().use { m ->
            val pairs = ArrayList<MatOfDMatch>()
            try {
                BFMatcher.create(Core.NORM_L2).knnMatch(query.descriptors, original.descriptors, pairs, 2)
                val src = ArrayList<Point>()
                val dst = ArrayList<Point>()
                val fq = query.scale.toFloat()
                val fo = original.scale.toFloat()
                for (pair in pairs) {
                    val two = pair.toArray()
                    if (two.size < 2 || two[0].distance.toDouble() >= RATIO * two[1].distance.toDouble()) continue
                    val a = query.points[two[0].queryIdx]
                    val b = original.points[two[0].trainIdx]
                    src += Point((a.x.toFloat() / fq).toDouble(), (a.y.toFloat() / fq).toDouble())
                    dst += Point((b.x.toFloat() / fo).toDouble(), (b.y.toFloat() / fo).toDouble())
                }
                if (src.size < MIN_INLIERS) return null
                val mask = m.own(Mat())
                val h = m.own(Geometry.findHomography(m.own(MatOfPoint2f(*src.toTypedArray())), m.own(MatOfPoint2f(*dst.toTypedArray())), Geometry.USAC_MAGSAC, 3.0 / original.scale, mask, 5000, .999))
                if (h.empty() || h.rows() != 3 || h.cols() != 3 || Core.countNonZero(mask) < MIN_INLIERS) return null
                val out = DoubleArray(9)
                h.get(0, 0, out)
                return if (out.all { it.isFinite() }) out else null
            } catch (e: CvException) {
                return null                                             // 点太少、全在一条线上之类：当作没找到
            } finally {
                pairs.forEach { it.release() }
            }
        }
    }

    /**
     * 把裁剪图放回原图的位置，返回完整露出的那些块：块的编号 -> 网络要的 3x256x256。
     * width、height 是原图的大小。
     */
    fun visibleCells(query: Jpg.Pixels, h: DoubleArray, width: Int, height: Int): Map<Int, FloatArray> {
        check(ready) { "OpenCV 没有装载上" }
        require(h.size == 9 && h.all { it.isFinite() }) { "单应矩阵要 9 个数" }
        require(width > 0 && height > 0 && maxOf(width, height) <= 65535) { "原图的大小不对" }
        val f = minOf(1.0, BACK_SIDE.toDouble() / maxOf(width, height))
        val w = Math.rint(width * f).toInt()
        val hh = Math.rint(height * f).toInt()
        if (w < Photo.GRID || hh < Photo.GRID) return emptyMap()
        Mats().use { m ->
            try {
                val to = m.own(Mat(3, 3, CvType.CV_64F))
                to.put(0, 0, *DoubleArray(9) { if (it < 6) f * h[it] else h[it] })
                val src = m.own(mat(query))
                val type = src.type()
                val buffer = ByteBuffer.allocateDirect(w * hh * query.channels)
                val back = m.own(Mat(hh, w, type, buffer))
                val at = back.dataAddr()
                Imgproc.warpPerspective(src, back, to, Size(w.toDouble(), hh.toDouble()), Imgproc.INTER_AREA)
                check(back.dataAddr() == at && back.rows() == hh && back.cols() == w && back.type() == type) { "放回去的图换了地方" }
                val ones = m.own(Mat(query.height, query.width, CvType.CV_32F, Scalar(1.0)))
                val seen = m.own(Mat())
                Imgproc.warpPerspective(ones, seen, to, Size(w.toDouble(), hh.toDouble()))
                val out = LinkedHashMap<Int, FloatArray>()
                for (c in Photo.cells(hh, w)) {
                    val part = seen.submat(c.y0, c.y1, c.x0, c.x1)
                    val share = try { Core.mean(part).`val`[0] } finally { part.release() }
                    if (share > SEEN) out[c.index] = Photo.rgb { shrink(buffer, w, hh, query.channels, minOf(it, query.channels - 1), c.x0, c.y0, c.x1, c.y1) }
                }
                return out
            } catch (e: CvException) {
                return emptyMap()
            }
        }
    }

    /**
     * 裁剪图是不是这张照片裁出来的。code 是图库里那张的 256 位编码（[Bch.encode] 的结果）。
     * 找不到位置，或者没有一块完整露出，返回 null；找到了，看 [Match.same]。
     */
    fun match(query: Jpg.Pixels, original: Features, code: ByteArray, pads: Pads, extract: Extractor): Match? {
        require(code.size == 256 && code.all { it.toInt() == 0 || it.toInt() == 1 }) { "编码要 256 位" }
        val h = features(query).use { homography(it, original) } ?: return null
        val seen = visibleCells(query, h, original.width, original.height)
        if (seen.isEmpty()) return null
        val sum = Photo.vote(seen.mapValues { extract.extract(it.value) }, pads)
        return Match(h, seen.keys, (0 until 256).count { (sum[it] > 0) != (code[it].toInt() == 1) })
    }
}
