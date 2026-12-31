package app.ocam.sign

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.ocam.crypto.KeyRing
import app.ocam.crypto.Keys
import app.ocam.crypto.RecoveryText
import app.ocam.mark.Embedder
import app.ocam.mark.Exif
import app.ocam.mark.Mark128
import app.ocam.mark.Model
import app.ocam.mark.Photo
import app.ocam.mark.SIDE
import app.ocam.crypto.hex
import app.ocam.mark.Segments
import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.cert.CertificateFactory
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 钥匙、签名、时间说明在设备上的测试（F6、F7 的前 5 条、F8）。
 * 签出来的照片存到 files/signed-out/，再由电脑上的 `uv run tools/signcheck.py` 用参考代码和 c2patool 验（F6-1 到 F6-5）。
 * 钥匙用测试自己的名字（ocamtest.*），不碰 App 真的那一套。
 */
@RunWith(AndroidJUnit4::class)
class SignOnDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext
    private fun asset(name: String) = inst.context.assets.open(name).use { it.readBytes() }
    private val doc = JSONObject(String(asset("golden.json")))
    private val out = File(app.getExternalFilesDir(null), "signed-out").apply { mkdirs() }
    private val work = File(app.cacheDir, "sign-test")
    private val small = doc.getJSONObject("files").keys().next() + ".jpg"

    /** 假的恢复密钥，只用于测试：字节 0 到 15，谁都能算出来。现算，不写成字面值。 */
    private val fakeKeys = Keys.derive(ByteArray(16) { it.toByte() })
    private val ct = doc.getString("encrypted").let { s -> ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() } }
    private val fields = mapOf("name" to "\"测试\"")

    /** 假网络，和 tools/golden.py 的 golden_embed 一样。只看签名时用它，快。 */
    private val goldenEmbed = Embedder { _, m ->
        val s = m.indices.sumOf { (it + 1) * m[it] } % 65521
        FloatArray(SIDE * SIDE) { i -> (((i / SIDE * 31 + i % SIDE * 17 + s).toLong() * 2654435761L % 4294967296L shr 24).toFloat() - 127.5f) / 64f }
    }

    /** 测试自己的一套钥匙，每次从头生成。 */
    private fun vault(name: String, sdk: Int = android.os.Build.VERSION.SDK_INT, keystorePq: Boolean = true, fresh: Boolean = true): Vault {
        val dir = File(app.filesDir, "test-$name/keys")
        if (fresh) Vault(dir, "ocamtest.$name").wipe()
        return Vault(dir, "ocamtest.$name", sdk, keystorePq)
    }

    private fun seal(me: Identity?, jpg: ByteArray = asset(small), k: Keys = fakeKeys, embed: Embedder = goldenEmbed, mark: ByteArray = ct, time: TimeStatement = Clocks.statement(app)) =
        Sealer.photo(jpg, k, mark, fields, embed, time, me, work)

    /**
     * 不进钥匙库的一套钥匙。只给“签名自己查不查”这类测试用：可以故意做坏（证书过期、第二把钥匙签出来的不对）。
     * 真的身份只能从 [Vault] 来。
     */
    private fun looseIdentity(certsMadeAt: Instant = Instant.now(), wrongPq: Boolean = false): Identity {
        val ec = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        val pq = SoftPq.generate()
        val signWith = if (wrongPq) SoftPq.generate().pkcs8 else pq.pkcs8
        return Identity(Certs.make(ec.public, ec.private, certsMadeAt), pq.pub, Where.KEYSTORE, Where.WRAPPED, 0, emptyList(), emptyList(), null, ec.private) { m -> SoftPq.sign(signWith, m) }
    }

    /** 系统自己有没有对过时，直接问系统，不经过我们的代码：拿它来考 [Clocks]。 */
    private fun systemNetworkTime(): Instant? = try { android.os.SystemClock.currentNetworkTimeClock().instant() } catch (e: java.time.DateTimeException) { null }
    private fun systemGnssTime(): Instant? = try { android.os.SystemClock.currentGnssTimeClock().instant() } catch (e: java.time.DateTimeException) { null }

    private fun assertClose(want: Instant?, got: String?, what: String) {
        if (want == null) { assertNull("$what：系统没有，我们却记了一个", got); return }
        assertNotNull("$what：系统有，我们没记下来", got)
        assertTrue("$what 差太多：系统 $want，我们记的 $got", kotlin.math.abs(java.time.Duration.between(want, Instant.parse(got)).seconds) <= 5)
    }

    private fun refused(jpg: ByteArray, what: String): IOException =
        try { val v = C2pa.verify(jpg, work); throw AssertionError("$what：应该拒绝，结果 ok=${v.ok}，时间 ${v.time.phone}") } catch (e: IOException) { e }

    private fun sh(cmd: String) = ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(cmd)).use { String(it.readBytes()) }.trim()

    @Test fun signedPhoto_verifies_restores_andGoesToTheMacForChecking() {
        val v = vault("a")
        val me = v.identity()
        val time = Clocks.statement(app)
        val jpg = asset(small)
        val made = seal(me, jpg, time = time)
        assertTrue(made.signed)
        val core = Segments.stripC2pa(made.bytes)
        assertTrue("签完应该多出 C2PA 段", made.bytes.size > core.size && Segments.walk(made.bytes).any { it.marker == 0xEB })
        assertFalse(Segments.walk(core).any { it.marker == 0xEB })

        val got = C2pa.verify(made.bytes, work)
        assertTrue(got.intact && got.signerOk && got.ok)
        assertEquals(me.pqPub != null, got.pq == true)
        assertEquals(me.fingerprint, got.fingerprint)
        assertEquals(64, me.fingerprint.length)
        assertEquals(me.fingerprint.substring(0, 2).toInt(16), me.keyNo)
        assertEquals(0, C2pa.netAttempts.get())                         // 签名和验证都没有想联网
        // F7 第 2 条：系统自己对过的时间有就要记下来（直接问系统，不经过我们的代码）
        assertClose(systemNetworkTime(), time.osNetwork, "系统网络时间")
        assertClose(systemGnssTime(), time.gnss, "卫星时间")

        // F7-1：公开记录和 EXIF 里都写明时间可以被更改
        val t = got.time.json()
        assertEquals(time.json().toString(), t.toString())
        assertTrue(t.getBoolean("changeable"))
        assertEquals("phone_clock", t.getString("source"))
        assertEquals(TimeStatement.NOTE_ZH, t.getString("note_zh"))
        assertEquals(TimeStatement.NOTE_EN, t.getString("note_en"))
        assertEquals(TimeStatement.EXIF_NOTE, Exif.userComment(made.bytes))
        assertEquals(Segments.meta(jpg).orientation, Segments.meta(made.bytes).orientation)

        // 签了名的成品照样能还原、能打开锁盒
        val back = Photo.restore(made.bytes, fakeKeys)
        assertTrue(back.same)
        assertArrayEquals(made.original, back.original)
        assertEquals("\"测试\"", back.box.getValue("name").value)

        // 改 1 位就验不过（六处逐个改的在电脑上做，F6-2）
        val bad = made.bytes.copyOf().also { it[it.size - 200] = (it[it.size - 200].toInt() xor 1).toByte() }
        C2pa.verify(bad, work).let { assertFalse(it.intact); assertFalse(it.ok); if (me.pqPub != null) assertEquals(false, it.pq) }
        try { C2pa.verify(core, work); throw AssertionError("没签名的应该报错") } catch (e: IOException) { /* 对 */ }

        // F6-3：别人的钥匙签的，贴上我们的根证书和第二把公钥
        val thief = vault("thief").identity()
        val raw = made.record.commitments.map { Base64.getDecoder().decode(it) }
        val forged = Record.build(time, made.record.commitments, me.certs.rootPem,
            me.pqPub?.let { PqPart(it, thief.signPq(Record.pqMessage(core, raw, time.hash(), me.rootDer))) })
        val fake = C2pa.embed(thief, core, forged, work)
        C2pa.verify(fake, work).let { assertFalse("贴别人的证书应该露馅", it.signerOk); assertFalse(it.ok); if (me.pqPub != null) assertEquals(false, it.pq); assertEquals(me.fingerprint, it.fingerprint) }

        // F6-5：留着第二把公钥，去掉第二签名
        val down = me.pqPub?.let { C2pa.embed(me, core, Record.build(time, made.record.commitments, me.certs.rootPem, PqPart(it, null)), work) }
        if (down != null) C2pa.verify(down, work).let { assertTrue(it.intact && it.signerOk); assertEquals(false, it.pq); assertFalse(it.ok) }

        // F8-2 的一半：系统不支持第二签名时只签一种，照片照常处理
        val old = vault("nopq", sdk = Vault.ML_DSA_SDK - 1).identity()
        assertEquals(Where.NONE, old.pqWhere)
        assertNull(old.pqPub)
        assertNull(old.signPq(byteArrayOf(1)))
        assertEquals(Record.fingerprint(old.rootDer, null), old.fingerprint)
        val nopq = seal(old, jpg, time = time)
        C2pa.verify(nopq.bytes, work).let { assertTrue(it.ok); assertNull(it.pq); assertEquals(old.fingerprint, it.fingerprint) }
        assertTrue(Photo.restore(nopq.bytes, fakeKeys).same)

        for (n in listOf("core.jpg", "a.jpg", "fake.jpg", "down.jpg", "nopq.jpg", "info.json", "probe.txt", "reader-plain.json", "reader-trusted.json")) File(out, n).delete()
        File(out, "core.jpg").writeBytes(core)
        File(out, "a.jpg").writeBytes(made.bytes)
        File(out, "fake.jpg").writeBytes(fake)
        if (down != null) File(out, "down.jpg").writeBytes(down)
        File(out, "nopq.jpg").writeBytes(nopq.bytes)
        File(out, "info.json").writeText(JSONObject().put("fingerprint", me.fingerprint).put("fingerprint_nopq", old.fingerprint).put("time", time.json())
            .put("ec_where", me.ecWhere.name).put("pq_where", me.pqWhere.name).put("pq_note", me.pqNote ?: JSONObject.NULL)
            .put("ec_birth_certs", me.ecBirth.size).put("pq_birth_certs", me.pqBirth.size).put("signed_bytes", made.bytes.size).put("core_bytes", core.size).toString(2))
        for (n in listOf("a", "thief", "nopq")) vault(n).wipe()
    }

    @Test fun signingOff_keepsLockboxWatermarkAndTheExifNote() {
        val made = seal(null)
        assertFalse(made.signed)
        assertFalse(Segments.walk(made.bytes).any { it.marker == 0xEB })
        assertEquals(TimeStatement.EXIF_NOTE, Exif.userComment(made.bytes))                 // 时间说明只留在 EXIF 里
        assertTrue(Photo.restore(made.bytes, fakeKeys).same)
        try { C2pa.verify(made.bytes, work); throw AssertionError("应该报没有签名") } catch (e: IOException) { assertEquals("没有签名", e.message) }
    }

    /** F8 第 1、2 条和 F8-2：钥匙放在哪里、出生证明、软件后备、重新打开还是同一个身份。 */
    @Test fun keys_areMadeOnce_withBirthCertificates_andFallBackToSoftware() {
        val me = vault("k").identity()
        assertNotEquals(Where.NONE, me.ecWhere)
        assertNotEquals(Where.WRAPPED, me.ecWhere)                      // 第一把一定在钥匙库里
        // 出生证明：一串证书，第一张说的就是我们这把钥匙，后一张签前一张
        val f = CertificateFactory.getInstance("X.509")
        val chain = me.ecBirth.map { f.generateCertificate(it.inputStream()) }
        assertTrue("没拿到出生证明", chain.size >= 2)
        assertArrayEquals(me.certs.leaf.publicKey.encoded, chain[0].publicKey.encoded)
        for (i in 0 until chain.size - 1) chain[i].verify(chain[i + 1].publicKey)
        // 第二把：在钥匙库里；或者是软件钥匙并且写明原因；系统太旧（跑测试的模拟器有 Android 14 的）就没有，也写明原因
        val msg = "ocam 测试".toByteArray()
        val hasPq = android.os.Build.VERSION.SDK_INT >= Vault.ML_DSA_SDK
        when (me.pqWhere) {
            Where.NONE -> { assertFalse(hasPq); assertEquals("系统低于 Android 17", me.pqNote); assertNull(me.pqPub); assertNull(me.signPq(msg)) }
            Where.WRAPPED -> assertTrue(me.pqNote!!.startsWith("钥匙库不支持"))
            else -> { assertNull(me.pqNote); assertTrue(me.pqBirth.isNotEmpty()) }
        }
        assertEquals(hasPq, me.pqPub != null)
        if (hasPq) {
            assertEquals(SoftPq.PUB_BYTES, me.pqPub!!.size)
            assertTrue(SoftPq.verify(me.pqPub!!, msg, me.signPq(msg)!!))
        }
        assertEquals(96, me.signEc(msg).size)

        // 重新打开（进程重启以后就是这样）：同一个身份，还能签
        val again = vault("k", fresh = false).identity()
        assertEquals(me.fingerprint, again.fingerprint)
        assertEquals(me.created, again.created)
        assertEquals(me.pqWhere, again.pqWhere)
        if (hasPq) assertTrue(SoftPq.verify(me.pqPub!!, msg, again.signPq(msg)!!))
        assertTrue(C2pa.verify(seal(again).bytes, work).ok)
        // 身份文件里没有私钥的明文：里面每一段 base64 都拿来当第二把私钥试一次，没有一段签得出验得过的签名
        val file = File(app.filesDir, "test-k/keys/identity.json")
        assertFalse(file.readText().contains("PRIVATE"))
        fun noPlainKey(f: File, pub: ByteArray) {
            val blobs = Regex("\"([A-Za-z0-9+/=]{100,})\"").findAll(f.readText().replace("\\/", "/")).map { Base64.getDecoder().decode(it.groupValues[1]) }.toList()
            assertTrue("身份文件里没找到几段数据，这一条等于没考", blobs.size >= 3)
            for (b in blobs) {
                val sig = try { SoftPq.sign(b, msg) } catch (e: Exception) { null }
                assertFalse("身份文件里有没加密的第二把私钥", sig != null && SoftPq.verify(pub, msg, sig))
            }
        }
        if (me.pqWhere == Where.WRAPPED) noPlainKey(file, me.pqPub!!)

        // 钥匙库不给做第二把时（这里是测试里关掉）：退到软件钥匙，照样两个签名
        val soft = vault("soft", sdk = Vault.ML_DSA_SDK, keystorePq = false).identity()       // sdk 写死：Android 14 的模拟器上也走软件这条路
        assertEquals(Where.WRAPPED, soft.pqWhere)
        assertTrue(soft.pqNote!!.startsWith("钥匙库不支持"))
        assertTrue(soft.pqBirth.isEmpty())
        C2pa.verify(seal(soft).bytes, work).let { assertTrue(it.ok); assertEquals(true, it.pq) }
        assertNotEquals(me.fingerprint, soft.fingerprint)
        val softAgain = vault("soft", sdk = Vault.ML_DSA_SDK, keystorePq = false, fresh = false).identity()      // 包起来的软件钥匙，重新打开还解得开
        assertEquals(soft.fingerprint, softAgain.fingerprint)
        assertTrue(SoftPq.verify(soft.pqPub!!, msg, softAgain.signPq(msg)!!))
        noPlainKey(File(app.filesDir, "test-soft/keys/identity.json"), soft.pqPub!!)

        // 生成到一半被打断（钥匙在，身份文件不在）：下次从头再来，不会卡住
        assertTrue(file.delete())
        val redo = vault("k", fresh = false).identity()
        assertNotEquals(me.fingerprint, redo.fingerprint)
        assertTrue(C2pa.verify(seal(redo).bytes, work).ok)
        assertFalse(vault("k", fresh = false).lost)

        // 身份文件是新版本写的（降级安装）：报错，不能把还能用的钥匙删掉重来
        val text = file.readText()
        file.writeText(text.replaceFirst("\"v\":1", "\"v\":2"))
        assertNotEquals(text, file.readText())
        try { vault("k", fresh = false).identity(); throw AssertionError("新版本写的文件应该报错") } catch (e: IOException) { /* 对 */ }
        file.writeText(text)
        assertEquals("读不了的时候把钥匙换掉了", redo.fingerprint, vault("k", fresh = false).identity().fingerprint)

        // 身份文件真的坏了：证书找不回来，只能重新生成一套；要留下记号，钥匙页好告诉用户“签名身份换过”
        file.writeText("{")
        val after = vault("k", fresh = false)
        assertNotEquals(redo.fingerprint, after.identity().fingerprint)
        assertTrue(after.lost)
        assertTrue(C2pa.verify(seal(after.identity()).bytes, work).ok)

        // 身份文件读得进来、但里面的证书被改过：哪怕只差一个字节，指纹就不是原来公布的那个了。
        // 不能悄悄接着用，也不能从此卡住：当成原来那一套没了，重新生成，留下记号
        // 钥匙库里的钥匙没了、身份文件还在（比如只恢复了文件）：一样，重新生成，留下记号
        val keystore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val b64 = { x: ByteArray -> Base64.getEncoder().encodeToString(x) }
        class Case(val what: String, val applies: (Identity) -> Boolean = { true }, val spoil: (JSONObject) -> Unit)
        var ran = 0
        for (c in listOf(
            Case("根证书是一堆乱码") { o -> o.put("root", b64(ByteArray(300) { 7 })) },
            Case("根证书的签名里改了一个字节") { o -> o.put("root", b64(Base64.getDecoder().decode(o.getString("root")).also { it[it.size - 5] = (it[it.size - 5].toInt() xor 1).toByte() })) },
            Case("签名证书换成了根证书") { o -> o.put("leaf", o.getString("root")) },
            Case("证书是别的钥匙的") { o -> looseIdentity().certs.let { c -> o.put("root", b64(c.root.encoded)).put("leaf", b64(c.leaf.encoded)) } },
            Case("第二把公钥没了", { it.pqPub != null }) { o -> o.put("pq_pub", JSONObject.NULL) },
            Case("第二把公钥换成了别人的", { it.pqPub != null }) { o -> o.put("pq_pub", b64(SoftPq.generate().pub)) },
            Case("包起来的第二把私钥坏了一个字节", { it.pqWhere == Where.WRAPPED }) { o ->
                o.put("pq_wrapped", b64(Base64.getDecoder().decode(o.getString("pq_wrapped")).also { it[it.size - 20] = (it[it.size - 20].toInt() xor 1).toByte() }))
            },
            Case("根证书签名里的 s 换成 n − s：证书照样验得过，字节和指纹却变了") { o ->
                val x = org.bouncycastle.asn1.x509.Certificate.getInstance(Base64.getDecoder().decode(o.getString("root")))
                val rs = org.bouncycastle.asn1.ASN1Sequence.getInstance(x.signature.bytes)
                val n = java.math.BigInteger("ffffffffffffffffffffffffffffffffffffffffffffffffc7634d81f4372ddf581a0db248b0a77aecec196accc52973", 16)
                val sig = org.bouncycastle.asn1.DERSequence(arrayOf(rs.getObjectAt(0), org.bouncycastle.asn1.ASN1Integer(n.subtract(org.bouncycastle.asn1.ASN1Integer.getInstance(rs.getObjectAt(1)).positiveValue)))).encoded
                val twin = org.bouncycastle.asn1.DERSequence(arrayOf(x.tbsCertificate, x.signatureAlgorithm, org.bouncycastle.asn1.DERBitString(sig))).encoded
                Certs.parse(twin).let { it.verify(it.publicKey) }                // 对照：换过以后确实还验得过，否则这一条和“改了一个字节”是一回事
                o.put("root", b64(twin))
            },
            Case("版本号是 0") { o -> o.put("v", 0) },
            Case("钥匙库里的第一把钥匙没了") { keystore.deleteEntry("ocamtest.c.sign.ec") },
            Case("钥匙库里加密用的钥匙没了", { it.pqWhere == Where.WRAPPED }) { keystore.deleteEntry("ocamtest.c.wrap") },
            Case("钥匙库里的第二把钥匙没了", { it.pqWhere == Where.KEYSTORE || it.pqWhere == Where.STRONGBOX }) { keystore.deleteEntry("ocamtest.c.sign.pq") },
        )) {
            val what = c.what
            val v = vault("c")
            val first = v.identity()
            val f = File(app.filesDir, "test-c/keys/identity.json")
            if (!c.applies(first)) continue
            if (what.startsWith("钥匙库里")) assertTrue("$what：对照，删之前钥匙要在", listOf("sign.ec", "wrap", "sign.pq").any { keystore.containsAlias("ocamtest.c.$it") })
            f.writeText(JSONObject(f.readText()).also(c.spoil).toString())
            val next = vault("c", fresh = false)
            val second = next.identity()                                // 不能抛异常：卡住就再也签不了名
            assertNotEquals(what, first.fingerprint, second.fingerprint)
            assertTrue("$what：没留下“签名身份换过”的记号", next.lost)
            assertTrue(what, C2pa.verify(seal(second).bytes, work).ok)
            assertEquals(what, second.fingerprint, vault("c", fresh = false).identity().fingerprint)        // 换过以后就稳定了
            ran++
        }
        // Android 17 以下没有第二把钥匙（Vault：钥匙库不支持 ML-DSA 的系统不做第二签名），和它有关的 5 种轮不到，剩下 7 种。
        // GitHub 上 Android 14、16 的模拟器就是这样，原来一律要 10 种，在那边一直不过（2026-12-31）
        val need = if (android.os.Build.VERSION.SDK_INT >= Vault.ML_DSA_SDK) 10 else 7
        assertTrue("只考到 $ran 种，少了（这个系统上要 $need 种）", ran >= need)
        // 身份文件里是嵌套了二十万层的东西：解析它会把栈撑爆。也算坏了，重新生成、留下记号，不能每次打开都崩（第四轮验收发现的）
        run {
            val first = vault("c").identity()
            File(app.filesDir, "test-c/keys/identity.json").writeText("{\"v\":1,\"root\":" + "[".repeat(200_000))
            val next = vault("c", fresh = false)
            val second = next.identity()
            assertNotEquals("嵌套二十万层", first.fingerprint, second.fingerprint)
            assertTrue("嵌套二十万层：没留下“签名身份换过”的记号", next.lost)
            assertEquals("嵌套二十万层", second.fingerprint, vault("c", fresh = false).identity().fingerprint)
        }
        // 反过来：只是给人看的那几项坏了（生成时间、出生证明、钥匙在哪），钥匙和证书都好，就接着用，不能把身份换掉
        val keep = vault("c")
        val kept = keep.identity()
        val keptFile = File(app.filesDir, "test-c/keys/identity.json")
        for ((what, spoil) in mapOf<String, (JSONObject) -> Unit>(
            "没有生成时间" to { o -> o.remove("created") }, "没有出生证明" to { o -> o.remove("ec_birth"); o.remove("pq_birth") },
            "出生证明是乱码" to { o -> o.put("ec_birth", JSONArray().put("***")) }, "钥匙在哪写成不认识的词" to { o -> o.put("ec_where", "MOON") },
            "没写第二把钥匙的原因" to { o -> o.remove("pq_note") },
        )) {
            keptFile.writeText(JSONObject(keptFile.readText()).also(spoil).toString())
            val next = vault("c", fresh = false)
            val again = next.identity()
            assertEquals(what, kept.fingerprint, again.fingerprint)
            assertFalse(what, next.lost)
            assertNotEquals(what, Where.NONE, again.ecWhere)
            assertTrue(what, C2pa.verify(seal(again).bytes, work).ok)
        }
        for (n in listOf("k", "soft", "c")) vault(n).wipe()
    }

    /** 第 3 步验收时发现的三种伪造办法。样张是 tools/attacks.py 用参考代码做的，在 testdata/attacks/。 */
    @Test fun knownForgeries_areRefused_andTheUntouchedOnesStillVerify() {
        val list = JSONObject(String(asset("attacks.json")))
        val files = list.getJSONObject("files")
        var genuine = 0
        var forged = 0
        for (name in files.keys()) {
            val f = files.getJSONObject(name)
            val jpg = asset(name)
            if (f.getBoolean("genuine")) {
                // 没动过的对照：电脑上的参考代码签的，手机上要验得过。它过不了，下面的“认得出”就不算数
                val v = C2pa.verify(jpg, work)
                assertTrue(name, v.ok)
                assertEquals(name, f.getString("fingerprint"), v.fingerprint)
                assertEquals(name, if (f.getBoolean("pq")) true else null, v.pq)
                assertFalse(name, v.time.phone.startsWith("2019"))
                genuine++
            } else {
                val e = refused(jpg, name)
                assertTrue("$name：${e.message}", e.message!!.startsWith("伪造的"))
                forged++
            }
        }
        assertTrue("样张不全：对照 $genuine 张，伪造 $forged 张", genuine >= 2 && forged >= 10)
        assertEquals(0, C2pa.netAttempts.get())
    }

    /** 外来的照片里，公开记录写成什么样的都可能有。验证只许干净地拒绝（IOException），不许冒出别的异常，更不许认下来。 */
    @Test fun strangeRecords_areRefusedCleanly() {
        val me = looseIdentity()
        val core = Segments.stripC2pa(seal(null).bytes)
        val time = Clocks.statement(app)
        val good = Record.build(time, List(8) { Base64.getEncoder().encodeToString(ByteArray(32) { 1 }) }, me.certs.rootPem, null)
        assertTrue("对照：没改的记录要验得过", C2pa.verify(C2pa.embed(me, core, good, work), work).ok)
        fun changed(edit: (JSONObject) -> Unit) = JSONObject(good.toString()).also(edit)
        val other = looseIdentity()
        val cases = mapOf<String, JSONObject>(
            "signer 不是证书" to changed { it.put("signer", "hello") },
            "signer 是空的" to changed { it.put("signer", "") },
            "signer 的证书是乱码" to changed { it.put("signer", "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n") },
            "signer 里两张证书，自己的在后" to changed { it.put("signer", other.certs.rootPem + me.certs.rootPem) },
            "signer 里两张证书，自己的在前" to changed { it.put("signer", me.certs.rootPem + other.certs.rootPem) },
            "signer 里同一张证书放两遍" to changed { it.put("signer", me.certs.rootPem + me.certs.rootPem) },
            "signer 是数字" to changed { it.put("signer", 5) },
            "没有 signer" to changed { it.remove("signer") },
            "没有时间说明" to changed { it.remove("time") },
            "手机时间不是时间" to changed { it.getJSONObject("time").put("phone", "昨天") },
            "网络时间不是时间" to changed { it.getJSONObject("time").put("os_network", "x") },
            "时间说明写着不能改" to changed { it.getJSONObject("time").put("changeable", false) },
            "版本是 2" to changed { it.put("v", 2) },
            "承诺只有 7 个" to changed { it.getJSONArray("commitments").remove(0) },
            "承诺不是数组" to changed { it.put("commitments", "x") },
            "pq 是一句话" to changed { it.put("pq", "x") },
            "pq 里的公钥不是 base64" to changed { it.put("pq", JSONObject().put("alg", "ML-DSA-65").put("pub", "***").put("sig", "AAAA")) },
            "pq 里没有公钥" to changed { it.put("pq", JSONObject().put("alg", "ML-DSA-65").put("sig", "AAAA")) },
            "记录是空的" to JSONObject(),
        )
        val unsigned = ArrayList<String>()
        for ((what, record) in cases) {
            val jpg = try { C2pa.embed(me, core, record, work) } catch (e: IOException) { unsigned += what; continue }       // 库自己就不肯签的，考不到
            val e = refused(jpg, what)
            // 新版本写的要分开说，别的都算伪造或者格式不对
            assertEquals("$what：${e.message}", what == "版本是 2", e.message!!.contains("新版本") && !e.message!!.contains("伪造"))
        }
        assertEquals("这几种库不肯签，等于没考到；真是这样就把它们从表里拿掉，写明原因", emptyList<String>(), unsigned)

        // 第二轮验收发现的：signer 里夹一段标签不是 CERTIFICATE 的证书。C2PA 的库读信任锚时不看标签，照样当一张证书。
        // 这里就在手机上做一遍：攻击者 other 自己签，signer 写成“me 的证书 + 换了标签的自己的证书”
        fun block(label: String, c: java.security.cert.X509Certificate) =
            "-----BEGIN $label-----\n${Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(c.encoded)}\n-----END $label-----\n"
        val mine = me.certs.rootPem
        val theirs = other.certs.root
        val odd = mapOf(
            "后面夹一段 X" to mine + block("X", theirs),
            "前面夹一段 X" to block("X", theirs) + mine,
            "后面夹一段 TRUSTED CERTIFICATE" to mine + block("TRUSTED CERTIFICATE", theirs),
            "后面夹一段 X509 CERTIFICATE" to mine + block("X509 CERTIFICATE", theirs),
            "后面夹一段小写的 certificate" to mine + block("certificate", theirs),
            "后面夹一段两个空格的" to mine + block(" CERTIFICATE", theirs),
            "后面夹一段空标签的" to mine + block("", theirs),
            "换行是 CRLF，后面夹一段 X" to (mine + block("X", theirs)).replace("\n", "\r\n"),
            "自己的换成 X，攻击者的用正常写法" to block("X", me.certs.root) + other.certs.rootPem,
            "后面跟着别的字" to other.certs.rootPem + "bye",
            "前面有一个不换行空格" to "\u00a0" + other.certs.rootPem,
        )
        for ((what, signer) in odd) {
            val e = refused(C2pa.embed(other, core, changed { it.put("signer", signer) }, work), what)
            assertTrue("$what：${e.message}", e.message!!.startsWith("伪造的"))
        }
        // 对照：同一张证书，只是换行和前后的空白不一样，要认，指纹也不变
        val plain = C2pa.verify(C2pa.embed(me, core, good, work), work)
        for ((what, signer) in mapOf("换行是 CRLF" to mine.replace("\n", "\r\n"), "前后有空白" to "\n  $mine\n", "写成一行" to mine.replace("\n", "").replace("-----BEGIN CERTIFICATE-----", "-----BEGIN CERTIFICATE-----\n").replace("-----END", "\n-----END"))) {
            val v = C2pa.verify(C2pa.embed(me, core, changed { it.put("signer", signer) }, work), work)
            assertTrue(what, v.ok)
            assertEquals(what, plain.fingerprint, v.fingerprint)
        }
        // 第二把公钥、第二签名的长度不对：不认
        for ((what, pq) in mapOf("公钥太短" to PqPart(ByteArray(10), ByteArray(SoftPq.SIG_BYTES)), "签名太短" to PqPart(me.pqPub!!, ByteArray(10))))
            refused(C2pa.embed(me, core, Record.build(time, List(8) { Base64.getEncoder().encodeToString(ByteArray(32) { 1 }) }, me.certs.rootPem, pq), work), what)
        // 长度都对、签名不对：读得进来，第二签名判不对，整张不算数
        val v = C2pa.verify(C2pa.embed(me, core, Record.build(time, List(8) { Base64.getEncoder().encodeToString(ByteArray(32) { 1 }) }, me.certs.rootPem, PqPart(me.pqPub!!, ByteArray(SoftPq.SIG_BYTES))), work), work)
        assertEquals(false, v.pq)
        assertFalse(v.ok)

        // 第三轮验收查出来的：下面这几种，手机、网页、参考代码的结论原来不一样。网页和参考代码的同一批在 tools/test_web.py 的“三处要一样”
        val raw = List(8) { ByteArray(32) { 1 } }
        val enc = { x: ByteArray -> Base64.getEncoder().encodeToString(x) }
        fun withPq(t: JSONObject, body: ByteArray = core, sig: Boolean = true): JSONObject {
            val pq = JSONObject().put("alg", "ML-DSA-65").put("pub", enc(me.pqPub!!))
            if (sig) pq.put("sig", enc(me.signPq(Record.pqMessage(body, raw, TimeStatement.parse(t).hash(), me.rootDer))!!))
            return changed { it.put("time", t).put("pq", pq) }
        }
        fun t(edit: (JSONObject) -> Unit) = JSONObject(time.json().toString()).also(edit)
        C2pa.verify(C2pa.embed(me, core, withPq(t { }), work), work).let { assertTrue("对照：有第二签名的好记录", it.ok); assertEquals(true, it.pq) }
        for ((what, record) in mapOf(
            "时间说明里没写 gnss" to withPq(t { it.remove("gnss") }),
            "时间说明里两个核对时间都没写" to withPq(t { it.remove("gnss"); it.remove("os_network") }),
            "时间说明里多出不认识的项" to withPq(t { it.put("proof", "已由第三方证明") }),
        )) C2pa.verify(C2pa.embed(me, core, record, work), work).let { assertTrue(what, it.ok); assertEquals(what, true, it.pq) }
        // 第二把钥匙那一段没写 sig 这一项：和写成 null 一样，算第二签名被去掉了
        C2pa.verify(C2pa.embed(me, core, withPq(t { }, sig = false), work), work).let {
            assertEquals(false, it.pq); assertTrue(it.intact && it.signerOk); assertFalse(it.ok)
        }
        // 两句固定的说明一个字都不能改：不查的话，别人换成“已由第三方证明”，界面照着显示就出事了
        for ((what, record) in mapOf(
            "中文说明改成已由第三方证明" to changed { it.put("time", t { x -> x.put("note_zh", "这个时间已经由第三方证明，不能被更改。") }) },
            "英文说明改了" to changed { it.put("time", t { x -> x.put("note_en", "This time has been proven by a third party.") }) },
            "两句说明都没有" to changed { it.put("time", t { x -> x.remove("note_zh"); x.remove("note_en") }) },
        )) assertTrue(what, refused(C2pa.embed(me, core, record, work), what).message!!.startsWith("伪造的"))
        // 没有图像数据的文件：头走不通，第二签名算不对，别的照常给结论，不抛异常
        val tiny = byteArrayOf(-1, -40, -1, -32, 0, 16) + "JFIF".toByteArray() + byteArrayOf(0, 1, 1, 0, 0, 1, 0, 1, 0, 0, -1, -39)
        C2pa.verify(C2pa.embed(me, tiny, withPq(t { }, body = tiny), work), work).let { assertEquals(false, it.pq); assertTrue(it.intact && it.signerOk) }
        // 签名那一段从中间截断：有签名但读不出来。开头几个字节改乱：库认不出那是签名，算没有签名。两种都不是“不是这个 App 签的”
        val whole = C2pa.embed(me, core, good, work)
        val seg = Segments.walk(whole).first { it.marker == 0xEB }
        assertEquals("签名读不出来", refused(whole.copyOfRange(0, (seg.start + seg.end) / 2), "截断").message)
        val garbled = whole.clone().also { java.util.Arrays.fill(it, seg.start + 12, seg.start + 36, 0) }
        assertEquals("没有签名", refused(garbled, "开头改乱").message)
    }

    /**
     * 找记录、查每一项的格式、signer 怎么写才认：照 testdata/attacks/rules.json 考。
     * 电脑上的单元测试、参考代码、网页考的是同一份；这里再考一遍，是因为手机上解析证书和 JSON 的是系统自己的库，和电脑上的不是同一个。
     */
    @Test fun rulesForRecordsAndSigners_areTheSameOnThePhone() {
        val rules = JSONObject(String(asset("rules.json")))
        val stores = rules.getJSONArray("stores")
        val signers = rules.getJSONArray("signers")
        val strips = rules.getJSONArray("strips")
        assertTrue("考题少了", stores.length() >= 160 && signers.length() >= 95 && strips.length() >= 30)
        for (i in 0 until strips.length()) {
            val c = strips.getJSONObject(i)
            val got = try { Segments.stripC2pa(c.getString("jpg").chunked(2).map { it.toInt(16).toByte() }.toByteArray()).hex() } catch (e: IOException) { null }
            assertEquals(c.getString("name"), if (c.isNull("want")) null else c.getString("want"), got)
        }
        for (i in 0 until stores.length()) {
            val c = stores.getJSONObject(i)
            val got = try {
                Record.find(c.getJSONObject("store")).let { if (it == null) "none" else it.getString("x") }
            } catch (e: Record.NewerRecord) {
                "newer"
            } catch (e: IllegalArgumentException) {
                "forged"
            }
            assertEquals(c.getString("name"), c.getString("want"), got)
        }
        for (i in 0 until signers.length()) {
            val c = signers.getJSONObject(i)
            val text = c.opt("signer") as? String ?: continue           // 不是文字的：读出来的那一步就当成空的了
            val got = try { Record.signerDer(text); true } catch (e: IllegalArgumentException) { false }
            assertEquals(c.getString("name"), c.getBoolean("ok"), got)
        }
    }

    /** F6 第 4 条：签完自己验一遍，验不过就不交出去。还有手机的钟不在证书有效期里时，说清楚原因。 */
    @Test fun signing_checksItsOwnWork_andSaysWhenTheClockIsOutOfRange() {
        val p = Photo.protect(asset(small), fakeKeys, ct, fields, goldenEmbed, exifNote = TimeStatement.EXIF_NOTE)
        val time = Clocks.statement(app)
        val before = work.list().orEmpty().toSet()
        // 对照：好的一套钥匙，签得出来
        assertTrue(C2pa.verify(C2pa.sign(looseIdentity(), p.final, p.record.commitments, time, work), work).ok)
        // 第二把钥匙签出来的不对（钥匙坏了、包错了）：C2PA 的库看不出来，只有我们自己签完再验才知道
        try {
            C2pa.sign(looseIdentity(wrongPq = true), p.final, p.record.commitments, time, work)
            throw AssertionError("第二签名不对的照片交出去了")
        } catch (e: IOException) {
            assertEquals("签完验证不过", e.message)
        }
        // 证书早就过期了（等于手机的钟比钥匙生成的时间晚了 24 年以上）
        val expired = looseIdentity(certsMadeAt = Instant.parse("1990-01-01T00:00:00Z"))
        try { C2pa.sign(expired, p.final, p.record.commitments, time, work); throw AssertionError("应该报钟不对") } catch (e: ClockOutOfRange) { /* 对 */ }
        // 签名前的文件里已经有一段 APP11（别的软件放的）：验证时去掉 C2PA 段，这一段也跟着没了，就对不回签名前的文件。
        // 没有第二把钥匙时，只有“去掉 C2PA 段要和签名前一样”这一句自查拦得住（第三轮验收发现它没有测试盯着）
        val plain = vault("selfcheck", sdk = Vault.ML_DSA_SDK - 1).identity()
        assertTrue("对照", C2pa.verify(C2pa.sign(plain, p.final, p.record.commitments, time, work), work).ok)
        val foreign = p.final.copyOfRange(0, 2) + byteArrayOf(-1, -21, 0, 6, 1, 2, 3, 4) + p.final.copyOfRange(2, p.final.size)
        try {
            C2pa.sign(plain, foreign, p.record.commitments, time, work)
            throw AssertionError("去掉 C2PA 段对不回原文件的照片交出去了")
        } catch (e: IOException) {
            assertEquals("签名改动了照片的内容", e.message)
        }
        vault("selfcheck").wipe()
        try { Sealer.photo(asset(small), fakeKeys, ct, fields, goldenEmbed, time, expired, work); throw AssertionError("应该报钟不对") } catch (e: ClockOutOfRange) { /* 对：接相机的地方要接住它，照片照常保存 */ }
        assertEquals("签名失败以后留下了临时文件", before, work.list().orEmpty().toSet())
    }

    /** F8-3：清除 App 数据后导入恢复密钥，旧照片的锁盒和隐形水印都能读，新照片用新指纹。 */
    @Test fun afterClearingData_importingTheRecoveryKey_readsOldPhotos_andNewPhotosGetANewFingerprint() {
        val dir = File(app.filesDir, "test-f83/keys")
        val v1 = vault("f83")
        val ring1 = KeyRing(File(dir, "recovery.json"), v1.wrap)
        val rk1 = ring1.current()
        val written = RecoveryText.of(rk1)                              // 用户抄在纸上的那一串
        val me1 = v1.identity()
        val k1 = Keys.derive(rk1)
        val a = seal(me1, asset("real.jpg"), k1, model.embedder, Mark128.pack(k1, Mark128.EPOCH + 100, null, null, me1.keyNo, 7))
        assertTrue(C2pa.verify(a.bytes, work).ok)

        v1.wipe()                                                       // 清除 App 数据：钥匙库里的钥匙和私有目录都没了
        assertFalse(dir.exists())
        val v2 = vault("f83", fresh = false)
        val ring2 = KeyRing(File(dir, "recovery.json"), v2.wrap)
        val rk2 = ring2.current()
        assertFalse(rk1.contentEquals(rk2))
        assertNull("还没导入旧的恢复密钥，不该打得开", ring2.open(Segments.get(a.bytes)))
        assertNull(Photo.read(a.bytes, Keys.derive(rk2), model.extractor))

        assertTrue(ring2.import(RecoveryText.parse(written.lowercase().replace("-", " "))!!))
        assertArrayEquals("导入旧的不能换掉当前这把", rk2, ring2.current())
        val match = ring2.open(Segments.get(a.bytes))!!
        assertEquals("\"测试\"", match.opened.box.getValue("name").value)
        val back = Photo.restore(a.bytes, match.keys)
        assertTrue(back.same)
        assertArrayEquals(a.original, back.original)
        val mark = Photo.read(a.bytes, match.keys, model.extractor)
        assertNotNull("旧照片的隐形水印读不出来", mark)
        assertEquals(7, mark!!.no)
        assertEquals(me1.keyNo, mark.keyId)

        val me2 = v2.identity()
        assertNotEquals(me1.fingerprint, me2.fingerprint)
        val k2 = Keys.derive(ring2.current())
        val b = seal(me2, asset("real.jpg"), k2, model.embedder, Mark128.pack(k2, Mark128.EPOCH + 200, null, null, me2.keyNo, 1))
        assertEquals(me2.fingerprint, C2pa.verify(b.bytes, work).fingerprint)
        C2pa.verify(a.bytes, work).let { assertTrue("旧照片的签名还得验得过", it.ok); assertEquals(me1.fingerprint, it.fingerprint) }
        v2.wipe()
    }

    /** F8-4：两把恢复密钥各拍一张，两张都能读。 */
    @Test fun twoRecoveryKeys_eachPhotoOpensWithItsOwn() {
        val v = vault("f84")
        val ring = KeyRing(File(app.filesDir, "test-f84/keys/recovery.json"), v.wrap)
        val now = ring.current()
        val old = ByteArray(16) { (0xA0 + it).toByte() }               // 假的旧恢复密钥，只用于测试：现算，不写成字面值
        assertTrue(ring.import(old))
        assertEquals(2, ring.size)
        val photos = listOf(old, now).mapIndexed { i, rk -> Keys.derive(rk).let { k -> seal(null, asset("real.jpg"), k, model.embedder, Mark128.pack(k, Mark128.EPOCH + i, null, null, 0, 40 + i)) } }
        photos.forEachIndexed { i, p ->
            val match = ring.open(Segments.get(p.bytes))!!
            assertTrue(Photo.restore(p.bytes, match.keys).same)
            assertEquals(40 + i, Photo.read(p.bytes, match.keys, model.extractor)!!.no)
        }
        // 各用各的：拿另一把读不出水印
        assertNull(Photo.read(photos[0].bytes, Keys.derive(now), model.extractor))
        assertNull(Photo.read(photos[1].bytes, Keys.derive(old), model.extractor))
        // 重新打开，两把都还在，当前的还是原来那把
        val again = KeyRing(File(app.filesDir, "test-f84/keys/recovery.json"), vault("f84", fresh = false).wrap)
        assertEquals(2, again.size)
        assertArrayEquals(now, again.current())
        assertNotNull(again.open(Segments.get(photos[0].bytes)))
        v.wipe()
    }

    /** F7-2：把系统时间手动改到 2020 年再拍，照片记的是 2020 年，phone_auto 是 false，和系统网络时间差多少算得出来。 */
    @Test fun clockSetBackTo2020_isRecordedAsIs_andTheGapToNetworkTimeIsKnown() {
        val auto = sh("settings get global auto_time")
        val realNow = System.currentTimeMillis()
        val up = android.os.SystemClock.elapsedRealtime()
        val me = vault("f72").identity()                                // 钥匙是在时间正常的时候生成的，和真的一样
        try {
            sh("settings put global auto_time 0")
            sh("cmd alarm set-time 1593604800000")                      // 2020-07-01 12:00:00 UTC
            val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
            while (System.currentTimeMillis() > 1600000000000 && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
            assertTrue("系统时间没改成", System.currentTimeMillis() < 1600000000000)

            val time = Clocks.statement(app)
            assertTrue(time.phone, time.phone.startsWith("2020-07-01T"))
            assertFalse(time.phoneAuto)
            assertClose(systemNetworkTime(), time.osNetwork, "系统网络时间")       // 钟改了以后，系统自己对的时间不跟着变，有就要照样记下来
            assertClose(systemGnssTime(), time.gnss, "卫星时间")
            File(out, "f72.txt").writeText("手机时间 ${time.phone}，系统网络时间 ${time.osNetwork}，卫星时间 ${time.gnss}，相差 ${time.gapSeconds()} 秒\n")
            if (time.osNetwork != null || time.gnss != null) {           // 系统自己对过时：差多少要算得出来，而且远超 2 分钟
                val gap = time.gapSeconds()!!
                assertEquals((1593604800000 - realNow) / 1000.0, gap.toDouble(), 120.0)
                assertTrue(-gap > TimeStatement.GAP_LIMIT_SECONDS)
            }
            val made = seal(me, time = time)                            // 时间不对也照样拍、照样签
            val got = C2pa.verify(made.bytes, work)
            assertTrue("时间改到钥匙生成之前，签名验不过了", got.ok)
            assertEquals(time.phone, got.time.phone)
            assertFalse(got.time.phoneAuto)
            File(out, "f72.jpg").writeBytes(made.bytes)
        } finally {
            sh("cmd alarm set-time ${realNow + android.os.SystemClock.elapsedRealtime() - up}")
            sh("settings put global auto_time $auto")
            vault("f72").wipe()
        }
        assertTrue("系统时间没改回来", System.currentTimeMillis() > realNow - 60_000)
    }

    companion object {
        private lateinit var model: Model
        @BeforeClass @JvmStatic fun open() { model = Model.open(InstrumentationRegistry.getInstrumentation().targetContext.assets) }
        @AfterClass @JvmStatic fun close() { model.close() }
    }
}
