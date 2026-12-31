package app.ocam.pipeline

import app.ocam.Fixtures
import app.ocam.TestPhotos
import app.ocam.crypto.Keys
import app.ocam.crypto.Lockbox
import app.ocam.mark.Embedder
import app.ocam.mark.Exif
import app.ocam.mark.Extractor
import app.ocam.mark.Jpg
import app.ocam.mark.Mark128
import app.ocam.mark.Photo
import app.ocam.mark.Segments
import app.ocam.sign.TimeStatement
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 从相机给的原图到成品，照“安全”页的开关做；哪一步失败了怎么办（F2 的表、F9）。签名用假的，真的在模拟器上测。 */
class PhotoMakerTest {
    private val k = Fixtures.fakeKeys
    private val work = Files.createTempDirectory("ocam-make").toFile()
    private val phone = "2026-12-27T10:15:07+01:00"
    private val taken = 1_798_362_907_000L                              // 2026-12-27T09:15:07Z
    private val shot = Exif.Shot(Exif.Ratio(1, 125), Exif.Ratio(18, 10), 640, Exif.Ratio(4380, 1000), 24, 1, Exif.Ratio(3, 2))

    /** 测试照片换上一段像真相机写的 EXIF：白名单里的几项，再加品牌和一段像位置的文字（不在白名单里，成品里不该有）。 */
    private fun camera(seed: Long = 1, o: Int = 6, h: Int = 96, w: Int = 128): ByteArray {
        val base = TestPhotos.photo(seed, h, w, o, icc = true)
        val meta = Segments.meta(base)
        val exif = Exif.segment(o, "FAKEMAKE-GPS-48.8566", shot, "2020-01-01T00:00:00+00:00", all = true)
        return Segments.canonical(base, o, meta.icc, exif)
    }

    private fun meta(sign: Boolean = true, watermark: Boolean = true, restore: Boolean = true, fields: Map<String, String> = mapOf("name" to "\"测试\"", "camera" to "{\"lens\": \"back\", \"zoom\": 2.0}"),
                     place: Boolean = true) = JSONObject()
        .put("name", "IMG_20261227_101507_123.jpg").put("taken", taken).put("no", 12345).put("key_no", 171).put("key", "ab".repeat(32))
        .put("time", JSONObject().put("phone", phone).put("phone_auto", true).put("os_network", "2026-12-27T09:15:06Z").put("gnss", JSONObject.NULL))
        .put("recipe", JSONObject().put("sign", sign).put("watermark", watermark).put("restore", restore))
        .put("fields", JSONObject(fields))
        .apply { if (place) put("mark_place", JSONObject().put("lat", 48.8566).put("lon", 2.3522)) }

    /** 假签名：在文件头后面塞一个 APP11 段，去掉它就是签名前的文件。 */
    private val signing = Signing("ab".repeat(32), 171) { core, commitments, _, _ ->
        assertEquals(8, commitments.size)
        core.copyOf(2) + TestPhotos.segment(0xEB, "fake-signature".toByteArray()) + core.copyOfRange(2, core.size)
    }

    private fun maker(embed: Embedder = strongEmbed, extract: Extractor = Extractor { FloatArray(256) }, keys: () -> Keys = { k }, sign: () -> Signing = { signing }) =
        PhotoMaker(keys, sign, { embed }, { extract }, { "0f".repeat(32) }, work, "1.2.3")

    private fun origin(final: ByteArray) = JSONObject(Lockbox.unseal(k, Segments.get(final)).box.getValue("origin").value)
    private fun coefficients(jpg: ByteArray) = Jpg(jpg).use { it.coefficients() }
    /** 这段文字在不在文件里，一个字一个字节和一个字两个字节（EXIF 的说明是这样存的）两种写法都找。 */
    private fun find(hay: ByteArray, needle: String): Boolean = listOf(needle.toByteArray(), needle.toByteArray(Charsets.UTF_16BE)).any { n ->
        (0..hay.size - n.size).any { i -> n.indices.all { hay[i + it] == n[it] } }
    }

    /** 假网络的改动放大 40 倍：照正式的强度，原来的改动太小，系数一个都不会变。 */
    private val strongEmbed = Embedder { y, m -> Fixtures.goldenEmbed.embed(y, m).also { for (i in it.indices) it[i] *= 40f } }

