package app.ocam.mark

import app.ocam.Fixtures
import app.ocam.Fixtures.prop
import app.ocam.Fixtures.raw16
import app.ocam.crypto.Keys
import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import io.kotest.property.Arb
import io.kotest.property.arbitrary.double
import io.kotest.property.arbitrary.filter
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.pair
import io.kotest.property.checkAll
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 隐形水印里的 128 位、纠错码、密码本。规则和 tools/test_ref.py 的一样。 */
class MarkTest {
    private val k = Fixtures.fakeKeys
    private val v = Fixtures.vectors
    private fun bits(code: ByteArray) = ByteArray(code.size / 8) { b -> (0 until 8).fold(0) { x, i -> x shl 1 or code[b * 8 + i].toInt() }.toByte() }
    private fun signs(code: ByteArray) = FloatArray(256) { 2f * code[it] - 1 }

    @Test fun `标准答案：密文、256 位编码、没有位置的密文`() {
        val m = v.getJSONObject("mark")
        val ct = Mark128.pack(k, m.getLong("t_unix"), m.getDouble("lat"), m.getDouble("lon"), m.getInt("key_id"), m.getInt("no"))
        assertEquals(m.getString("encrypted"), ct.hex())
        assertEquals(m.getString("codeword_256"), bits(Bch.encode(ct)).hex())
        assertEquals(m.getString("without_location_encrypted"), Mark128.pack(k, m.getLong("t_unix"), null, null, m.getInt("key_id"), m.getInt("no")).hex())
        assertEquals(Mark(1, m.getLong("t_unix"), 1, 12345, null, null), Mark128.unpack(k, Fixtures.hex(m.getString("without_location_encrypted"))))
    }

    @Test fun `标准答案：密码本`() {
        val p = Pads(k)
        val want = v.getJSONObject("pads")
        assertEquals(want.getString("sha256_of_256x16_bytes"), sha256(p.bytes()).hex())
        val rows = want.getJSONArray("first_rows")
        for (j in 0 until rows.length()) assertEquals(rows.getString(j), (0 until 16).joinToString("") { p[j, it].toString() })
    }

    @Test fun `标准答案：软判决译码`() {
        val s = v.getJSONObject("soft_decode")
        val soft = s.getJSONArray("soft")
        assertEquals(s.getString("decodes_to"), Bch.decode(FloatArray(256) { soft.getDouble(it).toFloat() })!!.hex())
    }

    @Test fun `水印内容加密再解开，时间和编号不变，位置误差不超过半格`() = prop {
        val real = { lo: Double, hi: Double -> Arb.double(lo, hi).filter { it >= lo && it <= hi } }          // Kotest 会塞进 NaN，这里不要
        val place = Arb.pair(real(-90.0, 90.0), real(-180.0, 180.0)).orNull(.2)
        checkAll(600, raw16, Arb.long(0L..0xFFFFFFFFL), place, Arb.int(0..255), Arb.int(0 until (1 shl 20))) { rk, t, where, kid, no ->
            val key = Keys.derive(rk)
            val d = Mark128.unpack(key, Mark128.pack(key, Mark128.EPOCH + t, where?.first, where?.second, kid, no))!!
            assertEquals(listOf(1, Mark128.EPOCH + t, kid, no), listOf(d.ver, d.t, d.keyId, d.no))
            if (where == null) {
                assertNull(d.lat); assertNull(d.lon)
            } else {                                                    // 解出来的是格子的中心，所以最多差半格
                val half = { span: Double -> span / ((1 shl 20) - 1) / 2 * (1 + 1e-9) }
                assertEquals(where.first, d.lat!!, half(180.0)); assertEquals(where.second, d.lon!!, half(360.0))
            }
        }
    }

    @Test fun `随便一串数，或者换一把密钥，都解不开`() = prop {
        var lucky = 0                                                   // 校验只有 24 位，每试一次有 1/1600 万的机会碰巧通过；4000 次里碰上 2 次的机会是亿分之三
        checkAll(2000, raw16, raw16, raw16) { rk, other, ct ->
            val key = Keys.derive(rk)
            if (Mark128.unpack(key, ct) != null) lucky++
            if (!rk.contentEquals(other) && Mark128.unpack(Keys.derive(other), Mark128.pack(key, Mark128.EPOCH, 1.0, 2.0, 3, 4)) != null) lucky++
        }
        assertTrue("4000 次里有 $lucky 次解开了", lucky <= 1)
    }

