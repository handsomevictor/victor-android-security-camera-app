package app.ocam.crypto

import app.ocam.Fixtures
import app.ocam.Fixtures.prop
import app.ocam.Fixtures.raw16
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 密钥和恢复密钥的文字（F8-1）。规则和 tools/test_ref.py 的一样。 */
class KeysTest {
    private val fake = Fixtures.FAKE_TEST_RECOVERY_KEY                  // 假的，只用于测试

    @Test fun `标准答案：四把派生密钥和恢复密钥的文字`() {
        val v = Fixtures.vectors
        val f = v.getJSONObject("fake_test_recovery_key")
        assertArrayEquals(fake, ByteArray(f.getInt("length")) { (f.getInt("first_byte") + it).toByte() })
        val k = Keys.derive(fake)
        val want = v.getJSONObject("fake_test_derived_keys_sha256")       // 长得像密钥的答案只比 SHA-256
        assertEquals(want.getString("wm/enc"), sha256(k.wmEnc).hex())
        assertEquals(want.getString("wm/mac"), sha256(k.wmMac).hex())
        assertEquals(want.getString("wm/pads"), sha256(k.wmPads).hex())
        assertEquals(want.getString("box/master"), sha256(k.boxMaster).hex())
        assertEquals(v.getString("fake_test_recovery_text_sha256"), sha256(RecoveryText.of(fake).toByteArray()).hex())
    }

    @Test fun `HKDF 的标准答案（RFC 5869 的第 1、2、3 组）`() {
        val h = Fixtures::hex
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            hkdf(h("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"), h("000102030405060708090a0b0c"), h("f0f1f2f3f4f5f6f7f8f9"), 42).hex())
        val seq = { from: Int, n: Int -> ByteArray(n) { (from + it).toByte() } }
        assertEquals("b11e398dc80327a1c8e7f78c596a49344f012eda2d4efad8a050cc4c19afa97c59045a99cac7827271cb41c65e590e09da3275600c2f09b8367793a9aca3db71cc30c58179ec3e87c14c01d5c1f3434f1d87",
            hkdf(seq(0, 80), seq(0x60, 80), seq(0xb0, 80), 82).hex())
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            hkdf(h("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"), ByteArray(0), ByteArray(0), 42).hex())
    }

    @Test fun `恢复密钥写成文字再读回来，不变；小写、空格、把 0 写成 O、把 1 写成 I 或 l 都认`() = prop {
        checkAll(400, raw16, Arb.long()) { rk, seed ->
            val rnd = Random(seed)
            val pick = { s: String -> s[rnd.nextInt(s.length)] }
            val t = RecoveryText.of(rk)
            assertEquals(39, t.length)
            assertArrayEquals(rk, RecoveryText.parse(t))
            val body = t.substring(5).map { c -> pick(when (c) { '0' -> "0Oo"; '1' -> "1IiLl"; else -> "$c${c.lowercaseChar()}" }) }.joinToString("")
            val gap = { listOf("-", " ", "")[rnd.nextInt(3)] }
            assertArrayEquals(rk, RecoveryText.parse("ocK1" + gap() + body.replace("-", gap())))
        }
    }

    @Test fun `恢复密钥抄错一个字符，几乎都能发现（漏掉的不超过千分之二）`() = prop {
        val b32 = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        checkAll(30, raw16) { seed ->
            var miss = 0
            var tried = 0
            for (n in 0 until 8) {                                      // 一次看 8 把密钥、六千多种抄错
                val s = RecoveryText.of(sha256(seed, byteArrayOf(n.toByte())).copyOf(16))
                for (i in 5 until s.length) if (s[i] != '-') for (c in b32) if (c != s[i]) {
                    tried++
                    if (RecoveryText.parse(s.substring(0, i) + c + s.substring(i + 1)) != null) miss++
                }
            }
            assertTrue("$miss / $tried", miss <= .002 * tried)
        }
    }

    @Test fun `假密钥的文字改最后一个字符，认不出来`() {
        val t = RecoveryText.of(fake)
        assertNull(RecoveryText.parse(t.dropLast(1) + if (t.last() != '0') '0' else '1'))
        assertArrayEquals(fake, RecoveryText.parse(t.lowercase()))
        assertArrayEquals(fake, RecoveryText.parse("  " + t.replace("-", " ") + "\n"))
    }

    @Test fun `随便一段文字，只会说“不对”，不会出错`() = prop {
        checkAll(2000, Arb.string(0..60)) { s ->
            RecoveryText.parse(s)?.let { assertEquals(16, it.size) }
            RecoveryText.parse("OCK1-$s")?.let { assertEquals(16, it.size) }
        }
    }

    @Test fun `密钥不会被顺手打印出来`() {
        val k = Keys.derive(fake)
        for (secret in listOf(k.wmEnc, k.wmMac, k.wmPads, k.boxMaster)) assertTrue(secret.hex() !in k.toString())
    }
}
