package app.ocam.sign

import app.ocam.Fixtures
import app.ocam.Fixtures.prop
import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.orNull
import io.kotest.property.checkAll
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 公开记录、时间说明、指纹（PLAN.md 5.4，F7 的前 5 条）。标准答案在 tools/vectors.json，和参考代码算的一样。 */
class RecordTest {
    private val v = Fixtures.vectors

    private fun statement(o: JSONObject) = TimeStatement(o.getString("phone"), o.getBoolean("phone_auto"),
        if (o.isNull("os_network")) null else o.getString("os_network"), if (o.isNull("gnss")) null else o.getString("gnss"))

    @Test fun `标准答案：时间说明的哈希、第二签名签的内容、指纹`() {
        val t = v.getJSONObject("time_hash")
        val time = statement(t.getJSONObject("time"))
        assertEquals(t.getString("sha256"), time.hash().hex())
        val p = v.getJSONObject("pq_message")
        val commitments = p.getJSONArray("commitments").let { a -> (0 until a.length()).map { Fixtures.hex(a.getString(it)) } }
        assertEquals(p.getString("message"), Record.pqMessage(p.getString("core_utf8").toByteArray(), commitments, time.hash(), p.getString("root_der_utf8").toByteArray()).hex())
        val f = v.getJSONObject("fingerprint")
        val root = f.getString("root_der_utf8").toByteArray()
        assertEquals(f.getString("with_pq"), Record.fingerprint(root, f.getString("pq_pub_utf8").toByteArray()))
        assertEquals(f.getString("without_pq"), Record.fingerprint(root, null))
        assertEquals(f.getString("without_pq"), Record.fingerprint(root, ByteArray(0)))
    }

