package app.ocam.ui

import app.ocam.mark.Embedder
import app.ocam.mark.Extractor
import app.ocam.Fixtures
import app.ocam.TestPhotos
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自检的逻辑和报告（F20-2）：报告里只有允许的那几项，搜不到私人信息。页面本身在模拟器上测。 */
class SelfTestTest {
    private val probe = object : Probe {
        var heat = 0
        override fun device() = mapOf("maker" to "TestMaker", "model" to "TestPhone", "android" to "17", "patch" to "2026-12-01")
        override fun thermal() = heat
        override fun memory() = intArrayOf(300, 40, 500)
    }
    private val sample = { i: Int -> TestPhotos.photo(100L + i, 1200, 1600, 1, quality = 95) }     // 太小的图水印读不出来：一块要有 256 个点上下
    /** 假的钟：每问一次走 stepMs 毫秒。达不达标就不看这台电脑当时忙不忙。 */
    private fun fakeClock(stepMs: Long): () -> Long { var t = 0L; return { t += stepMs * 1_000_000; t } }
    private fun run(first: Int = 2, then: Int = 3, stepMs: Long = 1) = SelfTest(Fixtures.model, probe, sample, clock = fakeClock(stepMs)).run(first, then)

    /** 报告里允许出现的东西，一层一层写死。多一项就不过。 */
    private val allowed = mapOf(
        "" to setOf("report", "format", "device", "signing", "settings", "first", "consecutive", "summary", "not_yet"),
        "device" to SelfTest.DEVICE_KEYS,
        "signing" to SelfTest.SIGNING_KEYS,
        "settings" to setOf("strength", "cells", "threads", "model"),
        "first[]" to setOf("steps_ms", "total_ms", "restore_ms", "read_ms", "restored_same", "mark_read", "input_bytes", "final_bytes", "thermal", "sign_ms", "signed_bytes", "signed_right"),
        "first[].steps_ms" to app.ocam.mark.Photo.STEPS.toSet(),
        "consecutive" to setOf("total_ms", "thermal"),
        "summary" to setOf("photos", "median_ms", "sign_median_ms", "min_ms", "max_ms", "wrong", "thermal_start", "thermal_max", "peak_native_mb", "peak_java_mb", "peak_total_mb", "pass"))
    private val textAllowed = setOf("report", "device", "settings.model", "not_yet[]")            // 只有这些地方可以是文字，别的都是数字或者对错

    private fun walk(path: String, v: Any) {
        when (v) {
            is JSONObject -> {
                val keys = v.keys().asSequence().toSet()
                assertTrue("报告里多了东西：$path -> ${keys - allowed.getValue(path)}", allowed.getValue(path).containsAll(keys))
                for (key in keys) walk(if (path.isEmpty()) key else "$path.$key", v.get(key))
            }
            is JSONArray -> for (i in 0 until v.length()) walk("$path[]", v.get(i))
            is String -> assertTrue("这里不该有文字：$path = $v", path in textAllowed || path.startsWith("device.") || path.startsWith("signing."))
            else -> assertTrue("$path 是 ${v.javaClass}", v is Number || v is Boolean || v == JSONObject.NULL)
        }
    }

    @Test fun `自检跑得完，每张都能还原、能读水印，报告里只有允许的那几项`() {
        var calls = 0
        val json = SelfTest(Fixtures.model, probe, sample, fakeClock(1)) { done, total, _ -> calls++; assertTrue(done <= total) }.run(2, 3)
        walk("", json)
        val s = json.getJSONObject("summary")
        assertEquals(5, s.getInt("photos"))
        assertEquals(json.getJSONArray("first").toString(), 0, s.getInt("wrong"))
        assertTrue(s.getBoolean("pass"))
        assertEquals(500, s.getInt("peak_total_mb"))
        assertEquals(6, calls)
        val first = json.getJSONArray("first")
        assertEquals(2, first.length())
        for (i in 0 until 2) first.getJSONObject(i).let {
            assertTrue(it.getBoolean("restored_same") && it.getBoolean("mark_read"))
            assertEquals(app.ocam.mark.Photo.STEPS.toSet(), it.getJSONObject("steps_ms").keys().asSequence().toSet())
        }
        assertEquals(3, json.getJSONObject("consecutive").getJSONArray("total_ms").length())
        // 报告的文字里搜不到：恢复密钥、长串的十六进制或 base64（密钥、哈希）、15 位数字（IMEI）、经纬度、电脑上的路径
        val text = json.toString(2)
        for (bad in listOf("OCK1", "(?i)imei", "(?i)serial", "(?i)\\blat\\b|\\blon\\b|latitude|longitude", "[0-9a-fA-F]{32,}", "[A-Za-z0-9+/]{40,}={0,2}", "\\b\\d{15}\\b", "/Users/|/home/|/sdcard/"))
            assertFalse("报告里有不该有的东西：$bad", Regex(bad).containsMatchIn(text))
    }

    @Test fun `太慢就不算达标：中位时间超过 10 秒`() {
        val fast = run(2, 3, stepMs = 9_000).getJSONObject("summary")      // 后 3 张每张正好问两次钟，是 9 秒；前 2 张带着分步计时，更长
        assertEquals(9_000, fast.getLong("median_ms"))
        assertTrue(fast.getBoolean("pass"))
        val slow = run(2, 3, stepMs = 10_001).getJSONObject("summary")
        assertEquals(10_001, slow.getLong("median_ms"))
        assertEquals(0, slow.getInt("wrong"))
        assertEquals(0, slow.getInt("thermal_max"))
        assertFalse(slow.getBoolean("pass"))
    }

