package app.ocam.pipeline

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.location.Location
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grapheneos.camera.CamConfig
import app.grapheneos.camera.CapturedItem
import app.grapheneos.camera.CapturedItems
import app.grapheneos.camera.ITEM_TYPE_IMAGE
import app.grapheneos.camera.capturer.DEFAULT_MEDIA_STORE_CAPTURE_PATH
import app.grapheneos.camera.util.removePendingFlagFromUri
import app.ocam.Busy
import app.ocam.Hooks
import app.ocam.NoTraffic
import app.ocam.Notices
import app.ocam.Prefs
import app.ocam.crypto.RecoveryText
import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import app.ocam.mark.Exif
import app.ocam.mark.Jpg
import app.ocam.mark.Mark128
import app.ocam.mark.Model
import app.ocam.mark.Photo
import app.ocam.mark.Segments
import app.ocam.sign.C2pa
import app.ocam.sign.Keychain
import app.ocam.sign.TimeStatement
import java.io.File
import java.io.FileNotFoundException
import java.util.Date
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 后台处理接进相机以后的整条路（F2、F4、F9），用真的钥匙、真的网络、真的系统相册。
 * 照片不是相机拍的：照上游 ImageSaver 的做法，要一个地址、打开、写、关、取消 pending，一步不差。
 * 送进去的照片都假装是 2031 年元旦拍的，文件名不会和真拍的撞上，测完删掉。
 */
@RunWith(AndroidJUnit4::class)
class PipelineOnDeviceTest {
    @get:org.junit.Rule val noTraffic = NoTraffic()                     // F7-3：后台处理从头到尾，这个 App 一个字节都没发出去
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context = inst.targetContext
    private val resolver: ContentResolver = app.contentResolver
    private val engine = Engine.get(app)
    private val prefs = Prefs(app)
    private val work = File(app.cacheDir, "pipeline-test")
    private fun asset(name: String) = inst.context.assets.open(name).use { it.readBytes() }
    private val names = JSONObject(String(asset("golden.json"))).getJSONObject("files").keys().asSequence().toList() + "real"      // 20 张程序画的，加一张真照片

