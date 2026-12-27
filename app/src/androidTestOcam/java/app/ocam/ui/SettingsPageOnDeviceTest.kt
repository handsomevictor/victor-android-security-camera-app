package app.ocam.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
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
import com.google.android.material.materialswitch.MaterialSwitch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * “设置”页（F22-2）：上游的那一页换了样子以后每一项照样管用；上游放在下拉面板里的三样（等对焦、对焦保持多久、自拍补光）
 * 在这一页里能拨、拨了真的生效；回到拍照界面时新设置马上用上。
 */
@RunWith(AndroidJUnit4::class)
class SettingsPageOnDeviceTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    @get:Rule val screenAwake = ScreenAwakeRule()
    @get:Rule val noMainThreadWork = NoMainThreadWork()
    @get:Rule val noTraffic = NoTraffic()

    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun <T> onMain(block: () -> T): T { var r: T? = null; instrumentation.runOnMainSync { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }

    private fun until(what: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            if (onMain(condition)) return
            if (SystemClock.uptimeMillis() > end) throw AssertionError("等了 $timeoutMs 毫秒：$what")
            Thread.sleep(100)
        }
    }

    private fun children(v: View): List<View> = if (v is ViewGroup) (0 until v.childCount).map(v::getChildAt) else emptyList()
    private fun all(v: View): List<View> = listOf(v) + children(v).flatMap(::all)
    private fun texts(v: View): List<String> = all(v).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }

    private fun ready(scenario: ActivityScenario<MainActivity>) = waitUntil(scenario, "相机画面出来、快门能按", 30_000) {
        it.previewView.previewStreamState.value == PreviewView.StreamState.STREAMING && it.captureButton.isEnabled && Chrome.of(it) != null && it.camConfig.camera != null && !Chrome.of(it)!!.moving
    }

    /** 上滑出工具排，点“设置”，等“设置”页出来。 */
    private fun openSettings(scenario: ActivityScenario<MainActivity>): MoreSettings {
        scenario.onActivity { if (!Chrome.of(it)!!.opening) it.findViewById<View>(R.id.ocam_tools).performClick() }
        waitUntil(scenario, "工具排打开", 10_000) { val c = Chrome.of(it)!!; !c.moving && c.shown == 1f }
        val monitor = instrumentation.addMonitor(MoreSettings::class.java.name, null, false)
        try {
            scenario.onActivity { a ->
                val want = a.getString(R.string.ocam_tool_settings)
                children(a.findViewById<ToolRow>(R.id.ocam_tool_row)).first { it.contentDescription?.toString()?.startsWith(want) == true }.performClick()
            }
            val page = monitor.waitForActivityWithTimeout(20_000) ?: throw AssertionError("“设置”页没出来")
            instrumentation.waitForIdleSync()
            until("“设置”页画出来") { page.findViewById<View>(R.id.root_view).isLaidOut }
            return page as MoreSettings
        } finally { instrumentation.removeMonitor(monitor) }
    }

    private fun close(scenario: ActivityScenario<MainActivity>, page: Activity) {
        onMain { page.finish() }
        until("“设置”页关掉") { page.isDestroyed }
        ready(scenario)
    }

    /** 页面上每个能点的东西：有读屏名称，不小于 48 dp；字没有被截断。 */
    private fun problems(a: Activity): List<String> {
        val out = ArrayList<String>()
        val d = a.resources.displayMetrics.density
        val min = (48f * d).toInt() - 1
        val root = a.findViewById<View>(android.R.id.content)
        for (v in all(root).filter { it.isClickable && it.isShown }) {
            val name = v.contentDescription?.toString()?.takeUnless(String::isBlank) ?: texts(v).firstOrNull { it.isNotBlank() }
                ?: (v.parent as? View)?.let { p -> texts(p).firstOrNull { it.isNotBlank() } }                 // 开关的名字是同一行左边的字
            if (name == null) out.add("有个 ${v.javaClass.simpleName} 没有读屏名称")
            if (v.width < min || v.height < min) out.add("“$name”（${v.javaClass.simpleName}）触摸范围 ${(v.width / d).toInt()}×${(v.height / d).toInt()} dp")
        }
        for (t in all(root).filterIsInstance<TextView>().filter { it.isShown && it.layout != null }) {
            val l = t.layout
            if ((0 until l.lineCount).any { l.getEllipsisCount(it) > 0 }) out.add("“${t.text}”被截断了")
        }
        return out
    }

    @Test fun settingsPage_everyRowWorks_andTheThreeMovedFromThePanelTakeEffect() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ready(scenario)
            var config = onMain { var c: app.grapheneos.camera.CamConfig? = null; scenario.onActivity { c = it.camConfig }; c!! }
            val was = onMain { listOf(config.waitForFocusLock, config.focusTimeout, config.gSuggestions, config.enableCameraSounds, config.saveImageAsPreviewed, config.photoQuality) }
            try {
                if (onMain { config.lensFacing } != CameraSelector.LENS_FACING_BACK) { scenario.onActivity { it.flipCameraCircle.performClick() }; waitUntil(scenario, "换到后置", 20_000) { it.camConfig.lensFacing == CameraSelector.LENS_FACING_BACK && it.camConfig.camera != null }; ready(scenario) }
                var page = openSettings(scenario)
                onMain {
                    // 样子：大标题、四组上游的、一组我们加的；清除 EXIF 那一行不显示
                    val shown = texts(page.findViewById(android.R.id.content))
                    for (id in listOf(R.string.ocam_more_title, R.string.ocam_more_general, R.string.ocam_more_photo, R.string.ocam_more_focus, R.string.ocam_more_video, R.string.ocam_more_storage,
                        R.string.ocam_more_level, R.string.ocam_more_sounds, R.string.ocam_more_mirror_photo, R.string.ocam_more_quality, R.string.ocam_more_highres,
                        R.string.ocam_more_wait_focus, R.string.ocam_more_focus_hold, R.string.ocam_more_selfie_light, R.string.ocam_more_mirror_video, R.string.ocam_more_folder))
                        assertTrue("页面上没有“${page.getString(id)}”", shown.contains(page.getString(id)))
                    assertFalse(page.findViewById<View>(R.id.remove_exif_setting).isShown)
                    assertEquals(emptyList<String>(), problems(page))

                    // 上游的行：点整行就是拨开关，设置跟着变
                    val level = config.gSuggestions
                    page.findViewById<View>(R.id.gyroscope_setting).performClick()
                    assertEquals(!level, config.gSuggestions)
                    assertEquals(!level, page.findViewById<MaterialSwitch>(R.id.gyroscope_setting_switch).isChecked)
                    val sounds = config.enableCameraSounds
                    page.findViewById<View>(R.id.camera_sounds_setting).performClick()
                    assertEquals(!sounds, config.enableCameraSounds)
                    val mirror = config.saveImageAsPreviewed
                    page.findViewById<View>(R.id.save_image_as_preview_setting).performClick()
                    assertEquals(!mirror, config.saveImageAsPreviewed)
                    assertEquals(config.photoQuality.toString(), page.findViewById<TextView>(R.id.photo_quality).text.toString())

                    // 我们加的三样
                    val wait = page.findViewById<View>(R.id.ocam_row_wait_focus)
                    assertEquals(config.waitForFocusLock, all(wait).filterIsInstance<SwitchView>().single().checked)
                    if (!config.waitForFocusLock) wait.performClick()
                    assertTrue(config.waitForFocusLock)
                    val hold = page.findViewById<SegmentBar>(R.id.ocam_row_focus_hold)
                    assertEquals(5, hold.childCount)
                    hold.getChildAt(1).performClick()
                    assertEquals(3L, config.focusTimeout)
                    hold.getChildAt(0).performClick()
                    assertEquals("“一直”就是上游的 Off", 0L, config.focusTimeout)
                    hold.getChildAt(3).performClick()
                    assertEquals(8L, config.focusTimeout)
                    val light = page.findViewById<View>(R.id.ocam_row_selfie_light)
                    assertTrue("后置镜头时说明要先切到前置", texts(light).contains(page.getString(R.string.ocam_more_selfie_light_rear)))
                    light.performClick()
                    assertFalse("后置镜头时点了没反应", config.selfIlluminate)
                }
                close(scenario, page)
                // 回到拍照界面：等对焦要重新接相机才生效，现在已经用上了
                scenario.onActivity { a ->
                    assertTrue(a.settingsDialog.waitForFocusLockSwitch.isChecked)
                    assertNotNull(a.camConfig.imageCapture)
                    if (!a.camConfig.enableZsl) assertEquals("等对好焦再拍：拍照用“质量优先”", ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY, a.camConfig.imageCapture!!.captureMode)
                }

                // 再进去：照设置画的，不是照上次的界面
                page = openSettings(scenario)
                onMain {
                    assertTrue(all(page.findViewById(R.id.ocam_row_wait_focus)).filterIsInstance<SwitchView>().single().checked)
                    assertEquals(3, page.findViewById<SegmentBar>(R.id.ocam_row_focus_hold).selected)
                    page.findViewById<View>(R.id.ocam_row_wait_focus).performClick()
                    assertFalse(config.waitForFocusLock)
                }
                close(scenario, page)
                scenario.onActivity { a -> if (!a.camConfig.enableZsl) assertEquals(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY, a.camConfig.imageCapture!!.captureMode) }

                // 前置镜头：自拍补光能开、能关。本机的模拟器只有后置镜头，这一段在有前置镜头的设备上才跑（docs/DEVICE_CHECKLIST.md）
                if (onMain { config.cameraProvider?.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) } != true) return@use
                scenario.onActivity { it.flipCameraCircle.performClick() }
                waitUntil(scenario, "换到前置", 20_000) { it.camConfig.lensFacing == CameraSelector.LENS_FACING_FRONT && it.camConfig.camera != null }
                ready(scenario)
                page = openSettings(scenario)
                onMain {
                    val light = page.findViewById<View>(R.id.ocam_row_selfie_light)
                    assertTrue(texts(light).contains(page.getString(R.string.ocam_more_selfie_light_sub)))
                    light.performClick()
                    assertTrue(config.selfIlluminate)
                }
                close(scenario, page)
                scenario.onActivity { a -> assertTrue(a.settingsDialog.selfIlluminationToggle.isChecked) }
                page = openSettings(scenario)
                onMain {
                    val light = page.findViewById<View>(R.id.ocam_row_selfie_light)
                    assertTrue(all(light).filterIsInstance<SwitchView>().single().checked)
                    light.performClick()
                    assertFalse(config.selfIlluminate)
                }
                close(scenario, page)
            } finally {
                scenario.onActivity { a ->
                    config = a.camConfig
                    if (config.lensFacing == CameraSelector.LENS_FACING_FRONT) { a.settingsDialog.selfIlluminationToggle.isChecked = false; a.flipCameraCircle.performClick() }
                    config.waitForFocusLock = was[0] as Boolean; a.settingsDialog.waitForFocusLockSwitch.isChecked = was[0] as Boolean
                    config.focusTimeout = was[1] as Long
                    config.gSuggestions = was[2] as Boolean; config.enableCameraSounds = was[3] as Boolean; config.saveImageAsPreviewed = was[4] as Boolean; config.photoQuality = was[5] as Int
                }
                waitUntil(scenario, "换回后置", 20_000) { it.camConfig.lensFacing == CameraSelector.LENS_FACING_BACK && it.camConfig.camera != null }
            }
        }
    }
}
