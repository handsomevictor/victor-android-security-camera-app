package app.ocam.mark

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 成品里的 EXIF（PLAN.md 5.2）。用白名单：只写这里列出的项，相机写的别的东西（GPS、品牌、机型、软件名、序列号、厂商备注、缩略图）一概不带。
 * 白名单：方向、拍摄时间（连同时区）、曝光时间、ISO、光圈、焦距，再加 UserComment 里的时间说明。
 */
object Exif {
    private val HEAD = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
    private val UNICODE = "UNICODE\u0000".toByteArray(Charsets.ISO_8859_1)
    private const val ORIENTATION = 0x0112
    private const val EXIF_IFD = 0x8769
    private const val EXPOSURE = 0x829A
    private const val F_NUMBER = 0x829D
    private const val ISO = 0x8827
    private const val VERSION = 0x9000
    private const val TAKEN = 0x9003
    private const val TAKEN_OFFSET = 0x9011
    private const val SUBJECT_DISTANCE = 0x9206
    private const val FLASH = 0x9209
    private const val FOCAL = 0x920A
    private const val USER_COMMENT = 0x9286
    private const val FOCAL_35 = 0xA405
    private val PHONE_TIME = Regex("""(\d{4})-(\d\d)-(\d\d)T(\d\d:\d\d:\d\d)([+-]\d\d:\d\d)""")

    /** 一个分数，分子分母都是 32 位无符号数。 */
    data class Ratio(val num: Long, val den: Long) {
        init { require(num in 0..0xFFFFFFFFL && den in 1..0xFFFFFFFFL) { "分数超出范围" } }
        val value: Double get() = num.toDouble() / den
    }

    /**
     * 相机写在 EXIF 里的拍摄参数。相机没写的是 null。
     * 前四项在白名单里，会写进成品的 EXIF；后三项只进锁盒的 camera 那一项。
     */
    data class Shot(val exposure: Ratio? = null, val fNumber: Ratio? = null, val iso: Int? = null, val focal: Ratio? = null,
                    val focal35: Int? = null, val flash: Int? = null, val distance: Ratio? = null)

    /** 只有方向和时间说明。 */
    fun segment(orientation: Int, comment: String): ByteArray = segment(orientation, comment, null, null)

