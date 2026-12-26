package app.ocam.crypto

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Wycheproof 的公开攻击样本（C2SP/wycheproof）：AES-GCM、HMAC-SHA256、HKDF-SHA256。
 * 文件由 python3 tools/models.py fetch 下载到 .local/models/，版本和 SHA-256 写在 tools/models.json。
 * 这里跑的是设备自己的加密库：电脑上过了不等于手机上也过。
 * 样本里的密钥都是公开的测试数据。ECDSA P-384 和 ML-DSA-65 的样本在第 3 步做签名时加。
 */
@RunWith(AndroidJUnit4::class)
class WycheproofOnDeviceTest {
    private fun load(file: String) = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets.open(file).use { String(it.readBytes()) })

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun cases(file: String, pick: (JSONObject) -> Boolean = { true }): List<Pair<JSONObject, JSONObject>> {
        val groups = load(file).getJSONArray("testGroups")
        return (0 until groups.length()).map(groups::getJSONObject).filter(pick).flatMap { g -> g.getJSONArray("tests").let { t -> (0 until t.length()).map { g to t.getJSONObject(it) } } }
    }

    /** 我们只用 256 位密钥、96 位 nonce、128 位标签，所以只取这一组；别的长度 aesGcm 直接拒绝。 */
    @Test fun aesGcm_matchesValidVectors_andRejectsEveryForgedOne() {
        val all = cases("wycheproof-aes_gcm_test.json") { it.getInt("keySize") == 256 && it.getInt("ivSize") == 96 && it.getInt("tagSize") == 128 }
        var valid = 0; var invalid = 0
        for ((_, t) in all) {
            val id = "tcId ${t.getInt("tcId")} ${t.getString("comment")}"
            val key = hex(t.getString("key")); val iv = hex(t.getString("iv")); val aad = hex(t.getString("aad"))
            val msg = hex(t.getString("msg")); val sealed = hex(t.getString("ct") + t.getString("tag"))
            when (t.getString("result")) {
                "valid" -> {
                    assertArrayEquals(id, sealed, Lockbox.aesGcm(Cipher.ENCRYPT_MODE, key, iv, aad, msg))
                    assertArrayEquals(id, msg, Lockbox.aesGcm(Cipher.DECRYPT_MODE, key, iv, aad, sealed))
                    valid++
                }
                "invalid" -> {
                    try { Lockbox.aesGcm(Cipher.DECRYPT_MODE, key, iv, aad, sealed); throw AssertionError("假的也解开了：$id") } catch (e: AEADBadTagException) { invalid++ }
                }
                else -> throw AssertionError("没见过的结果：$id")
            }
        }
        assertTrue("样本太少：$valid 个真的，$invalid 个假的", valid >= 30 && invalid >= 20)
        for ((g, t) in cases("wycheproof-aes_gcm_test.json") { it.getInt("ivSize") != 96 || it.getInt("keySize") != 256 }.take(40)) {       // 别的长度：直接拒绝，不算
            try { Lockbox.aesGcm(Cipher.DECRYPT_MODE, hex(t.getString("key")), hex(t.getString("iv")), hex(t.getString("aad")), hex(t.getString("ct") + t.getString("tag"))); throw AssertionError("长度不对也算了：${g.getInt("ivSize")}") } catch (e: IllegalArgumentException) { assertTrue(true) }
        }
    }

    @Test fun hmacSha256_matchesValidVectors_andNoForgedTagMatches() {
        var valid = 0; var invalid = 0
        for ((g, t) in cases("wycheproof-hmac_sha256_test.json")) {
            val id = "tcId ${t.getInt("tcId")} ${t.getString("comment")}"
            val mine = hmacSha256(hex(t.getString("key")), hex(t.getString("msg"))).copyOf(g.getInt("tagSize") / 8)
            val same = MessageDigest.isEqual(mine, hex(t.getString("tag")))
            when (t.getString("result")) {
                "valid" -> { assertTrue(id, same); valid++ }
                "invalid" -> { assertFalse(id, same); invalid++ }
                else -> throw AssertionError("没见过的结果：$id")
            }
        }
        assertTrue("样本太少：$valid 个真的，$invalid 个假的", valid >= 60 && invalid >= 100)
    }

    @Test fun hkdfSha256_matchesValidVectors_andRefusesOversizedOutput() {
        var valid = 0; var invalid = 0
        for ((_, t) in cases("wycheproof-hkdf_sha256_test.json")) {
            val id = "tcId ${t.getInt("tcId")} ${t.getString("comment")}"
            val run = { hkdf(hex(t.getString("ikm")), hex(t.getString("salt")), hex(t.getString("info")), t.getInt("size")) }
            when (t.getString("result")) {
                "valid" -> if (t.getInt("size") == 0) {
                    try { run(); throw AssertionError("长度 0 也给了：$id") } catch (e: IllegalArgumentException) { assertTrue(true) }      // 我们用不到长度 0，一律拒绝
                } else { assertArrayEquals(id, hex(t.getString("okm")), run()); valid++ }
                "invalid" -> { try { run(); throw AssertionError("太长也给了：$id") } catch (e: IllegalArgumentException) { invalid++ } }
                else -> throw AssertionError("没见过的结果：$id")
            }
        }
        assertTrue("样本太少：$valid 个真的，$invalid 个假的", valid >= 70 && invalid >= 3)
    }
}
