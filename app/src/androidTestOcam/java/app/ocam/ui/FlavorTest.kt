package app.ocam.ui

import android.Manifest
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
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

    @Test
    fun packageName_isOurs() {
        val name = context.packageName
        assertTrue("包名是 $name", name == "app.ocam" || name == "app.ocam.dev")
    }

    @Test
    fun launcherIcon_isOurs() {
        assertEquals("图标的底色", 0xFF0B0C0D.toInt(), context.getColor(R.color.ic_launcher_background))
    }

    /** 第 0 步只改了底色，用来确认同名布局盖得过去。以后重画布局时，把这里换成新布局的特征。 */
    @Test
    fun mainLayout_comesFromOurFlavor() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                val colour = (root.background as? ColorDrawable)?.color
                assertEquals("拍照页的底色", 0xFF10151C.toInt(), colour)
            }
        }
    }
}
