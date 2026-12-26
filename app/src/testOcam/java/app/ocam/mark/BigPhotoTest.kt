package app.ocam.mark

import app.ocam.Fixtures
import app.ocam.TestPhotos
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 大照片（F2-5）：1200 万和 5000 万像素，用真网络处理，再还原、读水印。顺便量每一步的时间。 */
class BigPhotoTest {
    private val k = Fixtures.fakeKeys

    private fun roundTrip(name: String, h: Int, w: Int, o: Int) {
        val jpg = TestPhotos.photo(h.toLong(), h, w, o, quality = 95)
        val ct = Mark128.pack(k, Mark128.EPOCH + 77, null, null, 3, 4242)
        val steps = LinkedHashMap<String, Long>()
        var t = System.nanoTime()
        val out = Photo.protect(jpg, k, ct, mapOf("note" to "\"big\""), Fixtures.model.embedder, lap = { s -> val now = System.nanoTime(); steps[s] = (now - t) / 1_000_000; t = now })
        t = System.nanoTime()
        val back = Photo.restore(out.final, k)
        val restoreMs = (System.nanoTime() - t) / 1_000_000
        println("计时 $name：${jpg.size / 1_000_000} MB -> ${out.final.size / 1_000_000} MB；$steps；还原 $restoreMs 毫秒")
        assertEquals(Photo.STEPS, steps.keys.toList())
        assertTrue(back.same)
        assertArrayEquals(out.original, back.original)
        assertEquals(o, Segments.meta(out.final).orientation)
        assertEquals(4242, Photo.read(out.final, k, Fixtures.model.extractor)!!.no)
        Jpg(out.final).use { assertEquals(w to h, it.width to it.height) }
    }

    @Test fun `1200 万像素`() = roundTrip("1200 万", 3060, 4080, 6)

    @Test fun `5000 万像素`() = roundTrip("5000 万", 6120, 8160, 1)

    @Test fun `补丁压缩的档位：量一量每一档的大小和时间`() {
        val jpg = TestPhotos.photo(5, 3060, 4080, 1, quality = 95)
        Jpg(jpg).use { j ->
            j.decode(1, 1)
            val p = j.pixels()
            for (c in Photo.cells(p.height, p.width)) j.place(Fixtures.model.embedder.embed(j.cell(c.x0, c.y0, c.x1, c.y1), ByteArray(256) { (it % 2).toByte() }), c.x0, c.y0, c.x1, c.y1)
            j.jnd(Photo.STRENGTH)
            val step = j.embed()
            for (preset in 0..6) {
                val t = System.nanoTime()
                val patch = Photo.packPatch(j, step, preset)
                println("计时 xz 第 $preset 档：${patch.size / 1024} KB，${(System.nanoTime() - t) / 1_000_000} 毫秒")
            }
        }
    }
}
