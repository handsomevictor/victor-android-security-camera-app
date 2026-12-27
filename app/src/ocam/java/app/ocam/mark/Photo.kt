package app.ocam.mark

import app.ocam.crypto.Keys
import app.ocam.crypto.Lockbox
import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.SecureRandom
import org.json.JSONException
import org.json.JSONObject
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZInputStream
import org.tukaani.xz.XZOutputStream

// 整条链路。对应 tools/ocam_ref.py 的 residual、pack_patch、unpack_patch、protect、restore、read_mark。

/** 写水印的网络：y 是 256x256 的亮度（0 到 1），msg 是 256 个 0 或 1；返回 256x256 的改动。 */
fun interface Embedder { fun embed(y: FloatArray, msg: ByteArray): FloatArray }

/** 读水印的网络：rgb 是 3x256x256（0 到 1）；返回 256 个数，大于 0 表示 1。 */
fun interface Extractor { fun extract(rgb: FloatArray): FloatArray }

/** 处理一张照片时，每做完一步报一次名字。自检用它分步计时。 */
fun interface Lap { fun done(step: String) }

object Photo {
    /** 第 1 步在 30 张手机原图上定的，和 ocam_ref.STRENGTH 一样。 */
    const val STRENGTH = .175f
    const val GRID = 4
    private const val MIN_SIDE = 16                                     // 再小，分成 4x4 块以后一块就不到 4 个点
    private val OP1 = "OP1".toByteArray()

    /** xz 的档位。参考代码用第 6 档；这里用第 1 档：1200 万像素的照片，补丁只大 18%（约 35 KB），压缩快 9 倍，占的内存也少得多。解压不分档位，两边互相读得了。 */
    const val PATCH_PRESET = 1

    class Cell(val index: Int, val x0: Int, val y0: Int, val x1: Int, val y1: Int)

    /** 把 h x w 的图分成 4x4 块。 */
    fun cells(h: Int, w: Int): List<Cell> = (0 until GRID * GRID).map { c -> Cell(c, c % GRID * w / GRID, c / GRID * h / GRID, (c % GRID + 1) * w / GRID, (c / GRID + 1) * h / GRID) }

    /** psnr：加水印前后亮度图的差别（dB），只有 [Extras] 要求量的时候才有。 */
    class Protected(val final: ByteArray, val record: Lockbox.Record, val original: ByteArray, val psnr: Double? = null, val readable: Boolean? = null)

    /**
     * 接进相机以后才用得到的几样（F9 的开关、F4 的 origin、5.2 的 EXIF 白名单）。都不给时，[protect] 做的和参考代码的 protect() 一模一样。
     * watermark：加不加隐形水印。不加时亮度系数一个都不动。
     * restorable：留不留还原用的补丁。只在加了水印时才有补丁；别的情况补丁是空的（0 个字节，和视频一样），这张照片以后还原不了。
     * verify：加完水印马上自己读一遍用的网络（F3 第 5 条）。读得出读不出，写进 origin 的 readable。
     * origin：写进锁盒 origin 那一项的别的内容，名字 -> 一段 JSON；sha256 永远由这里填，量了 PSNR 的话 psnr 也由这里填。
     * exif：成品的整个 EXIF 段（见 [Exif.segment]），拿到的参数是照片的方向。
     */
    class Extras(val watermark: Boolean = true, val restorable: Boolean = true, val origin: Map<String, String> = emptyMap(), val psnr: Boolean = false, val exif: ((orientation: Int) -> ByteArray)? = null,
                 val verify: Extractor? = null)

