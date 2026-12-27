package app.ocam.sign

import app.ocam.Fixtures.prop
import app.ocam.TestPhotos
import app.ocam.mark.Segments
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.bind
import io.kotest.property.checkAll
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第二签名的软件实现（F8-2 的一半），和“去掉 C2PA 段”（F6-4）。 */
class SignPureTest {
    @Test fun `软件的 ML-DSA-65：签了能验；改消息、改签名、换公钥都验不过`() {
        val a = SoftPq.generate()
        val b = SoftPq.generate()
        assertEquals(SoftPq.PUB_BYTES, a.pub.size)
        val msg = "ocam/pq/1 测试".toByteArray()
        val sig = SoftPq.sign(a.pkcs8, msg)
        assertEquals(SoftPq.SIG_BYTES, sig.size)
        assertTrue(SoftPq.verify(a.pub, msg, sig))
        assertFalse(SoftPq.verify(b.pub, msg, sig))
        assertFalse(SoftPq.verify(a.pub, msg + 0, sig))
        assertFalse(SoftPq.verify(a.pub, msg, sig.copyOf(sig.size - 1)))
        assertFalse(SoftPq.verify(a.pub.copyOf(a.pub.size - 1), msg, sig))
        assertFalse(SoftPq.verify(a.pub, msg, ByteArray(SoftPq.SIG_BYTES)))
        for (at in listOf(0, 1, sig.size / 2, sig.size - 1)) assertFalse(SoftPq.verify(a.pub, msg, sig.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }))
        for (at in listOf(0, a.pub.size / 2, a.pub.size - 1)) assertFalse(SoftPq.verify(a.pub.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }, msg, sig))
    }

    @Test fun `公钥的标准包装只认 ML-DSA-65 的`() {
        val raw = ByteArray(SoftPq.PUB_BYTES) { it.toByte() }
        val a = SoftPq.generate()
        val spki = java.security.KeyFactory.getInstance("ML-DSA", org.bouncycastle.jce.provider.BouncyCastleProvider())
            .generatePublic(java.security.spec.X509EncodedKeySpec(byteArrayOf(0x30, 0x82.toByte(), 0x07, 0xB2.toByte(), 0x30, 0x0B, 0x06, 0x09, 0x60, 0x86.toByte(), 0x48, 0x01, 0x65, 0x03, 0x04, 0x03, 0x12, 0x03, 0x82.toByte(), 0x07, 0xA1.toByte(), 0x00) + a.pub)).encoded
        assertArrayEquals(a.pub, SoftPq.raw(spki))
        for (bad in listOf(raw, spki.copyOf(spki.size - 1), spki.copyOf().also { it[16] = 0x13 }, ByteArray(0)))      // 0x13 是 ML-DSA-87
            try { SoftPq.raw(bad); throw AssertionError("应该拒绝") } catch (e: IllegalArgumentException) { /* 对 */ }
    }

    private class Part(val pad: Int, val marker: Int, val data: ByteArray)

    @Test fun `去掉 C2PA 段：只少了 APP11，别的字节一个不丢，连垫的 FF 也留着`() = prop {
        val image = TestPhotos.photo(3, 32, 32, 1).let { j -> Segments.walk(j).last().let { j.copyOfRange(it.start, it.end) } }       // 从 FFDA 到文件末尾
        val markers = listOf(0xE0, 0xE1, 0xE2, 0xEA, 0xEB, 0xEB, 0xEC, 0xFE, 0xDB)
        val part = Arb.bind(Arb.int(0..3), Arb.int(markers.indices), Arb.byteArray(Arb.int(0..40), Arb.byte())) { pad, m, data -> Part(pad, markers[m], data) }
        checkAll(500, Arb.list(part, 0..12), Arb.int(0..2), Arb.boolean()) { parts, lastPad, _ ->
            val ff = { n: Int -> ByteArray(n) { 0xFF.toByte() } }
            val soi = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
            val all = soi + parts.fold(ByteArray(0)) { acc, p -> acc + ff(p.pad) + TestPhotos.segment(p.marker, p.data) } + ff(lastPad) + image
            val want = soi + parts.fold(ByteArray(0)) { acc, p -> acc + ff(p.pad) + (if (p.marker == 0xEB) ByteArray(0) else TestPhotos.segment(p.marker, p.data)) } + ff(lastPad) + image
            val got = Segments.stripC2pa(all)
            assertArrayEquals(want, got)
            assertArrayEquals(got, Segments.stripC2pa(got))                 // 再去一次不变
            if (parts.none { it.marker == 0xEB }) assertArrayEquals(all, got)
        }
    }

    @Test fun `去掉 C2PA 段：图像数据里长得像 APP11 的字节不动`() {
        val jpg = TestPhotos.photo(4, 48, 48, 1)
        val tail = byteArrayOf(0xFF.toByte(), 0xEB.toByte(), 0, 4, 1, 2)
        assertArrayEquals(jpg + tail, Segments.stripC2pa(jpg + tail))
    }
}