    @Test fun `默认：水印、锁盒、签名都有；五步各报一次；还原得回来；编号和位置在水印里`() {
        val jpg = camera()
        val steps = ArrayList<Int>()
        val o = maker().make(jpg, meta(), steps::add)
        assertEquals(Kept.PROTECTED, o.kept)
        assertTrue(o.signed)
        assertNull(o.error)
        assertEquals(listOf(1, 2, 3, 4, 5), steps)
        assertEquals("假网络读不出来，照片照常保存", false, o.readable)
        val mark = Mark128.unpack(k, o.mark!!)!!
        assertEquals(12345, mark.no); assertEquals(171, mark.keyId); assertEquals(taken / 1000, mark.t)
        assertEquals(48.8566, mark.lat!!, 1e-3)
        val core = Segments.stripC2pa(o.bytes)
        val back = Photo.restore(core, k)
        assertTrue(back.same)
        assertEquals("\"测试\"", back.box.getValue("name").value)
        assertEquals("null", back.box.getValue("hwid").value)
        val og = origin(core)
        assertEquals(12345, og.getInt("no"))
        assertEquals(PhotoMaker.ALG, og.getJSONObject("watermark").getString("alg"))
        assertEquals(Photo.STRENGTH.toDouble(), og.getJSONObject("watermark").getDouble("strength"), 1e-6)
        assertEquals("0f".repeat(32), og.getJSONObject("watermark").getString("model"))
        assertEquals(0, og.getJSONArray("errors").length())
        // PSNR 自己另算一遍：加水印前后的亮度图，一个点一个点比
        fun luma(b: ByteArray) = Jpg(b).use { j -> j.decode(1, 6); j.pixels().data.let { d -> ByteArray(d.remaining()).also { d.duplicate().get(it) } } }
        val (y0, y1) = luma(jpg) to luma(core)
        val mse = y0.indices.sumOf { val e = (y0[it].toInt() and 0xFF) - (y1[it].toInt() and 0xFF); (e * e).toDouble() } / y0.size
        assertTrue(mse > 0)
        assertEquals(10 * Math.log10(255.0 * 255.0 / mse), og.getDouble("psnr"), .006)
        assertEquals(false, og.getBoolean("readable"))
        // 锁盒的 camera：拍的时候记的，加上相机写在 EXIF 里的
        val cam = JSONObject(back.box.getValue("camera").value)
        assertEquals("back", cam.getString("lens")); assertEquals(640, cam.getInt("iso")); assertEquals("1/125", cam.getString("exposure"))
        assertEquals("18/10", cam.getString("f_number")); assertEquals("4380/1000", cam.getString("focal_mm")); assertEquals(24, cam.getInt("focal_35mm"))
        assertEquals(true, cam.getBoolean("flash_fired")); assertEquals("3/2", cam.getString("focus_distance_m")); assertEquals("1.2.3", cam.getString("app"))
    }

    @Test fun `成品的 EXIF 照白名单：方向、拍摄时间、曝光、ISO、光圈、焦距、时间说明，别的一概没有`() {
        val jpg = camera()
        assertTrue("样张里得先有这段不该留下的文字", find(jpg, "FAKEMAKE"))
        for (m in listOf(meta(), meta(sign = false), meta(sign = false, watermark = false, fields = emptyMap()))) {
            val out = maker().make(jpg, m) { }.bytes
            assertEquals(TimeStatement.EXIF_NOTE, Exif.userComment(out))
            assertEquals("2026:12:27 10:15:07" to "+01:00", Exif.taken(out))
            assertEquals(Exif.Shot(shot.exposure, shot.fNumber, shot.iso, shot.focal), Exif.shot(out))
            assertEquals(6, Segments.meta(out).orientation)
            assertEquals(Segments.meta(jpg).icc.size, Segments.meta(out).icc.size)
            assertFalse("相机写的别的东西不能留下", find(out, "FAKEMAKE") || find(out, "48.8566") || find(out, "TestCam"))
            assertEquals("只有一段 EXIF", 1, Segments.walk(out).count { it.marker == 0xE1 })
            assertEquals("没有别的附加段", emptyList<Int>(), Segments.walk(out).map { it.marker }.filter { it in 0xE0..0xEF && it !in setOf(0xE1, 0xE2, 0xEA, 0xEB) || it == 0xFE })
        }
    }

    @Test fun `隐形水印那一步失败：不加水印，后面照做，origin 里写明，系数一个没动`() {
        val jpg = camera()
        for (bad in listOf<Embedder>(Embedder { _, _ -> throw IllegalStateException("网络坏了，带着路径 /data/secret") }, Embedder { _, _ -> throw OutOfMemoryError() }, Embedder { _, _ -> FloatArray(3) })) {
            val o = maker(embed = bad).make(jpg, meta()) { }
            assertEquals(Kept.PROTECTED, o.kept)
            assertTrue(o.signed)
            assertNull("没有水印，索引里不记水印编码", o.mark)
            assertNull(o.readable)
            assertTrue(o.error, o.error!!.startsWith("watermark:"))
            assertFalse("错误里只有是哪一类", o.error!!.contains("secret"))
            val core = Segments.stripC2pa(o.bytes)
            val og = origin(core)
            assertTrue(og.isNull("watermark"))
            assertEquals(o.error, og.getJSONArray("errors").getString(0))
            assertFalse(og.has("psnr"))
            assertArrayEquals(coefficients(jpg), coefficients(core))
            try { Photo.restore(core, k); throw AssertionError("没有补丁，不该还原得出来") } catch (e: Photo.NotRestorable) { /* 对 */ }
        }
    }

