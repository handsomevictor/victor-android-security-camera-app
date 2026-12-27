package app.ocam.mark

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 成品里的 EXIF（PLAN.md 5.2）。用白名单：只写我们自己列出的项，相机写的别的东西（GPS、品牌、机型、软件名、序列号、厂商备注、缩略图）一概不带。
 * 现在只有方向和 UserComment 里的时间说明；拍摄时间、曝光这些，第 4 步接相机时照白名单加。
 */
object Exif {
    private val HEAD = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
    private val UNICODE = "UNICODE\u0000".toByteArray(Charsets.ISO_8859_1)
    private const val ORIENTATION = 0x0112
    private const val EXIF_IFD = 0x8769
    private const val USER_COMMENT = 0x9286

    /** 一整个 APP1 段（含 FF E1 和长度）。comment 写进 UserComment，用 UTF-16。 */
    fun segment(orientation: Int, comment: String): ByteArray {
        require(orientation in 1..8) { "方向只能是 1 到 8" }
        val text = UNICODE + comment.toByteArray(Charsets.UTF_16BE)
        val t = ByteBuffer.allocate(56 + text.size).order(ByteOrder.BIG_ENDIAN)
        t.put('M'.code.toByte()).put('M'.code.toByte()).putShort(42).putInt(8)
        t.putShort(2)                                                   // 第一个目录，在第 8 个字节：2 项
        t.putShort(ORIENTATION.toShort()).putShort(3).putInt(1).putShort(orientation.toShort()).putShort(0)
        t.putShort(EXIF_IFD.toShort()).putShort(4).putInt(1).putInt(38)
        t.putInt(0)
        t.putShort(1)                                                   // Exif 目录，在第 38 个字节：1 项
        t.putShort(USER_COMMENT.toShort()).putShort(7).putInt(text.size).putInt(56)
        t.putInt(0)
        t.put(text)
        val n = 2 + HEAD.size + t.capacity()
        require(n <= 0xFFFF) { "说明太长" }
        return ByteArrayOutputStream(n + 2).apply { write(0xFF); write(0xE1); write(n shr 8); write(n and 0xFF); write(HEAD); write(t.array()) }.toByteArray()
    }

    /** 读出 UserComment。没有 EXIF、没有这一项、格式不对，都返回 null。 */
    fun userComment(jpg: ByteArray): String? {
        val s = Segments.walk(jpg).firstOrNull { it.marker == 0xE1 && it.end - it.start >= 4 + HEAD.size + 8 && HEAD.indices.all { i -> jpg[it.start + 4 + i] == HEAD[i] } } ?: return null
        val t = ByteBuffer.wrap(jpg, s.start + 4 + HEAD.size, s.end - s.start - 4 - HEAD.size).slice()
        t.order(when (t.getShort(0).toInt()) { 0x4949 -> ByteOrder.LITTLE_ENDIAN; 0x4D4D -> ByteOrder.BIG_ENDIAN; else -> return null })
        if (t.getShort(2).toInt() != 42) return null
        val exif = entry(t, t.getInt(4), EXIF_IFD)?.takeIf { t.getShort(it + 2).toInt() == 4 }?.let { t.getInt(it + 8) } ?: return null
        val e = entry(t, exif, USER_COMMENT) ?: return null
        val n = t.getInt(e + 4)
        val at = if (n <= 4) e + 8 else t.getInt(e + 8)
        if (n < 8 || at < 0 || at > t.limit() - n) return null
        val code = ByteArray(8).also { t.position(at); t.get(it) }
        val body = ByteArray(n - 8).also { t.get(it) }
        return when {
            code.contentEquals(UNICODE) -> String(body, if (t.order() == ByteOrder.BIG_ENDIAN) Charsets.UTF_16BE else Charsets.UTF_16LE)
            String(code, Charsets.ISO_8859_1).startsWith("ASCII") -> String(body, Charsets.US_ASCII).trimEnd('\u0000', ' ')
            else -> null
        }
    }

    /** 在 at 处的目录里找一项，返回这一项 12 个字节的位置。 */
    private fun entry(t: ByteBuffer, at: Int, tag: Int): Int? {
        if (at < 8 || at > t.limit() - 2) return null
        val n = t.getShort(at).toInt() and 0xFFFF
        for (i in 0 until n) {
            val p = at + 2 + 12 * i
            if (p + 12 > t.limit()) return null
            if (t.getShort(p).toInt() and 0xFFFF == tag) return p
        }
        return null
    }
}
