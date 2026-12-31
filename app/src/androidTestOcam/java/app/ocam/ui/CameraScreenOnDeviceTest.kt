package app.ocam.ui

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.camera.core.AspectRatio
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.grapheneos.camera.CamConfig
import app.grapheneos.camera.CameraMode
import app.grapheneos.camera.R
import app.grapheneos.camera.ScreenAwakeRule
import app.ocam.Hooks
import app.ocam.NoMainThreadWork
import app.ocam.NoTraffic
import app.grapheneos.camera.awaitOutputSettled
import app.grapheneos.camera.awaitRecordingStarted
import app.grapheneos.camera.recordASecond
import app.grapheneos.camera.ui.activities.MainActivity
import app.grapheneos.camera.waitUntil
import app.ocam.Prefs
import app.ocam.pipeline.Engine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 拍照界面（F22、F25）：每个工具改了以后拍出来的东西和设置一致；每个按钮都有读屏名称、触摸范围不小于 48 dp；
 * 手势能打断、不跳；动画过程中根视图不重新量尺寸。
 */
@RunWith(AndroidJUnit4::class)
class CameraScreenOnDeviceTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    @get:Rule val screenAwake = ScreenAwakeRule()
    @get:Rule val noMainThreadWork = NoMainThreadWork()
    @get:Rule val noTraffic = NoTraffic()                               // F7-3：拍照、处理从头到尾，这个 App 一个字节都没发出去

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext
    private val resolver: ContentResolver = app.contentResolver
    private val engine = Engine.get(app)
    private val prefs = Prefs(app)
    private val stored = app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
    private var saved: Map<String, *> = emptyMap<String, Any>()
    private var rowsBefore: Set<String> = emptySet()
    private var startedS = 0L
    private val d = app.resources.displayMetrics.density
    /** GitHub 上的模拟器没有显卡（.github/workflows/ocam-ci.yml 传进来的）：量帧间隔的那几条在那边放宽或跳过。 */
    private val noGpu = InstrumentationRegistry.getArguments().getString("ocamNoGpu") == "true"

    @Before fun before() {
        saved = HashMap(stored.all)
        // 这里查的是界面，不是保护：全关掉，照片直接进相册，测得快
        prefs.sign = false; prefs.watermark = false; prefs.restore = false
        for (i in Prefs.ITEMS) prefs.setItem(i, false)
        engine.paused = false
        rowsBefore = engine.index.all().map { it.name }.toSet()
        startedS = System.currentTimeMillis() / 1000 - 1
    }

    @After fun after() {
        for (id in engine.stage.all()) engine.stage.remove(id)
        for (r in engine.index.all()) if (r.name !in rowsBefore) engine.index.remove(r.name)
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.MediaColumns.DATE_ADDED} >= ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(app.packageName, startedS.toString()))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        val mine = ArrayList<Uri>()
        resolver.query(files, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { c -> while (c.moveToNext()) mine.add(Uri.withAppendedPath(files, c.getLong(0).toString())) }
        for (uri in mine) resolver.delete(uri, null, null)
        val e = stored.edit().clear()
        for ((k, v) in saved) when (v) { is Boolean -> e.putBoolean(k, v); is String -> e.putString(k, v); else -> throw AssertionError("设置里有没见过的类型：$k") }
        assertTrue(e.commit())
    }

    // ---------- 小工具 ----------

    private fun launch(): ActivityScenario<MainActivity> {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        ready(scenario)
        return scenario
    }

    private fun ready(scenario: ActivityScenario<MainActivity>) {
        waitUntil(scenario, "相机画面出来、快门能按", 20_000) {
            it.previewView.previewStreamState.value == PreviewView.StreamState.STREAMING && it.captureButton.isEnabled && Chrome.of(it) != null && it.camConfig.camera != null
        }
        still(scenario)
    }

    /** 等工具排和变焦都停下来。 */
    private fun still(scenario: ActivityScenario<MainActivity>) {
        waitUntil(scenario, "动画停下来", 10_000) { !Chrome.of(it)!!.moving }
    }

    private fun mode(scenario: ActivityScenario<MainActivity>, mode: CameraMode) {
        scenario.onActivity { if (it.camConfig.currentMode != mode) it.camConfig.switchMode(mode) }
        waitUntil(scenario, "换到 $mode", 20_000) { it.camConfig.currentMode == mode && it.camConfig.camera != null && it.captureButton.isEnabled && it.previewView.previewStreamState.value == PreviewView.StreamState.STREAMING }
        scenario.onActivity { Chrome.of(it)!!.refresh() }
        still(scenario)
    }

    private fun tools(scenario: ActivityScenario<MainActivity>, open: Boolean) {
        scenario.onActivity { if (Chrome.of(it)!!.opening != open) it.findViewById<View>(R.id.ocam_tools).performClick() }
        waitUntil(scenario, if (open) "工具排打开" else "工具排收起", 10_000) { val c = Chrome.of(it)!!; !c.moving && c.shown == (if (open) 1f else 0f) }
    }

    private fun children(v: ViewGroup): List<View> = (0 until v.childCount).map(v::getChildAt)

    private fun toolButton(a: MainActivity, name: Int): View {
        val want = a.getString(name)
        return children(a.findViewById<ToolRow>(R.id.ocam_tool_row)).firstOrNull { it.contentDescription?.toString()?.startsWith(want) == true }
            ?: throw AssertionError("工具排里没有“$want”，现在有：${children(a.findViewById<ToolRow>(R.id.ocam_tool_row)).map { it.contentDescription }}")
    }

    /** 点一个工具，再点它的第 [index] 个选法。 */
    private fun pick(scenario: ActivityScenario<MainActivity>, tool: Int, index: Int) {
        tools(scenario, true)
        scenario.onActivity { toolButton(it, tool).performClick() }
        scenario.onActivity { a ->
            val chips = a.findViewById<OptionRow>(R.id.ocam_options).chips
            assertEquals("选项应该显示出来", View.VISIBLE, chips.visibility)
            assertTrue("“${a.getString(tool)}”只有 ${chips.childCount} 个选法，要点第 $index 个", index < chips.childCount)
            chips.getChildAt(index).performClick()
        }
        instrumentation.waitForIdleSync()
    }

    private fun optionLabels(a: MainActivity): List<String> = children(a.findViewById<OptionRow>(R.id.ocam_options).chips).map { it.contentDescription.toString() }

    private fun shoot(scenario: ActivityScenario<MainActivity>): Uri {
        var before: Uri? = null
        waitUntil(scenario, "快门能按", 20_000) { it.captureButton.isEnabled && it.camConfig.camera != null }
        scenario.onActivity { before = it.camConfig.lastCapturedItem?.uri; it.captureButton.performClick() }
        var now: Uri? = null
        waitUntil(scenario, "照片拍下来", 40_000) { now = it.camConfig.lastCapturedItem?.uri; now != null && now != before }
        return now!!
    }

    private fun photoSize(uri: Uri): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, o) }
        return max(o.outWidth, o.outHeight) to minOf(o.outWidth, o.outHeight)
    }

    private fun record(scenario: ActivityScenario<MainActivity>): Uri {
        var before: Uri? = null
        scenario.onActivity { before = it.camConfig.lastCapturedItem?.uri; it.captureButton.performClick() }
        awaitRecordingStarted(scenario)
        recordASecond(scenario)
        scenario.onActivity { it.captureButton.performClick() }
        waitUntil(scenario, "录像停下来", 20_000) { !it.videoCapturer.isRecording }
        awaitOutputSettled(scenario)
        var now: Uri? = null
        waitUntil(scenario, "录像存好", 20_000) { now = it.camConfig.lastCapturedItem?.uri; now != null && now != before }
        return now!!
    }

    /** 录像里的轨道：每条的类型，和画面那条的短边。 */
    private fun tracks(uri: Uri): Pair<List<String>, Int> {
        val x = MediaExtractor()
        try {
            resolver.openFileDescriptor(uri, "r")!!.use { x.setDataSource(it.fileDescriptor) }
            val mimes = ArrayList<String>()
            var shortSide = 0
            for (i in 0 until x.trackCount) {
                val f = x.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                mimes.add(mime)
                if (mime.startsWith("video/")) shortSide = minOf(f.getInteger(MediaFormat.KEY_WIDTH), f.getInteger(MediaFormat.KEY_HEIGHT))
            }
            return mimes to shortSide
        } finally { x.release() }
    }

    // ---------- F22-1：每个工具改了，拍出来的和设置一致 ----------

    @Test fun photoTools_exposureTimerAspectGridLocation_takeEffect() {
        launch().use { scenario ->
            mode(scenario, CameraMode.CAMERA)

            // 画幅：16:9 拍出来是 16:9，4:3 拍出来是 4:3
            pick(scenario, R.string.ocam_tool_aspect, 1)
            waitUntil(scenario, "画幅换成 16:9", 20_000) { it.camConfig.aspectRatio == AspectRatio.RATIO_16_9 && it.captureButton.isEnabled && it.camConfig.camera != null }
            photoSize(shoot(scenario)).let { (long, short) -> assertEquals("16:9 的照片：$long×$short", 16f / 9f, long / short.toFloat(), 0.02f) }
            scenario.onActivity { a -> assertTrue("改了画幅，顶上有标签", tagTexts(a).contains("16:9")) }
            pick(scenario, R.string.ocam_tool_aspect, 0)
            waitUntil(scenario, "画幅换回 4:3", 20_000) { it.camConfig.aspectRatio == AspectRatio.RATIO_4_3 && it.captureButton.isEnabled && it.camConfig.camera != null }
            photoSize(shoot(scenario)).let { (long, short) -> assertEquals("4:3 的照片：$long×$short", 4f / 3f, long / short.toFloat(), 0.02f) }
            scenario.onActivity { a -> assertFalse("恢复默认，标签消失", tagTexts(a).contains("16:9")) }

            // 定时：选 3 秒，按了快门以后过 3 秒才拍
            pick(scenario, R.string.ocam_tool_timer, 1)
            scenario.onActivity { a -> assertEquals(3, a.timerDuration); assertTrue("顶上有定时的标签：${tagTexts(a)}", tagTexts(a).any { it.startsWith("3") }) }
            tools(scenario, false)
            val pressed = SystemClock.uptimeMillis()
            shoot(scenario)
            val took = SystemClock.uptimeMillis() - pressed
            assertTrue("定时 3 秒，实际 $took 毫秒就拍了", took >= 2_900)
            pick(scenario, R.string.ocam_tool_timer, 0)
            scenario.onActivity { a -> assertEquals(0, a.timerDuration); assertTrue("定时关了，标签消失：${tagTexts(a)}", tagTexts(a).isEmpty()) }

            // 网格：四个选法各点一次
            for ((i, type) in CamConfig.GridType.entries.withIndex().toList().asReversed()) {
                pick(scenario, R.string.ocam_tool_grid, i)
                scenario.onActivity { a -> assertEquals(type, a.camConfig.gridType); assertEquals(i, a.findViewById<OptionRow>(R.id.ocam_options).chips.selected) }
            }

            // 位置：打开、关上（权限测试开头已经给了）
            pick(scenario, R.string.ocam_tool_location, 1)
            waitUntil(scenario, "位置打开") { it.camConfig.requireLocation }
            // 位置只进锁盒。“安全”页里锁盒的“位置”关着时，上游那一半开着也哪里都不会记：这里得显示“关”，不能骗人
            scenario.onActivity { a -> Prefs(a).setItem("place", false); Chrome.of(a)!!.refresh() }
            scenario.onActivity { a -> assertEquals("锁盒里的位置关了，选中的应该是“关”", 0, a.findViewById<OptionRow>(R.id.ocam_options).chips.selected) }
            // 在这里点“开”：两样都开
            scenario.onActivity { a -> a.findViewById<OptionRow>(R.id.ocam_options).chips.getChildAt(1).performClick() }
            waitUntil(scenario, "点了“开”，锁盒里的位置也开了") { Prefs(it).item("place") && it.camConfig.requireLocation && it.findViewById<OptionRow>(R.id.ocam_options).chips.selected == 1 }
            pick(scenario, R.string.ocam_tool_location, 0)
            waitUntil(scenario, "位置关上") { !it.camConfig.requireLocation }

            // 曝光：滑杆拨到头，相机里的值跟着变，顶上出现标签；拨回 0，标签消失
            tools(scenario, true)
            var hi = 0
            scenario.onActivity { a ->
                toolButton(a, R.string.ocam_tool_exposure).performClick()
                val slider = a.findViewById<OptionRow>(R.id.ocam_options).slider
                assertTrue("曝光的滑杆要显示出来", slider.isShown)
                hi = slider.max
                assertTrue("模拟器的相机应该能调曝光", slider.max > slider.min)
                dragSlider(slider, 1f)
            }
            waitUntil(scenario, "曝光调到 $hi") { it.camConfig.camera!!.cameraInfo.exposureState.exposureCompensationIndex == hi }
            scenario.onActivity { Chrome.of(it)!!.refresh() }
            scenario.onActivity { a -> assertTrue("改了曝光，顶上有标签：${tagTexts(a)}", tagTexts(a).any { it.startsWith("+") }) }
            scenario.onActivity { a -> val s = a.findViewById<OptionRow>(R.id.ocam_options).slider; dragSlider(s, (0 - s.min) / (s.max - s.min).toFloat()) }
            waitUntil(scenario, "曝光回到 0") { it.camConfig.camera!!.cameraInfo.exposureState.exposureCompensationIndex == 0 }
            scenario.onActivity { Chrome.of(it)!!.refresh() }
            scenario.onActivity { a -> assertTrue("曝光回到 0，标签消失：${tagTexts(a)}", tagTexts(a).isEmpty()) }
            // “恢复默认值”的按钮（作者 2026-12-31 要的）：是默认值时点不动；改过以后点一下回到 0，滑杆也跟着回去
            scenario.onActivity { a ->
                val row = a.findViewById<OptionRow>(R.id.ocam_options)
                assertTrue("恢复默认值的按钮在滑杆旁边", row.reset.isShown)
                assertFalse("现在就是默认值：按钮点不动", row.reset.isEnabled)
                dragSlider(row.slider, 1f)
                assertEquals("手指拖到头，滑杆就在头上，不等相机", row.slider.max, row.slider.value)
            }
            waitUntil(scenario, "曝光又调到 $hi") { it.camConfig.camera!!.cameraInfo.exposureState.exposureCompensationIndex == hi }
            scenario.onActivity { Chrome.of(it)!!.refresh() }
            scenario.onActivity { a ->
                val row = a.findViewById<OptionRow>(R.id.ocam_options)
                assertTrue("改过了：按钮能点", row.reset.isEnabled)
                row.reset.performClick()
            }
            waitUntil(scenario, "点了恢复默认值，曝光回到 0") { it.camConfig.camera!!.cameraInfo.exposureState.exposureCompensationIndex == 0 }
            scenario.onActivity { Chrome.of(it)!!.refresh() }
            scenario.onActivity { a ->
                val row = a.findViewById<OptionRow>(R.id.ocam_options)
                assertEquals("滑杆回到 0", 0, row.slider.value)
                assertFalse("又是默认值了：按钮点不动", row.reset.isEnabled)
                assertTrue("标签消失：${tagTexts(a)}", tagTexts(a).isEmpty())
            }
        }
    }

    private fun tagTexts(a: MainActivity): List<String> = children(a.findViewById(R.id.ocam_tags)).map { (it as TextView).text.toString() }

    /** 在滑杆上按下、拖到 [fraction] 的位置、松手。 */
    private fun dragSlider(slider: View, fraction: Float) {
        val t = SystemClock.uptimeMillis()
        val knob = 8f * d
        val y = slider.height / 2f
        val from = slider.width / 2f
        val to = knob + (slider.width - 2 * knob) * fraction
        for ((i, e) in listOf(MotionEvent.ACTION_DOWN to from, MotionEvent.ACTION_MOVE to (from + to) / 2f, MotionEvent.ACTION_MOVE to to, MotionEvent.ACTION_UP to to).withIndex()) {
            val ev = MotionEvent.obtain(t, t + i * 10L, e.first, e.second, y, 0)
            slider.dispatchTouchEvent(ev); ev.recycle()
        }
    }

    @Test fun videoTools_qualitySoundSteady_takeEffect() {
        launch().use { scenario ->
            mode(scenario, CameraMode.VIDEO)
            tools(scenario, true)

            // 画质：每个选法录一段，短边和名字对得上
            var labels: List<String> = emptyList()
            scenario.onActivity { a -> toolButton(a, R.string.ocam_tool_quality).performClick(); labels = optionLabels(a) }
            assertTrue("画质至少有一个选法", labels.isNotEmpty())
            scenario.onActivity { a -> assertEquals("画质的选法就是上游下拉框里的那几个", (0 until a.settingsDialog.videoQualitySpinner.adapter.count).map { a.settingsDialog.videoQualitySpinner.adapter.getItem(it).toString() }, labels) }
            for ((i, label) in labels.withIndex().toList().takeLast(2)) {           // 最后两个是最小的两档，模拟器录得动
                val want = label.takeWhile(Char::isDigit).toIntOrNull() ?: throw AssertionError("没见过的画质名字：$label")      // “720p (HD)”
                pick(scenario, R.string.ocam_tool_quality, i)
                waitUntil(scenario, "画质换成 $label", 20_000) { it.settingsDialog.videoQualitySpinner.selectedItemPosition == i && it.camConfig.camera != null && it.captureButton.isEnabled }
                tools(scenario, false)
                val (mimes, shortSide) = tracks(record(scenario))
                assertEquals("选了 $label，录出来的轨道 $mimes", want, shortSide)
                ready(scenario)
            }

            // 声音：关了，录像里没有声音那一条；开着，有
            pick(scenario, R.string.ocam_tool_sound, 0)
            waitUntil(scenario, "声音关掉") { !it.camConfig.includeAudio }
            tools(scenario, false)
            tracks(record(scenario)).let { (mimes, _) -> assertTrue("声音关了，轨道里不该有声音：$mimes", mimes.none { it.startsWith("audio/") }) }
            ready(scenario)
            pick(scenario, R.string.ocam_tool_sound, 1)
            waitUntil(scenario, "声音打开") { it.camConfig.includeAudio }
            tools(scenario, false)
            tracks(record(scenario)).let { (mimes, _) -> assertTrue("声音开着，轨道里要有声音：$mimes", mimes.any { it.startsWith("audio/") }) }
            ready(scenario)

            // 防抖：这台相机做不到时，按钮是淡的，读屏会说“不支持”，点了没反应；做得到时，开关和设置一致
            tools(scenario, true)
            var can = false
            scenario.onActivity { a -> can = a.camConfig.canApplyVideoStabilization() }
            if (can) {
                val was = run { var v = false; scenario.onActivity { v = it.camConfig.enableEIS }; v }
                pick(scenario, R.string.ocam_tool_steady, if (was) 0 else 1)
                waitUntil(scenario, "防抖换过来", 20_000) { it.camConfig.enableEIS == !was }
                pick(scenario, R.string.ocam_tool_steady, if (was) 1 else 0)
                waitUntil(scenario, "防抖换回去", 20_000) { it.camConfig.enableEIS == was }
            } else scenario.onActivity { a ->
                val b = toolButton(a, R.string.ocam_tool_steady)
                assertTrue("做不到的工具画得淡", b.alpha < 0.5f)
                assertEquals(a.getString(R.string.ocam_unsupported, a.getString(R.string.ocam_tool_steady)), b.contentDescription.toString())
                val before = Chrome.of(a)!!.picked
                b.performClick()
                assertEquals("点了做不到的工具，选中的不变", before, Chrome.of(a)!!.picked)
            }
        }
    }

    // ---------- F22-4：读屏名称和触摸范围 ----------

    private fun checkButtons(a: MainActivity, where: String, views: List<View>, problems: MutableList<String>) {
        val min = (48f * d).toInt() - 1                                   // dp 换成像素有零头，差 1 像素不算
        for (v in views) {
            val name = v.contentDescription?.toString().takeUnless { it.isNullOrBlank() } ?: (v as? TextView)?.text?.toString()
                ?: (v as? ViewGroup)?.let { g -> children(g).firstNotNullOfOrNull { it.contentDescription?.toString()?.takeUnless(String::isBlank) } }      // 读屏把能点的容器和里面的说明合在一起念
            val id = if (v.id != View.NO_ID) a.resources.getResourceEntryName(v.id) else v.javaClass.simpleName
            if (!v.isShown) { problems.add("$where：$id 没显示出来"); continue }
            if (name.isNullOrBlank()) problems.add("$where：$id 没有读屏名称")
            if (v.width < min || v.height < min) problems.add("$where：$id（$name）触摸范围 ${(v.width / d).toInt()}×${(v.height / d).toInt()} dp，不到 48")
            if (!v.isClickable && v.accessibilityClassName != android.widget.SeekBar::class.java.name) problems.add("$where：$id（$name）点不了")
        }
    }

    /** 等这一轮排版做完：刚换上去的选法要排过版才有大小。 */
    private fun laidOut(scenario: ActivityScenario<MainActivity>) {
        waitUntil(scenario, "排版做完") { !it.findViewById<View>(R.id.root).isLayoutRequested && !it.findViewById<View>(R.id.ocam_options).isLayoutRequested }
        instrumentation.waitForIdleSync()
    }

    @Test fun everyButton_hasAScreenReaderName_andATouchTargetOf48dp() {
        val problems = ArrayList<String>()
        launch().use { scenario ->
            mode(scenario, CameraMode.CAMERA)
            scenario.onActivity { a ->
                val tabs = (0 until a.tabLayout.tabCount).map { a.tabLayout.getTabAt(it)!!.view }
                checkButtons(a, "拍照", listOf<View>(a.findViewById(R.id.ocam_flash), a.findViewById(R.id.ocam_tools), a.thirdCircle, a.captureButton, a.flipCameraCircle)
                    + children(a.findViewById<Chips>(R.id.ocam_zoom)) + tabs, problems)
            }
            tools(scenario, true)
            scenario.onActivity { a ->
                val row = children(a.findViewById<ToolRow>(R.id.ocam_tool_row))
                assertEquals("拍照时工具排是 7 个", 7, row.size)
                checkButtons(a, "拍照的工具排", row + listOf(a.findViewById(R.id.ocam_tools)), problems)
            }
            for (name in listOf(R.string.ocam_tool_timer, R.string.ocam_tool_aspect, R.string.ocam_tool_grid, R.string.ocam_tool_location)) {
                scenario.onActivity { a -> toolButton(a, name).performClick() }
                laidOut(scenario)
                scenario.onActivity { a ->
                    val chips = children(a.findViewById<OptionRow>(R.id.ocam_options).chips)
                    assertTrue("“${a.getString(name)}”至少有两个选法", chips.size >= 2)
                    checkButtons(a, "“${a.getString(name)}”的选法", chips, problems)
                }
            }
            scenario.onActivity { a -> toolButton(a, R.string.ocam_tool_exposure).performClick() }
            laidOut(scenario)
            scenario.onActivity { a ->
                val slider = a.findViewById<OptionRow>(R.id.ocam_options).slider
                checkButtons(a, "曝光", listOf(slider), problems)
                val info = slider.createAccessibilityNodeInfo()
                assertNotNull("滑杆要告诉读屏它的范围", info.rangeInfo)
                assertFalse("滑杆要告诉读屏现在是多少", slider.stateDescription.isNullOrBlank())
                assertTrue("读屏能把滑杆往大里调", info.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD))
            }
            mode(scenario, CameraMode.VIDEO)
            tools(scenario, true)
            scenario.onActivity { a ->
                val row = children(a.findViewById<ToolRow>(R.id.ocam_tool_row))
                assertEquals("录像时工具排是 7 个", 7, row.size)
                checkButtons(a, "录像的工具排", row, problems)
            }
            for (name in listOf(R.string.ocam_tool_quality, R.string.ocam_tool_sound)) {
                scenario.onActivity { a -> toolButton(a, name).performClick() }
                laidOut(scenario)
                scenario.onActivity { a ->
                    val chips = children(a.findViewById<OptionRow>(R.id.ocam_options).chips)
                    assertTrue("“${a.getString(name)}”至少有一个选法", chips.isNotEmpty())
                    checkButtons(a, "“${a.getString(name)}”的选法", chips, problems)
                }
            }
            tools(scenario, false)
            scenario.onActivity { it.captureButton.performClick() }
            awaitRecordingStarted(scenario)
            try {
                scenario.onActivity { a -> Chrome.of(a)!!.refresh() }
                scenario.onActivity { a -> checkButtons(a, "录像中", listOf<View>(a.findViewById(R.id.ocam_flash), a.findViewById(R.id.mute_toggle), a.thirdCircle, a.captureButton, a.flipCameraCircle), problems) }
            } finally {
                scenario.onActivity { it.captureButton.performClick() }
                waitUntil(scenario, "录像停下来", 20_000) { !it.videoCapturer.isRecording }
                awaitOutputSettled(scenario)
            }
        }
        assertTrue(problems.joinToString("\n", "\n"), problems.isEmpty())
    }

    // ---------- F25-2、F25-3：手势和动画 ----------

    /** 每一帧记一笔：手指在哪、工具排开了多少、几样东西的位置、根视图量了几次。 */
    private companion object {
        /** 手指每一步的时间。 */
        const val STEP_MS = 16.667f
        /** 一步说“还没到时候，下一帧再问我”。 */
        const val NOT_YET = Float.NEGATIVE_INFINITY
    }

    private class Frame(val t: Long, val finger: Float, val shown: Float, val y: FloatArray, val measures: Int)

    /**
     * 在主线程上一帧一帧地做 [steps]：每一帧先做这一帧的动作（发触摸、点按钮），画完以后记一笔。
     * 动作做完以后接着记，直到都停下来。返回每一帧的记录。
     */
    /** 上一次 [play] 里最长的一帧隔了多少毫秒。电脑忙的时候模拟器会掉帧，断言失败时先看这个数。 */
    private var worstGap = 0L

    /**
     * 一帧做一步，每一帧记下工具排开了多少。一步返回手指的位置（没有手指就返回 null）；
     * 返回 [NOT_YET] 表示“还没到时候，下一帧再问我”（比如等动画走到一半再点），最多问 240 帧。
     * 每一帧的时刻用真的时间：弹簧也是照真的时间走的，这样“这一帧走了多远”才能和“这一帧有多长”对上。
     */
    private fun play(scenario: ActivityScenario<MainActivity>, steps: List<(MainActivity) -> Float?>): List<Frame> {
        val frames = ArrayList<Frame>()
        val done = CountDownLatch(1)
        var error: Throwable? = null
        scenario.onActivity { a ->
            val chrome = Chrome.of(a)!!
            val root = a.findViewById<CameraRoot>(R.id.root)
            val watched = listOf<View>(a.findViewById(R.id.ocam_tool_row), a.tabLayout, a.findViewById(R.id.ocam_zoom), a.findViewById(R.id.ocam_options))
            var i = 0
            var finger = Float.NaN
            var quiet = 0
            var asked = 0
            Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
                override fun doFrame(nanos: Long) {
                    try {
                        if (i < steps.size) {
                            val r = steps[i](a)
                            if (r == NOT_YET && ++asked < 240) { /* 下一帧再问 */ } else { asked = 0; i++; if (r != null && r != NOT_YET) finger = r }
                        }
                        frames.add(Frame(SystemClock.uptimeMillis(), finger, chrome.shown, FloatArray(watched.size) { watched[it].translationY }, root.measures))
                        quiet = if (i >= steps.size && !chrome.moving) quiet + 1 else 0
                        if (quiet >= 3 || frames.size > 2_000) done.countDown() else Choreographer.getInstance().postFrameCallback(this)
                    } catch (t: Throwable) { error = t; done.countDown() }
                }
            })
        }
        assertTrue("动画 60 秒还没停", done.await(60, TimeUnit.SECONDS))
        worstGap = (1 until frames.size).maxOfOrNull { frames[it].t - frames[it - 1].t } ?: 0
        error?.let { throw it }
        return frames
    }

    /** 等工具排开到 [range] 里面再往下做（动画走到一半的时候）。 */
    private fun whenShown(range: ClosedFloatingPointRange<Float>): List<(MainActivity) -> Float?> = listOf({ a -> if (Chrome.of(a)!!.shown in range) null else NOT_YET })

    /** 出错时把现场写进报告：每一帧是第几毫秒、手指在哪、工具排开了多少。 */
    private fun trace(frames: List<Frame>): String = frames.take(40).joinToString(" ") { "%d:%.0f:%.2f".format(it.t - frames[0].t, it.finger, it.shown) }

    /**
     * 一根手指。它的时间照“每一步 16.7 毫秒”走，不跟真的时间：电脑一忙帧就不匀，照真的时间算，
     * 匀速划的手指就成了走走停停（最后一下和抬手隔了 40 毫秒以上，系统还会当它先停住了），那就不是要测的手势了。
     */
    private class Touch(val root: View, val x: Float) {
        private var down = 0L
        private var steps = 0
        fun send(action: Int, y: Float): Float {
            if (action == MotionEvent.ACTION_DOWN) { down = SystemClock.uptimeMillis(); steps = 0 } else steps++
            val e = MotionEvent.obtain(down, down + (steps * STEP_MS).toLong(), action, x, y, 0)
            root.dispatchTouchEvent(e); e.recycle()
            return y
        }
    }

    private fun swipe(parts: List<Pair<Int, Float>>, startY: (MainActivity) -> Float): List<(MainActivity) -> Float?> {
        val steps = ArrayList<(MainActivity) -> Float?>()
        var touch: Touch? = null
        var y = 0f
        steps.add { a -> touch = Touch(a.findViewById(R.id.root), a.findViewById<View>(R.id.root).width / 2f); y = startY(a); touch!!.send(MotionEvent.ACTION_DOWN, y) }
        for ((count, perFrame) in parts) repeat(count) { steps.add { _ -> y += perFrame * d; touch!!.send(MotionEvent.ACTION_MOVE, y) } }
        steps.add { _ -> touch!!.send(MotionEvent.ACTION_UP, y) }
        return steps
    }

    private fun wait(frames: Int): List<(MainActivity) -> Float?> = List(frames) { { _: MainActivity -> null } }

    private fun middleOfPreview(a: MainActivity): Float {
        val p = IntArray(2); a.previewView.getLocationInWindow(p)
        val r = IntArray(2); a.findViewById<View>(R.id.root).getLocationInWindow(r)
        return p[1] - r[1] + a.previewView.height * 0.55f
    }

    /**
     * 相邻两帧，每样东西的位置差不超过“手指走的距离 + 24 dp”。
     * 另外查工具排开了多少：换成手指走的距离（全开是 150 dp）也不能跳，松手以后可以接着手指的速度走。
     * 模拟器掉帧时一帧的时间变长，这一条按时间放宽。
     */
    private fun assertNoJumps(what: String, frames: List<Frame>) {
        val travel = 150f * d
        var carried = 0f                                                  // 松手时手指的速度，像素每毫秒
        for (k in 1 until frames.size) {
            val a = frames[k - 1]; val b = frames[k]
            val dt = (b.t - a.t).coerceAtLeast(1)
            val moved = if (a.finger.isNaN() || b.finger.isNaN()) 0f else abs(b.finger - a.finger)
            if (moved > 0f) carried = moved / STEP_MS                     // 手指的时间是照设定走的
            val slack = 24f * d * max(1f, dt / STEP_MS)                   // 一帧 24 dp；这一帧拖长了，照比例放宽
            for (i in a.y.indices) {
                val jump = abs(b.y[i] - a.y[i])
                assertTrue("$what：第 $k 帧（$dt 毫秒），第 $i 样东西跳了 ${jump / d} dp，手指只走了 ${moved / d} dp", jump <= moved + slack)
            }
            val progress = abs(b.shown - a.shown) * travel
            assertTrue("$what：第 $k 帧（${dt} 毫秒），工具排一下走了 ${progress / d} dp，手指走了 ${moved / d} dp", progress <= moved + slack + carried * dt * 1.5f)
        }
    }

    /** F25-6 要在手机上量冷启动：第一次打开相机时记下到第一帧、到相机画面出来各用了多久（[Hooks.firstFrameMs]、[Hooks.previewMs]）。 */
    @Test fun theFirstOpen_isTimed_toTheFirstFrame_andToThePreview() {
        launch().use { scenario ->
            waitUntil(scenario, "两个时间都记下了", 30_000) { Hooks.firstFrameMs > 0 && Hooks.previewMs > 0 }
            assertTrue("先有第一帧，后有相机画面", Hooks.firstFrameMs <= Hooks.previewMs)
        }
    }

    @Test fun gestures_canBeReversedAndInterrupted_withoutJumps_andTapsAlwaysWork() {
        launch().use { scenario ->
            mode(scenario, CameraMode.CAMERA)
            // 电脑忙的时候模拟器会掉帧。帧是匀的还不对，就是真的不对；帧不匀又不对，量的条件不成立，收好重来，最多 6 次
            val stalls = ArrayList<String>()
            while (true) {
                try { gestures(scenario); break } catch (e: AssertionError) {
                    if (worstGap <= 36) throw e
                    stalls.add("有一帧隔了 $worstGap 毫秒，这时：${e.message?.take(160)}")
                    android.util.Log.w("ocam-test", "手势测试重录第 ${stalls.size} 次：${stalls.last()}")      // 最后过了也留个痕迹，事后查得到
                    // GitHub 上的模拟器没有显卡，帧和帧之间隔一两百毫秒，这一条在那边量不了：跳过，不算没过。本机和手机上照样量
                    if (stalls.size >= 6) org.junit.Assume.assumeFalse("没有显卡的模拟器上量不了：$stalls", noGpu)
                    if (stalls.size >= 6) throw AssertionError("模拟器一直在掉帧，录了 6 次都没过，这一条量不了（电脑上是不是有别的重活在跑）：$stalls", e)
                    tools(scenario, false)
                    SystemClock.sleep(2_000)
                }
            }
        }
    }

    private fun gestures(scenario: ActivityScenario<MainActivity>) {
        run {

            // 上滑到一半，反方向划回去：跟着手指走，最后是收起的
            var frames = play(scenario, swipe(listOf(1 to -6f, 8 to -11f, 10 to 14f)) { middleOfPreview(it) })
            assertNoJumps("上滑到一半往回划", frames)
            assertTrue("上滑的时候工具排跟着出来了", frames.maxOf { it.shown } > 0.4f)
            assertEquals("划回去以后是收起的（${trace(frames)}）", 0f, frames.last().shown, 0f)
            // 跟手：手指每一帧走 11 dp，工具排也是一比一（150 dp 全开），超过 8 dp 才开始
            val firstMoving = frames.indexOfFirst { it.shown > 0f }
            assertEquals("第 0 帧按下，第 1 帧只走了 6 dp（不到 8 dp，不动），第 2 帧才开始", 2, firstMoving)
            assertEquals("从手指按下的位置算：这时一共走了 17 dp", 17f / 150f, frames[firstMoving].shown, 0.005f)
            assertEquals("一比一跟手：每帧 11 dp", 11f / 150f, frames[firstMoving + 2].shown - frames[firstMoving + 1].shown, 0.005f)

            // 上滑以后松手：打开。动画没走完就点别的工具：马上有反应，动画接着走完
            var pickedAtTap: String? = null
            var shownAtTap = 0f
            frames = play(scenario, swipe(listOf(6 to -12f)) { middleOfPreview(it) } + whenShown(0.55f..0.97f) + listOf<(MainActivity) -> Float?>({ a ->
                shownAtTap = Chrome.of(a)!!.shown
                toolButton(a, R.string.ocam_tool_grid).performClick()
                pickedAtTap = Chrome.of(a)!!.picked
                null
            }))
            assertNoJumps("上滑松手、中途点工具", frames)
            assertTrue("点的时候动画还没走完（开了 $shownAtTap）", shownAtTap > 0f && shownAtTap < 1f)
            assertEquals("动画中点工具，马上选中", Chrome.GRID, pickedAtTap)
            assertEquals("动画接着走到全开（${trace(frames)}）", 1f, frames.last().shown, 0f)

            // 正在收起时又点右上角：从现在的位置往回走，不等它收完
            var atSecondTap = 0f
            frames = play(scenario, listOf<(MainActivity) -> Float?>({ a -> a.findViewById<View>(R.id.ocam_tools).performClick(); null }) + whenShown(0.15f..0.85f) + listOf({ a ->
                atSecondTap = Chrome.of(a)!!.shown
                a.findViewById<View>(R.id.ocam_tools).performClick(); null
            }))
            assertNoJumps("收到一半又点开", frames)
            assertTrue("第二次点的时候正收到一半（$atSecondTap）", atSecondTap > 0f && atSecondTap < 1f)
            assertEquals("又打开了", 1f, frames.last().shown, 0f)

            // 动画中按住：停在手指下面，接着跟手，不跳回头
            var grabbedAt = 0f
            frames = play(scenario, listOf<(MainActivity) -> Float?>({ a -> a.findViewById<View>(R.id.ocam_tools).performClick(); null }) + whenShown(0.25f..0.9f)
                + listOf<(MainActivity) -> Float?>({ a -> grabbedAt = Chrome.of(a)!!.shown; null }) + swipe(listOf(6 to 12f)) { middleOfPreview(it) })
            assertNoJumps("收起的动画中按住往下拉", frames)
            assertTrue("按住的时候正在收（$grabbedAt）", grabbedAt > 0f && grabbedAt < 1f)
            assertEquals(0f, frames.last().shown, 0f)

            // 连续快划 10 次，一上一下
            val flicks = ArrayList<(MainActivity) -> Float?>()
            repeat(10) { n -> flicks += swipe(listOf(4 to (if (n % 2 == 0) -30f else 30f))) { middleOfPreview(it) }; flicks += wait(1) }
            frames = play(scenario, flicks)
            assertNoJumps("连续快划 10 次", frames)
            assertEquals("最后一次是往下划，收起", 0f, frames.last().shown, 0f)
            assertTrue("中间打开过", frames.maxOf { it.shown } > 0.9f)

            // 划完以后点击照样有反应
            tools(scenario, true)
            val flashBefore = run { var v = 0; scenario.onActivity { v = it.camConfig.flashMode }; v }
            scenario.onActivity { a -> if (a.camConfig.isFlashAvailable) a.findViewById<View>(R.id.ocam_flash).performClick() }
            scenario.onActivity { a -> if (a.camConfig.isFlashAvailable) assertNotEquals("点闪光灯有反应", flashBefore, a.camConfig.flashMode) }
            scenario.onActivity { a -> while (a.camConfig.isFlashAvailable && a.camConfig.flashMode != flashBefore) a.findViewById<View>(R.id.ocam_flash).performClick() }
            tools(scenario, false)
        }
    }

    /**
     * 连着快点模式（2026-12-31 作者在手机上碰到的）：模糊盖上去了，标签也滑到了新的模式上，相机却没有真的换过去，画面一直是糊的。
     * 不管点得多快、点在什么时候，最后都要停在标签上的那个模式，画面出来，模糊退掉。
     */
    @Test fun tappingModesQuickly_alwaysEndsOnTheModeTheStripShows_withTheBlurGone() {
        launch().use { scenario ->
            mode(scenario, CameraMode.CAMERA)
            for (round in 0 until 3) {
                for ((n, pause) in longArrayOf(0, 40, 120, 250, 400, 600, 30, 180, 320, 500, 80, 220).withIndex()) {
                    scenario.onActivity { a ->
                        val tabs = a.tabLayout
                        tabs.getTabAt((tabs.selectedTabPosition + 1 + n % 2) % tabs.tabCount)!!.view.performClick()      // 换着跳一格、两格
                    }
                    Thread.sleep(pause)
                }
                waitUntil(scenario, "第 ${round + 1} 轮：停在标签上的那个模式，画面出来，模糊退掉", 20_000) { a ->
                    a.tabLayout.selectedTab?.tag == a.camConfig.currentMode && a.camConfig.camera != null &&
                        a.previewView.previewStreamState.value == PreviewView.StreamState.STREAMING && !a.findViewById<View>(R.id.main_overlay).isShown
                }
            }
        }
    }

    /**
     * 同一个模式名连点两下（第二下落在标签还在滑的时候）：上游在手指按下时把“滑到位再换相机”那一步收了起来，
     * 抬手时点的还是已经选中的那个标签，没有人把那一步放回去，相机就不换了，模糊一直盖着（2026-12-31 作者在手机上碰到的“完全卡死”）。
     * 用真的触摸事件，从整个窗口发进去。
     */
    @Test fun tappingTheSameModeTwiceWhileTheStripGlides_stillSwitches_andTheBlurGoes() {
        launch().use { scenario ->
            mode(scenario, CameraMode.CAMERA)
            fun tap(a: MainActivity, position: Int) {
                val tabs = a.tabLayout
                val v = tabs.getTabAt(position)!!.view
                val at = IntArray(2).also { v.getLocationInWindow(it) }
                val x = at[0] + v.width / 2f
                val y = at[1] + v.height / 2f
                val t = SystemClock.uptimeMillis()
                for ((action, dt) in listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 30L)) {
                    val e = MotionEvent.obtain(t, t + dt, action, x, y, 0)
                    a.window.decorView.dispatchTouchEvent(e)
                    e.recycle()
                }
            }
            for (gap in longArrayOf(40, 90, 150, 15)) {
                var target = -1
                scenario.onActivity { a -> target = (a.tabLayout.selectedTabPosition + 1) % a.tabLayout.tabCount; tap(a, target) }
                Thread.sleep(gap)
                scenario.onActivity { a -> tap(a, target) }                    // 同一个，再点一下
                waitUntil(scenario, "隔 $gap 毫秒连点两下：换到了标签上的那个模式，画面出来，模糊退掉", 20_000) { a ->
                    a.tabLayout.selectedTabPosition == target && a.tabLayout.selectedTab?.tag == a.camConfig.currentMode && a.camConfig.camera != null &&
                        a.previewView.previewStreamState.value == PreviewView.StreamState.STREAMING && !a.findViewById<View>(R.id.main_overlay).isShown
                }
            }
        }
    }

    /**
     * 换模式换到一半没人管了（2026-12-31 作者在手机上碰到的“完全卡死”）：标签到了新的模式，相机没跟过去，模糊一直盖着。
     * 这里把这个状态直接造出来：上游的第一步（盖模糊、滑标签）照做，“滑到位再换相机”那一步不给。
     * 不用再碰屏幕，它自己要换过去，画面出来，模糊退掉，上游那边的记号也要是收掉了的。
     * 第二种：相机没动，模糊却盖在出着画面的预览上，也要自己收掉。
     */
    @Test fun aSwitchLeftHalfDone_finishesByItself_andTheBlurGoes() {
        launch().use { scenario ->
            mode(scenario, CameraMode.CAMERA)
            val raise = MainActivity::class.java.getDeclaredMethod("showPreviewTransition").apply { isAccessible = true }
            val raised = MainActivity::class.java.getDeclaredField("transitionShown").apply { isAccessible = true }
            fun settled(a: MainActivity) = a.tabLayout.selectedTab?.tag == a.camConfig.currentMode && a.camConfig.camera != null &&
                a.previewView.previewStreamState.value == PreviewView.StreamState.STREAMING && !a.findViewById<View>(R.id.main_overlay).isShown && !raised.getBoolean(a)
            for (round in 0 until 2) {
                var target: CameraMode? = null
                scenario.onActivity { a ->
                    a.updateLastFrame()
                    val tabs = a.tabLayout
                    val tab = tabs.getTabAt((tabs.selectedTabPosition + 1) % tabs.tabCount)!!
                    target = tab.tag as CameraMode
                    raise.invoke(a)
                    tabs.goToTab(tab)
                    assertTrue("模糊没盖上，这条测试没测到东西", a.findViewById<View>(R.id.main_overlay).isShown)
                }
                waitUntil(scenario, "第 ${round + 1} 次：自己换到 $target，画面出来，模糊退掉", 20_000) { a -> a.camConfig.currentMode == target && settled(a) }
            }
            scenario.onActivity { a ->
                a.updateLastFrame()
                raise.invoke(a)
                assertTrue("模糊没盖上，这条测试没测到东西", a.findViewById<View>(R.id.main_overlay).isShown)
            }
            waitUntil(scenario, "相机没动、模糊盖着：自己收掉", 10_000) { a -> settled(a) }
        }
    }

    @Test fun whileAnythingAnimates_theRootViewIsNeverMeasured() {
        launch().use { scenario ->
            mode(scenario, CameraMode.CAMERA)
            fun check(what: String, frames: List<Frame>, needMotion: Boolean = true) {
                // 这一句只是防“动画根本没播，下面那句白过”。GitHub 上的模拟器没有显卡，整段动画只画得出几帧，所以只要求看到过一帧走到一半的
                if (needMotion) assertTrue("$what：应该看到动画走到一半的样子（${frames.size} 帧）", frames.any { it.shown > 0f && it.shown < 1f })
                assertEquals("$what：${frames.size} 帧里根视图重新量了尺寸", frames.first().measures, frames.last().measures)
            }
            // 点右上角：打开、收起
            check("点开工具排", play(scenario, listOf({ a -> a.findViewById<View>(R.id.ocam_tools).performClick(); null })))
            check("点收工具排", play(scenario, listOf({ a -> a.findViewById<View>(R.id.ocam_tools).performClick(); null })))
            // 上滑、下滑，带拉过头
            check("上滑打开", play(scenario, swipe(listOf(20 to -12f)) { middleOfPreview(it) }))
            check("下滑收起", play(scenario, swipe(listOf(20 to 12f)) { middleOfPreview(it) }))
            // 点变焦的一档：倍数一路变过去，数字一直在换，也不重新排版
            var chips = 0
            scenario.onActivity { chips = it.findViewById<Chips>(R.id.ocam_zoom).childCount }
            if (chips >= 2) {
                var before = 1f
                scenario.onActivity { before = it.camConfig.camera!!.cameraInfo.zoomState.value!!.zoomRatio }
                val frames = play(scenario, listOf({ a -> a.findViewById<Chips>(R.id.ocam_zoom).getChildAt(chips - 1).performClick(); null }))
                check("点变焦", frames, needMotion = false)
                assertTrue("变焦走了好几帧", frames.size > 6)
                waitUntil(scenario, "变焦到了最后一档") { it.camConfig.camera!!.cameraInfo.zoomState.value!!.zoomRatio > before + 0.5f }
                scenario.onActivity { a ->
                    Chrome.of(a)!!.refresh()
                    assertEquals("选中的是最后一档", chips - 1, a.findViewById<Chips>(R.id.ocam_zoom).selected)
                }
                check("变焦回去", play(scenario, listOf({ a -> a.findViewById<Chips>(R.id.ocam_zoom).getChildAt(if (chips >= 3 && before >= 1f) chips - 2 else 0).performClick(); null })), needMotion = false)
            }
        }
    }

    // ---------- F22 第 2 条：往下滑、换模式、开始录像时收起 ----------

    @Test fun toolRow_closesOnModeChange_andOnRecording_andStaysOutOfTheWayInScanMode() {
        launch().use { scenario ->
            mode(scenario, CameraMode.CAMERA)
            tools(scenario, true)
            mode(scenario, CameraMode.VIDEO)
            waitUntil(scenario, "换模式以后工具排收起") { val c = Chrome.of(it)!!; !c.moving && c.shown == 0f }
            scenario.onActivity { a -> assertEquals("模式条回来了", 1f, a.tabLayout.alpha, 0f) }

            // 上游认出“在画面上往下滑”时，点的是它的设置按钮。我们这里下滑只管收起：收着的时候点它，不会反过来打开
            scenario.onActivity { it.settingsIcon.performClick() }
            still(scenario)
            scenario.onActivity { a -> assertEquals("收着的时候下滑：还是收着", 0f, Chrome.of(a)!!.shown, 0f); assertFalse(Chrome.of(a)!!.opening) }
            tools(scenario, true)
            scenario.onActivity { it.settingsIcon.performClick() }
            waitUntil(scenario, "开着的时候下滑：收起") { val c = Chrome.of(it)!!; !c.moving && c.shown == 0f }

            tools(scenario, true)
            scenario.onActivity { it.captureButton.performClick() }
            awaitRecordingStarted(scenario)
            try {
                waitUntil(scenario, "开始录像以后工具排收起") { val c = Chrome.of(it)!!; c.refresh(); !c.moving && c.shown == 0f }
                scenario.onActivity { a ->
                    assertEquals("录像时右上角让给静音按钮", View.INVISIBLE, a.findViewById<View>(R.id.ocam_tools).visibility)
                    assertEquals(View.VISIBLE, a.muteToggle.visibility)
                    assertEquals("静音按钮没有上游那个大红的底", android.graphics.Color.TRANSPARENT, a.muteToggle.backgroundTintList?.defaultColor)
                    a.findViewById<View>(R.id.ocam_tools).performClick()
                    a.settingsIcon.performClick()
                }
                scenario.onActivity { a -> assertEquals("录像时开不了工具排", 0f, Chrome.of(a)!!.shown, 0f) }
            } finally {
                scenario.onActivity { it.captureButton.performClick() }
                waitUntil(scenario, "录像停下来", 20_000) { !it.videoCapturer.isRecording }
                awaitOutputSettled(scenario)
            }
            ready(scenario)

            mode(scenario, CameraMode.QR_SCAN)
            scenario.onActivity { a ->
                assertEquals("扫码时没有工具按钮", View.INVISIBLE, a.findViewById<View>(R.id.ocam_tools).visibility)
                assertEquals("扫码时没有闪光灯按钮", View.INVISIBLE, a.findViewById<View>(R.id.ocam_flash).visibility)
                assertEquals("扫码时没有变焦那一行", View.INVISIBLE, a.findViewById<View>(R.id.ocam_float).visibility)
            }
            // 扫码的样子照 design/04：中间一个框、一句提示，右边“全部条码”。上游只认框里的码，所以我们的框得和它认的范围一样
            waitUntil(scenario, "上游量出了框的大小（它那一层不显示，但识别时要问它）") { it.qrOverlay.size > 0f }
            var all = false
            scenario.onActivity { a ->
                val frame = a.findViewById<ScanFrame>(R.id.ocam_scan_frame)
                assertEquals("扫码时有取景框", View.VISIBLE, frame.visibility)
                assertEquals("读屏念那句提示", a.getString(R.string.ocam_scan_hint), frame.contentDescription.toString())
                assertEquals("我们的框和上游认的范围一样大", a.qrOverlay.size, frame.box.width(), 1f)
                assertEquals("框是方的", frame.box.width(), frame.box.height(), 0.5f)
                assertEquals("框在画面正中", frame.width / 2f, frame.box.centerX(), 1f)
                assertEquals(frame.height / 2f, frame.box.centerY(), 1f)
                assertEquals("上游压暗的那一层不显示", 0f, a.qrOverlay.alpha, 0f)
                val label = a.findViewById<TextView>(R.id.ocam_scan_all)
                assertEquals("右边的按钮写着“全部条码”", View.VISIBLE, label.visibility)
                assertEquals(a.getString(R.string.ocam_scan_all), label.text.toString())
                all = a.camConfig.scanAllCodes
                assertEquals("按钮亮不亮跟着设置走", all, label.isSelected)
                assertEquals("没开“全部条码”时，上游的格式开关显示着", if (all) View.GONE else View.VISIBLE, a.qrScanToggles.visibility)
                assertEquals("格式开关显示着的时候，它们底下垫一条暗的，白字才看得清", !all, frame.shade)
            }
            for (want in listOf(!all, all)) {                                 // 点一下换过去，再点一下换回来
                scenario.onActivity { it.flipCameraCircle.performClick() }
                waitUntil(scenario, "“全部条码”换成 $want，按钮跟着变") { a -> Chrome.of(a)!!.refresh(); a.camConfig.scanAllCodes == want && a.findViewById<View>(R.id.ocam_scan_all).isSelected == want }
                scenario.onActivity { a ->
                    assertEquals(if (want) View.GONE else View.VISIBLE, a.qrScanToggles.visibility)
                    assertEquals(!want, a.findViewById<ScanFrame>(R.id.ocam_scan_frame).shade)
                }
            }
            mode(scenario, CameraMode.CAMERA)
            scenario.onActivity { a ->
                assertEquals(View.VISIBLE, a.findViewById<View>(R.id.ocam_tools).visibility)
                assertEquals("离开扫码，框和“全部条码”都收起来", View.INVISIBLE, a.findViewById<View>(R.id.ocam_scan_frame).visibility)
                assertEquals(View.INVISIBLE, a.findViewById<View>(R.id.ocam_scan_all).visibility)
            }
        }
    }

    /**
     * 相机慢的时候，界面不能跟着卡。夜景这类模式用的是手机厂商的相机扩展，每读一次、每设一次变焦都要几百毫秒；
     * 模拟器没有这种相机，所以这里包一层假的：读变焦、设变焦各要 300 毫秒。
     * 2026-12-31 在真机上量到过：一动变焦界面卡 1.8 秒，就是因为这两件事是在主线程上做的。
     */
    @Test fun aSlowCamera_neverHoldsUpTheScreen() {
        launch().use { scenario ->
            ready(scenario)
            val reads = java.util.concurrent.atomic.AtomicInteger()
            val writes = java.util.concurrent.CopyOnWriteArrayList<Float>()
            val onMain = java.util.concurrent.atomic.AtomicInteger()
            fun slow() {
                val ours = Thread.currentThread().stackTrace.any { it.className.startsWith("app.ocam.ui.Chrome") }
                if (ours && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) onMain.incrementAndGet()
                SystemClock.sleep(300)
            }
            lateinit var real: androidx.camera.core.Camera
            scenario.onActivity { a ->
                real = a.camConfig.camera!!
                val info = object : androidx.camera.core.CameraInfo by real.cameraInfo {
                    override fun getZoomState(): androidx.lifecycle.LiveData<androidx.camera.core.ZoomState> { reads.incrementAndGet(); slow(); return real.cameraInfo.zoomState }
                }
                val control = object : androidx.camera.core.CameraControl by real.cameraControl {
                    override fun setZoomRatio(ratio: Float): com.google.common.util.concurrent.ListenableFuture<Void> { writes.add(ratio); slow(); return real.cameraControl.setZoomRatio(ratio) }
                }
                a.camConfig.camera = object : androidx.camera.core.Camera by real {
                    override fun getCameraInfo(): androidx.camera.core.CameraInfo = info
                    override fun getCameraControl(): androidx.camera.core.CameraControl = control
                }
            }
            try {
                var worst = 0L
                scenario.onActivity { a ->
                    repeat(5) { val t = SystemClock.uptimeMillis(); Chrome.of(a)!!.refresh(); worst = maxOf(worst, SystemClock.uptimeMillis() - t) }
                }
                assertTrue("刷新界面不该等相机：最慢一次 $worst 毫秒", worst < 100)
                waitUntil(scenario, "换了相机以后，变焦是在后台读到的", 10_000) { reads.get() >= 1 }
                var chips = 0
                scenario.onActivity { chips = it.findViewById<Chips>(R.id.ocam_zoom).childCount }
                assertTrue("换相机的那一会儿，变焦的几档不该缩没了", chips >= 1)
                if (chips >= 2) {
                    fun tap(i: Int): Long {
                        var took = 0L
                        scenario.onActivity { a -> val t = SystemClock.uptimeMillis(); a.findViewById<Chips>(R.id.ocam_zoom).getChildAt(i).performClick(); took = SystemClock.uptimeMillis() - t }
                        return took
                    }
                    val first = tap(chips - 1)
                    assertTrue("点一档变焦不该等相机：用了 $first 毫秒", first < (if (noGpu) 250 else 100))     // 没有显卡的模拟器上点一下本身就要一百多毫秒；等了相机的话至少 slow() 那么久
                    waitUntil(scenario, "倍数送到了相机，动画也停了", 20_000) { writes.isNotEmpty() && !Chrome.of(it)!!.moving }
                    SystemClock.sleep(1200)                             // 后台最后那一趟送完
                    assertTrue("慢相机不该被塞一串指令：送了 ${writes.size} 次 $writes", writes.size <= 6)
                    assertTrue("最后送到的是点的那一档：$writes", writes.last() > 1.5f)
                    // 已经知道这台相机慢了：再点就一步到位，只送一次
                    val before = writes.size
                    val second = tap(0)
                    assertTrue("第二次点也不该等相机：用了 $second 毫秒", second < 100)
                    SystemClock.sleep(1500)
                    assertEquals("慢相机上点一档，只送一次：$writes", before + 1, writes.size)
                    assertEquals("送的就是那一档", 1f, writes.last(), 0.01f)
                }
                assertEquals("我们的界面读变焦、设变焦，没有一次是在主线程上做的", 0, onMain.get())
                assertTrue("每台相机只读一次变焦，读了 ${reads.get()} 次", reads.get() <= 2)
            } finally { scenario.onActivity { it.camConfig.camera = real } }
        }
    }

    /** 变焦那一排的正中间，在根视图里的位置。 */
    private fun zoomRowCenter(a: MainActivity): Pair<Float, Float> {
        val row = a.findViewById<View>(R.id.ocam_zoom)
        val p = IntArray(2); row.getLocationInWindow(p)
        val r = IntArray(2); a.findViewById<View>(R.id.root).getLocationInWindow(r)
        return (p[0] - r[0] + row.width / 2f) to (p[1] - r[1] + row.height / 2f)
    }

    private fun zoomNow(a: MainActivity): Float = a.camConfig.camera!!.cameraInfo.zoomState.value!!.zoomRatio

    /**
     * 变焦的刻度盘（作者 2026-12-31 要的：不能只有 1、3、10 三档）。在几个档位上横着拖，展开成一条尺子，
     * 倍数跟着手指连续地变；手指停住再松开，就停在那里；过一会儿自己收回成几个档位。整个过程不重新排版。
     */
    @Test fun draggingAcrossTheZoomRow_opensTheDial_andZoomsContinuously_withoutRelayout() {
        launch().use { scenario ->
            ready(scenario)
            var chips = 0
            scenario.onActivity { chips = it.findViewById<Chips>(R.id.ocam_zoom).childCount }
            org.junit.Assume.assumeTrue("这台相机只有一档变焦，没有可拖的", chips >= 2)
            val seen = ArrayList<Float>()                                  // 每一帧相机的倍数
            var widest = 0f                                               // 刻度盘最多展开了多少
            var down = 0L; var n = 0; var x = 0f; var y = 0f
            fun send(a: MainActivity, action: Int): Float {
                if (action == MotionEvent.ACTION_DOWN) { down = SystemClock.uptimeMillis(); n = 0 } else n++
                val e = MotionEvent.obtain(down, down + (n * STEP_MS).toLong(), action, x, y, 0)
                a.findViewById<View>(R.id.root).dispatchTouchEvent(e); e.recycle()
                seen.add(zoomNow(a)); widest = maxOf(widest, Chrome.of(a)!!.dialShown)
                return y
            }
            val steps = ArrayList<(MainActivity) -> Float?>()
            steps.add { a -> val c = zoomRowCenter(a); x = c.first; y = c.second; send(a, MotionEvent.ACTION_DOWN) }
            repeat(20) { steps.add { a -> x -= 3.25f * d; send(a, MotionEvent.ACTION_MOVE) } }   // 往左 65 dp：大的倍数过来。每 85 dp 是 e 倍；开头有几 dp 不算（超过了才认定是拖），所以落在 1.8 到 2.15 倍
            repeat(8) { steps.add { a -> send(a, MotionEvent.ACTION_MOVE) } }                    // 停住，不甩
            steps.add { a -> send(a, MotionEvent.ACTION_UP) }
            val frames = play(scenario, steps)
            assertTrue("拖的时候刻度盘展开了：最多 $widest", widest > 0.9f)
            assertEquals("从按下到停稳，没有重新排版", frames.first().measures, frames.last().measures)
            waitUntil(scenario, "倍数停在手指松开的地方（1.7 到 2.3 倍之间，不是 1、3、10）", 10_000) { zoomNow(it) in 1.7f..2.3f }
            val between = seen.filter { it > 1.05f && it < 1.75f }.distinct().size
            assertTrue("拖的过程中倍数是连续变的：1 到 1.75 之间见到了 $between 个不同的倍数（$seen）", between >= 4)
            waitUntil(scenario, "手指离开以后，刻度盘自己收回", 8_000) { Chrome.of(it)!!.dialShown == 0f && !Chrome.of(it)!!.moving }
            scenario.onActivity { a ->
                val row = a.findViewById<Chips>(R.id.ocam_zoom)
                assertEquals("几个档位回来了", 1f, row.alpha, 0.001f)
                assertEquals("选中的还是 1 到 3 之间的那一档", row.childCount - chips, row.selected)
                assertTrue("它上面写的是实际的倍数：${row.getChildAt(row.selected).contentDescription}", row.getChildAt(row.selected).contentDescription.toString().contains(Regex("1[.,][6-9]|2([.,][01])?")))
            }
            // 收回以后，点一档照样能用
            scenario.onActivity { it.findViewById<Chips>(R.id.ocam_zoom).getChildAt(0).performClick() }
            waitUntil(scenario, "点第一档回到最小的那一档", 10_000) { zoomNow(it) < 1.05f && !Chrome.of(it)!!.moving }
        }
    }

    /** 画面上两根手指张开：归我们管（不在主线程上碰相机），倍数变大，刻度盘跟着出来。 */
    /**
     * 夜景这类慢的模式（给相机设一次变焦要零点几秒，作者的手机上量的）：拖的时候相机先不动，屏幕上的画面先跟着放大，边滚边看；
     * 手指停住以后相机才真的变，画面的比例回到 1。模拟器上没有这种模式，用测试开关走这一路。
     */
    @Test fun inASlowZoomMode_thePreviewScalesWithTheFinger_andTheCameraFollowsOnceItRests() {
        launch().use { scenario ->
            ready(scenario)
            var chips = 0
            scenario.onActivity { chips = it.findViewById<Chips>(R.id.ocam_zoom).childCount; Chrome.of(it)!!.lazyZoomForTest = true }
            org.junit.Assume.assumeTrue("这台相机只有一档变焦，没有可拖的", chips >= 2)
            val camera = ArrayList<Float>()                               // 每一帧相机的倍数
            val scale = ArrayList<Float>()                                // 每一帧屏幕上画面放大了多少
            var down = 0L; var n = 0; var x = 0f; var y = 0f
            fun send(a: MainActivity, action: Int): Float {
                if (action == MotionEvent.ACTION_DOWN) { down = SystemClock.uptimeMillis(); n = 0 } else n++
                val e = MotionEvent.obtain(down, down + (n * STEP_MS).toLong(), action, x, y, 0)
                a.findViewById<View>(R.id.root).dispatchTouchEvent(e); e.recycle()
                camera.add(zoomNow(a)); scale.add(Chrome.of(a)!!.previewScale)
                return y
            }
            val steps = ArrayList<(MainActivity) -> Float?>()
            steps.add { a -> val c = zoomRowCenter(a); x = c.first; y = c.second; send(a, MotionEvent.ACTION_DOWN) }
            repeat(20) { steps.add { a -> x -= 3.25f * d; send(a, MotionEvent.ACTION_MOVE) } }   // 往左 65 dp：开头有几 dp 不算，落在 1.8 到 2.15 倍
            play(scenario, steps)
            assertTrue("拖的时候相机没动：$camera", camera.all { it < 1.05f })
            assertTrue("画面跟着手指放大，到了 1.7 到 2.3 倍：$scale", scale.last() in 1.7f..2.3f)
            assertTrue("是一点一点放大的，不是跳过去的：$scale", scale.zipWithNext().all { (p, q) -> q >= p - 0.001f && q - p < 0.15f })
            scenario.onActivity { a ->
                val v = a.previewView
                val clip = v.clipBounds
                assertTrue("放大的画面裁回原来的框：$clip", clip != null && Math.abs(clip.width() * v.scaleX - v.width) < 3f && Math.abs(clip.height() * v.scaleY - v.height) < 3f)
            }
            waitUntil(scenario, "手指停住：相机真的变到 1.7 到 2.3 倍，画面的比例回到 1", 10_000) { zoomNow(it) in 1.7f..2.3f && Chrome.of(it)!!.previewScale == 1f && it.previewView.clipBounds == null }
            scenario.onActivity { a -> send(a, MotionEvent.ACTION_UP) }
            scenario.onActivity { it.findViewById<Chips>(R.id.ocam_zoom).getChildAt(0).performClick() }
            waitUntil(scenario, "点第一档回到最小的那一档，画面的比例还是 1", 10_000) { zoomNow(it) < 1.05f && !Chrome.of(it)!!.moving && Chrome.of(it)!!.previewScale == 1f }
            scenario.onActivity { Chrome.of(it)!!.lazyZoomForTest = false }
        }
    }

    @Test fun pinchingOnThePreview_zooms_andShowsTheDial() {
        launch().use { scenario ->
            ready(scenario)
            var chips = 0
            scenario.onActivity { chips = it.findViewById<Chips>(R.id.ocam_zoom).childCount }
            org.junit.Assume.assumeTrue("这台相机只有一档变焦", chips >= 2)
            var widest = 0f
            scenario.onActivity { a ->
                val root = a.findViewById<View>(R.id.root)
                val cx = root.width / 2f; val cy = middleOfPreview(a)
                val props = Array(2) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
                val t0 = SystemClock.uptimeMillis(); var k = 0
                fun send(action: Int, pointers: Int, half: Float) {
                    val coords = Array(pointers) { i -> MotionEvent.PointerCoords().apply { x = cx + (if (i == 0) -half else half); y = cy; pressure = 1f; size = 1f } }
                    val e = MotionEvent.obtain(t0, t0 + (k++ * STEP_MS).toLong(), action, pointers, props.copyOf(pointers), coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                    root.dispatchTouchEvent(e); e.recycle()
                    widest = maxOf(widest, Chrome.of(a)!!.dialShown)
                }
                var half = 100f * d
                send(MotionEvent.ACTION_DOWN, 1, half)
                send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, half)
                repeat(20) { half += 5f * d; send(MotionEvent.ACTION_MOVE, 2, half) }               // 两指的距离从 200 dp 到 400 dp
                send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, half)
                send(MotionEvent.ACTION_UP, 1, half)
            }
            waitUntil(scenario, "两指张开，倍数变大了", 10_000) { zoomNow(it) > 1.4f }
            waitUntil(scenario, "刻度盘出来过，手指离开以后收回", 8_000) { widest = maxOf(widest, Chrome.of(it)!!.dialShown); Chrome.of(it)!!.dialShown == 0f && !Chrome.of(it)!!.moving }
            assertTrue("缩放的时候刻度盘出来了：最多 $widest", widest > 0f)
        }
    }
}
