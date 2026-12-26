package app.ocam.crypto

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.ocam.mark.Bch
import app.ocam.mark.Mark128
import app.ocam.mark.Pads
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** tools/vectors.json 的标准答案，在设备自己的加密库上再对一遍：电脑上过了不等于手机上也过。 */
@RunWith(AndroidJUnit4::class)
class OnDeviceVectorsTest {
    private val v = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets.open("vectors.json").use { String(it.readBytes()) })

    /** 假的恢复密钥，只用于测试：字节 0 到 15。现算，不写成字面值。 */
    private val fake = ByteArray(16) { it.toByte() }
    private val k = Keys.derive(fake)
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test fun keys_andRecoveryText() {
        val want = v.getJSONObject("fake_test_derived_keys_sha256")
        assertEquals(want.getString("wm/enc"), sha256(k.wmEnc).hex())
        assertEquals(want.getString("wm/mac"), sha256(k.wmMac).hex())
        assertEquals(want.getString("wm/pads"), sha256(k.wmPads).hex())
        assertEquals(want.getString("box/master"), sha256(k.boxMaster).hex())
        val text = RecoveryText.of(fake)
        assertEquals(v.getString("fake_test_recovery_text_sha256"), sha256(text.toByteArray()).hex())
        assertArrayEquals(fake, RecoveryText.parse(text.lowercase().replace('0', 'o')))
        assertNull(RecoveryText.parse(text.dropLast(1) + if (text.last() != '0') '0' else '1'))
    }

    @Test fun mark_codeword_pads_softDecode() {
        val m = v.getJSONObject("mark")
        val ct = Mark128.pack(k, m.getLong("t_unix"), m.getDouble("lat"), m.getDouble("lon"), m.getInt("key_id"), m.getInt("no"))
        assertEquals(m.getString("encrypted"), ct.hex())
        val code = Bch.encode(ct)
        assertEquals(m.getString("codeword_256"), ByteArray(32) { b -> (0 until 8).fold(0) { x, i -> x shl 1 or code[b * 8 + i].toInt() }.toByte() }.hex())
        assertEquals(m.getString("without_location_encrypted"), Mark128.pack(k, m.getLong("t_unix"), null, null, m.getInt("key_id"), m.getInt("no")).hex())
        assertEquals(12345, Mark128.unpack(k, ct)!!.no)
        assertEquals(v.getJSONObject("pads").getString("sha256_of_256x16_bytes"), sha256(Pads(k).bytes()).hex())
        val s = v.getJSONObject("soft_decode")
        assertEquals(s.getString("decodes_to"), Bch.decode(FloatArray(256) { s.getJSONArray("soft").getDouble(it).toFloat() })!!.hex())
    }

    @Test fun lockbox_matchesVectors_roundTrips_andRejectsTampering() {
        val p = v.getJSONObject("photo_keys")
        val salt = hex(p.getString("salt"))
        val key = Lockbox.photoKey(k, salt, "box/photo")
        assertEquals(p.getString("fake_test_box_key_sha256"), sha256(key).hex())
        assertEquals(p.getString("box_ciphertext_and_tag"), Lockbox.gcm(Cipher.ENCRYPT_MODE, key, salt, p.getString("plaintext_utf8").toByteArray()).hex())
        val c = v.getJSONObject("commitment")
        assertEquals(c.getString("sha256"), Lockbox.commit(hex(c.getString("r")), c.getString("name"), c.getString("value_utf8").toByteArray()).hex())

        val patch = ByteArray(3000) { (it * 7).toByte() }
        val sealed = Lockbox.seal(k, mapOf("name" to "\"测试 \\\" \\n\"", "note" to "\"\uD83D\uDE00\""), patch)
        val opened = Lockbox.unseal(k, sealed.blob)
        assertArrayEquals(patch, opened.patch)
        assertEquals("\"测试 \\\" \\n\"", opened.box.getValue("name").value)
        assertEquals("null", opened.box.getValue("hwid").value)
        assertFalse(Lockbox.seal(k, emptyMap(), patch).blob.copyOfRange(4, 20).contentEquals(sealed.blob.copyOfRange(4, 20)))
        for (i in sealed.blob.indices step 37) {                        // 改任何一位都打不开
            val bad = sealed.blob.clone().also { it[i] = (it[i].toInt() xor 4).toByte() }
            val opens = try { Lockbox.unseal(k, bad); true } catch (e: BadLockbox) { false } catch (e: AEADBadTagException) { false }
            assertFalse("改了第 $i 个字节还能打开", opens)
        }
        try { Lockbox.unseal(Keys.derive(ByteArray(16) { 5 }), sealed.blob); throw AssertionError("换了密钥还能打开") } catch (e: AEADBadTagException) { assertTrue(true) }
    }
}