    @Test fun `热到降速就不算达标`() {
        probe.heat = 3
        try {
            val s = run(1, 1).getJSONObject("summary")
            assertEquals(3, s.getInt("thermal_max"))
            assertFalse(s.getBoolean("pass"))
        } finally {
            probe.heat = 0
        }
    }

    @Test fun `温控读不到就不算达标`() {
        probe.heat = -1
        try {
            val s = run(1, 1).getJSONObject("summary")
            assertEquals(-1, s.getInt("thermal_max"))
            assertFalse(s.getBoolean("pass"))
        } finally {
            probe.heat = 0
        }
    }

    @Test fun `点了停下，下一块就不再过网络，不用等整张处理完`() {
        lateinit var test: SelfTest
        var blocks = 0
        val counting = Embedder { y, m -> blocks++; if (blocks == 3) test.cancel(); Fixtures.model.embedder.embed(y, m) }
        test = SelfTest(counting, Fixtures.model.extractor, probe, sample)
        try { test.run(1, 0); throw AssertionError("应该停下") } catch (e: SelfTest.Cancelled) { /* 对 */ }
        assertEquals(3, blocks)                                         // 一张有 16 块
    }

    @Test fun `读水印读到一半点了停下，下一块也不再过网络`() {
        lateinit var test: SelfTest
        var blocks = 0
        val counting = Extractor { rgb -> blocks++; if (blocks == 3) test.cancel(); Fixtures.model.extractor.extract(rgb) }
        test = SelfTest(Fixtures.model.embedder, counting, probe, sample)
        try { test.run(1, 0); throw AssertionError("应该停下") } catch (e: SelfTest.Cancelled) { /* 对 */ }
        assertEquals(3, blocks)                                         // 读也是 16 块
    }

    /** 假的签名：在文件开头塞一个 C2PA 段（APP11），内容是随便几个字节。只用于测试。 */
    private fun fakeSigned(core: ByteArray) = core.copyOf(2) + TestPhotos.segment(0xEB, ByteArray(300) { it.toByte() }) + core.copyOfRange(2, core.size)
    private fun signingProbe(sign: (ByteArray) -> ByteArray) = object : Probe by probe {
        override fun signing() = mapOf("ec_where" to "TEE", "pq_where" to "WRAPPED", "pq_note" to "钥匙库不支持：NoSuchAlgorithmException", "ec_birth_certs" to "4", "network_time" to "true")
        override fun sign(core: ByteArray, commitments: List<String>): ByteArray { assertEquals(8, commitments.size); return sign(core) }
    }

    @Test fun `带签名的自检：报告里有钥匙放在哪里、签名用时；签名的时间算进达不达标`() {
        val json = SelfTest(Fixtures.model, signingProbe(::fakeSigned), sample, fakeClock(5_000)).run(2, 3)
        walk("", json)
        assertEquals("TEE", json.getJSONObject("signing").getString("ec_where"))
        val s = json.getJSONObject("summary")
        assertEquals(5_000, s.getLong("median_ms"))
        assertEquals(5_000, s.getLong("sign_median_ms"))                // 处理 5 秒加签名 5 秒，正好 10 秒：达标
        assertEquals(0, s.getInt("wrong"))
        assertTrue(s.getBoolean("pass"))
        json.getJSONArray("first").getJSONObject(0).let {
            assertEquals(5_000, it.getLong("sign_ms"))
            assertTrue(it.getBoolean("signed_right"))
            assertEquals(it.getInt("final_bytes") + 304, it.getInt("signed_bytes"))
        }
        val slow = SelfTest(Fixtures.model, signingProbe(::fakeSigned), sample, fakeClock(5_001)).run(2, 3).getJSONObject("summary")
        assertEquals(0, slow.getInt("wrong"))
        assertFalse(slow.getBoolean("pass"))                            // 各多 1 毫秒，加起来超过 10 秒
        val none = run(2, 3).let { it.getJSONObject("summary").isNull("sign_median_ms") && it.getJSONArray("first").getJSONObject(0).isNull("sign_ms") }
        assertTrue("不测签名时，签名用时应该是空的", none)
    }

    @Test fun `签名动了照片的内容，算不对`() {
        val json = SelfTest(Fixtures.model, signingProbe { core -> fakeSigned(core).also { it[it.size - 3] = (it[it.size - 3].toInt() xor 1).toByte() } }, sample, fakeClock(1)).run(2, 0)
        assertEquals(2, json.getJSONObject("summary").getInt("wrong"))
        assertFalse(json.getJSONObject("summary").getBoolean("pass"))
        assertFalse(json.getJSONArray("first").getJSONObject(0).getBoolean("signed_right"))
        assertTrue(json.getJSONArray("first").getJSONObject(0).getBoolean("restored_same"))
    }

    @Test fun `钥匙的情况里多带一项，直接拒绝`() {
        val nosy = object : Probe by probe { override fun signing() = mapOf("ec_where" to "TEE", "fingerprint" to "abcd") }
        try { SelfTest(Fixtures.model, nosy, sample).run(1, 0); throw AssertionError("应该拒绝") } catch (e: IllegalArgumentException) { /* 对 */ }
    }

    @Test fun `设备信息里多带一项，直接拒绝`() {
        val nosy = object : Probe by probe { override fun device() = mapOf("model" to "X", "imei" to "000000000000000") }
        try { SelfTest(Fixtures.model, nosy, sample).run(1, 0); throw AssertionError("应该拒绝") } catch (e: IllegalArgumentException) { /* 对 */ }
    }

    @Test fun `中途可以停`() {
        lateinit var test: SelfTest
        test = SelfTest(Fixtures.model, probe, sample) { done, _, _ -> if (done == 1) test.cancel() }
        try { test.run(2, 3); throw AssertionError("应该停下") } catch (e: SelfTest.Cancelled) { /* 对 */ }
    }
}