    @Test fun `超出范围的输入直接拒绝`() {
        for (bad in listOf<() -> Unit>(
            { Mark128.pack(k, Mark128.EPOCH - 1, null, null, 0, 0) }, { Mark128.pack(k, Mark128.EPOCH + (1L shl 32), null, null, 0, 0) },
            { Mark128.pack(k, Mark128.EPOCH, 90.1, 0.0, 0, 0) }, { Mark128.pack(k, Mark128.EPOCH, 0.0, -180.1, 0, 0) }, { Mark128.pack(k, Mark128.EPOCH, Double.NaN, 0.0, 0, 0) },
            { Mark128.pack(k, Mark128.EPOCH, 1.0, null, 0, 0) }, { Mark128.pack(k, Mark128.EPOCH, null, null, 256, 0) }, { Mark128.pack(k, Mark128.EPOCH, null, null, 0, -1) },
            { Mark128.unpack(k, ByteArray(15)) }, { Bch.encode(ByteArray(17)) }, { Bch.decode(FloatArray(255)) }, { Bch.decode(FloatArray(256) { Float.NaN }) })) {
            try { bad(); throw AssertionError("应该拒绝") } catch (e: IllegalArgumentException) { /* 对 */ }
        }
    }

    @Test fun `位置不会被顺手打印出来`() {
        val m = Mark128.unpack(k, Mark128.pack(k, Mark128.EPOCH + 5, 48.8566, 2.3522, 1, 2))!!
        assertTrue("48" !in m.toString() && "2.35" !in m.toString())
    }

    @Test fun `纠错：256 位里错 12 位，而且错的那些把握较低，总能救回来`() = prop {
        checkAll(120, raw16, Arb.long()) { ct, seed ->
            val g = Random(seed)
            val s = signs(Bch.encode(ct)).also { for (i in it.indices) it[i] *= (.6 + .8 * g.nextDouble()).toFloat() }
            (0 until 256).shuffled(g).take(12).forEach { s[it] *= -.5f }
            assertArrayEquals(ct, Bch.decode(s))
        }
    }

    @Test fun `纠错：没有错的时候原样读回，256 位的奇偶总是偶数`() = prop {
        checkAll(300, raw16) { ct ->
            val code = Bch.encode(ct)
            assertArrayEquals(ct, bits(code).copyOf(16))                // 信息在最前面
            assertEquals(0, code.sum() % 2)
            assertArrayEquals(ct, Bch.decode(signs(code)))
        }
    }

    @Test fun `纠错在大噪声下的本事：平均要错四分之一时，200 次里至少读出 100 次`() {
        val g = Random(5)
        var ok = 0
        repeat(200) {
            val ct = ByteArray(16).also(g::nextBytes)
            val s = signs(Bch.encode(ct)).also { for (i in it.indices) it[i] = (it[i] * 1.2 + g.nextGaussian()).toFloat() }
            if (Bch.decode(s)?.contentEquals(ct) == true) ok++
        }
        assertTrue("$ok", ok >= 100)
    }

    @Test fun `密码本：每一位正好在 8 块里翻转；换一把密钥就完全不同`() = prop {
        checkAll(15, raw16, raw16) { a, b ->
            val p = Pads(Keys.derive(a)); val q = Pads(Keys.derive(b))
            for (j in 0 until 256) assertEquals(8, (0 until 16).sumOf { p[j, it] })
            if (!a.contentEquals(b)) {
                val same = (0 until 256 * 16).count { p[it / 16, it % 16] == q[it / 16, it % 16] } / 4096.0
                assertTrue("$same", same > .4 && same < .6)
            }
        }
    }

    @Test fun `投票：16 块各自只读对七成多，合起来读得出`() {
        val g = Random(0)
        val p = Pads(k)
        val ct = Mark128.pack(k, Mark128.EPOCH + 30_000_000, 48.8566, 2.3522, 1, 12345)
        val s = signs(Bch.encode(ct))
        val logits = (0 until 16).associateWith { c -> FloatArray(256) { (s[it] * (1 - 2 * p[it, c]) * .75 + g.nextGaussian()).toFloat() } }
        assertEquals(12345, Mark128.unpack(k, Bch.decode(Photo.vote(logits, p))!!)!!.no)
        val naive = FloatArray(256) { i -> logits.values.sumOf { it[i].toDouble() }.toFloat() }              // 不按密码本翻回来、直接加：读不出
        assertTrue(Bch.decode(naive)?.let { Mark128.unpack(k, it) } == null)
    }
}
