package app.ocam.ui

import app.grapheneos.camera.awaitRecordingStarted
import app.grapheneos.camera.awaitOutputSettled
import app.grapheneos.camera.CameraMode
import android.provider.MediaStore
import android.os.Bundle
import android.net.Uri
import android.content.ContentResolver
import android.Manifest
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.grapheneos.camera.R
import app.grapheneos.camera.ScreenAwakeRule
import app.grapheneos.camera.ui.activities.MainActivity
import app.grapheneos.camera.ui.activities.MoreSettings
import app.grapheneos.camera.waitUntil
import app.ocam.NoMainThreadWork
import app.ocam.NoTraffic
import app.ocam.Prefs
import java.io.File
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * F21-1：中文和英文、深色和浅色、字体放大到 200%，每个新页面各截一张图（存在 App 自己的文件夹 files/shots/ 里，给人看），
 * 同时自动查：每个能点的东西不小于 48 dp、有读屏名称，字没有被截断，页面用的确实是这种语言和这种深浅。
 */
@RunWith(AndroidJUnit4::class)
class LooksOnDeviceTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    @get:Rule val screenAwake = ScreenAwakeRule()
    @get:Rule val noMainThreadWork = NoMainThreadWork()
    @get:Rule val noTraffic = NoTraffic()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext
    private val stored = app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
    private var saved: Map<String, *> = emptyMap<String, Any>()
    private val out = File(app.getExternalFilesDir(null), "shots")
    private var fontBefore = "1.0"
    private var nightBefore = "no"
    private val startedS = System.currentTimeMillis() / 1000 - 2

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    @Before fun before() {
        saved = HashMap(stored.all)
        assertTrue(stored.edit().clear().commit())
        out.deleteRecursively(); out.mkdirs()
        fontBefore = shell("settings get system font_scale").trim().ifEmpty { "1.0" }.let { if (it == "null") "1.0" else it }
        nightBefore = if (shell("cmd uimode night").contains("yes")) "yes" else "no"
    }

    @After fun after() {
        // 截“录像中”那张图时真的录了几秒：这条测试存进相册的东西都删掉
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.MediaColumns.DATE_ADDED} >= ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(app.packageName, startedS.toString()))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        val mine = ArrayList<Uri>()
        app.contentResolver.query(files, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { c -> while (c.moveToNext()) mine.add(Uri.withAppendedPath(files, c.getLong(0).toString())) }
        for (uri in mine) app.contentResolver.delete(uri, null, null)
        shell("settings put system font_scale $fontBefore")
        shell("cmd uimode night $nightBefore")
        shell("cmd locale set-app-locales ${app.packageName} --locales \"\"")
        val e = stored.edit().clear()
        for ((k, v) in saved) when (v) { is Boolean -> e.putBoolean(k, v); is String -> e.putString(k, v); else -> throw AssertionError("设置里有没见过的类型：$k") }
        assertTrue(e.commit())
    }

    private fun children(v: View): List<View> = if (v is ViewGroup) (0 until v.childCount).map(v::getChildAt) else emptyList()
    private fun all(v: View): List<View> = listOf(v) + children(v).flatMap(::all)

    private fun shot(name: String) {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(600)                                           // 等开关、页面切换的动画停下来
        // 页面还没画出第一帧时截到的是一片底色。等到画面上真的有东西；等不到就是页面空白，算没过
        val end = SystemClock.uptimeMillis() + 15_000
        var b: Bitmap
        while (true) {
            b = instrumentation.uiAutomation.takeScreenshot() ?: throw AssertionError("截不了图")
            if (colours(b) >= 6) break
            if (SystemClock.uptimeMillis() > end) {
                // 把这张空白的也存下来：是黑屏、是底色、还是别的窗口挡着，看图才知道
                File(out, "$name-空白.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
                throw AssertionError("$name：页面是空白的（等了 15 秒；截到的图存成了 $name-空白.png）")
            }
            SystemClock.sleep(200)
        }
        File(out, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** 状态栏以下的画面里有几种颜色（隔 16 个像素取一个点，颜色取到 16 级）。一片底色只有一种。 */
    private fun colours(b: Bitmap): Int {
        val seen = HashSet<Int>()
        var y = b.height / 12
        while (y < b.height * 11 / 12) {
            var x = 0
            while (x < b.width) { val c = b.getPixel(x, y); seen.add(((c shr 20) and 0xF shl 8) or ((c shr 12) and 0xF shl 4) or ((c shr 4) and 0xF)); x += 16 }
            y += 16
        }
        return seen.size
    }

    private fun check(where: String, a: Activity, zh: Boolean, night: Boolean, problems: MutableList<String>) {
        val d = a.resources.displayMetrics.density
        val min = (48f * d).toInt() - 1
        val root = a.findViewById<View>(android.R.id.content)
        // 上游的设置按钮在我们的布局里是 0×0、不给读屏的一个钩子（上游的代码要点它），上游自己会把它设回“显示”：看不见也摸不到，不算控件
        val hook = { v: View -> v.width == 0 && v.height == 0 && v.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        for (v in all(root).filter { it.isClickable && it.isShown && !hook(it) }) {
            val name = v.contentDescription?.toString()?.takeUnless(String::isBlank) ?: all(v).filterIsInstance<TextView>().firstOrNull { it.text.isNotBlank() }?.text?.toString()
            if (name == null) problems.add("$where：有个 ${v.javaClass.simpleName} 没有读屏名称")
            if (v.width < min || v.height < min) problems.add("$where：“$name”触摸范围 ${(v.width / d).toInt()}×${(v.height / d).toInt()} dp")
        }
        for (t in all(root).filterIsInstance<TextView>().filter { it.isShown && it.layout != null && it.text.isNotEmpty() }) {
            val l = t.layout
            if ((0 until l.lineCount).any { l.getEllipsisCount(it) > 0 }) problems.add("$where：“${t.text}”被截断了")
            if (l.height > t.height - t.paddingTop - t.paddingBottom + 1) problems.add("$where：“${t.text}”上下放不下（字高 ${l.height}，控件 ${t.height}）")
            if (t.maxLines == 1 && l.lineCount > 0 && l.getLineWidth(0) > t.width - t.paddingLeft - t.paddingRight + 1) problems.add("$where：“${t.text}”左右放不下")
        }
        val language = a.resources.configuration.locales[0].language
        if ((language == Locale.CHINESE.language) != zh) problems.add("$where：语言是 $language")
        val isNight = a.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
        if (isNight != night) problems.add("$where：深浅色不对")
        val scroll = a.findViewById<ScrollView?>(R.id.ocam_page_scroll)
        if (scroll != null) {
            // 列表页的底色：深色时是深的，浅色时是浅的
            val page = a.getColor(R.color.ocam_page)
            val light = android.graphics.Color.luminance(page) > 0.5f
            if (light == night) problems.add("$where：页面底色和深浅色对不上")
        }
    }

    private fun <A : Activity> page(cls: Class<A>, name: String, zh: Boolean, night: Boolean, problems: MutableList<String>, ready: (A) -> Boolean = { true }) {
        ActivityScenario.launch(cls).use { s ->
            waitUntil(s, "$name 准备好", 60_000, ready)
            s.onActivity { check(name, it, zh, night, problems) }
            shot(name)
            var more = false
            s.onActivity { a -> a.findViewById<ScrollView?>(R.id.ocam_page_scroll)?.let { if (it.canScrollVertically(1)) { it.scrollTo(0, it.getChildAt(0).height); more = true } } }
            if (more) { shot("$name-下半"); s.onActivity { check("$name 下半", it, zh, night, problems) } }
        }
    }

    @Test fun everyNewPage_inBothLanguages_darkAndLight_andAtDoubleFontSize() {
        val problems = ArrayList<String>()
        val variants = listOf(Triple("en", true, "1.0"), Triple("zh-CN", true, "1.0"), Triple("zh-CN", false, "1.0"), Triple("en", false, "2.0"), Triple("zh-CN", true, "2.0"))
        for ((locale, night, font) in variants) {
            shell("cmd locale set-app-locales ${app.packageName} --locales $locale")
            shell("cmd uimode night ${if (night) "yes" else "no"}")
            shell("settings put system font_scale $font")
            SystemClock.sleep(1500)
            val tag = "${locale.take(2)}-${if (night) "深" else "浅"}-${if (font == "2.0") "200" else "100"}"
            val zh = locale.startsWith("zh")
            val prefs = Prefs(app)

            prefs.noticed = false; prefs.welcomed = false
            page(WelcomeActivity::class.java, "$tag-1须知", zh, night, problems)
            prefs.noticed = true
            page(WelcomeActivity::class.java, "$tag-2关于你", zh, night, problems)
            prefs.welcomed = true
            page(SecurityActivity::class.java, "$tag-3安全", zh, night, problems)
            page(KeysActivity::class.java, "$tag-4钥匙", zh, night, problems) { it.findViewById<View?>(R.id.ocam_fingerprint) != null }

            // 拍照界面永远是深色。平时一张，工具排打开一张
            ActivityScenario.launch(MainActivity::class.java).use { s ->
                waitUntil(s, "相机准备好", 30_000) { it.previewView.previewStreamState.value == PreviewView.StreamState.STREAMING && it.captureButton.isEnabled && Chrome.of(it) != null }
                s.onActivity { a ->
                    assertEquals("拍照界面的底永远是黑的", android.graphics.Color.BLACK, a.getColor(R.color.ocam_camera_bg))
                    val language = a.resources.configuration.locales[0].language
                    if ((language == Locale.CHINESE.language) != zh) problems.add("$tag 相机：语言是 $language")
                    val tabs = (0 until a.tabLayout.tabCount).map { a.tabLayout.getTabAt(it)!!.text.toString() }
                    if (zh != tabs.any { t -> t.any { it.code > 0x2E80 } }) problems.add("$tag 相机：模式名的语言不对 $tabs")
                }
                shot("$tag-5拍照")
                s.onActivity { it.findViewById<View>(R.id.ocam_tools).performClick() }
                waitUntil(s, "工具排打开") { val c = Chrome.of(it)!!; !c.moving && c.shown == 1f }
                shot("$tag-6工具排")

                // “设置”页是上游的那一页换了样子，从工具排进去
                val monitor = instrumentation.addMonitor(MoreSettings::class.java.name, null, false)
                try {
                    s.onActivity { a ->
                        val want = a.getString(R.string.ocam_tool_settings)
                        val row = a.findViewById<ViewGroup>(R.id.ocam_tool_row)
                        (0 until row.childCount).map(row::getChildAt).first { it.contentDescription?.toString()?.startsWith(want) == true }.performClick()
                    }
                    val more = monitor.waitForActivityWithTimeout(20_000) ?: throw AssertionError("“设置”页没出来")
                    instrumentation.waitForIdleSync()
                    instrumentation.runOnMainSync { check("$tag-7设置", more, zh, night, problems) }
                    shot("$tag-7设置")
                    instrumentation.runOnMainSync { more.findViewById<View>(R.id.scroll_view).let { it.scrollTo(0, more.findViewById<View>(R.id.root_view).height) } }
                    shot("$tag-7设置-下半")
                    instrumentation.runOnMainSync { check("$tag-7设置 下半", more, zh, night, problems); more.finish() }
                    waitUntil(s, "回到相机", 20_000) { it.hasWindowFocus() }
                } finally { instrumentation.removeMonitor(monitor) }

                // 录像中、扫码（设计图 03、04）
                fun streaming(a: MainActivity) = a.previewView.previewStreamState.value == PreviewView.StreamState.STREAMING
                s.onActivity { it.camConfig.switchMode(CameraMode.VIDEO) }
                waitUntil(s, "录像准备好", 30_000) { it.camConfig.currentMode == CameraMode.VIDEO && it.camConfig.videoCapture != null && it.captureButton.isEnabled && streaming(it) }
                s.onActivity { it.captureButton.performClick() }
                awaitRecordingStarted(s)
                try {
                    SystemClock.sleep(1_200)
                    s.onActivity { Chrome.of(it)!!.refresh() }
                    shot("$tag-8录像中")
                } finally {
                    s.onActivity { it.captureButton.performClick() }
                    waitUntil(s, "录像停下来", 20_000) { !it.videoCapturer.isRecording }
                    awaitOutputSettled(s)
                }
                s.onActivity { it.camConfig.switchMode(CameraMode.QR_SCAN) }
                waitUntil(s, "扫码准备好", 30_000) { it.camConfig.isQRMode && streaming(it) }
                s.onActivity { Chrome.of(it)!!.refresh() }
                SystemClock.sleep(600)
                s.onActivity { check("$tag-9扫码", it, zh, night, problems) }   // 顶上那排条码格式的字，字体放大以后也要放得下
                shot("$tag-9扫码")
                s.onActivity { it.camConfig.switchMode(CameraMode.CAMERA) }
                waitUntil(s, "回到拍照", 30_000) { it.camConfig.currentMode == CameraMode.CAMERA && it.captureButton.isEnabled && streaming(it) }
            }
        }
        assertTrue(problems.joinToString("\n", "\n"), problems.isEmpty())
        assertTrue("图都存下来了", out.listFiles().orEmpty().size >= variants.size * 10)
    }
}
