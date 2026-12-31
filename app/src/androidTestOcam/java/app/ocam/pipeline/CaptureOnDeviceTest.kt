package app.ocam.pipeline

import android.Manifest
import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.net.Uri
import android.os.SystemClock
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.grapheneos.camera.App
import app.grapheneos.camera.CamConfig
import app.grapheneos.camera.CameraMode
import app.grapheneos.camera.ImmediateTunePlayer
import app.grapheneos.camera.ScreenAwakeRule
import app.ocam.NoMainThreadWork
import app.ocam.NoTraffic
import app.grapheneos.camera.awaitConfirmScreen
import app.grapheneos.camera.awaitModeTabs
import app.grapheneos.camera.awaitOutputSettled
import app.grapheneos.camera.awaitRecordingStarted
import app.grapheneos.camera.awaitShutterReady
import app.grapheneos.camera.ui.activities.CaptureActivity
import app.grapheneos.camera.ui.activities.MainActivity
import app.grapheneos.camera.ui.activities.SecureMainActivity
import app.grapheneos.camera.waitUntil
import app.ocam.Prefs
import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import app.ocam.mark.Segments
import app.ocam.sign.C2pa
import app.ocam.sign.Keychain
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 真的按快门（F1-2、F1-3）：模拟器的相机拍出来的照片，从上游的 ImageSaver 经接口 1 进暂存，处理完进相册。
 * 五个入口各拍一张：主界面、锁屏、定时、音量键、录像时拍照，都要带保护。别的 App 调相机时不保护，原样返回。
 */