    private val base = 1_925_000_000_000L                               // 2031-01-01 前后
    private fun taken(i: Int) = Date(base + i * 1000L + i)
    private fun id(i: Int) = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US).format(taken(i))
    private fun name(i: Int) = "IMG_${id(i)}.jpg"

    private fun defaults() {
        prefs.sign = true; prefs.watermark = true; prefs.restore = true
        for (i in Prefs.ITEMS) prefs.setItem(i, true)
        for (t in Prefs.TEXTS) prefs.setText(t, "")
    }

    /** 相册里我们自己的、名字以 prefix 开头的照片：名字 -> 地址。pending 的也算。 */
    private fun album(prefix: String = "IMG_2031"): Map<String, Uri> {
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("%$prefix%"))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, MediaStore.MediaColumns._ID)
        }
        val out = LinkedHashMap<String, Uri>()
        resolver.query(CamConfig.imageCollectionUri, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING), args, null)!!.use { c ->
            while (c.moveToNext()) {
                assertEquals("DCIM/Camera", c.getString(2).trimEnd('/'))
                assertEquals("相册里不该留下 pending 的：${c.getString(1)}", 0, c.getInt(3))
                assertNull("同一个名字只能有一份：${c.getString(1)}", out.put(c.getString(1), Uri.withAppendedPath(CamConfig.imageCollectionUri, c.getLong(0).toString())))
            }
        }
        return out
    }

    private fun read(uri: Uri) = resolver.openInputStream(uri)!!.use { it.readBytes() }

    private fun clean() {
        engine.paused = false
        for (id in engine.stage.all()) engine.stage.remove(id)
        for (r in engine.index.all()) if ("IMG_2031" in r.name) engine.index.remove(r.name)
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("%IMG_2031%"))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        resolver.delete(CamConfig.imageCollectionUri, args)
    }

    // “安全”页的设置：测之前记下来，测完原样放回去，并且等它真的写进磁盘（测试一结束进程就没了，apply() 来不及落盘，下一个用这个 App 的人会拿到测试留下的设置）
    private val stored = app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
    private var saved: Map<String, *> = emptyMap<String, Any>()

    @Before fun before() { saved = HashMap(stored.all); clean(); defaults() }

    @After fun after() {
        clean()
        val e = stored.edit().clear()
        for ((k, v) in saved) when (v) { is Boolean -> e.putBoolean(k, v); is String -> e.putString(k, v); else -> throw AssertionError("设置里有没见过的类型：$k") }
        assertTrue(e.commit())
    }

    /** 照上游 ImageSaver.saveImageInner 的写法送一张进来。 */
    private fun send(i: Int, jpg: ByteArray, where: Location? = null): Uri {
        val uri = engine.open(taken(i), ".jpg", "", where, null)
        assertNotNull("暂存不收：模拟器的存储是不是快满了？", uri)
        resolver.openAssetFileDescriptor(uri!!, "w")!!.use { var off = 0; while (off != jpg.size) off += Os.write(it.fileDescriptor, jpg, off, jpg.size - off) }
        removePendingFlagFromUri(resolver, uri)
        return uri
    }

    /**
     * 等暂存里的照片都处理完。这里自己也叫一次处理：测试进程没有界面，前台服务起不来，WorkManager 什么时候开工由系统定，等它会时快时慢。
     * 前台服务和 WorkManager 那条路，由 tools/kill_test.py 在真的 App 进程上测。
     */
    private fun waitDone(seconds: Int = 240) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (true) {
            engine.drain()
            if (engine.stage.all().isEmpty()) return
            assertTrue("等了 $seconds 秒还有 ${engine.stage.all().size} 张没处理完", System.nanoTime() < end)
            Thread.sleep(200)
        }
    }

    private fun origin(core: ByteArray) = Keychain.ring(app).open(Segments.get(core))!!.let { JSONObject(it.opened.box.getValue("origin").value) }

    /** F2-1：连续送入 30 张，相册里正好 30 张，编号连续，顺序正确；每一张都验得过、还原得回来。 */
    @Test fun thirtyPhotosInARow_allArriveInOrder_numberedAndProtected() {
        val me = Keychain.vault(app).identity()
        val n = 30
        val sent = (0 until n).map { asset(names[it % names.size] + ".jpg") }
        val done = ArrayList<String>()
        var offMain = 0
        val l = Engine.Listener { id, _ -> if (Looper.myLooper() != Looper.getMainLooper()) offMain++; done += id }
        engine.listeners += l
        try {
            for (i in 0 until n) send(i, sent[i])                       // 连着送，不等处理
            waitDone(600)
            inst.waitForIdleSync()
        } finally { engine.listeners -= l }
        assertEquals("处理完的通知要在主线程上", 0, offMain)
        assertEquals("先拍的先处理完", (0 until n).map(::id), done)

        val got = album()
        assertEquals((0 until n).map(::name), got.keys.toList())        // 按进相册的先后排的，和拍的先后一样
        val rows = (0 until n).map { engine.index.get(name(it))!! }
        assertEquals("编号连续", (rows[0].no until rows[0].no + n).toList(), rows.map { it.no })
        var readable = 0
        Model.open(app.assets).use { model ->
            for (i in 0 until n) {
                val row = rows[i]
                val bytes = read(got.getValue(name(i)))
                assertEquals(got.getValue(name(i)).toString(), row.uri)
                assertEquals(sha256(bytes).hex(), row.sha256)
                assertEquals(Kept.PROTECTED, row.kept); assertTrue(row.signed); assertNull(row.error)
                assertEquals(me.fingerprint, row.fingerprint); assertEquals(me.keyNo, row.keyNo); assertEquals(taken(i).time, row.taken)
                // 签名验得过，是这部手机签的
                val v = C2pa.verify(bytes, work)
                assertTrue(name(i), v.ok)
                assertEquals(me.fingerprint, v.fingerprint)
                // 锁盒打得开，还原出来和送进去的画面逐字节相同
                val core = Segments.stripC2pa(bytes)
                val match = Keychain.ring(app).open(Segments.get(core))!!
                val back = Photo.restore(core, match.keys)
                assertTrue(name(i), back.same)
                val meta = Segments.meta(sent[i])
                assertArrayEquals(name(i), Jpg(sent[i]).use { Segments.canonical(it.write(), meta.orientation, meta.icc) }, back.original)
                val og = origin(core)
                assertEquals(row.no, og.getInt("no"))
                assertEquals(64, og.getJSONObject("watermark").getString("model").length)
                assertEquals(0, og.getJSONArray("errors").length())
                // 水印编码就是索引里记的那个；读得出来的，读到的编号、钥匙号、时间都对
                val mark = Mark128.unpack(match.keys, ByteArray(16) { row.mark!!.substring(2 * it, 2 * it + 2).toInt(16).toByte() })!!
                assertEquals(row.no and 0xFFFFF, mark.no); assertEquals(me.keyNo, mark.keyId); assertEquals(taken(i).time / 1000, mark.t); assertNull(mark.lat)
                assertEquals(row.readable, og.getBoolean("readable"))
                if (row.readable == true) { readable++; assertEquals(mark, Photo.read(core, match.keys, model.extractor)) }
                // EXIF：时间说明、拍摄时间
                assertEquals(TimeStatement.EXIF_NOTE, Exif.userComment(bytes))
                assertEquals(v.time.phone.substring(0, 19).replace('-', ':').replace('T', ' '), Exif.taken(bytes)!!.first)
            }
        }
        assertTrue("真照片那一张的水印应该读得出来（读得出的有 $readable 张）", rows[names.indexOf("real")].readable == true)
        assertEquals("暂存清空", emptyList<String>(), engine.stage.dir.list().orEmpty().filter { it != Counter.NAME })
        assertEquals(0, C2pa.netAttempts.get())
    }

    /**
     * F2-3：开机以后自己接着做。照片刚拍完就断电时，交给系统的任务可能没存下来（docs/LESSONS.md 第 103 条），
     * 所以开机广播来了要自己把暂存里的处理掉。这里不叫 drain()，也不叫 kick()：只有 [BootReceiver] 能让它动起来。
     */
    @Test fun afterBoot_theWaitingPhotoIsProcessed_withoutAnyoneOpeningTheApp() {
        engine.paused = true
        send(0, asset("o6.jpg"))
        engine.paused = false                                           // 现在没有人叫它干活：照片停在暂存里
        BootReceiver().onReceive(app, Intent(Intent.ACTION_USER_PRESENT))       // 别的广播不理
        Thread.sleep(1500)
        assertEquals("不是开机广播，不该动", 1, engine.waiting())
        BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        val end = System.currentTimeMillis() + 120_000
        while (engine.waiting() != 0 && System.currentTimeMillis() < end) Thread.sleep(500)
        assertEquals("开机广播以后 2 分钟内该处理完", 0, engine.waiting())
        val row = engine.index.all().single { it.name == name(0) }
        assertEquals(Kept.PROTECTED, row.kept)
        assertEquals(row.sha256, sha256(read(album().getValue(name(0)))).hex())
    }

    /** F2 第 7 条、接口 5：处理完之前，App 自己的相册里看得到，系统相册里还没有；处理完，地址换成相册里的。 */
    @Test fun whileProcessing_photoShowsInAppGalleryOnly_thenMovesToTheAlbum() {
        val jpg = asset("o6.jpg")
        engine.paused = true
        val uri = send(0, jpg)
        assertEquals(Engine.uri(app, id(0)), uri)
        assertEquals("image/jpeg", resolver.getType(uri))
        assertTrue(album().isEmpty())
        // 上游的几种用法
        val item = CapturedItem(ITEM_TYPE_IMAGE, id(0), uri)
        assertTrue(CapturedItems.isPresent(app, item))
        assertArrayEquals("相册里看到的是相机给的原图", jpg, read(uri))
        val listed = ArrayList<CapturedItem>().also { Hooks.addPending(app, it) }
        assertEquals(listOf(uri), listed.map { it.uri })
        assertEquals(id(0), listed[0].dateString)
        assertTrue("上游列相册时要列得到它", CapturedItems.list(app).items.any { it.uri == uri })
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, "没有这一列"), null, null)!!.use {
            assertTrue(it.moveToFirst()); assertEquals(1, it.count)
            assertEquals(name(0), it.getString(0)); assertEquals(jpg.size.toLong(), it.getLong(1)); assertTrue(it.isNull(2))
        }
        assertEquals(1, engine.waiting())
        // 还没处理的原图分享不出去：别的 App 拿不到授权
        try { app.grantUriPermission("com.android.shell", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); throw AssertionError("不该能授权") } catch (e: SecurityException) { /* 对 */ }
        // 写完了就不能再改
        try { resolver.openFileDescriptor(uri, "w"); throw AssertionError("不该能再写") } catch (e: FileNotFoundException) { /* 对 */ }
        // 上游记着“最后拍的一张”
        val commons = app.getSharedPreferences(CamConfig.COMMON_SHARED_PREFS_NAME, Context.MODE_PRIVATE)
        val before = commons.getString(CamConfig.SettingValues.Key.LAST_CAPTURED_ITEM_URI, null)
        commons.edit().putString(CamConfig.SettingValues.Key.LAST_CAPTURED_ITEM_URI, uri.toString()).commit()
        try {
            engine.paused = false
            engine.kick()
            waitDone()
            val final = album().getValue(name(0))
            assertEquals(final.toString(), commons.getString(CamConfig.SettingValues.Key.LAST_CAPTURED_ITEM_URI, null))
            assertFalse(CapturedItems.isPresent(app, item))
            assertTrue(ArrayList<CapturedItem>().also { Hooks.addPending(app, it) }.isEmpty())
            try { resolver.openInputStream(uri); throw AssertionError("暂存里已经没有了") } catch (e: FileNotFoundException) { /* 对 */ }
            assertEquals(0, engine.waiting())
        } finally {
            commons.edit().apply { if (before == null) remove(CamConfig.SettingValues.Key.LAST_CAPTURED_ITEM_URI) else putString(CamConfig.SettingValues.Key.LAST_CAPTURED_ITEM_URI, before) }.commit()
        }
    }

    /** F25 第 2 条：每做一块水印之前都看一眼界面忙不忙。手指按着屏幕时它等着，抬起来接着做，照片照样受保护。 */
    @Test fun whileAFingerIsOnTheScreen_processingWaits_andGoesOnWhenItLifts() {
        engine.paused = true
        send(0, asset("o6.jpg"))
        Thread.sleep(Busy.AFTER_SHUTTER + 100)                           // 送一张进来算按了一次快门：等它那一段过去，下面只看“手指按着”
        val before = Busy.asked
        Busy.touching = true
        try {
            engine.paused = false
            engine.kick()
            val end = System.nanoTime() + 120 * 1_000_000_000L
            while (Busy.asked == before) { assertTrue("两分钟了还没开始做水印", System.nanoTime() < end); Thread.sleep(10) }
            Thread.sleep(700)
            assertEquals("手指按着的这 0.7 秒里，第一块没有做下去", before + 1, Busy.asked)
        } finally {
            Busy.touching = false
        }
        waitDone()
        assertEquals("一张照片 16 块，每块之前问一次", 16, Busy.asked - before)
        assertTrue(album().containsKey(name(0)))
        assertEquals(Kept.PROTECTED, engine.index.get(name(0))!!.kept)
    }

    /** F2 的表：处理不了的照片（这里是少了后半截的），原样进相册，标未保护。 */
    @Test fun photoThatCannotBeProcessed_isKeptAsIs_andMarkedUnprotected() {
        val whole = asset("real.jpg")
        val broken = whole.copyOf(whole.size * 2 / 3)
        val notices = app.getSystemService(android.app.NotificationManager::class.java)
        inst.uiAutomation.grantRuntimePermission(app.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        notices.cancel(Notices.UNPROTECTED_ID)
        try {
            send(0, broken)
            waitDone()
            val row = engine.index.get(name(0))!!
            assertEquals(Kept.UNPROTECTED, row.kept)
            assertFalse(row.signed); assertNull(row.mark)
            assertTrue(row.error, row.error!!.startsWith("protect:"))
            assertArrayEquals(broken, read(album().getValue(name(0))))
            // 这条路（进了暂存、处理时才发现不行）也要告诉用户一声；另一条路（暂存放不下）在 PagesOnDeviceTest 里查
            // 通知是交给系统去发的，过一会儿才查得到：电脑忙的时候马上查会查不到。最多等 15 秒
            var notice: android.app.Notification? = null
            val until = android.os.SystemClock.uptimeMillis() + 15_000
            while (notice == null && android.os.SystemClock.uptimeMillis() < until) {
                notice = notices.activeNotifications.firstOrNull { it.id == Notices.UNPROTECTED_ID }?.notification
                if (notice == null) android.os.SystemClock.sleep(100)
            }
            assertEquals("发了一条“1 张没保护成功”的通知", 1, notice?.number)
        } finally { notices.cancel(Notices.UNPROTECTED_ID) }
    }

    /** 还在处理的照片被删掉（上游写到一半出错，或者用户在相册里删）：不会再冒出来。 */
    @Test fun deletingAPhotoThatIsStillWaiting_removesItForGood() {
        engine.paused = true
        val uri = send(0, asset("o1.jpg"))
        assertEquals(1, resolver.delete(uri, null, null))
        assertEquals(0, resolver.delete(uri, null, null))
        assertFalse(CapturedItems.isPresent(app, CapturedItem(ITEM_TYPE_IMAGE, id(0), uri)))
        engine.paused = false
        engine.kick()
        Thread.sleep(1500)
        assertTrue(album().isEmpty())
        // 写到一半就删（上游的 deleteIncompleteImage）
        val half = engine.open(taken(1), ".jpg", "", null, null)!!
        resolver.openAssetFileDescriptor(half, "w")!!.use { Os.write(it.fileDescriptor, ByteArray(100), 0, 100); assertEquals(1, resolver.delete(half, null, null)) }
        Thread.sleep(1500)
        assertTrue(album().isEmpty())
        assertEquals(emptyList<String>(), engine.stage.all())
    }

    /** 暂存的门面只认自己发出去的地址；别的一概不理，不会碰到暂存目录外面的文件。 */
    @Test fun stageProvider_ignoresAddressesItDidNotHandOut() {
        val auth = Engine.authority(app)
        val bad = listOf("content://$auth/", "content://$auth/p", "content://$auth/p/x", "content://$auth/p/..%2F..%2Fshared_prefs%2Focam.xml", "content://$auth/p/${id(0)}/x",
            "content://$auth/q/${id(0)}", "content://$auth/p/${id(0)}.json", "content://$auth/p/${id(0)}").map(Uri::parse)      // 最后一个样子对，但没有这张
        for (u in bad) {
            for (mode in listOf("r", "w", "rw", "wt")) try { resolver.openFileDescriptor(u, mode)?.close(); throw AssertionError("不该打得开：$u $mode") } catch (e: FileNotFoundException) { /* 对 */ }
            assertEquals(0, resolver.delete(u, null, null))
            assertEquals(0, resolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null))
            assertEquals(0, resolver.query(u, null, null, null)!!.use { it.count })
            try { resolver.insert(u, ContentValues()); throw AssertionError("不该能 insert") } catch (e: UnsupportedOperationException) { /* 对 */ }
        }
        assertNull(resolver.getType(bad[2]))
        assertEquals(emptyList<String>(), engine.stage.all())
        // 取消 pending 以外的 update 不认
        engine.paused = true
        val uri = engine.open(taken(0), ".jpg", "", null, null)!!
        assertEquals(0, resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, "x.jpg") }, null, null))
        assertEquals(0, resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 1) }, null, null))
        assertEquals("还没写就来取消 pending：不算写完", 0, resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null))
        assertEquals(emptyList<String>(), engine.stage.ready())
    }

    /** F9-1、F4：每个开关单独关掉，都能正常保存，对应的项是 null；手填的内容和位置记得对（F4-3 的模拟位置）。 */
    @Test fun eachSwitchOffInTurn_photoStillSaved_andThatItemIsNull() {
        prefs.setText("name", "测试的名字"); prefs.setText("user", "tester"); prefs.setText("note", "一段\"带引号\"的备注\n第二行")
        prefs.setText("imei1", "490154203237518"); prefs.setText("serial", "SN-1")
        val where = Location("gps").apply { latitude = 48.8566; longitude = 2.3522; accuracy = 12.5f; altitude = 35.0; time = base; isMock = true }
        val jpg = asset("real.jpg")
        val cases = Prefs.ITEMS + listOf("sign", "watermark", "restore", "")
        for ((i, off) in cases.withIndex()) {
            defaults().also { prefs.setText("name", "测试的名字"); prefs.setText("user", "tester"); prefs.setText("note", "一段\"带引号\"的备注\n第二行"); prefs.setText("imei1", "490154203237518"); prefs.setText("serial", "SN-1") }
            when (off) { "sign" -> prefs.sign = false; "watermark" -> prefs.watermark = false; "restore" -> prefs.restore = false; "" -> Unit; else -> prefs.setItem(off, false) }
            send(i, jpg, where)
        }
        defaults()                                                       // 开关从下一张起生效：已经拍的那几张照拍的时候的设置处理
        waitDone(400)
        val got = album()
        for ((i, off) in cases.withIndex()) {
            val row = engine.index.get(name(i))!!
            val bytes = read(got.getValue(name(i)))
            assertEquals(off, Kept.PROTECTED, row.kept)
            assertEquals(off, off != "sign", row.signed)
            assertEquals(off, off != "sign", Segments.walk(bytes).any { it.marker == 0xEB })
            if (row.signed) assertTrue(off, C2pa.verify(bytes, work).ok)
            val core = Segments.stripC2pa(bytes)
            val match = Keychain.ring(app).open(Segments.get(core))!!
            val box = match.opened.box
            for (item in Prefs.ITEMS) {
                val v = box.getValue(item).value
                if (item == off) { assertEquals("关掉的 $item", "null", v); continue }
                when (item) {
                    "name" -> assertEquals("\"测试的名字\"", v)
                    "user" -> assertEquals("\"tester\"", v)
                    "note" -> assertEquals("一段\"带引号\"的备注\n第二行", org.json.JSONTokener(v).nextValue())
                    "hwid" -> JSONObject(v).let { assertEquals("490154203237518", it.getString("imei1")); assertTrue(it.isNull("imei2")); assertEquals("SN-1", it.getString("serial")) }
                    "phone" -> JSONObject(v).let { assertEquals(android.os.Build.MODEL, it.getString("model")); assertEquals(android.os.Build.VERSION.SECURITY_PATCH, it.getString("patch")) }
                    "place" -> JSONObject(v).let {
                        assertEquals(48.8566, it.getDouble("lat"), 1e-9); assertEquals(2.3522, it.getDouble("lon"), 1e-9); assertEquals(12.5, it.getDouble("accuracy_m"), 1e-6)
                        assertEquals(35.0, it.getDouble("altitude_m"), 1e-9); assertEquals("gps", it.getString("provider")); assertTrue("模拟位置要记下来", it.getBoolean("mock"))
                    }
                    "camera" -> assertEquals(app.packageManager.getPackageInfo(app.packageName, 0).versionName, JSONObject(v).getString("app"))
                }
            }
            val marked = off != "watermark"
            assertEquals(off, marked, row.mark != null)
            if (marked) {
                val mark = Mark128.unpack(match.keys, ByteArray(16) { row.mark!!.substring(2 * it, 2 * it + 2).toInt(16).toByte() })!!
                if (off == "place") assertNull("位置关掉，水印里也不能有", mark.lat) else assertEquals(48.8566, mark.lat!!, 1e-3)
            }
            if (off == "watermark" || off == "restore") {
                try { Photo.restore(core, match.keys); throw AssertionError("$off 关掉了，不该还原得出来") } catch (e: Photo.NotRestorable) { /* 对 */ }
            } else assertTrue(off, Photo.restore(core, match.keys).same)
            if (off == "watermark") assertArrayEquals("没加水印，系数一个不动", Jpg(jpg).use { it.coefficients() }, Jpg(core).use { it.coefficients() })
            assertFalse("相机写的 EXIF 里的位置不能留在成品里", Segments.walk(bytes).count { it.marker == 0xE1 } != 1)
        }
    }

    /**
     * F4-4：名字、用户名、备注、硬件号码、位置都填上，处理一张好的、一张处理不了的（会记错误），
     * 然后把整台设备的日志翻一遍：这些内容和恢复密钥一个字都不能出现。
     */
    @Test fun afterProcessing_theLogHasNoNameLocationHardwareNumberOrKey() {
        val since = "%.3f".format(java.util.Locale.US, System.currentTimeMillis() / 1000.0)
        val canary = "canary-" + java.util.UUID.randomUUID()
        android.util.Log.i("ocam-test", canary)
        prefs.setText("name", "Zqxname7719测名"); prefs.setText("user", "uzr7719marker"); prefs.setText("note", "note7719marker 备注")
        prefs.setText("imei1", "490154203237518"); prefs.setText("serial", "SN7719MARK")
        val where = Location("gps").apply { latitude = 37.123457; longitude = -122.765432; accuracy = 8f; altitude = 5.0; time = base }
        val whole = asset("real.jpg")
        send(0, whole, where)
        send(1, whole.copyOf(whole.size * 2 / 3), where)
        waitDone()
        assertEquals(Kept.PROTECTED, engine.index.get(name(0))!!.kept)
        assertEquals(Kept.UNPROTECTED, engine.index.get(name(1))!!.kept)
        val place = JSONObject(Keychain.ring(app).open(Segments.get(Segments.stripC2pa(read(album().getValue(name(0))))))!!.opened.box.getValue("place").value)
        assertEquals("位置确实写进锁盒了", 37.123457, place.getDouble("lat"), 1e-9)

        fun log() = android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("logcat -d -T $since")).use { String(it.readBytes()) }.lowercase().replace("-", "")
        assertTrue("日志没读到：连自己刚写的那一行都找不到", canary.replace("-", "") in log())
        val secrets = LinkedHashMap<String, String>()
        secrets["名字"] = "Zqxname7719"; secrets["名字（中文）"] = "测名"; secrets["用户名"] = "uzr7719marker"; secrets["备注"] = "note7719marker"
        secrets["IMEI"] = "490154203237518"; secrets["序列号"] = "SN7719MARK"; secrets["纬度"] = "37.1234"; secrets["经度"] = "122.7654"
        for ((i, rk) in Keychain.ring(app).all().withIndex()) {
            secrets["恢复密钥 $i（十六进制）"] = rk.hex()
            secrets["恢复密钥 $i（Base64）"] = android.util.Base64.encodeToString(rk, android.util.Base64.NO_WRAP).trimEnd('=')
            secrets["恢复密钥 $i（抄写用的文字）"] = RecoveryText.of(rk).removePrefix("OCK1-")
        }
        fun found() = log().let { l -> secrets.filterValues { it.lowercase().replace("-", "") in l }.keys }      // 只报是哪一类，不把内容打出来；横线去掉再比
        assertEquals("日志里出现了不该有的", emptySet<String>(), found())
        // 这个查法真的查得到：故意把名字写进日志，要被发现
        android.util.Log.i("ocam-test", "Zqxname7719")
        assertEquals(setOf("名字"), found())
    }

    /** F9-2：全部关掉，拍出的照片和上游一样，只多 EXIF 里的时间说明。 */
    @Test fun everythingOff_photoIsWhatTheCameraGave_plusTheTimeNote() {
        prefs.sign = false; prefs.watermark = false
        for (i in Prefs.ITEMS) prefs.setItem(i, false)
        val jpg = asset("real.jpg")
        send(0, jpg)
        waitDone()
        val row = engine.index.get(name(0))!!
        assertEquals(Kept.PLAIN, row.kept)
        assertFalse(row.signed); assertNull(row.mark); assertNull(row.error)
        val bytes = read(album().getValue(name(0)))
        assertEquals(emptyList<Int>(), Segments.walk(bytes).map { it.marker }.filter { it == 0xEA || it == 0xEB })
        fun rest(b: ByteArray) = Segments.walk(b).filter { it.marker !in 0xE0..0xEF && it.marker != 0xFE }.map { sha256(b.copyOfRange(it.start, it.end)).hex() }
        assertEquals("画面数据和相机给的逐字节相同", rest(jpg), rest(bytes))
        assertEquals(TimeStatement.EXIF_NOTE, Exif.userComment(bytes))
        assertEquals(Segments.meta(jpg).orientation, Segments.meta(bytes).orientation)
    }
}
