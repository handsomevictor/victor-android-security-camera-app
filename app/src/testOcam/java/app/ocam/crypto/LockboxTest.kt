package app.ocam.crypto

import app.ocam.Fixtures
import app.ocam.Fixtures.prop
import app.ocam.Fixtures.raw16
import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 锁盒和逐项承诺（F4-1、F4-2）。规则和 tools/test_ref.py 的一样。 */
class LockboxTest {
    private val k = Fixtures.fakeKeys
    private val v = Fixtures.vectors
    private fun bytes(max: Int) = Arb.byteArray(Arb.int(0..max), Arb.byte())
    private fun boxLength(blob: ByteArray) = ByteBuffer.wrap(blob, 20, 4).int

    /** 打不开的两种正常报法：格式不对，或者密钥不对、内容被改过。别的异常都算 bug。 */
    private fun opens(k: Keys, blob: ByteArray): Boolean = try {
        Lockbox.unseal(k, blob); true
    } catch (e: BadLockbox) { false } catch (e: AEADBadTagException) { false }

    @Test fun `标准答案：一张照片的两把密钥、密文、承诺`() {
        val p = v.getJSONObject("photo_keys")
        val salt = Fixtures.hex(p.getString("salt"))
        val key = Lockbox.photoKey(k, salt, "box/photo")
        assertEquals(p.getString("fake_test_box_key_sha256"), sha256(key).hex())
        assertEquals(p.getString("fake_test_patch_key_sha256"), sha256(Lockbox.photoKey(k, salt, "patch/photo")).hex())
        assertEquals(p.getString("aad"), ("ocam/1".toByteArray() + salt).hex())
        assertEquals(p.getString("box_ciphertext_and_tag"), Lockbox.gcm(Cipher.ENCRYPT_MODE, key, salt, p.getString("plaintext_utf8").toByteArray()).hex())
        val c = v.getJSONObject("commitment")
        assertEquals(c.getString("sha256"), Lockbox.commit(Fixtures.hex(c.getString("r")), c.getString("name"), c.getString("value_utf8").toByteArray()).hex())
    }

    @Test fun `锁盒：放进去什么，拿出来就是什么；长度总是 1024 的倍数；每一项的承诺都对得上`() = prop {
        checkAll(200, raw16, Fixtures.fields, bytes(3000)) { rk, fields, patch ->
            val key = Keys.derive(rk)
            val sealed = Lockbox.seal(key, fields, patch)
            val got = Lockbox.unseal(key, sealed.blob)
            assertArrayEquals(patch, got.patch)
            assertEquals(Lockbox.FIELDS.associateWith { fields[it] ?: "null" }, got.box.mapValues { it.value.value })
            assertEquals(0, (boxLength(sealed.blob) - 16) % 1024)
            assertEquals(sha256(sealed.blob).hex(), sealed.record.payloadSha256)
            assertEquals(8, sealed.record.commitments.size)
            for ((i, e) in got.box.entries.withIndex()) {
                val value = e.value.value.toByteArray()
                assertEquals(sealed.record.commitments[i], Base64.getEncoder().encodeToString(Lockbox.commit(e.value.r, e.key, value)))
                assertFalse(Lockbox.commit(e.value.r, e.key, value + ' '.code.toByte()).contentEquals(Lockbox.commit(e.value.r, e.key, value)))
            }
            // 每次都要换盐：密钥由它推出，nonce 固定是 0，盐重复就等于没加密
            assertFalse(Lockbox.seal(key, fields, patch).blob.copyOfRange(4, 20).contentEquals(sealed.blob.copyOfRange(4, 20)))
        }
    }

    @Test fun `锁盒改任何一位都打不开`() = prop {
        checkAll(300, Fixtures.fields, bytes(200), Arb.int(0..1_000_000_000), Arb.int(0..7)) { fields, patch, at, bit ->
            val blob = Lockbox.seal(k, fields, patch).blob
            val i = at % blob.size
            blob[i] = (blob[i].toInt() xor (1 shl bit)).toByte()
            assertFalse("改了第 $i 个字节还能打开", opens(k, blob))
        }
    }

