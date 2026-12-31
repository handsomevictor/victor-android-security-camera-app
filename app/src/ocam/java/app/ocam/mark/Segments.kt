package app.ocam.mark

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

// JPEG 的附加段。对应 tools/ocam_ref.py 的 segments、meta、mini_exif、write_jpg、put_segments、get_segments。

object Segments {
    /** 一段：marker 是标记的第二个字节，[start, end) 是它在文件里的位置（含 FF 和标记）。最后一段是 0xDA，一直到文件末尾。 */
    class Seg(val marker: Int, val start: Int, val end: Int)

    private val TAG = byteArrayOf('O'.code.toByte(), 'C'.code.toByte(), 'A'.code.toByte(), 'M'.code.toByte(), '1'.code.toByte(), 0)
    private const val PART = 65533 - 6 - 4                              // 一段最多放这么多数据
    private val EXIF = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
    private val ICC = "ICC_PROFILE\u0000".toByteArray(Charsets.ISO_8859_1)
    private val XMP = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1)

    private fun bad(): Nothing = throw IOException("JPEG 的结构不对")
    private fun u8(b: ByteArray, p: Int) = if (p in b.indices) b[p].toInt() and 0xFF else bad()
    private fun u16(b: ByteArray, p: Int) = u8(b, p) shl 8 or u8(b, p + 1)

    /** 逐段走 JPEG 的头，直到图像数据。 */
    fun walk(b: ByteArray): List<Seg> {
        if (u16(b, 0) != 0xFFD8) bad()
        val out = ArrayList<Seg>()
        var p = 2
        while (true) {
            if (u8(b, p) != 0xFF) bad()
            while (u8(b, p + 1) == 0xFF) p++                            // 标准允许标记前面垫几个 FF
            val m = u8(b, p + 1)
            if (m == 0xDA) return out.also { it += Seg(m, p, b.size) }
            if (m == 0 || m == 1 || m in 0xD0..0xD9) bad()               // 这些标记不该出现在头里
            val n = u16(b, p + 2) + 2
            if (n < 4 || p + n > b.size) bad()
            out += Seg(m, p, p + n)
            p += n
        }
    }

    /**
     * 去掉 C2PA 段（APP11），得到签名前的文件，逐字节相同。别的字节一个都不丢，连段前面垫的 FF 也留着：
     * 这样在成品里多塞一个字节也验不过。对应 tools/ocam_ref.py 的 strip_c2pa。
     */
    fun stripC2pa(jpg: ByteArray): ByteArray {
        val segs = walk(jpg)                                            // 先走一遍：头的结构不对（连两个字节都没有也算）在这里抛 IOException
        val out = java.io.ByteArrayOutputStream(jpg.size)
        out.write(jpg, 0, 2)
        var from = 2
        for (s in segs) {
            out.write(jpg, from, (if (s.marker == 0xEB) s.start else s.end) - from)
            from = s.end
        }
        return out.toByteArray()
    }

    private fun starts(b: ByteArray, s: Seg, head: ByteArray) = s.end - s.start >= 4 + head.size && head.indices.all { b[s.start + 4 + it] == head[it] }

    class Meta(val orientation: Int, val icc: ByteArray)

    /** 方向和色彩配置：没有它们，还原出来的图会躺倒或偏色。 */
    fun meta(jpg: ByteArray): Meta {
        val segs = walk(jpg)
        val icc = ByteArrayOutputStream()
        for (s in segs) if (s.marker == 0xE2 && starts(jpg, s, ICC)) icc.write(jpg, s.start, s.end - s.start)
        return Meta(orientation(jpg, segs), icc.toByteArray())
    }

    private fun orientation(jpg: ByteArray, segs: List<Seg>): Int {
        val o = segs.firstOrNull { it.marker == 0xE1 && starts(jpg, it, EXIF) }?.let { exifOrientation(jpg, it.start + 10, it.end) }
            ?: segs.lastOrNull { it.marker == 0xE1 && starts(jpg, it, XMP) }?.let { s ->                 // 和 Pillow 一样：EXIF 里没有，再看 XMP
                Regex("tiff:Orientation(=\"|>)([0-9])").find(String(jpg, s.start + 4 + XMP.size, s.end - s.start - 4 - XMP.size, Charsets.ISO_8859_1))?.groupValues?.get(2)?.toInt()
            }
        return if (o != null && o in 1..8) o else 1
    }

    private fun exifOrientation(b: ByteArray, from: Int, to: Int): Int? {
        if (to - from < 14) return null
        val t = ByteBuffer.wrap(b, from, to - from).slice()
        t.order(when (t.getShort(0).toInt()) { 0x4949 -> ByteOrder.LITTLE_ENDIAN; 0x4D4D -> ByteOrder.BIG_ENDIAN; else -> return null })
        if (t.getShort(2).toInt() != 42) return null
        val ifd = t.getInt(4)
        if (ifd < 8 || ifd > t.limit() - 2) return null
        val n = t.getShort(ifd).toInt() and 0xFFFF
        for (i in 0 until n) {
            val p = ifd + 2 + 12 * i
            if (p + 12 > t.limit()) return null
            if (t.getShort(p).toInt() and 0xFFFF != 0x0112) continue
            return when (t.getShort(p + 2).toInt()) {
                3 -> t.getShort(p + 8).toInt() and 0xFFFF               // SHORT
                4 -> t.getInt(p + 8)                                    // LONG
                else -> null
            }
        }
        return null
    }

    fun miniExif(o: Int): ByteArray {
        require(o in 1..8) { "方向只能是 1 到 8" }
        return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, 0x22) + EXIF + byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, o.toByte(), 0, 0, 0, 0, 0, 0)
    }

    /**
     * “标准原图”：libocam 写出来的文件，加上方向和色彩配置，别的附加段一个都不带。
     * 成品也用它写，只是 EXIF 那一段（exif）可以多带几项，见 [Exif]；还原时参考代码和我们都只认里面的方向。
     */
    fun canonical(written: ByteArray, o: Int, icc: ByteArray, exif: ByteArray = miniExif(o)): ByteArray {
        val out = ByteArrayOutputStream(written.size + icc.size + exif.size + 64)
        out.write(written, 0, 2); out.write(exif); out.write(icc)
        for (s in walk(written)) if (s.marker !in 0xE0..0xEF && s.marker != 0xFE) out.write(written, s.start, s.end - s.start)
        return out.toByteArray()
    }

    /** 把锁盒放进照片：APP10，排在开头的 APP0、APP1 后面，每段带序号和总数。 */
    fun put(jpg: ByteArray, blob: ByteArray): ByteArray {
        if (u16(jpg, 0) != 0xFFD8) bad()
        var p = 2
        while (u8(jpg, p) == 0xFF && u8(jpg, p + 1).let { it == 0xE0 || it == 0xE1 }) p += 2 + u16(jpg, p + 2)
        if (p > jpg.size) bad()
        val count = (blob.size + PART - 1) / PART
        require(count <= 0xFFFF) { "锁盒太大" }
        val out = ByteArrayOutputStream(jpg.size + blob.size + count * 16)
        out.write(jpg, 0, p)
        for (i in 0 until count) {
            val n = minOf(PART, blob.size - i * PART)
            out.write(0xFF); out.write(0xEA); out.write((n + 12) shr 8); out.write((n + 12) and 0xFF); out.write(TAG)
            out.write(i shr 8); out.write(i and 0xFF); out.write(count shr 8); out.write(count and 0xFF)
            out.write(blob, i * PART, n)
        }
        out.write(jpg, p, jpg.size - p)
        return out.toByteArray()
    }

    /** 取出锁盒。没有锁盒返回空数组；段的序号不全或者重复，说明文件被动过。 */
    fun get(jpg: ByteArray): ByteArray {
        val parts = HashMap<Int, Seg>()
        var count = -1
        for (s in walk(jpg)) {
            if (s.marker != 0xEA || !starts(jpg, s, TAG)) continue
            if (s.end - s.start < 14) bad()
            val i = u16(jpg, s.start + 10)
            val n = u16(jpg, s.start + 12)
            if ((count != -1 && n != count) || i >= n || parts.put(i, s) != null) throw IOException("锁盒的段不对")
            count = n
        }
        if (parts.size != maxOf(count, 0)) throw IOException("锁盒的段不全")
        val out = ByteArrayOutputStream()
        for (i in 0 until parts.size) parts.getValue(i).let { out.write(jpg, it.start + 14, it.end - it.start - 14) }
        return out.toByteArray()
    }
}