    /**
     * 拍到的 JPEG -> 还没签名的成品。ct 来自 [Mark128.pack]。
     * original 是“标准原图”，[restore] 还原出来的和它逐字节相同。
     * exifNote 写进成品 EXIF 的 UserComment（F7 第 3 条的时间说明）；不给就只写方向。
     */
    fun protect(jpg: ByteArray, k: Keys, ct: ByteArray, fields: Map<String, String>, embed: Embedder, strength: Float = STRENGTH, random: SecureRandom = SecureRandom(), lap: Lap = Lap { },
                exifNote: String? = null, extras: Extras = Extras()): Protected {
        require("origin" !in fields) { "origin 这一项由这里填" }
        require(extras.origin.keys.none { it == "sha256" || it == "psnr" || it == "readable" }) { "sha256、psnr 和 readable 由这里填" }
        val meta = Segments.meta(jpg)
        val code = Bch.encode(ct)
        val pads = Pads(k)
        Jpg(jpg).use { j ->
            if (minOf(j.width, j.height) < MIN_SIDE) throw IOException("照片太小")
            if (j.warnings > 0) throw IOException("照片文件不完整")           // 截断或者损坏的文件，“逐字节还原”没有意义
            val original = Segments.canonical(j.write(), meta.orientation, meta.icc)
            lap.done(STEPS[0])
            var psnr: Double? = null
            var readable: Boolean? = null
            val patch: ByteArray
            val body: ByteArray
            if (extras.watermark) {
                j.decode(1, meta.orientation)
                val p = j.pixels()
                val before = if (extras.psnr) copy(p.data) else null
                lap.done(STEPS[1])
                for (c in cells(p.height, p.width)) {
                    val q = embed.embed(j.cell(c.x0, c.y0, c.x1, c.y1), ByteArray(256) { (code[it].toInt() xor pads[it, c.index]).toByte() })
                    j.place(q, c.x0, c.y0, c.x1, c.y1)
                }
                lap.done(STEPS[2])
                j.jnd(strength)
                val step = j.embed()
                lap.done(STEPS[3])
                patch = if (extras.restorable) packPatch(j, step) else ByteArray(0)
                lap.done(STEPS[4])
                body = j.write()
                if (before != null) psnr = Jpg(body).use { after -> after.decode(1, meta.orientation); psnr(before, after.pixels().data) }
                extras.verify?.let { readable = Jpg(body).use { after -> bits(after, meta.orientation, k, it) }?.contentEquals(ct) == true }
            } else {
                // 不加水印：系数一个不动，也没有补丁（PLAN.md F9 第 1 条：关掉隐形水印时，原图还原一起关）
                for (i in 1..4) lap.done(STEPS[i])
                patch = ByteArray(0)
                body = j.write()
            }
            val origin = buildString {
                append("{\"sha256\": \"").append(sha256(original).hex()).append('"')
                psnr?.let { append(", \"psnr\": ").append(if (it.isInfinite()) "null" else "%.2f".format(java.util.Locale.ROOT, it)) }
                readable?.let { append(", \"readable\": ").append(it) }
                for ((name, value) in extras.origin) append(", ").append(Lockbox.quote(name)).append(": ").append(value)
                append('}')
            }
            val exif = extras.exif?.invoke(meta.orientation) ?: if (exifNote == null) Segments.miniExif(meta.orientation) else Exif.segment(meta.orientation, exifNote)
            val sealed = Lockbox.seal(k, fields + ("origin" to origin), patch, random)
            return Protected(Segments.put(Segments.canonical(body, meta.orientation, meta.icc, exif), sealed.blob), sealed.record, original, psnr, readable).also { lap.done(STEPS[5]) }
        }
    }

    private fun copy(src: ByteBuffer): ByteBuffer = ByteBuffer.allocateDirect(src.capacity()).also { it.put(src.duplicate().apply { clear() }); it.clear() }

    /** 两张一样大的亮度图差多少（dB）。完全一样是正无穷。 */
    internal fun psnr(a: ByteBuffer, b: ByteBuffer): Double {
        val x = a.duplicate().apply { clear() }
        val y = b.duplicate().apply { clear() }
        require(x.remaining() == y.remaining() && x.remaining() > 0) { "两张图不一样大" }
        val n = x.remaining()
        val p = ByteArray(1 shl 16)
        val q = ByteArray(1 shl 16)
        var sum = 0L
        while (x.hasRemaining()) {
            val m = minOf(p.size, x.remaining())
            x.get(p, 0, m); y.get(q, 0, m)
            for (i in 0 until m) { val d = (p[i].toInt() and 0xFF) - (q[i].toInt() and 0xFF); sum += d * d }
        }
        return if (sum == 0L) Double.POSITIVE_INFINITY else 10 * Math.log10(255.0 * 255.0 * n / sum)
    }

    /** [protect] 依次做的几步，[Lap] 报的就是这些名字。 */
    val STEPS = listOf("读系数、写标准原图", "解出亮度图", "16 块过网络", "算系数改动", "压缩补丁", "加密、写成品")

    /** 拍的时候关掉了“原图还原”：照片里没有留补丁，还原不了。 */
    class NotRestorable : IOException("这张照片拍的时候关掉了原图还原")

    class Restored(val original: ByteArray, val box: Map<String, Lockbox.Field>, val same: Boolean)

    /** 成品 -> 标准原图。same 为 true 表示和拍摄时的逐字节相同。 */
    fun restore(final: ByteArray, k: Keys): Restored {
        val opened = Lockbox.unseal(k, Segments.get(final))
        val meta = Segments.meta(final)
        if (opened.patch.isEmpty()) throw NotRestorable()
        Jpg(final).use { j ->
            unpackPatch(opened.patch, j)
            val out = Segments.canonical(j.write(), meta.orientation, meta.icc)
            val want = try {
                JSONObject(opened.box.getValue("origin").value).getString("sha256")
            } catch (e: JSONException) {
                throw IOException("锁盒里没有原图的哈希", e)
            }
            return Restored(out, opened.box, sha256(out).hex() == want)
        }
    }

