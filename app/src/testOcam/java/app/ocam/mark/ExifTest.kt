package app.ocam.mark

import app.ocam.Fixtures
import app.ocam.Fixtures.prop
import app.ocam.TestPhotos
import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.flatMap
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.orNull
import io.kotest.property.checkAll
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** 成品里的 EXIF：方向和 UserComment 里的时间说明（F7 第 3 条，PLAN.md 5.2）。Pillow 那一侧的核对在 tools/signcheck.py。 */
class ExifTest {
    private fun withExif(jpg: ByteArray, app1: ByteArray): ByteArray {                 // 把样张原来的 APP0、APP1 换成这一段
        val keep = Segments.walk(jpg).filter { it.marker != 0xE0 && it.marker != 0xE1 }
        return jpg.copyOf(2) + app1 + keep.map { jpg.copyOfRange(it.start, it.end) }.reduce { a, b -> a + b }
    }

    @Test fun `写进去的方向和说明读得回来，画面照样打得开`() = prop {
        val base = TestPhotos.photo(7, 64, 48, 1)
        checkAll(300, Arb.int(1..8), Fixtures.text(200)) { o, text ->
            val seg = Exif.segment(o, text)
            assertEquals(0xFF, seg[0].toInt() and 0xFF)
            assertEquals(0xE1, seg[1].toInt() and 0xFF)
            assertEquals(seg.size - 2, (seg[2].toInt() and 0xFF shl 8) or (seg[3].toInt() and 0xFF))
            val jpg = withExif(base, seg)
            assertEquals(o, Segments.meta(jpg).orientation)
            assertEquals(text, Exif.userComment(jpg))
            assertNotNull(ImageIO.read(ByteArrayInputStream(jpg)))
        }
    }

    @Test fun `只有方向的小 EXIF、没有 EXIF：说明是 null`() {
        val base = TestPhotos.photo(8, 64, 48, 1)
        assertNull(Exif.userComment(withExif(base, Segments.miniExif(6))))
        assertNull(Exif.userComment(withExif(base, ByteArray(0))))
    }

