package app.ocam.pipeline

import android.Manifest
import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.grapheneos.camera.CamConfig
import app.grapheneos.camera.CameraMode
import app.grapheneos.camera.ImmediateTunePlayer
import app.grapheneos.camera.ScreenAwakeRule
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
        scenario.onActivity(press)
        waitUntil(scenario, "$how：照片进了暂存", 30_000) { engine.stage.ready().size == 1 }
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
        assertTrue("$how：拍摄时间应该是刚才", Math.abs(row.taken - System.currentTimeMillis()) < 10 * 60_000L)
        waitUntil(scenario, "$how：缩略图换成相册里的地址", 30_000) { it.camConfig.lastCapturedItem?.uri == Uri.parse(row.uri) }
        return row
    }

    private fun <A : MainActivity> ready(scenario: ActivityScenario<A>) {
        awaitModeTabs(scenario)
        waitUntil(scenario, "快门能按", 30_000) { it.captureButton.isShown && it.captureButton.isEnabled && it.camConfig.imageCapture != null }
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
}