    @Test fun `读回水印时网络算出的不是数：水印照样算加上了，只记读不出来，不算出错`() {
        var calls = 0
        for (bad in listOf<(Int) -> Float>({ Float.NaN }, { Float.POSITIVE_INFINITY }, { if (it == 200) Float.NaN else 1f })) {
            val out = maker(extract = Extractor { calls++; FloatArray(256, bad) }).make(camera(), meta(), {})
            assertEquals(Kept.PROTECTED, out.kept)
            assertNull(out.error)
            assertNotNull("水印是加上了的", out.mark)
            assertEquals(false, out.readable)
            assertEquals(false, origin(Segments.stripC2pa(out.bytes)).getBoolean("readable"))
            assertEquals(0, origin(Segments.stripC2pa(out.bytes)).getJSONArray("errors").length())
            assertNull(Photo.read(Segments.stripC2pa(out.bytes), k, Extractor { FloatArray(256, bad) }))      // 平时读一张图也一样：读不出来，不崩
        }
        assertTrue(calls > 0)
    }

    @Test fun `签名失败、钥匙拿不到、读回验证不过：交回相机给的原图，标未保护`() {
        val jpg = camera()
        val cases = listOf(
            "sign:IOException" to maker(sign = { Signing("", 0) { _, _, _, _ -> throw IOException("手机时间不在证书的有效期里") } }),
            "identity:IllegalStateException" to maker(sign = { error("钥匙库出错") }),
            "keys:IOException" to maker(keys = { throw IOException("恢复密钥的文件坏了") }),
            "verify:changed" to maker(sign = { Signing("", 0) { core, _, _, _ -> core.copyOf().also { it[it.size - 3] = (it[it.size - 3] + 1).toByte() } } }),
            "verify:lockbox" to maker(sign = { Signing("", 0) { core, _, _, _ ->                // 签名的时候把锁盒换了一个字节，又装得像没动过
                val s = Segments.walk(core).first { it.marker == 0xEA }
                core.copyOf().also { it[s.end - 1] = (it[s.end - 1] + 1).toByte() }.let { it.copyOf(2) + TestPhotos.segment(0xEB, ByteArray(4)) + it.copyOfRange(2, it.size) }
            } }),
        )
        for ((why, m) in cases) {
            val steps = ArrayList<Int>()
            val o = m.make(jpg, meta(), steps::add)
            assertEquals(why, Kept.UNPROTECTED, o.kept)
            assertArrayEquals(why, jpg, o.bytes)
            assertFalse(o.signed); assertNull(o.mark)
            if (why == "verify:lockbox") assertTrue(o.error, o.error == "verify:changed" || o.error == why) else assertEquals(why, o.error)
            assertFalse("没过读回验证，不能报第 5 步", 5 in steps)
        }
    }

    @Test fun `关掉签名：水印和锁盒照常，没有签名`() {
        val jpg = camera()
        val o = maker(sign = { error("关了签名就不该碰钥匙") }).make(jpg, meta(sign = false)) { }
        assertEquals(Kept.PROTECTED, o.kept)
        assertFalse(o.signed)
        assertNotNull(o.mark)
        assertEquals(0, Segments.walk(o.bytes).count { it.marker == 0xEB })
        assertTrue(Photo.restore(o.bytes, k).same)
    }

    @Test fun `关掉原图还原：水印照加，补丁是空的；关掉水印：系数不动，原图还原跟着关`() {
        val jpg = camera()
        val a = maker().make(jpg, meta(sign = false, restore = false)) { }
        assertNotNull(a.mark)
        assertFalse(coefficients(jpg).contentEquals(coefficients(a.bytes)))
        assertEquals(0, Lockbox.unseal(k, Segments.get(a.bytes)).patch.size)
        try { Photo.restore(a.bytes, k); throw AssertionError("不该还原得出来") } catch (e: Photo.NotRestorable) { /* 对 */ }
        val b = maker(embed = { _, _ -> error("关了水印就不该用网络") }).make(jpg, meta(sign = false, watermark = false, restore = true)) { }
        assertEquals(Kept.PROTECTED, b.kept)
        assertNull(b.mark); assertNull(b.error)
        assertArrayEquals(coefficients(jpg), coefficients(b.bytes))
        assertEquals(0, Lockbox.unseal(k, Segments.get(b.bytes)).patch.size)
        assertTrue(origin(b.bytes).isNull("watermark"))
        assertEquals("\"测试\"", Lockbox.unseal(k, Segments.get(b.bytes)).box.getValue("name").value)
    }