    /** 读一张 JPEG 里的隐形水印。读不出来，或者不是这把钥匙写的，返回 null。 */
    fun read(jpg: ByteArray, k: Keys, extract: Extractor): Mark? {
        val meta = Segments.meta(jpg)
        return Jpg(jpg).use { j -> bits(j, meta.orientation, k, extract) }?.let { Mark128.unpack(k, it) }
    }

    /** 水印里的 16 个字节（还没解密）。纠错纠不回来返回 null。 */
    private fun bits(j: Jpg, orientation: Int, k: Keys, extract: Extractor): ByteArray? {
        if (minOf(j.width, j.height) < MIN_SIDE) return null
        if (j.components == 3) j.decode(3, orientation) else j.decode(1, orientation)
        val p = j.pixels()
        // 网络在个别块上会算出“不是数”（半精度的模型在一台模拟器上见过，Mac 上同样的图没有）。这样的块不算数，别的块照样投票；一块能用的都没有就是读不出来
        val logits = cells(p.height, p.width).associate { c -> c.index to extract.extract(rgb { j.cell(c.x0, c.y0, c.x1, c.y1, minOf(it, p.channels - 1)) }) }
            .filterValues { l -> l.all { it.isFinite() } }
        if (logits.isEmpty()) return null
        return Bch.decode(vote(logits, Pads(k)))
    }

    /** 三个通道拼成网络要的 3x256x256。 */
    fun rgb(channel: (Int) -> FloatArray): FloatArray = FloatArray(3 * SIDE * SIDE).also { for (i in 0 until 3) channel(i).copyInto(it, i * SIDE * SIDE) }

    /** 各块读到的数，按密码本翻回来再相加。logits：块的编号 -> 256 个数。 */
    fun vote(logits: Map<Int, FloatArray>, pads: Pads): FloatArray {
        val sum = FloatArray(256)
        for ((c, l) in logits.toSortedMap()) {
            require(l.size == 256 && c in 0 until GRID * GRID) { "要 256 个数" }
            for (i in 0 until 256) sum[i] += l[i] * (1f - 2f * pads[i, c])
        }
        return sum
    }

    /** 补丁：OP1、是不是两个字节一个数、方块的行数和列数、64 个步长，然后是 xz 压缩的正文。 */
    internal fun packPatch(j: Jpg, step: Jpg.Step, preset: Int = PATCH_PRESET): ByteArray {
        val body = j.body()
        val out = ByteArrayOutputStream(1 shl 16)
        out.write(OP1); out.write(if (step.wide) 1 else 0)
        out.write(j.blocksH shr 8); out.write(j.blocksH and 0xFF); out.write(j.blocksW shr 8); out.write(j.blocksW and 0xFF)
        out.write(step.k)
        XZOutputStream(out, LZMA2Options(preset)).use { xz ->
            val chunk = ByteArray(1 shl 16)
            while (body.hasRemaining()) {
                val n = minOf(chunk.size, body.remaining())
                body.get(chunk, 0, n)
                xz.write(chunk, 0, n)
            }
        }
        return out.toByteArray()
    }

    /** 解开补丁，从 j 的亮度系数里减掉。 */
    internal fun unpackPatch(patch: ByteArray, j: Jpg) {
        if (patch.size < 72 || !patch.copyOf(3).contentEquals(OP1) || patch[3].toInt() !in 0..1) throw IOException("补丁的格式不对")
        val wide = patch[3].toInt() == 1
        val h = ByteBuffer.wrap(patch, 4, 4)
        val bh = h.short.toInt() and 0xFFFF
        val bw = h.short.toInt() and 0xFFFF
        if (bh != j.blocksH || bw != j.blocksW) throw IOException("补丁和照片对不上")
        val body = j.newBody(64L * bh * bw * (if (wide) 2 else 1))
        try {
            XZInputStream(ByteArrayInputStream(patch, 72, patch.size - 72), 1 shl 17).use { xz ->          // 解压最多用 128 MB
                val chunk = ByteArray(1 shl 16)
                while (true) {
                    val n = xz.read(chunk)
                    if (n < 0) break
                    if (n > body.remaining()) throw IOException("补丁比照片大")
                    body.put(chunk, 0, n)
                }
            }
        } catch (e: org.tukaani.xz.XZIOException) {
            throw IOException("补丁解不开", e)
        } catch (e: java.io.EOFException) {
            throw IOException("补丁解不开", e)
        }
        if (body.hasRemaining()) throw IOException("补丁比照片小")
        j.unpatch(wide, bh, bw, patch.copyOfRange(8, 72))
    }
}