@RunWith(AndroidJUnit4::class)
class CaptureOnDeviceTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    @get:Rule val screenAwake = ScreenAwakeRule()
    @get:Rule val noMainThreadWork = NoMainThreadWork()
    @get:Rule val noTraffic = NoTraffic()                               // F7-3：拍照、处理从头到尾，这个 App 一个字节都没发出去

    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver: ContentResolver = app.contentResolver
    private val engine = Engine.get(app)
    private val prefs = Prefs(app)
    private val work = File(app.cacheDir, "capture-test")
    private val stored = app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
    private var saved: Map<String, *> = emptyMap<String, Any>()
    private var rowsBefore: Set<String> = emptySet()
    private var startedS = 0L

    /** 这次测试开始以后，这个 App 存进系统相册的东西（照片和录像）。 */
    private fun added(): Map<String, Uri> {
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.MediaColumns.DATE_ADDED} >= ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(app.packageName, startedS.toString()))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        val out = LinkedHashMap<String, Uri>()
        resolver.query(files, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME), args, null)!!.use { c ->
            while (c.moveToNext()) assertNull("同一个名字只能有一份：${c.getString(1)}", out.put(c.getString(1), Uri.withAppendedPath(files, c.getLong(0).toString())))
        }
        return out
    }

    @Before fun before() {
        saved = HashMap(stored.all)
        prefs.sign = true; prefs.watermark = true; prefs.restore = true
        for (i in Prefs.ITEMS) prefs.setItem(i, true)
        for (t in Prefs.TEXTS) prefs.setText(t, "")
        engine.paused = false
        for (id in engine.stage.all()) engine.stage.remove(id)
        rowsBefore = engine.index.all().map { it.name }.toSet()
        startedS = System.currentTimeMillis() / 1000 - 1               // 相册记的是秒，早一秒
    }

    @After fun after() {
        engine.paused = false
        engine.minFree = Engine.MIN_FREE
        for (id in engine.stage.all()) engine.stage.remove(id)
        for (r in engine.index.all()) if (r.name !in rowsBefore) engine.index.remove(r.name)
        for (uri in added().values) resolver.delete(uri, null, null)
        work.deleteRecursively()
        val e = stored.edit().clear()
        for ((k, v) in saved) when (v) { is Boolean -> e.putBoolean(k, v); is String -> e.putString(k, v); else -> throw AssertionError("设置里有没见过的类型：$k") }
        assertTrue(e.commit())
    }

    private fun waitDone(seconds: Int = 240) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (true) {
            engine.drain()
            if (engine.stage.all().isEmpty()) return
            assertTrue("等了 $seconds 秒还有 ${engine.stage.all().size} 张没处理完", System.nanoTime() < end)
            Thread.sleep(200)
        }
    }

    /**
     * 拍一张，一路看到底：先停在暂存里（缩略图指着它，系统相册里还没有），放开以后进相册，带签名、带锁盒，界面上的缩略图换成相册里的地址。
     * 返回索引里的那一行。
     */
    private fun <A : MainActivity> shootAndCheck(scenario: ActivityScenario<A>, how: String, press: (A) -> Unit): Row {
        fun photos() = added().keys.filter { it.endsWith(".jpg") }.toSet()
        val before = photos()
        engine.paused = true                                            // 先不处理：看得见“拍完了、还没进相册”的那一刻
        val pressedAt = System.currentTimeMillis(); val pressedUp = SystemClock.elapsedRealtime()
        scenario.onActivity(press)
        // 这一句要读磁盘，不能放进上游的 waitUntil（它在主线程上问）：在测试自己的线程上等
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (engine.stage.ready().size != 1) {
            if (SystemClock.uptimeMillis() > deadline) throw AssertionError("$how：照片进了暂存：等了 30 秒还没有（暂存里 ${engine.stage.all()}）")
            SystemClock.sleep(30)
        }
        val id = engine.stage.ready().single()
        val name = "IMG_$id.jpg"
        waitUntil(scenario, "$how：缩略图指着暂存里的这一张", 30_000) { it.camConfig.lastCapturedItem?.uri == Engine.uri(app, id) }
        assertEquals("$how：处理完之前，系统相册里不该有", before, photos())
        assertNull(engine.index.get(name))

        engine.paused = false
        waitDone()
        val row = engine.index.get(name)
        assertNotNull("$how：索引里没有这一张", row)
        assertEquals(how, Kept.PROTECTED, row!!.kept); assertTrue(how, row.signed); assertNull(how, row.error)
        assertEquals("$how：相册里正好多一张", before + name, photos())
        val bytes = resolver.openInputStream(Uri.parse(row.uri))!!.use { it.readBytes() }
        assertEquals(sha256(bytes).hex(), row.sha256)
        val me = Keychain.vault(app).identity()
        val v = C2pa.verify(bytes, work)
        assertTrue("$how：签名验不过", v.ok)
        assertEquals(me.fingerprint, v.fingerprint)
        val core = Segments.stripC2pa(bytes)
        val opened = Keychain.ring(app).open(Segments.get(core))
        assertNotNull("$how：锁盒打不开", opened)
        val origin = JSONObject(opened!!.opened.box.getValue("origin").value)
        assertEquals(row.no, origin.getInt("no"))
        assertEquals("$how：处理时不该出错", 0, origin.getJSONArray("errors").length())
        // 拍摄时间就是按快门的那一刻（定时拍的晚几秒）。和按之前读的钟比，不和现在比：处理要多久、模拟器的钟中途被系统校没校，都不该影响这一条
        val now = System.currentTimeMillis()
        val jumped = (now - pressedAt) - (SystemClock.elapsedRealtime() - pressedUp)
        if (Math.abs(jumped) > 30_000) android.util.Log.w("ocam-test", "$how：从按快门到现在，模拟器的钟被改了 ${jumped / 1000} 秒")
        assertTrue("$how：拍摄时间应该是按快门的那一刻：差了 ${(row.taken - pressedAt) / 1000} 秒（到现在过了 ${(now - pressedAt) / 1000} 秒，其间钟被改了 ${jumped / 1000} 秒）",
            row.taken - pressedAt in -2_000L..60_000L)
        waitUntil(scenario, "$how：缩略图换成相册里的地址", 30_000) { it.camConfig.lastCapturedItem?.uri == Uri.parse(row.uri) }
        return row
    }

    private fun <A : MainActivity> ready(scenario: ActivityScenario<A>) {
        awaitModeTabs(scenario)
        waitUntil(scenario, "快门能按", 30_000) { it.captureButton.isShown && it.captureButton.isEnabled && it.camConfig.imageCapture != null }
    }

    private val ui = InstrumentationRegistry.getInstrumentation().uiAutomation

    /** 在模拟器上跑一句命令行（以 shell 的身份），返回它打印的。 */
    private fun sh(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    /** 锁盒里“位置”那一项的原文：一段 JSON；关掉了或者拍的时候没有位置，是 null 这四个字母。 */
    private fun placeOf(row: Row): String {
        val bytes = resolver.openInputStream(Uri.parse(row.uri))!!.use { it.readBytes() }
        return Keychain.ring(app).open(Segments.get(Segments.stripC2pa(bytes)))!!.opened.box.getValue("place").value
    }

    private fun texts(v: View): List<String> = when (v) {
        is TextView -> listOf(v.text.toString())
        is ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
        else -> emptyList()
    }

    /** 界面底下那条提示（上游的 Snackbar）现在写着什么；没显示是 null。上游把它收在自己手里，只能从界面上找。 */
    private fun message(a: Activity): String? {
        fun find(v: View): View? = if (v.javaClass.name.contains("Snackbar")) v else (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return find(a.window.decorView)?.takeIf { it.isShown }?.let { bar -> texts(bar).firstOrNull { it.isNotBlank() } }
    }

    private fun pressVolumeDown(activity: MainActivity) {
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) activity.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_VOLUME_DOWN))
    }

    /** F1-2：主界面按快门、按音量键、定时，三张都带保护，编号连着。 */
    @Test fun shutterButton_volumeKey_selfTimer_eachPhotoIsProtected() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val a = shootAndCheck(scenario, "快门") { it.captureButton.performClick() }
            ready(scenario)
            val b = shootAndCheck(scenario, "音量键") { pressVolumeDown(it) }
            ready(scenario)
            val c = shootAndCheck(scenario, "定时") {
                it.timerDuration = 1
                it.captureButton.performClick()
                assertTrue("定时没开始倒数", it.cdTimer.isRunning)
            }
            scenario.onActivity { it.timerDuration = 0 }
            assertEquals("编号连着", listOf(a.no + 1, a.no + 2), listOf(b.no, c.no))
        }
    }

    /** F1-2：锁屏上打开的相机拍的也带保护；它自己那份“这次拍的”清单里，地址也换成相册里的。 */
    @Test fun lockScreenCamera_photoIsProtected() {
        ActivityScenario.launch(SecureMainActivity::class.java).use { scenario ->
            ready(scenario)
            val row = shootAndCheck(scenario, "锁屏") { it.captureButton.performClick() }
            waitUntil(scenario, "锁屏：这次拍的清单里是相册的地址") { a -> a.capturedItems.map { it.uri } == listOf(Uri.parse(row.uri)) }
        }
    }

    /** F1-2：录像的时候拍的那一张带保护，录像照常存下来。 */
    @Test fun snapshotWhileRecording_photoIsProtected_videoIsSaved() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitModeTabs(scenario)
            scenario.onActivity { it.camConfig.switchMode(CameraMode.VIDEO) }
            waitUntil(scenario, "录像准备好") { it.camConfig.videoCapture != null }
            var canSnapshot = false
            scenario.onActivity { canSnapshot = it.camConfig.canTakePicture }
            assumeTrue("这个相机录像时不能拍照", canSnapshot)
            scenario.onActivity { it.camConfig.mPlayer = ImmediateTunePlayer(it) }
            try {
                scenario.onActivity { it.captureButton.performClick() }
                awaitRecordingStarted(scenario)
                shootAndCheck(scenario, "录像时拍照") { it.thirdCircle.performClick() }
                scenario.onActivity { assertTrue("拍了一张以后录像还在录", it.videoCapturer.isRecording) }
            } finally {
                runCatching { scenario.onActivity { it.videoCapturer.stopRecording() } }
                runCatching { waitUntil(scenario, "录像停了") { !it.videoCapturer.isRecording } }
                runCatching { awaitOutputSettled(scenario) }
                runCatching { scenario.onActivity { it.camConfig.switchMode(CameraMode.CAMERA) } }
            }
            assertEquals("录像存下来一个", 1, added().keys.count { it.endsWith(".mp4") })
        }
    }

    /**
     * F2-4 的一半：暂存所在的盘快满了（这里是把门槛调高，不是真的写满），按快门不崩，
     * 照片照上游的做法直接进相册，索引里记“未保护”和原因。真的把盘写满要等 emu.py 有了 fill 命令。
     */
    @Test fun whenStorageIsNearlyFull_photoGoesStraightToTheAlbum_markedUnprotected() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            engine.minFree = Long.MAX_VALUE
            var before: Uri? = null
            scenario.onActivity { before = it.camConfig.lastCapturedItem?.uri; it.captureButton.performClick() }
            waitUntil(scenario, "照片存下来了", 30_000) { it.camConfig.lastCapturedItem?.uri.let { u -> u != null && u != before } }
            assertEquals("不进暂存", emptyList<String>(), engine.stage.all())
            val photos = added().filterKeys { it.endsWith(".jpg") }
            assertEquals("相册里正好一张", 1, photos.size)
            val (name, uri) = photos.entries.single()
            scenario.onActivity { assertEquals("缩略图指着相册里的这一张", uri.lastPathSegment, it.camConfig.lastCapturedItem!!.uri.lastPathSegment) }
            val row = engine.index.get(name)
            assertNotNull("索引里要记一行", row)
            assertEquals(Kept.UNPROTECTED, row!!.kept); assertFalse(row.signed); assertEquals("space", row.error)
            val bytes = resolver.openInputStream(uri)!!.use { it.readBytes() }
            assertFalse("上游存的原图，不带签名", Segments.walk(bytes).any { it.marker == 0xEB })
            assertEquals("不带锁盒", 0, Segments.get(bytes).size)
            // 盘有地方了，下一张照常保护
            engine.minFree = Engine.MIN_FREE
            ready(scenario)
            shootAndCheck(scenario, "空间够了以后") { it.captureButton.performClick() }
        }
    }

    /**
     * F2-4：真的把盘占满。在模拟器的数据盘上占一个大文件，只给 App 剩几百 KB，按快门：App 不崩；
     * 照片要么留在相册里、索引里记“未保护”，要么界面上明说没存上。腾出地方以后，下一张照常保护。
     * 占位的文件万一没删掉（测试中途被杀），[app.ocam.TestSetup] 在下一轮开始时会删。
     */
    @Test fun whenTheDiskIsReallyFull_theAppSurvives_andThePhotoIsKeptUnprotectedOrTheUserIsTold() {
        sh("rm -f $FILL")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            val free = StatFs(app.filesDir.path).availableBytes
            val leave = 300L shl 10
            assumeTrue("盘上本来就没地方了", free > 64L shl 20)
            var told: String? = null
            var photos: Map<String, Uri> = emptyMap()
            var left = 0L
            try {
                sh("fallocate -l ${free - leave} $FILL")
                left = StatFs(app.filesDir.path).availableBytes
                assertTrue("盘没占满：还剩 ${left shr 10} KB", left < 2L shl 20)
                var before: Uri? = null
                waitUntil(scenario, "按快门之前界面上没有别的提示", 20_000) { message(it) == null }
                scenario.onActivity { before = it.camConfig.lastCapturedItem?.uri; it.captureButton.performClick() }
                // 等一个结果：相册里多了一张，或者界面上出了提示
                val deadline = SystemClock.uptimeMillis() + 40_000
                while (true) {
                    var saved = false
                    scenario.onActivity { a ->
                        saved = a.camConfig.lastCapturedItem?.uri.let { u -> u != null && u != before }
                        told = message(a)
                    }
                    if (saved || told != null) break
                    assertTrue("盘满了按快门，40 秒里既没有照片也没有提示", SystemClock.uptimeMillis() < deadline)
                    SystemClock.sleep(200)
                }
                SystemClock.sleep(1_500)                                // 存不上的提示和照片可能一前一后到
                scenario.onActivity { a ->
                    assertFalse("App 还开着", a.isFinishing || a.isDestroyed)
                    if (told == null) told = message(a)
                }
                assertEquals("盘满的时候不进暂存", emptyList<String>(), engine.stage.all())
                photos = added().filterKeys { it.endsWith(".jpg") }
            } finally {
                sh("rm -f $FILL")
            }
            assertTrue("占位的文件删掉了", StatFs(app.filesDir.path).availableBytes > 32L shl 20)
            assertTrue("同一张不会存两份：${photos.keys}", photos.size <= 1)
            // 两种结果都算对，记一笔这次是哪一种（给看日志的人）
            android.util.Log.i("ocam-test", "disk full: left ${left shr 10} KB, photos kept ${photos.size}, index row ${photos.keys.firstOrNull()?.let { engine.index.get(it)?.error }}, message shown ${told != null}")
            if (photos.isEmpty()) {
                assertNotNull("照片没存上，界面上要明说（盘上只剩 ${left shr 10} KB）", told)
            } else {
                // 留下来了：是上游直接存的原图，不带签名和锁盒；索引那一行当时写得进去的话，记的是“未保护、空间”
                val (name, uri) = photos.entries.single()
                val size = resolver.openFileDescriptor(uri, "r")!!.use { it.statSize }
                if (size > 0) {
                    val bytes = resolver.openInputStream(uri)!!.use { it.readBytes() }
                    assertFalse("不带签名", Segments.walk(bytes).any { it.marker == 0xEB })
                    assertEquals("不带锁盒", 0, Segments.get(bytes).size)
                } else assertNotNull("相册里那一张是空的，界面上要明说没存上", told)
                engine.index.get(name)?.let { row -> assertEquals(Kept.UNPROTECTED, row.kept); assertFalse(row.signed); assertEquals("space", row.error) }
            }
            // 腾出地方以后，下一张照常保护
            ready(scenario)
            shootAndCheck(scenario, "腾出地方以后") { it.captureButton.performClick() }
        }
    }

    /**
     * F4-3：系统真的给一个模拟位置（测试用的定位来源，系统自己给它打上“模拟”的记号），打开“位置”按快门：
     * 锁盒里记的经纬度、精度、海拔都对，并且写着是模拟的。
     * 然后把手机的定位开关关掉（相机里的“位置”还开着），再拍一张：照片照常保护，锁盒里没有位置，不拿上一次的位置充数。
     * 收回位置权限这一种没法在这里测：系统会把 App 的进程杀掉，测试也跟着没了。上游在没有权限时自己把“位置”关掉，
     * 到我们这里和“没开位置”是同一条路，别的真按快门的测试走的就是它。
     */
    @Test fun aMockLocationFromTheSystem_isRecordedAsMock_andWithNoLocationThePhotoIsStillProtected() {
        val manager = app.getSystemService(LocationManager::class.java)
        val provider = if (manager.hasProvider(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER else LocationManager.GPS_PROVIDER   // 上游听的就是这一个
        val pkg = app.packageName
        val wasOn = manager.isLocationEnabled
        for (p in listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) ui.grantRuntimePermission(pkg, p)
        sh("cmd location set-location-enabled true")
        sh("appops set $pkg MOCK_LOCATION allow")
        // 一个一眼看得出是编的位置
        fun push() = manager.setTestProviderLocation(provider, Location(provider).apply {
            latitude = 10.5; longitude = 20.25; accuracy = 4.5f; altitude = 321.0
            time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        })
        val upstream = app.applicationContext as App
        manager.addTestProvider(provider, ProviderProperties.Builder().setAccuracy(ProviderProperties.ACCURACY_FINE).setPowerUsage(ProviderProperties.POWER_USAGE_LOW).build())
        try {
            manager.setTestProviderEnabled(provider, true)
            push()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                try {
                    ready(scenario)
                    scenario.onActivity { if (!it.camConfig.requireLocation) it.settingsDialog.locToggle.performClick() }
                    waitUntil(scenario, "“位置”打开了") { it.camConfig.requireLocation }
                    var deadline = SystemClock.uptimeMillis() + 30_000
                    while (true) {
                        push()
                        var got: Location? = null
                        scenario.onActivity { got = upstream.getLocation() }
                        if (got?.latitude == 10.5 && got?.isMock == true) break
                        assertTrue("等了 30 秒，上游还没拿到模拟位置（手里是 ${got?.provider}）", SystemClock.uptimeMillis() < deadline)
                        SystemClock.sleep(500)
                    }
                    val row = shootAndCheck(scenario, "模拟位置") { it.captureButton.performClick() }
                    JSONObject(placeOf(row)).let {
                        assertEquals(10.5, it.getDouble("lat"), 1e-9); assertEquals(20.25, it.getDouble("lon"), 1e-9)
                        assertEquals(4.5, it.getDouble("accuracy_m"), 1e-6); assertEquals(321.0, it.getDouble("altitude_m"), 1e-9)
                        assertEquals(provider, it.getString("provider"))
                        assertTrue("系统说这是模拟位置，锁盒里要照实记下来", it.getBoolean("mock"))
                    }

                    // 手机的定位开关关掉
                    sh("cmd location set-location-enabled false")
                    // 开关一拨，App 这边马上读得到“关了”，系统里面要晚一点才把手里的位置清掉：等到它真的不给了
                    waitUntil(scenario, "定位关掉了，系统手里的位置也清了") { !manager.isLocationEnabled && manager.getLastKnownLocation(provider) == null }
                    scenario.onActivity { upstream.disableLocationFetching(); upstream.requestLocationUpdates(true) }
                    deadline = SystemClock.uptimeMillis() + 3_000
                    while (SystemClock.uptimeMillis() < deadline) { runCatching { push() }; SystemClock.sleep(500) }
                    scenario.onActivity { assertNull("定位关了，上游手里不该还有位置", upstream.getLocation()) }
                    ready(scenario)
                    val second = shootAndCheck(scenario, "定位关着") { it.captureButton.performClick() }
                    assertEquals("没有位置就不记位置，不编一个", "null", placeOf(second))
                } finally {
                    scenario.onActivity { if (it.camConfig.requireLocation) it.settingsDialog.locToggle.performClick() }
                }
            }
        } finally {
            sh("cmd location set-location-enabled $wasOn")
            runCatching { manager.removeTestProvider(provider) }
            sh("appops set $pkg MOCK_LOCATION default")
        }
    }

    /** F1-3：别的 App 调相机拍照，照上游的做法原样返回：不进暂存，不进相册，不记索引。 */
    @Test fun captureForAnotherApp_isReturnedAsUpstreamDoes_andNotProtected() {
        val intent = Intent(app, CaptureActivity::class.java).setAction(MediaStore.ACTION_IMAGE_CAPTURE)
        ActivityScenario.launchActivityForResult<CaptureActivity>(intent).use { scenario ->
            awaitShutterReady(scenario)
            scenario.onActivity { it.captureButton.performClick() }
            awaitConfirmScreen(scenario)
            assertEquals("别的 App 要的照片不该进暂存", emptyList<String>(), engine.stage.all())
            scenario.onActivity { it.confirmButton.performClick() }
            val result = scenario.result
            assertEquals(Activity.RESULT_OK, result.resultCode)
            val picture = result.resultData.getParcelableExtra("data", Bitmap::class.java)
            assertNotNull("没有把照片交回去", picture)
            assertTrue(picture!!.width > 0 && picture.height > 0)
        }
        assertEquals(emptyList<String>(), engine.stage.all())
        assertEquals("不该进相册", emptySet<String>(), added().keys)
        assertEquals("不该记索引", rowsBefore, engine.index.all().map { it.name }.toSet())
        assertFalse(engine.paused)
    }

    private companion object {
        /** 占满盘用的文件。和 [app.ocam.TestSetup] 里删的是同一个。 */
        const val FILL = "/data/local/tmp/ocam-fill.bin"
    }
}
