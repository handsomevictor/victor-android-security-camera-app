package app.ocam.mark

import app.ocam.Fixtures
import app.ocam.crypto.Keys
import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用真的 Pixel Seal 网络（半精度 ONNX），和参考代码处理同一张样张对答案。 */
class RealModelTest {
    private val k = Fixtures.fakeKeys
    private val doc = Fixtures.golden
    private val mark = doc.getJSONObject("mark")

    private fun check(m: Mark?) {
        assertNotNull(m)
        assertEquals(mark.getInt("no"), m!!.no)
        assertEquals(mark.getInt("key_id"), m.keyId)
        assertEquals(mark.getLong("t"), m.t)
        assertEquals(mark.getDouble("lat"), m.lat!!, 180.0 / (1 shl 20))
        assertEquals(mark.getDouble("lon"), m.lon!!, 360.0 / (1 shl 20))
    }

    @Test fun `参考代码写的水印，这边读得出；换一把钥匙读不出`() {
        val final = Fixtures.goldenFile("real.final.jpg")
        check(Photo.read(final, k, Fixtures.model.extractor))
        assertNull(Photo.read(final, Keys.derive(ByteArray(16) { (it + 1).toByte() }), Fixtures.model.extractor))       // 另一把假钥匙
        assertNull(Photo.read(Fixtures.goldenFile("real.jpg"), k, Fixtures.model.extractor))                            // 没有水印的原图
    }

    @Test fun `同一张照片，系数改动至少 99% 和参考代码相同，写出来的能读、能还原`() {
        val out = Photo.protect(Fixtures.goldenFile("real.jpg"), k, Fixtures.hex(doc.getString("encrypted")), mapOf("name" to "\"测试\""), Fixtures.model.embedder)
        assertEquals(doc.getJSONObject("real").getString("original_sha256"), sha256(out.original).hex())
        val (_, body) = Fixtures.patchOf(out.final)
        val (_, ref) = Fixtures.patchOf(Fixtures.goldenFile("real.final.jpg"))
        assertEquals(ref.size, body.size)
        val same = body.indices.count { body[it] == ref[it] }
        println("真网络：${body.size} 个系数里有 ${body.size - same} 个和参考代码不一样；改了 ${body.count { it.toInt() != 0 }} 个")
        assertTrue(same >= body.size * .99)
        assertTrue(body.count { it.toInt() != 0 } > body.size / 100)                    // 不能是“都没改，所以都一样”
        check(Photo.read(out.final, k, Fixtures.model.extractor))
        val back = Photo.restore(out.final, k)
        assertTrue(back.same && back.original.contentEquals(out.original))
    }
}
