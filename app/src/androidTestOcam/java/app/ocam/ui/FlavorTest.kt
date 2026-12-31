package app.ocam.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.grapheneos.camera.R
import app.grapheneos.camera.ScreenAwakeRule
import app.grapheneos.camera.ui.activities.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 我们的风味确实盖过了上游：名字、包名、图标、布局都是我们自己的。
 * 这些都不改上游的文件，只靠 app/src/ocam/ 里的同名文件；哪一条红了，说明盖过去的办法失效了。
 */
@RunWith(AndroidJUnit4::class)
class FlavorTest {

    @get:Rule
    val grantPermissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    @get:Rule
    val screenAwake = ScreenAwakeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun name_isOursNotUpstreams() {
        val label = context.packageManager.getApplicationLabel(context.applicationInfo).toString()
        assertTrue("应用名是 $label", label == "Original" || label.startsWith("Original "))
        assertFalse("应用名里还有上游的名字：$label", label.contains("Camera", ignoreCase = true))
    }

    /** 每一个入口各有自己的名字：桌面图标、双击电源键、别的 App 调相机时的选择框。一个都不能露出上游的名字。 */
    @Test
    fun everyEntryPoint_showsOurName() {
        val pm = context.packageManager
        val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or PackageManager.MATCH_DISABLED_COMPONENTS
        val info = pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        val components = info.activities.orEmpty().toList() + info.services.orEmpty().toList()
        assertTrue("一个入口都没找到", components.any { it.name.endsWith("CameraLauncher") })
        val upstreamName = context.getString(R.string.app_name)       // 上游的应用名，这个字符串我们改不了，只能不用它
        val wrong = components.map { it.name.substringAfterLast('.') to it.loadLabel(pm).toString() }
            .filter { (_, label) -> label == upstreamName || label.startsWith("Camera") }
        assertTrue("这些入口还在用上游的名字：$wrong", wrong.isEmpty())
        val launcher = components.first { it.name.endsWith("CameraLauncher") }.loadLabel(pm).toString()
        assertTrue("相机入口的名字是 $launcher", launcher == "Original" || launcher.startsWith("Original "))
    }

    @Test
    fun packageName_isOurs() {
        val name = context.packageName
        assertTrue("包名是 $name", name == "app.ocam" || name == "app.ocam.dev")
    }

    @Test
    fun launcherIcon_isOurs() {
        assertEquals("图标的底色", 0xFF0B0C0D.toInt(), context.getColor(R.color.ic_launcher_background))
    }

    /** 同名布局盖得过去：底色是我们的颜色，上游叫 root 的那一层是我们自己的 [CameraRoot]，工具排的入口在页面上。 */
    @Test
    fun mainLayout_comesFromOurFlavor() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val page = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                assertEquals("拍照页的底色", activity.getColor(R.color.ocam_camera_bg), (page.background as? ColorDrawable)?.color)
                val root = activity.findViewById<android.view.View>(R.id.root)
                assertTrue("上游叫 root 的那一层，在我们的布局里是 ${root.javaClass.name}", root is CameraRoot)
                assertTrue("右上角打开工具排的按钮", activity.findViewById<android.view.View>(R.id.ocam_tools) != null)
                assertEquals("相机画面用 SurfaceView，不用 TextureView（F25 第 4 条）", PreviewView.ImplementationMode.PERFORMANCE, activity.previewView.implementationMode)
            }
        }
    }
}
