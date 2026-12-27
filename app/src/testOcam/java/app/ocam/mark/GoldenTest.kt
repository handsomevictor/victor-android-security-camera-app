package app.ocam.mark

import app.ocam.Fixtures
import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 和参考代码对答案：testdata/golden/ 里的样张是 tools/golden.py 用 ocam_ref.py 处理出来的。 */
class GoldenTest {
    private val k = Fixtures.fakeKeys
    private val doc = Fixtures.golden
    private val names = doc.getJSONObject("files").keys().asSequence().toList()
    private val strong = doc.getDouble("strong").toFloat()

    private fun bytes(b: ByteBuffer): ByteArray = ByteArray(b.remaining()).also { b.duplicate().get(it) }

    @Test fun `样张齐全`() = assertEquals(20, names.size)

    @Test fun `方向、色彩配置、亮度图、缩小的一块，都和参考代码一样`() {
        for (name in names) {
            val want = doc.getJSONObject("files").getJSONObject(name)
            val jpg = Fixtures.goldenFile("$name.jpg")
            val meta = Segments.meta(jpg)
            assertEquals(name, want.getInt("orientation"), meta.orientation)
            assertEquals(name, want.getInt("icc_bytes"), meta.icc.size)
            Jpg(jpg).use { j ->
                j.decode(1, meta.orientation)
                val p = j.pixels()
                assertEquals(name, want.getInt("width") to want.getInt("height"), p.width to p.height)
                assertEquals("$name 亮度图", want.getString("luma_sha256"), sha256(bytes(p.data)).hex())
                val c = Photo.cells(p.height, p.width)[0]
                val cell = j.cell(c.x0, c.y0, c.x1, c.y1)
                val raw = ByteBuffer.allocate(4 * cell.size).order(ByteOrder.LITTLE_ENDIAN).also { b -> cell.forEach(b::putFloat) }.array()
                assertEquals("$name 缩小的一块", want.getString("cell0_sha256"), sha256(raw).hex())
            }
        }
    }

    @Test fun `标准原图和参考代码写的逐字节相同`() {
        for (name in names) {
            val jpg = Fixtures.goldenFile("$name.jpg")
            val meta = Segments.meta(jpg)
            val original = Jpg(jpg).use { Segments.canonical(it.write(), meta.orientation, meta.icc) }
            assertEquals(name, doc.getJSONObject("files").getJSONObject(name).getString("original_sha256"), sha256(original).hex())
        }
    }

    @Test fun `参考代码写的成品，这边能还原，逐字节相同`() {
        for (name in names + "real") {
            val want = if (name == "real") doc.getJSONObject("real") else doc.getJSONObject("files").getJSONObject(name)
            val r = Photo.restore(Fixtures.goldenFile("$name.final.jpg"), k)
            assertTrue(name, r.same)
            assertEquals(name, want.getString("original_sha256"), sha256(r.original).hex())
            assertEquals(name, doc.getJSONObject("fields").getString("name"), r.box.getValue("name").value)
            assertEquals(name, doc.getJSONObject("fields").getString("note"), r.box.getValue("note").value)
            assertEquals(name, "null", r.box.getValue("hwid").value)
        }
    }

    @Test fun `同样的输入，系数改动和参考代码一样`() {
        val ct = Fixtures.hex(doc.getString("encrypted"))
        var total = 0L
        var differ = 0L
        for (name in names) {
            val want = doc.getJSONObject("files").getJSONObject(name)
            val out = Photo.protect(Fixtures.goldenFile("$name.jpg"), k, ct, mapOf("name" to "\"测试\""), Fixtures.goldenEmbed, strong)
            assertEquals(name, want.getString("original_sha256"), sha256(out.original).hex())
            val (head, body) = Fixtures.patchOf(out.final)
            val (refHead, refBody) = Fixtures.patchOf(Fixtures.goldenFile("$name.final.jpg"))
            assertArrayEquals("$name 补丁的头", refHead, head)
            assertEquals(name, refBody.size, body.size)
            val d = body.indices.count { body[it] != refBody[it] }
            total += body.size; differ += d
            assertTrue("$name：${d} / ${body.size} 个系数不一样", d <= body.size / 1000)
            val back = Photo.restore(out.final, k)
            assertTrue(name, back.same && back.original.contentEquals(out.original))
        }
        println("系数改动：$total 个里有 $differ 个和参考代码不一样")
    }

    @Test fun `带时间说明的成品：说明在 EXIF 里读得回来，别的都一样，照样能还原`() {
        val ct = Fixtures.hex(doc.getString("encrypted"))
        val note = "Time from phone clock; it can be changed. 时间来自手机时钟，可以被更改。"
        val name = names.first()
        val plain = Photo.protect(Fixtures.goldenFile("$name.jpg"), k, ct, mapOf("name" to "\"测试\""), Fixtures.goldenEmbed, strong)
        val out = Photo.protect(Fixtures.goldenFile("$name.jpg"), k, ct, mapOf("name" to "\"测试\""), Fixtures.goldenEmbed, strong, exifNote = note)
        assertEquals(null, Exif.userComment(plain.final))
        assertEquals(note, Exif.userComment(out.final))
        assertEquals(Segments.meta(plain.final).orientation, Segments.meta(out.final).orientation)
        assertArrayEquals(plain.original, out.original)
        // 只有 EXIF 那一段不一样：去掉 APP1 以后，两个成品的画面数据一样长（补丁里的随机数不同，内容不比）
        fun rest(b: ByteArray) = Segments.walk(b).filter { it.marker != 0xE1 }.sumOf { it.end - it.start }
        assertEquals(rest(plain.final), rest(out.final))
        val back = Photo.restore(out.final, k)
        assertTrue(back.same && back.original.contentEquals(out.original))
        assertEquals("\"测试\"", back.box.getValue("name").value)
    }
}