    @Test fun `锁盒截短、加长、乱写，都只会干净地报错`() = prop {
        checkAll(300, bytes(200), Arb.int(0..1_000_000_000), bytes(40)) { patch, cut, extra ->
            val blob = Lockbox.seal(k, mapOf("name" to "\"x\""), patch).blob
            assertFalse(opens(k, blob.copyOf(cut % blob.size)))
            assertFalse(opens(k, blob + 0))
            assertFalse(opens(k, extra))
            assertFalse(opens(k, "OC01".toByteArray() + extra))
        }
    }

    @Test fun `锁盒后面多出字节、少了字节，报的是“格式不对”，不是“密钥不对”`() {
        val blob = Lockbox.seal(k, mapOf("name" to "\"测试\""), ByteArray(500) { it.toByte() }).blob
        for (bad in listOf(blob + byteArrayOf(0), blob + ByteArray(1024), blob.copyOf(blob.size - 1), blob.copyOf(27), ByteArray(0))) {
            try { Lockbox.unseal(k, bad); throw AssertionError("长度不对的锁盒也打开了") } catch (e: BadLockbox) { assertTrue(e.message!!.contains("格式")) }
        }
    }

    @Test fun `换一把密钥打不开`() = prop {
        checkAll(100, raw16, Fixtures.fields, bytes(100)) { other, fields, patch ->
            if (!other.contentEquals(Fixtures.FAKE_TEST_RECOVERY_KEY)) {
                try {
                    Lockbox.unseal(Keys.derive(other), Lockbox.seal(k, fields, patch).blob)
                    throw AssertionError("换了密钥还能打开")
                } catch (e: GeneralSecurityException) {
                    assertTrue(e is AEADBadTagException)
                }
            }
        }
    }

    @Test fun `逐项关掉，结构和长度都不变：外人看不出关了哪几项`() {
        val full = mapOf("name" to "\"张三\"", "user" to "\"zs\"", "place" to "{\"lat\": 48.8566, \"lon\": 2.3522, \"acc\": 12.5}", "phone" to "{\"model\": \"X\", \"os\": \"17\"}",
            "hwid" to "{\"imei1\": \"000000000000000\"}", "note" to "\"备注\"", "camera" to "{\"iso\": 100, \"zoom\": 1.0}", "origin" to "{\"sha256\": \"${"0".repeat(64)}\"}")
        val patch = ByteArray(5000) { it.toByte() }
        val base = Lockbox.seal(k, full, patch)
        for (off in Lockbox.FIELDS.map { setOf(it) } + setOf(Lockbox.FIELDS.toSet())) {
            val sealed = Lockbox.seal(k, full - off, patch)
            assertEquals("关掉 $off", base.blob.size, sealed.blob.size)
            assertEquals(boxLength(base.blob), boxLength(sealed.blob))
            assertEquals(8, sealed.record.commitments.size)
            val box = Lockbox.unseal(k, sealed.blob).box
            assertEquals(Lockbox.FIELDS, box.keys.toList())
            for (n in Lockbox.FIELDS) assertEquals(if (n in off) "null" else full.getValue(n), box.getValue(n).value)
        }
    }

    @Test fun `不认识的项、编码不对的文字，直接拒绝`() {
        for (bad in listOf(mapOf("nickname" to "\"x\""), mapOf("name" to "\"\ud800\""))) {
            try { Lockbox.seal(k, bad, ByteArray(0)); throw AssertionError("应该拒绝") } catch (e: IllegalArgumentException) { /* 对 */ }
        }
    }

    @Test fun `写出来的 JSON 和 Python 的一样`() {
        assertEquals("\"a\\\"b\\\\c\\n\\r\\t\\b\\f\\u0001\\u001f 测试 \uD83D\uDE00\"", Lockbox.quote("a\"b\\c\n\r\t\b\u000c\u0001\u001f 测试 \uD83D\uDE00"))
    }
}
