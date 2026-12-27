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
        // 每个坏例子只坏一处，别的都是对的：这样每一项检查各有各的考题
        val good = """{"source":"phone_clock","changeable":true,"phone":"2026-12-25T11:02:33+01:00","phone_auto":true,"os_network":"2026-12-25T10:02:33Z","gnss":null,""" +
            """"note_zh":${JSONObject.quote(TimeStatement.NOTE_ZH)},"note_en":${JSONObject.quote(TimeStatement.NOTE_EN)}}"""
        assertEquals(a.hash().hex(), TimeStatement.parse(JSONObject(good)).hash().hex())
        assertEquals(a.hash().hex(), TimeStatement.parse(JSONObject(good.replace("\"gnss\":null,", ""))).hash().hex())          // 没写的核对时间当成没有
        for (bad in listOf(good.replace("phone_clock", "gps"), good.replace("\"source\":\"phone_clock\",", ""), good.replace("\"changeable\":true", "\"changeable\":false"),
            good.replace("\"changeable\":true", "\"changeable\":\"true\""), good.replace("\"changeable\":true,", ""), good.replace("\"phone_auto\":true", "\"phone_auto\":\"yes\""),
            good.replace("\"phone_auto\":true", "\"phone_auto\":1"), good.replace("\"phone_auto\":true,", ""), good.replace("\"phone\":\"2026-12-25T11:02:33+01:00\"", "\"phone\":5"),
            good.replace("\"phone\":\"2026-12-25T11:02:33+01:00\",", ""), good.replace("\"gnss\":null", "\"gnss\":5"), good.replace("\"os_network\":\"2026-12-25T10:02:33Z\"", "\"os_network\":false"),
            good.replace("不能单独证明拍摄时间", "已经证明拍摄时间"), good.replace("does not prove", "proves"), good.replace("\"note_zh\"", "\"note\""), good.replace("\"note_en\"", "\"note\""))) {
            assertFalse(bad, bad == good)
            try { TimeStatement.parse(JSONObject(bad)); throw AssertionError("应该拒绝：$bad") } catch (e: IllegalArgumentException) { /* 对 */ }
        }
    }

    @Test fun `时间说明里的三个时间必须真的是时间、写法是定死的：不是的读不进来，读进来的算相差多少不会出错`() = prop {
        fun json(phone: String, net: String?, gnss: String?) = JSONObject().put("source", "phone_clock").put("changeable", true).put("phone", phone).put("phone_auto", true)
            .put("os_network", net ?: JSONObject.NULL).put("gnss", gnss ?: JSONObject.NULL).put("note_zh", TimeStatement.NOTE_ZH).put("note_en", TimeStatement.NOTE_EN)
        val phone = "2026-12-25T11:02:33+01:00"
        val z = "2026-12-25T10:02:33Z"
        assertEquals(0L, TimeStatement.parse(json(phone, z, z)).gapSeconds())
        assertNull(TimeStatement.parse(json(phone, null, null)).gapSeconds())
        for ((p, n, g) in listOf(Triple("昨天", z, z), Triple("2026-12-25T11:02:33", z, z), Triple("2026-13-25T11:02:33+01:00", z, z), Triple(phone, "x", null), Triple(phone, null, "2026-12-25"),
            Triple(phone, "2026-12-25T10:02:33+01:00x", null), Triple("", null, null), Triple("2026-02-29T11:02:33+01:00", null, null), Triple("2026-12-25T11:02+01:00", null, null),
            Triple("2026-12-25T11:02:33+19:00", null, null), Triple(phone, "2026-12-25T10:02:33.5Z", null), Triple(phone, null, "2026-12-25T10:02:33+00:00"), Triple(phone + "\n", null, null)))
            try { TimeStatement.parse(json(p, n, g)); throw AssertionError("应该拒绝：$p $n $g") } catch (e: IllegalArgumentException) { /* 对 */ }
        // 到 9999 年为止（年份只认 4 位：随机测试试到过当地时间跨进 10000 年的那一秒，那时写出来的是 5 位）
        // App 自己写出来的，什么时刻、什么时区都读得回来；随便改一个字，要么读不进来，要么读进来的还是能算相差多少（不会冒出别的异常）
        var refused = 0
        checkAll(2000, Arb.long(0L, 253402300799L - 18 * 3600), Arb.int(-18 * 60, 18 * 60), Arb.int(0, 24), Arb.int(32, 126)) { sec, offset, at, ch ->
            val t = TimeStatement.of(Instant.ofEpochSecond(sec), ZoneOffset.ofTotalSeconds(offset * 60), true, Instant.ofEpochSecond(sec), Instant.ofEpochSecond(sec))
            assertEquals(0L, TimeStatement.parse(t.json()).gapSeconds())
            val broken = t.phone.substring(0, at) + ch.toChar() + t.phone.substring(at + 1)
            try { TimeStatement.parse(json(broken, t.osNetwork, null)).gapSeconds() } catch (e: IllegalArgumentException) { refused++ }
        }
        assertTrue("改坏的至少有一半读不进来：$refused", refused > 1000)
    }

    /** testdata/attacks/rules.json：两条规矩的考题和答案。参考代码（test_ref.py）和网页（test_web.py）考的是同一份。 */
    private val rules by lazy { JSONObject(java.io.File(Fixtures.root, "testdata/attacks/rules.json").readText()) }

    @Test fun `找公开记录、查每一项的格式：照 rules_json 考，和参考代码、网页的结论一样`() {
        val cases = rules.getJSONArray("stores")
        val seen = HashMap<String, Int>()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val got = try {
                Record.find(c.getJSONObject("store")).let { if (it == null) "none" else it.getString("x") }
            } catch (e: Record.NewerRecord) {
                "newer"
            } catch (e: IllegalArgumentException) {
                "forged"
            }
            assertEquals(c.getString("name"), c.getString("want"), got)
            seen.merge(got, 1, Int::plus)
        }
        assertTrue("考题少了：$seen", cases.length() >= 140 && seen.getValue("forged") >= 90 && seen.getValue("A") >= 20 && seen.getValue("none") >= 3 && seen.getValue("newer") >= 2)
    }

    @Test fun `去掉 C2PA 段：头的结构对不对、去掉以后是什么，照 rules_json 考`() {
        val cases = rules.getJSONArray("strips")
        var bad = 0
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val got = try { app.ocam.mark.Segments.stripC2pa(c.getString("jpg").chunked(2).map { it.toInt(16).toByte() }.toByteArray()).hex() } catch (e: java.io.IOException) { null }
            assertEquals(c.getString("name"), if (c.isNull("want")) null else c.getString("want"), got)
            if (got == null) bad++
        }
        assertTrue("考题少了", cases.length() >= 30 && bad >= 15 && bad <= cases.length() - 8)
    }

    @Test fun `signer 必须是正好一张证书、一个字都不能多：照 rules_json 考；认下来的，重新写出来就是原文去掉空白`() = prop {
        val cases = rules.getJSONArray("signers")
        var ok = 0
        var pem = ""
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val text = c.opt("signer") as? String ?: continue           // 不是文字的那几题：手机端在读出来的那一步就当成空的了，下面单独考
            val got = try { Record.signerDer(text); true } catch (e: IllegalArgumentException) { false }
            assertEquals(c.getString("name"), c.getBoolean("ok"), got)
            if (got) ok++
            if (c.getString("name") == "标准写法") pem = text
        }
        assertTrue("考题少了", cases.length() >= 70 && ok >= 8 && ok <= cases.length() - 55)
        try { Record.signerDer(""); throw AssertionError("空的不该认") } catch (e: IllegalArgumentException) { /* 对 */ }
        // 交给 C2PA 的库当信任锚的，是重新写出来的标准写法
        val der = Record.signerDer(pem)
        assertEquals(pem, Certs.pem(der))
        assertArrayEquals(der, Record.signerDer(pem.replace("\n", "\r\n")))
        // 随便在哪里插一个字、删一个字、换一个字：要么不认，要么认下来的那张证书重新写出来，和原文去掉四种空白以后一模一样
        val blank = " \t\r\n"
        var accepted = 0
        var refused = 0
        checkAll(8000, Arb.int(0, pem.length), Arb.int(0, 2), Arb.int(0, 300)) { at, how, ch ->
            val c = when { ch < 128 -> ch.toChar(); ch < 200 -> blank[ch % 4]; else -> "\u00a0\u2028\ufeff-=A"[ch % 6] }
            val text = when (how) { 0 -> pem.substring(0, at) + c + pem.substring(at); 1 -> pem.removeRange(minOf(at, pem.length - 1), minOf(at, pem.length - 1) + 1); else -> pem.substring(0, minOf(at, pem.length - 1)) + c + pem.substring(minOf(at, pem.length - 1) + 1) }
            val got = try { Record.signerDer(text) } catch (e: IllegalArgumentException) { refused++; return@checkAll }
            accepted++
            assertEquals(text.filterNot { it in blank }, Certs.pem(got).filterNot { it in blank })
        }
        assertTrue("认的 $accepted 次，不认的 $refused 次：两种都要考到", accepted > 50 && refused > 200)
    }

    // 下面几条是第 3 步验收时发现的伪造办法：往别人签好的照片里多塞一个声明，里面放一条假记录
    private val time = TimeStatement("2026-12-25T11:02:33+01:00", true, null, null).json().toString()
    private val eight = List(8) { "\"" + Base64.getEncoder().encodeToString(ByteArray(32)) + "\"" }.joinToString(",")
    private val rec = """{"v":1,"time":$time,"commitments":[$eight],"signer":"x","pq":null}"""
    private fun has(vararg r: String) = """{"assertions":[${r.joinToString(",") { """{"label":"app.ocam.record","data":$it}""" }}]}"""
    private fun up(vararg to: String) = """{"assertions":[{"label":"c2pa.actions.v2","data":{}}],"ingredients":[${to.joinToString(",") { """{"relationship":"parentOf","active_manifest":"$it"}""" }}]}"""
    private fun store(active: String?, vararg m: Pair<String, String>) =
        JSONObject("""{${if (active == null) "" else """"active_manifest":"$active","""}"manifests":{${m.joinToString(",") { "\"${it.first}\":${it.second}" }}}}""")

    @Test fun `找公开记录：在当前声明里，或者经 parentOf 一路找到的，才认`() {
        assertEquals("x", Record.find(store("A", "A" to has(rec)))!!.getString("signer"))
        assertEquals("x", Record.find(store("C", "A" to has(rec), "B" to up("A"), "C" to up("B")))!!.getString("signer"))
        assertEquals("x", Record.find(store("C", "C" to up("B"), "B" to up("A"), "A" to has(rec)))!!.getString("signer"))        // 清单里的先后顺序不算数
        assertNull(Record.find(store("A", "A" to """{"assertions":[{"label":"c2pa.actions.v2","data":{}}]}""")))                  // 别的软件签的：没有记录
        assertNull(Record.find(JSONObject("{}")))
    }

    @Test fun `找公开记录：多塞的声明、两条记录、绕圈、两个来料、格式不对，都不认`() {
        val fake = rec.replace("\"signer\":\"x\"", "\"signer\":\"假的\"")
        val bad = mapOf(
            "多塞一个声明，放在前面" to store("A", "X" to has(fake), "A" to has(rec)),
            "多塞一个声明，放在后面" to store("A", "A" to has(rec), "X" to has(fake)),
            "多塞一个没有记录的声明" to store("A", "A" to has(rec), "X" to up()),
            "一个声明里两条记录" to store("A", "A" to has(rec, fake)),
            "绕圈" to store("B", "A" to up("B"), "B" to up("A"), "X" to has(rec)),
            "两个来料" to store("B", "A" to has(rec), "X" to has(fake), "B" to up("A", "X")),
            "来料指到不存在的声明，记录在别处" to store("B", "A" to has(rec), "B" to up("Z")),
            "来料不是 parentOf（是拼进来的素材）" to store("B", "A" to has(rec), "B" to up("A").replace("parentOf", "componentOf")),
            "来料没写是什么关系" to store("B", "A" to has(rec), "B" to up("A").replace("\"relationship\":\"parentOf\",", "")),
            "没写当前声明是哪个" to store(null, "A" to has(rec)),
            "当前声明不存在" to store("Q", "A" to has(rec)),
            "版本不是 1" to store("A", "A" to has(rec.replace("\"v\":1", "\"v\":2"))),
            "承诺不是 8 个" to store("A", "A" to has(rec.replace("\"commitments\":[", "\"commitments\":[\"\","))),
            "版本是 0" to store("A", "A" to has(rec.replace("\"v\":1", "\"v\":0"))),
            "没有时间说明" to store("A", "A" to has(rec.replace("\"time\":$time,", ""))),
            "pq 写成了字符串" to store("A", "A" to has(rec.replace("\"pq\":null", "\"pq\":\"x\""))),
            "记录不是一个对象" to store("A", "A" to """{"assertions":[{"label":"app.ocam.record","data":"x"}]}"""),
        )
        for ((name, s) in bad) try { Record.find(s); throw AssertionError("应该不认：$name") } catch (e: IllegalArgumentException) { /* 对 */ }
        // 版本比这一版新：不是伪造，是这一版读不了，要分开说
        try { Record.find(store("A", "A" to has(rec.replace("\"v\":1", "\"v\":2")))); throw AssertionError("版本 2 不该认") } catch (e: Record.NewerRecord) { assertTrue(e.message!!.contains("新版本")) }
        assertEquals("x", Record.find(store("A", "A" to has(rec.replace("\"v\":1", "\"v\":1.0"))))!!.getString("signer"))
    }

    @Test fun `找公开记录：随便怎么拼的清单，认下来的那条一定在当前声明这一串里，而且整个文件里只有这一串`() = prop {
        // 随机的清单：最多 5 个声明，每个随机带 0 到 2 条记录、0 到 2 个来料
        var accepted = 0
        var refused = 0
        checkAll(3000, Arb.int(0, 4), Arb.byteArray(Arb.constant(20), Arb.byte())) { n, raw ->
            val names = (0..n).map { "M$it" }
            val recs = HashMap<String, Int>()
            val ups = HashMap<String, List<String>>()
            val body = names.mapIndexed { i, name ->
                val count = (raw[i * 3].toInt() and 0xFF) % 3
                val to = (0 until (raw[i * 3 + 1].toInt() and 0xFF) % 3).map { k -> names[((raw[i * 3 + 2].toInt() and 0xFF) + k) % names.size] }
                recs[name] = count; ups[name] = to
                val r = (0 until count).joinToString(",") { """{"label":"app.ocam.record","data":{"v":1,"time":$time,"commitments":[$eight],"signer":"$name","pq":null}}""" }
                name to """{"assertions":[$r],"ingredients":[${to.joinToString(",") { """{"relationship":"parentOf","active_manifest":"$it"}""" }}]}"""
            }
            val active = names[(raw[19].toInt() and 0xFF) % names.size]
            val got = try { Record.find(store(active, *body.toTypedArray())) } catch (e: IllegalArgumentException) { refused++; return@checkAll }
            if (got == null) { assertEquals(0, recs.values.sum()); return@checkAll }
            accepted++
            // 自己走一遍：从当前声明出发，每个声明只有一个来料，走到带记录的那个
            val chain = ArrayList<String>()
            var at = active
            while (recs[at] == 0) { chain += at; assertEquals(1, ups[at]!!.size); at = ups[at]!![0] }
            chain += at
            assertEquals(at, got.getString("signer"))
            assertEquals(1, recs[at])
            assertEquals(names.toSet(), chain.toSet())
        }
        assertTrue("认的 $accepted 次，不认的 $refused 次：两种都要考到", accepted > 100 && refused > 100)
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