    /**
     * 一整个 APP1 段（含 FF E1 和长度）。comment 写进 UserComment，用 UTF-16。
     * phoneTime 是时间说明里的手机时间（2026-12-27T10:00:00+01:00 这种），写成拍摄时间和时区；格式不对就不写。
     * all 只有测试才用：把 [Shot] 里不在白名单上的三项也写上，用来造一段“相机写的 EXIF”。
     */
    fun segment(orientation: Int, comment: String, shot: Shot?, phoneTime: String?, all: Boolean = false): ByteArray {
        require(orientation in 1..8) { "方向只能是 1 到 8" }
        fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII) + 0
        fun ratio(r: Ratio) = ByteBuffer.allocate(8).putInt(r.num.toInt()).putInt(r.den.toInt()).array()
        val rows = ArrayList<Triple<Int, Int, ByteArray>>()             // 标签、类型、数据；类型 2 文字、3 两字节数、5 分数、7 原样
        shot?.exposure?.let { rows += Triple(EXPOSURE, 5, ratio(it)) }
        shot?.fNumber?.let { rows += Triple(F_NUMBER, 5, ratio(it)) }
        shot?.iso?.takeIf { it in 1..0xFFFF }?.let { rows += Triple(ISO, 3, byteArrayOf((it shr 8).toByte(), it.toByte())) }
        rows += Triple(VERSION, 7, "0232".toByteArray(Charsets.US_ASCII))
        phoneTime?.let(PHONE_TIME::matchEntire)?.destructured?.let { (y, mo, d, hms, zone) ->
            rows += Triple(TAKEN, 2, ascii("$y:$mo:$d $hms"))
            rows += Triple(TAKEN_OFFSET, 2, ascii(zone))
        }
        if (all) shot?.distance?.let { rows += Triple(SUBJECT_DISTANCE, 5, ratio(it)) }
        if (all) shot?.flash?.takeIf { it in 0..0xFFFF }?.let { rows += Triple(FLASH, 3, byteArrayOf((it shr 8).toByte(), it.toByte())) }
        shot?.focal?.let { rows += Triple(FOCAL, 5, ratio(it)) }
        rows += Triple(USER_COMMENT, 7, UNICODE + comment.toByteArray(Charsets.UTF_16BE))
        if (all) shot?.focal35?.takeIf { it in 0..0xFFFF }?.let { rows += Triple(FOCAL_35, 3, byteArrayOf((it shr 8).toByte(), it.toByte())) }
        val size = intArrayOf(0, 1, 1, 2, 4, 8, 0, 1)                   // 每种类型一个值几个字节
        val dir = 38                                                    // Exif 目录的位置：文件头 8，第一个目录 2 + 2 项 x 12 + 4
        var data = dir + 2 + 12 * rows.size + 4
        val tail = ByteArrayOutputStream()
        val t = ByteBuffer.allocate(data).order(ByteOrder.BIG_ENDIAN)
        t.put('M'.code.toByte()).put('M'.code.toByte()).putShort(42).putInt(8)
        t.putShort(2)
        t.putShort(ORIENTATION.toShort()).putShort(3).putInt(1).putShort(orientation.toShort()).putShort(0)
        t.putShort(EXIF_IFD.toShort()).putShort(4).putInt(1).putInt(dir)
        t.putInt(0)
        t.putShort(rows.size.toShort())
        for ((tag, type, bytes) in rows) {                              // 标签从小到大，上面就是按这个顺序加的
            t.putShort(tag.toShort()).putShort(type.toShort()).putInt(bytes.size / size[type])
            if (bytes.size <= 4) t.put(bytes.copyOf(4)) else {
                t.putInt(data)
                tail.write(bytes)
                if (bytes.size % 2 == 1) tail.write(0)                  // 数据要从偶数位置开始
                data += bytes.size + bytes.size % 2
            }
        }
        t.putInt(0)
        val n = 2 + HEAD.size + t.capacity() + tail.size()
        require(n <= 0xFFFF) { "说明太长" }
        return ByteArrayOutputStream(n + 2).apply { write(0xFF); write(0xE1); write(n shr 8); write(n and 0xFF); write(HEAD); write(t.array()); write(tail.toByteArray()) }.toByteArray()
    }

    /** 成品里写的拍摄时间：(2026:12:27 10:00:00, +01:00)。没写返回 null。 */
    fun taken(jpg: ByteArray): Pair<String, String?>? {
        val (t, exif) = exifDir(jpg) ?: return null
        val at = text(t, exif, TAKEN) ?: return null
        return at to text(t, exif, TAKEN_OFFSET)
    }

    /** 读出相机写的拍摄参数。没有 EXIF、格式不对，返回一个全是 null 的 [Shot]；某一项读不出来，那一项是 null。 */
    fun shot(jpg: ByteArray): Shot {
        val (t, exif) = (try { exifDir(jpg) } catch (e: java.io.IOException) { null }) ?: return Shot()
        fun ratio(tag: Int): Ratio? {
            val e = entry(t, exif, tag) ?: return null
            if (t.getShort(e + 2).toInt() != 5 || t.getInt(e + 4) != 1) return null
            val at = t.getInt(e + 8)
            if (at < 0 || at > t.limit() - 8) return null
            val num = t.getInt(at).toLong() and 0xFFFFFFFFL
            val den = t.getInt(at + 4).toLong() and 0xFFFFFFFFL
            return if (den == 0L) null else Ratio(num, den)
        }
        fun number(tag: Int): Int? {
            val e = entry(t, exif, tag) ?: return null
            if (t.getInt(e + 4) < 1) return null
            return when (t.getShort(e + 2).toInt()) {
                3 -> t.getShort(e + 8).toInt() and 0xFFFF
                4 -> t.getInt(e + 8).takeIf { it >= 0 }
                else -> null
            }
        }
        return Shot(ratio(EXPOSURE), ratio(F_NUMBER), number(ISO), ratio(FOCAL), number(FOCAL_35), number(FLASH), ratio(SUBJECT_DISTANCE))
    }

    /** EXIF 的数据和里面 Exif 目录的位置。 */
    private fun exifDir(jpg: ByteArray): Pair<ByteBuffer, Int>? {
        val s = Segments.walk(jpg).firstOrNull { it.marker == 0xE1 && it.end - it.start >= 4 + HEAD.size + 8 && HEAD.indices.all { i -> jpg[it.start + 4 + i] == HEAD[i] } } ?: return null
        val t = ByteBuffer.wrap(jpg, s.start + 4 + HEAD.size, s.end - s.start - 4 - HEAD.size).slice()
        t.order(when (t.getShort(0).toInt()) { 0x4949 -> ByteOrder.LITTLE_ENDIAN; 0x4D4D -> ByteOrder.BIG_ENDIAN; else -> return null })
        if (t.getShort(2).toInt() != 42) return null
        val exif = entry(t, t.getInt(4), EXIF_IFD)?.takeIf { t.getShort(it + 2).toInt() == 4 }?.let { t.getInt(it + 8) } ?: return null
        return t to exif
    }

    private fun text(t: ByteBuffer, dir: Int, tag: Int): String? {
        val e = entry(t, dir, tag) ?: return null
        val n = t.getInt(e + 4)
        if (t.getShort(e + 2).toInt() != 2 || n < 1 || n > 64) return null
        val at = if (n <= 4) e + 8 else t.getInt(e + 8)
        if (at < 0 || at > t.limit() - n) return null
        return String(ByteArray(n).also { t.position(at); t.get(it) }, Charsets.US_ASCII).trimEnd('\u0000')
    }

    /** 读出 UserComment。没有 EXIF、没有这一项、格式不对，都返回 null。 */
    fun userComment(jpg: ByteArray): String? {
        val (t, exif) = exifDir(jpg) ?: return null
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