    @Test fun `全部关掉（F9-2）：画面数据一个字节不动，没有锁盒和签名，只多 EXIF 里的时间说明；钥匙都不碰`() {
        val jpg = camera()
        val steps = ArrayList<Int>()
        val o = maker(embed = { _, _ -> error("不该用") }, keys = { error("不该用") }, sign = { error("不该用") }).make(jpg, meta(sign = false, watermark = false, fields = emptyMap()), steps::add)
        assertEquals(Kept.PLAIN, o.kept)
        assertFalse(o.signed); assertNull(o.mark); assertNull(o.error)
        assertEquals(listOf(1, 2, 3, 4, 5), steps)
        assertEquals(emptyList<Int>(), Segments.walk(o.bytes).map { it.marker }.filter { it == 0xEA || it == 0xEB })
        fun rest(b: ByteArray) = Segments.walk(b).filter { it.marker !in 0xE0..0xEF && it.marker != 0xFE }.map { b.copyOfRange(it.start, it.end).toList() }
        assertEquals("量化表、哈夫曼表、画面数据都和相机给的逐字节相同", rest(jpg), rest(o.bytes))
        assertEquals(TimeStatement.EXIF_NOTE, Exif.userComment(o.bytes))
    }

    @Test fun `每个开关单独关（F9-1）：都能做成，关掉的项在锁盒里是 null，承诺永远 8 个`() {
        val jpg = camera()
        val all = mapOf("name" to "\"名\"", "user" to "\"u\"", "place" to "{\"lat\": 1.5}", "phone" to "{\"os\": \"17\"}", "hwid" to "{\"serial\": \"x\"}", "note" to "\"n\"", "camera" to "{}")
        var commitments = 0
        val count = Signing("", 0) { core, c, _, _ -> commitments = c.size; core }
        for (off in all.keys) {
            val o = maker(sign = { count }).make(jpg, meta(fields = all - off)) { }
            assertEquals(off, Kept.PROTECTED, o.kept)
            assertEquals(8, commitments)
            val box = Lockbox.unseal(k, Segments.get(o.bytes)).box
            assertEquals(off, "null", box.getValue(off).value)
            for (on in all.keys - off - "camera") assertEquals(all[on], box.getValue(on).value)
        }
        // 位置关掉：水印里的位置是“未记录”
        val o = maker().make(jpg, meta(place = false)) { }
        assertNull(Mark128.unpack(k, o.mark!!)!!.lat)
    }

    @Test fun `手机的钟早于 2026 年：水印里的时间按最早能写的写，照片照常保护`() {
        val o = maker().make(camera(), meta().put("taken", 946_684_800_000L)) { }
        assertEquals(Kept.PROTECTED, o.kept)
        assertEquals(Mark128.EPOCH, Mark128.unpack(k, o.mark!!)!!.t)
    }

    @Test fun `拍摄信息缺东西、写得不对：不崩，原图留下`() {
        val jpg = camera()
        for (m in listOf(JSONObject(), meta().apply { remove("time") }, meta().put("time", JSONObject().put("phone", 7)), meta().put("mark_place", JSONObject().put("lat", 999).put("lon", 0)),
            meta().put("no", -1), meta().put("fields", JSONObject().put("name", JSONArray())))) {
            val o = maker().make(jpg, m) { }
            assertTrue(o.kept == Kept.UNPROTECTED && o.bytes.contentEquals(jpg) || o.kept == Kept.PROTECTED)
        }
        assertEquals(Kept.UNPROTECTED, maker().make(jpg, JSONObject()) { }.kept)
    }

    @Test fun `随便什么字节当照片送进来：不崩，原样留下，标未保护`() = Fixtures.prop {
        val good = camera(h = 48, w = 64)
        checkAll(150, Arb.byteArray(Arb.int(0..400), Arb.byte()), Arb.int(0..good.size), Arb.boolean(), Arb.long()) { junk, cut, flip, seed ->
            val broken = when {
                flip -> good.copyOf().also { if (it.isNotEmpty()) { val at = Math.floorMod(seed, it.size.toLong()).toInt(); it[at] = (it[at] + 1 + Math.floorMod(seed shr 20, 255L)).toByte() } }
                cut % 2 == 0 -> good.copyOf(cut)
                else -> junk
            }
            for (m in listOf(meta(), meta(sign = false, watermark = false, fields = emptyMap()))) {
                val o = maker().make(broken, m) { }
                if (o.kept == Kept.UNPROTECTED) assertArrayEquals(broken, o.bytes)
                if (o.kept == Kept.PROTECTED) Jpg(Segments.stripC2pa(o.bytes)).use { assertTrue(it.width > 0) }      // 改的那一位没伤到画面：成品得是打得开的 JPEG
            }
        }
    }
}
