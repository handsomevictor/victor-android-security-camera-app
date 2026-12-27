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
import app.ocam.mark.Segments
import java.io.File
import java.io.IOException
import java.security.cert.CertificateFactory
import java.util.Base64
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

        // F7-1：公开记录和 EXIF 里都写明时间可以被更改
        val t = got.time!!.json()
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
        // 身份文件里没有私钥的明文
        val file = File(app.filesDir, "test-k/keys/identity.json")
        assertFalse(file.readText().contains("PRIVATE"))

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
        for (n in listOf("k", "soft")) vault(n).wipe()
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
            File(out, "f72.txt").writeText("手机时间 ${time.phone}，系统网络时间 ${time.osNetwork}，卫星时间 ${time.gnss}，相差 ${time.gapSeconds()} 秒\n")
            if (time.osNetwork != null || time.gnss != null) {           // 系统自己对过时：差多少要算得出来，而且远超 2 分钟
                val gap = time.gapSeconds()!!
                assertEquals((1593604800000 - realNow) / 1000.0, gap.toDouble(), 120.0)
                assertTrue(-gap > TimeStatement.GAP_LIMIT_SECONDS)
            }
            val made = seal(me, time = time)                            // 时间不对也照样拍、照样签
            val got = C2pa.verify(made.bytes, work)
            assertTrue("时间改到钥匙生成之前，签名验不过了", got.ok)
            assertEquals(time.phone, got.time!!.phone)
            assertFalse(got.time!!.phoneAuto)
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