    @Test fun `时间说明：手机时间带时区，核对时间是 UTC，都只到秒；写进记录再读回来不变`() = prop {
        val zones = listOf("UTC", "Europe/Paris", "Asia/Shanghai", "America/St_Johns", "Asia/Kathmandu", "Pacific/Auckland").map(ZoneId::of)
        checkAll(300, Arb.long(1_700_000_000_000L..2_500_000_000_000L), Arb.int(0 until zones.size), Arb.boolean(), Arb.long(-90_000_000L..90_000_000L).orNull(.3), Arb.long(-90_000_000L..90_000_000L).orNull(.5)) { ms, z, auto, dn, dg ->
            val shutter = Instant.ofEpochMilli(ms)
            val t = TimeStatement.of(shutter, zones[z], auto, dn?.let { shutter.plusMillis(it) }, dg?.let { shutter.plusMillis(it) })
            assertTrue(t.phone, Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d[+-]\d\d:\d\d""").matches(t.phone))
            assertEquals(shutter.epochSecond, java.time.OffsetDateTime.parse(t.phone).toEpochSecond())
            assertEquals(zones[z].rules.getOffset(shutter), java.time.OffsetDateTime.parse(t.phone).offset)
            for (other in listOfNotNull(t.osNetwork, t.gnss)) assertTrue(other, Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ""").matches(other))
            assertEquals(dn == null, t.osNetwork == null)
            assertEquals(dg == null, t.gnss == null)
            val o = JSONObject(t.json().toString())                     // 走一遍文字，和真的写进文件再读出来一样
            assertEquals("phone_clock", o.getString("source"))
            assertEquals(true, o.get("changeable"))
            assertEquals(TimeStatement.NOTE_ZH, o.getString("note_zh"))
            assertEquals(TimeStatement.NOTE_EN, o.getString("note_en"))
            assertEquals(setOf("source", "changeable", "phone", "phone_auto", "os_network", "gnss", "note_zh", "note_en"), o.keys().asSequence().toSet())
            val back = TimeStatement.parse(o)
            assertEquals(listOf(t.phone, t.phoneAuto, t.osNetwork, t.gnss), listOf(back.phone, back.phoneAuto, back.osNetwork, back.gnss))
            assertArrayEquals(t.hash(), back.hash())
            // 和核对时间差多少：先用系统网络时间，没有再用卫星时间
            val ref = dn ?: dg
            if (ref == null) assertNull(t.gapSeconds())
            else assertEquals(shutter.epochSecond - shutter.plusMillis(ref).epochSecond, t.gapSeconds())
        }
    }

    @Test fun `时间说明里的固定字句和参考代码的一字不差，没有“已证明”这类说法`() {
        val demo = java.io.File(Fixtures.root, "tools/sign_demo.py").readText()
        assertTrue(demo.contains("NOTE_ZH = \"" + TimeStatement.NOTE_ZH + "\""))
        val en = Regex("""NOTE_EN = \("(.*?)"\s*\n\s*"(.*?)"\)""").find(demo)!!.let { it.groupValues[1] + it.groupValues[2] }
        assertEquals(en, TimeStatement.NOTE_EN)
        assertEquals("Time from phone clock; it can be changed. 时间来自手机时钟，可以被更改。", TimeStatement.EXIF_NOTE)
        for (s in listOf(TimeStatement.NOTE_ZH, TimeStatement.EXIF_NOTE)) assertFalse(s, s.contains("已证明"))
    }

    @Test fun `时间说明改任何一项，哈希都变；格式不对的读不进来`() {
        val a = TimeStatement("2026-12-25T11:02:33+01:00", true, "2026-12-25T10:02:33Z", null)
        val others = listOf(TimeStatement("2026-12-25T11:02:34+01:00", true, "2026-12-25T10:02:33Z", null), TimeStatement(a.phone, false, a.osNetwork, null),
            TimeStatement(a.phone, true, null, null), TimeStatement(a.phone, true, null, a.osNetwork), TimeStatement(a.phone, true, a.osNetwork, a.osNetwork))
        assertEquals(others.size + 1, (others + a).map { it.hash().hex() }.toSet().size)
        for (bad in listOf("""{"source":"gps","changeable":true,"phone":"x","phone_auto":true}""", """{"source":"phone_clock","changeable":false,"phone":"x","phone_auto":true}""",
            """{"source":"phone_clock","changeable":true,"phone_auto":true}""", """{"source":"phone_clock","changeable":true,"phone":"x","phone_auto":"yes"}""", """{"source":"phone_clock","changeable":true,"phone":5,"phone_auto":true}"""))
            try { TimeStatement.parse(JSONObject(bad)); throw AssertionError("应该拒绝：$bad") } catch (e: IllegalArgumentException) { /* 对 */ }
    }

    @Test fun `公开记录的样子和 PLAN 5_4 一样；没有第二签名时 pq 是 null`() {
        val time = TimeStatement("2026-12-25T11:02:33+01:00", true, "2026-12-25T10:02:33Z", null)
        val com = (0 until 8).map { Base64.getEncoder().encodeToString(ByteArray(32) { _ -> it.toByte() }) }
        val full = JSONObject(Record.build(time, com, "PEM", PqPart(byteArrayOf(1, 2, 3), byteArrayOf(4, 5))).toString())
        assertEquals(setOf("v", "time", "commitments", "signer", "pq"), full.keys().asSequence().toSet())
        assertEquals(1, full.getInt("v"))
        assertEquals(com, full.getJSONArray("commitments").let { a -> (0 until a.length()).map(a::getString) })
        assertEquals("PEM", full.getString("signer"))
        val pq = full.getJSONObject("pq")
        assertEquals(listOf("ML-DSA-65", "AQID", "BAU="), listOf(pq.getString("alg"), pq.getString("pub"), pq.getString("sig")))
        assertTrue(JSONObject(Record.build(time, com, "PEM", null).toString()).isNull("pq"))
        assertTrue(JSONObject(Record.build(time, com, "PEM", PqPart(byteArrayOf(1), null)).toString()).getJSONObject("pq").isNull("sig"))
        assertFalse(full.toString().contains("水印") || full.toString().lowercase().contains("watermark"))      // 公开部分不提隐形水印（F6 第 3 条）
        try { Record.build(time, com.drop(1), "PEM", null); throw AssertionError("应该拒绝") } catch (e: IllegalArgumentException) { /* 对 */ }
    }

    @Test fun `指纹：换根证书或者换第二把公钥都会变；给人看的是 4 个一组`() = prop {
        checkAll(200, Arb.byteArray(Arb.int(1..600), Arb.byte()), Arb.byteArray(Arb.int(1..2000), Arb.byte())) { root, pub ->
            val f = Record.fingerprint(root, pub)
            assertTrue(Regex("[0-9a-f]{64}").matches(f))
            assertFalse(f == Record.fingerprint(root + 0, pub))
            assertFalse(f == Record.fingerprint(root, pub + 0))
            assertFalse(f == Record.fingerprint(root, null))
            val shown = Record.groups(f)
            assertEquals(16, shown.split(" ").size)
            assertEquals(f, shown.replace(" ", "").lowercase())
        }
    }

    @Test fun `第二签名签的内容：每一段改了都会变，承诺的个数和长度不对直接拒绝`() = prop {
        val b32 = Arb.byteArray(Arb.constant(32), Arb.byte())
        checkAll(100, Arb.byteArray(Arb.int(0..300), Arb.byte()), b32, b32, Arb.byteArray(Arb.int(1..300), Arb.byte()), Arb.int(0 until 8)) { core, c, th, root, i ->
            val com = (0 until 8).map { n -> sha256(c, byteArrayOf(n.toByte())) }
            val m = Record.pqMessage(core, com, th, root)
            assertEquals(9 + 32 + 8 * 32 + 32 + 32, m.size)
            val flip = { b: ByteArray -> b.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() } }
            assertFalse(m.contentEquals(Record.pqMessage(core + 1, com, th, root)))
            assertFalse(m.contentEquals(Record.pqMessage(core, com.mapIndexed { n, x -> if (n == i) flip(x) else x }, th, root)))
            assertFalse(m.contentEquals(Record.pqMessage(core, com, flip(th), root)))
            assertFalse(m.contentEquals(Record.pqMessage(core, com, th, flip(root))))
            if (i < 7) assertFalse(m.contentEquals(Record.pqMessage(core, com.toMutableList().also { val x = it[i]; it[i] = it[i + 1]; it[i + 1] = x }, th, root)))       // 顺序固定，换了位置也算改
            for (bad in listOf(com.drop(1), com + com[0], com.mapIndexed { n, x -> if (n == i) x.copyOf(31) else x }))
                try { Record.pqMessage(core, bad, th, root); throw AssertionError("应该拒绝") } catch (e: IllegalArgumentException) { /* 对 */ }
        }
    }

    @Test fun `ECDSA 签名从 DER 换成固定长度：和系统签出来的对得上，r 和 s 很小、最高位是 1 的情况都对`() = prop {
        val n = 48
        fun der(r: BigInteger, s: BigInteger): ByteArray {
            fun int(x: BigInteger) = x.toByteArray().let { byteArrayOf(2, it.size.toByte()) + it }
            val body = int(r) + int(s)
            return (if (body.size < 128) byteArrayOf(0x30, body.size.toByte()) else byteArrayOf(0x30, 0x81.toByte(), body.size.toByte())) + body
        }
        fun fixed(x: BigInteger) = x.toByteArray().let { b -> ByteArray(n).also { out -> val m = minOf(n, b.size); System.arraycopy(b, b.size - m, out, n - m, m) } }
        val big = Arb.byteArray(Arb.int(1..n), Arb.byte())
        checkAll(500, big, big) { a, b ->
            val r = BigInteger(1, a).max(BigInteger.ONE)
            val s = BigInteger(1, b).max(BigInteger.ONE)
            assertArrayEquals(fixed(r) + fixed(s), EcdsaSig.raw(der(r, s), n))
        }
        // 真的签一次：换出来的 r、s 拼回 DER 以后，系统验得过
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        val data = "data".toByteArray()
        repeat(20) {
            val sig = Signature.getInstance("SHA384withECDSA").run { initSign(pair.private); update(data); sign() }
            val raw = EcdsaSig.raw(sig, n)
            assertEquals(96, raw.size)
            val again = der(BigInteger(1, raw.copyOf(n)), BigInteger(1, raw.copyOfRange(n, 2 * n)))
            assertTrue(Signature.getInstance("SHA384withECDSA").run { initVerify(pair.public); update(data); verify(again) })
        }
    }

    @Test fun `ECDSA 签名的 DER 不对：截短、多出字节、长度写错、数太大，都只会干净地拒绝`() = prop {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        val good = Signature.getInstance("SHA384withECDSA").run { initSign(pair.private); update(byteArrayOf(1)); sign() }
        val reject = { b: ByteArray -> try { EcdsaSig.raw(b, 48); false } catch (e: IllegalArgumentException) { true } }
        assertTrue(reject(ByteArray(0)))
        assertTrue(reject(good + 0))
        for (cut in 0 until good.size) assertTrue("截到 $cut", reject(good.copyOf(cut)))
        assertTrue(reject(good.copyOf().also { it[0] = 0x31 }))
        assertTrue(reject(byteArrayOf(0x30, 0x06, 2, 1, 1, 3, 1, 1)))    // 第二个不是整数
        assertTrue(reject(byteArrayOf(0x30, 0x08, 2, 1, 1, 2, 1, 1, 5, 0)))      // 两个整数后面、序列里面还多出东西（外面的长度是对的）
        assertFalse(reject(byteArrayOf(0x30, 0x06, 2, 1, 1, 2, 1, 1)))           // 对照：不多出东西就认
        assertTrue(reject(byteArrayOf(0x30, 54) + byteArrayOf(2, 50) + ByteArray(50) { 1 } + byteArrayOf(2, 1, 1) ))   // r 有 50 个字节，放不进 48 个
        checkAll(300, Arb.byteArray(Arb.int(0..120), Arb.byte())) { junk ->
            try { EcdsaSig.raw(junk, 48) } catch (e: IllegalArgumentException) { /* 干净地拒绝 */ }
        }
    }
}
