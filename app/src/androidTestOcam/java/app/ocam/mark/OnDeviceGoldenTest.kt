package app.ocam.mark

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.ocam.crypto.Keys
import app.ocam.crypto.Lockbox
import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.tukaani.xz.XZInputStream

/**
 * 在设备上和参考代码对答案（F3-2、F5-2）。样张在测试包里，是 tools/golden.py 用 ocam_ref.py 处理出来的。
 * 设备写的成品存到 files/golden-out/，再由电脑上的 `uv run tools/golden.py check` 用参考代码读一遍。
 */
@RunWith(AndroidJUnit4::class)
class OnDeviceGoldenTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun asset(name: String) = inst.context.assets.open(name).use { it.readBytes() }
    private val doc = JSONObject(String(asset("golden.json")))
    private val names = doc.getJSONObject("files").keys().asSequence().toList()

    /** 假的恢复密钥，只用于测试：字节 0 到 15，谁都能算出来。现算，不写成字面值。 */
    private val fakeKeys = Keys.derive(ByteArray(16) { it.toByte() })
    private val ct = hex(doc.getString("encrypted"))
    private val out = File(inst.targetContext.getExternalFilesDir(null), "golden-out").apply { mkdirs() }

    /** 假网络，和 tools/golden.py 的 golden_embed 一样。 */
    private val goldenEmbed = Embedder { _, m ->
        val s = m.indices.sumOf { (it + 1) * m[it] } % 65521
        FloatArray(SIDE * SIDE) { i -> (((i / SIDE * 31 + i % SIDE * 17 + s).toLong() * 2654435761L % 4294967296L shr 24).toFloat() - 127.5f) / 64f }
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun body(final: ByteArray): Pair<ByteArray, ByteArray> {
        val patch = Lockbox.unseal(fakeKeys, Segments.get(final)).patch
        return patch.copyOf(72) to XZInputStream(ByteArrayInputStream(patch, 72, patch.size - 72)).use { it.readBytes() }
    }

    @Test fun luma_cell_andOriginal_matchReference() {
        assertEquals(20, names.size)
        for (name in names) {
            val want = doc.getJSONObject("files").getJSONObject(name)
            val jpg = asset("$name.jpg")
            val meta = Segments.meta(jpg)
            assertEquals(name, want.getInt("orientation"), meta.orientation)
            Jpg(jpg).use { j ->
                assertEquals("$name 标准原图", want.getString("original_sha256"), sha256(Segments.canonical(j.write(), meta.orientation, meta.icc)).hex())
                j.decode(1, meta.orientation)
                val p = j.pixels()
                assertEquals("$name 亮度图", want.getString("luma_sha256"), sha256(ByteArray(p.data.remaining()).also { p.data.duplicate().get(it) }).hex())
                val c = Photo.cells(p.height, p.width)[0]
                val cell = j.cell(c.x0, c.y0, c.x1, c.y1)
                val raw = ByteBuffer.allocate(4 * cell.size).order(ByteOrder.LITTLE_ENDIAN).also { b -> cell.forEach(b::putFloat) }.array()
                assertEquals("$name 缩小的一块", want.getString("cell0_sha256"), sha256(raw).hex())
            }
        }
    }

    @Test fun restore_ofReferenceOutput_isByteIdentical() {
        for (name in names + "real") {
            val want = if (name == "real") doc.getJSONObject("real") else doc.getJSONObject("files").getJSONObject(name)
            val r = Photo.restore(asset("$name.final.jpg"), fakeKeys)
            assertTrue(name, r.same)
            assertEquals(name, want.getString("original_sha256"), sha256(r.original).hex())
            assertEquals(name, doc.getJSONObject("fields").getString("name"), r.box.getValue("name").value)
        }
    }

    @Test fun coefficientChanges_matchReference_withFakeNet() {
        var total = 0L
        var differ = 0L
        for (name in names) {
            val made = Photo.protect(asset("$name.jpg"), fakeKeys, ct, mapOf("name" to "\"测试\""), goldenEmbed, doc.getDouble("strong").toFloat())
            val (head, mine) = body(made.final)
            val (refHead, ref) = body(asset("$name.final.jpg"))
            assertArrayEquals(name, refHead, head)
            assertEquals(name, ref.size, mine.size)
            total += ref.size; differ += ref.indices.count { ref[it] != mine[it] }
            val back = Photo.restore(made.final, fakeKeys)
            assertTrue(name, back.same && back.original.contentEquals(made.original))
            File(out, "$name.final.jpg").writeBytes(made.final)
        }
        File(out, "fake-net.txt").writeText("$total 个系数里有 $differ 个和参考代码不一样\n")
        assertTrue("$differ / $total", differ * 100 <= total)                // 至少 99% 相同
    }

    @Test fun realNet_coefficientChangesMatch_andMarksReadBothWays() {
        val mark = doc.getJSONObject("mark")
        val check = { m: Mark? ->
            assertNotNull(m)
            assertEquals(mark.getInt("no"), m!!.no); assertEquals(mark.getLong("t"), m.t); assertEquals(mark.getInt("key_id"), m.keyId)
            assertEquals(mark.getDouble("lat"), m.lat!!, 180.0 / (1 shl 20)); assertEquals(mark.getDouble("lon"), m.lon!!, 360.0 / (1 shl 20))
        }
        val reference = asset("real.final.jpg")
        check(Photo.read(reference, fakeKeys, model.extractor))                                  // 参考代码写的，设备能读
        assertNull(Photo.read(reference, Keys.derive(ByteArray(16) { (it + 1).toByte() }), model.extractor))        // 另一把假密钥读不出
        val made = Photo.protect(asset("real.jpg"), fakeKeys, ct, mapOf("name" to "\"测试\""), model.embedder)
        assertEquals(doc.getJSONObject("real").getString("original_sha256"), sha256(made.original).hex())
        val (_, mine) = body(made.final)
        val (_, ref) = body(reference)
        assertEquals(ref.size, mine.size)
        val differ = ref.indices.count { ref[it] != mine[it] }
        val touched = ref.indices.count { ref[it].toInt() != 0 || mine[it].toInt() != 0 }       // 两边至少有一边改过的
        val far = ref.indices.maxOf { kotlin.math.abs(ref[it] - mine[it]) }
        File(out, "real-net.txt").writeText("${ref.size} 个系数里有 $differ 个和参考代码不一样；改了 ${mine.count { it.toInt() != 0 }} 个；两边至少一边改过的 $touched 个里 ${touched - differ} 个相同，最多差 $far\n")
        assertTrue("$differ / ${ref.size}", differ * 100 <= ref.size)                         // 计划的口径：全部系数里至少 99% 相同
        assertTrue("差得最多的有 $far", far <= 1)                                              // 不一样的只能是取整时差 1：半精度的网络在不同处理器上算出来有细微差别
        assertTrue("改过的 $touched 个里有 $differ 个不一样", differ * 100 <= touched * 15)    // 更严的口径：只看改过的，至少 85% 相同
        assertTrue(mine.count { it.toInt() != 0 } * 100 > mine.size)
        check(Photo.read(made.final, fakeKeys, model.extractor))
        assertTrue(Photo.restore(made.final, fakeKeys).same)
        File(out, "real.final.jpg").writeBytes(made.final)                                      // 设备写的，留给参考代码读
    }

    companion object {
        private lateinit var model: Model
        @BeforeClass @JvmStatic fun open() { model = Model.open(InstrumentationRegistry.getInstrumentation().targetContext.assets) }
        @AfterClass @JvmStatic fun close() = model.close()
    }
}