    @Test fun `别的软件写的也读得出：低位在前、ASCII 的说明`() {
        val text = "hello".toByteArray(Charsets.US_ASCII)
        val t = ByteBuffer.allocate(8 + 2 + 12 + 4 + 2 + 12 + 4 + 8 + text.size).order(ByteOrder.LITTLE_ENDIAN)
        t.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        t.putShort(1).putShort(0x8769.toShort()).putShort(4).putInt(1).putInt(26).putInt(0)
        t.putShort(1).putShort(0x9286.toShort()).putShort(7).putInt(8 + text.size).putInt(44).putInt(0)
        t.put("ASCII\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)).put(text)
        val jpg = withExif(TestPhotos.photo(9, 64, 48, 1), TestPhotos.segment(0xE1, "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + t.array()))
        assertEquals("hello", Exif.userComment(jpg))
    }

    @Test fun `EXIF 里随便改、随便截，读说明只会得到 null 或者一段文字，不会出错`() = prop {
        val base = TestPhotos.photo(10, 64, 48, 1)
        val good = Exif.segment(3, "时间来自手机时钟").copyOfRange(4, Exif.segment(3, "时间来自手机时钟").size)
        checkAll(2000, Arb.int(0 until good.size), Arb.byte(), Arb.int(0..good.size)) { at, value, cut ->
            val changed = good.copyOf().also { it[at] = value }
            Exif.userComment(withExif(base, TestPhotos.segment(0xE1, changed)))
            Exif.userComment(withExif(base, TestPhotos.segment(0xE1, good.copyOf(cut))))
        }
        checkAll(500, Arb.byteArray(Arb.int(0..200), Arb.byte())) { junk ->
            Exif.userComment(withExif(base, TestPhotos.segment(0xE1, "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + junk)))
        }
    }

    private val ratio: Arb<Exif.Ratio?> = Arb.long(0L..0xFFFFFFFFL).flatMap { n -> Arb.long(1L..0xFFFFFFFFL).map { d -> Exif.Ratio(n, d) } }.orNull(.2)
    private val shots: Arb<Exif.Shot> = Arb.bind(ratio, ratio, Arb.int(1..0xFFFF).orNull(.2), ratio, Arb.int(0..0xFFFF).orNull(.2), Arb.int(0..0xFFFF).orNull(.2), ratio, Exif::Shot)

    @Test fun `拍摄参数和拍摄时间：写进去读得回来；白名单以外的三项不写`() = prop {
        val base = TestPhotos.photo(11, 64, 48, 1)
        checkAll(300, Arb.int(1..8), Fixtures.text(60), shots, Arb.int(0..3)) { o, text, shot, zone ->
            val phone = "2026-12-27T10:15:07" + listOf("+01:00", "-09:30", "+00:00", "+14:00")[zone]
            val jpg = withExif(base, Exif.segment(o, text, shot, phone))
            assertEquals(text, Exif.userComment(jpg))
            assertEquals(o, Segments.meta(jpg).orientation)
            assertEquals("2026:12:27 10:15:07" to phone.substring(19), Exif.taken(jpg))
            assertEquals(Exif.Shot(shot.exposure, shot.fNumber, shot.iso, shot.focal), Exif.shot(jpg))
            assertNotNull(ImageIO.read(ByteArrayInputStream(jpg)))
            val all = withExif(base, Exif.segment(o, text, shot, phone, all = true))       // 造一段“相机写的”，七项都读得回来
            assertEquals(shot, Exif.shot(all))
            assertEquals(text, Exif.userComment(all))
        }
    }

    @Test fun `手机时间的写法不对就不写拍摄时间，别的照写；没有 EXIF 读出来全是空的`() {
        val base = TestPhotos.photo(12, 64, 48, 1)
        for (bad in listOf("", "2026-12-27", "2026-12-27T10:15:07Z", "2026-12-27T10:15:07+0100", "2026-12-27 10:15:07+01:00", "x2026-12-27T10:15:07+01:00", "2026-12-27T10:15:07+01:00\n")) {
            val jpg = withExif(base, Exif.segment(1, "n", Exif.Shot(iso = 100), bad))
            assertNull(bad, Exif.taken(jpg))
            assertEquals(100, Exif.shot(jpg).iso)
            assertEquals("n", Exif.userComment(jpg))
        }
        assertEquals(Exif.Shot(), Exif.shot(withExif(base, ByteArray(0))))
        assertNull(Exif.taken(withExif(base, ByteArray(0))))
        assertEquals(Exif.Shot(), Exif.shot(ByteArray(5)))                // 连 JPEG 都不是
        assertEquals("分母是 0 的不算", Exif.Shot(), Exif.shot(withExif(base, Exif.segment(1, "", Exif.Shot(Exif.Ratio(1, 9)), null).also { seg ->
            val at = seg.size - 12                                          // 曝光时间的分母：数据区里先是分数的 8 个字节（分子、分母），后面是说明的 8 个字节
            check(seg[at + 3] == 9.toByte()) { "样张的布局变了，这一条要跟着改" }
            seg[at + 3] = 0
        })))
    }

    @Test fun `EXIF 里随便改、随便截，读拍摄参数和拍摄时间也不会出错`() = prop {
        val base = TestPhotos.photo(13, 64, 48, 1)
        val shot = Exif.Shot(Exif.Ratio(1, 125), Exif.Ratio(18, 10), 640, Exif.Ratio(4380, 1000), 24, 1, Exif.Ratio(3, 2))
        val good = Exif.segment(3, "note", shot, "2026-12-27T10:15:07+01:00", all = true).let { it.copyOfRange(4, it.size) }
        checkAll(3000, Arb.int(0 until good.size), Arb.byte(), Arb.int(0..good.size)) { at, value, cut ->
            for (seg in listOf(good.copyOf().also { it[at] = value }, good.copyOf(cut))) {
                val jpg = withExif(base, TestPhotos.segment(0xE1, seg))
                Exif.shot(jpg); Exif.taken(jpg)
            }
        }
    }

    @Test fun `方向不对、说明太长，直接拒绝`() {
        for (o in listOf(0, 9, -1)) try { Exif.segment(o, ""); throw AssertionError("应该拒绝") } catch (e: IllegalArgumentException) { /* 对 */ }
        try { Exif.segment(1, "长".repeat(40000)); throw AssertionError("应该拒绝") } catch (e: IllegalArgumentException) { /* 对 */ }
        assertArrayEquals(Exif.segment(1, "x"), Exif.segment(1, "x"))    // 同样的输入，写出来逐字节相同
    }
}
