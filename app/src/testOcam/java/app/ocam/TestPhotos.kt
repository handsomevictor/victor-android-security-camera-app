package app.ocam

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.ImageWriteParam
import javax.imageio.metadata.IIOMetadataNode

/** 程序画的测试照片，用 JDK 自带的 JPEG 编码器写：和 libocam、和参考代码都没有关系，所以拿它当输入是公平的。 */
object TestPhotos {
    /**
     * 画法和 tools/test_ref.py 的 photo 一样：粗的色块放大，再加一点噪声。
     * o 是 EXIF 方向；sub 是 0（4:4:4）、1（4:2:2）、2（4:2:0）。
     */
    fun photo(seed: Long, h: Int, w: Int, o: Int, sub: Int = 2, gray: Boolean = false, icc: Boolean = false, quality: Int? = null, progressive: Boolean = false, noise: Double = 6.0): ByteArray {
        val g = Random(seed)
        val gh = maxOf(2, h / 24); val gw = maxOf(2, w / 24)
        val small = Array(3) { DoubleArray(gh * gw) { g.nextDouble() * 255 } }
        val img = BufferedImage(w, h, if (gray) BufferedImage.TYPE_BYTE_GRAY else BufferedImage.TYPE_INT_RGB)
        val line = IntArray(w)
        for (y in 0 until h) {
            val fy = (y + .5) * gh / h - .5; val y0 = fy.toInt().coerceIn(0, gh - 2); val ty = (fy - y0).coerceIn(0.0, 1.0)
            for (x in 0 until w) {
                val fx = (x + .5) * gw / w - .5; val x0 = fx.toInt().coerceIn(0, gw - 2); val tx = (fx - x0).coerceIn(0.0, 1.0)
                var rgb = 0
                for (c in 0 until 3) {
                    val s = small[c]
                    val v = (s[y0 * gw + x0] * (1 - tx) + s[y0 * gw + x0 + 1] * tx) * (1 - ty) + (s[(y0 + 1) * gw + x0] * (1 - tx) + s[(y0 + 1) * gw + x0 + 1] * tx) * ty
                    rgb = rgb shl 8 or (v + g.nextGaussian() * noise).toInt().coerceIn(0, 255)
                }
                line[x] = rgb
            }
            img.setRGB(0, y, w, 1, line, 0, w)
        }
        return finish(encode(img, (quality ?: (80 + g.nextInt(20))) / 100f, sub, gray, progressive), g, o, icc)
    }

    /** 每个方块是一种纯色的灰度图，质量 100（量化表全是 1）。values 里有接近纯白和纯黑的，亮度的直流系数就压在 JPEG 允许范围的边上。 */
    fun blocks(seed: Long, bh: Int, bw: Int, values: IntArray): ByteArray {
        val g = Random(seed)
        val img = BufferedImage(bw * 8, bh * 8, BufferedImage.TYPE_BYTE_GRAY)
        val order = (0 until bh * bw).map { values[it % values.size] }.shuffled(g)       // 每种颜色都轮得到，位置随机
        for (by in 0 until bh) for (bx in 0 until bw) {
            val v = order[by * bw + bx]
            for (y in 0 until 8) for (x in 0 until 8) img.raster.setSample(bx * 8 + x, by * 8 + y, 0, v)
        }
        return finish(encode(img, 1f, 0, true, false), g, 1, false)
    }

    private fun encode(img: BufferedImage, quality: Float, sub: Int, gray: Boolean, progressive: Boolean): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        try {
            val param = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = quality
                if (progressive) progressiveMode = ImageWriteParam.MODE_DEFAULT
            }
            val meta = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(img), param)
            if (!gray) {                                                // 颜色的点数：改亮度那一行的采样因子
                val format = "javax_imageio_jpeg_image_1.0"
                val root = meta.getAsTree(format) as IIOMetadataNode
                val y = (root.getElementsByTagName("sof").item(0) as IIOMetadataNode).getElementsByTagName("componentSpec").item(0) as IIOMetadataNode
                y.setAttribute("HsamplingFactor", if (sub == 0) "1" else "2")
                y.setAttribute("VsamplingFactor", if (sub == 2) "2" else "1")
                meta.setFromTree(format, root)
            }
            val out = ByteArrayOutputStream()
            ImageIO.createImageOutputStream(out).use { s -> writer.output = s; writer.write(null, IIOImage(img, null, meta), param) }
            return out.toByteArray()
        } finally {
            writer.dispose()
        }
    }

    /** 在文件头后面插进 EXIF（带方向）和色彩配置。EXIF 的字节序随机，方向前后各有一个别的标签。 */
    private fun finish(jpg: ByteArray, g: Random, o: Int, icc: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(jpg, 0, 2)
        var p = 2
        while (jpg[p + 1].toInt() and 0xFF == 0xE0) { val n = 2 + ((jpg[p + 2].toInt() and 0xFF) shl 8 or (jpg[p + 3].toInt() and 0xFF)); out.write(jpg, p, n); p += n }
        out.write(segment(0xE1, "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + exif(o, g.nextBoolean())))
        if (icc) {
            val profile = ByteArray(70000).also(g::nextBytes)                            // 不是真的色彩配置，只看它会不会原样留下。要分成两段
            val parts = profile.toList().chunked(65519)
            parts.forEachIndexed { i, part -> out.write(segment(0xE2, "ICC_PROFILE\u0000".toByteArray(Charsets.ISO_8859_1) + byteArrayOf((i + 1).toByte(), parts.size.toByte()) + part.toByteArray())) }
        }
        out.write(jpg, p, jpg.size - p)
        return out.toByteArray()
    }

    fun segment(marker: Int, data: ByteArray): ByteArray = byteArrayOf(0xFF.toByte(), marker.toByte(), ((data.size + 2) shr 8).toByte(), (data.size + 2).toByte()) + data

    private fun exif(o: Int, little: Boolean): ByteArray {
        val make = "TestCam\u0000".toByteArray(Charsets.ISO_8859_1)
        val b = ByteBuffer.allocate(8 + 2 + 3 * 12 + 4 + make.size).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        b.put((if (little) "II" else "MM").toByteArray()).putShort(42).putInt(8).putShort(3)
        b.putShort(0x010F).putShort(2).putInt(make.size).putInt(8 + 2 + 3 * 12 + 4)      // Make，文字放在后面
        b.putShort(0x0112).putShort(3).putInt(1).putShort(o.toShort()).putShort(0)        // Orientation
        b.putShort(0x0128).putShort(3).putInt(1).putShort(2).putShort(0)                  // ResolutionUnit
        b.putInt(0).put(make)
        return b.array()
    }
}
