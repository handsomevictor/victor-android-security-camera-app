package app.ocam.mark

import app.ocam.Fixtures
import app.ocam.Fixtures.prop
import app.ocam.TestPhotos
import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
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

    @Test fun `方向不对、说明太长，直接拒绝`() {
        for (o in listOf(0, 9, -1)) try { Exif.segment(o, ""); throw AssertionError("应该拒绝") } catch (e: IllegalArgumentException) { /* 对 */ }
        try { Exif.segment(1, "长".repeat(40000)); throw AssertionError("应该拒绝") } catch (e: IllegalArgumentException) { /* 对 */ }
        assertArrayEquals(Exif.segment(1, "x"), Exif.segment(1, "x"))    // 同样的输入，写出来逐字节相同
    }
}
