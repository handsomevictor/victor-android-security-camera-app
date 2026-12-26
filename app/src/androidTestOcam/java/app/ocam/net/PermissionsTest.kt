package app.ocam.net

import android.Manifest
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 默认不联网。现在（第 2 步）App 里还没有任何联网的代码，所以安装包不该申请联网权限。
 * 等第 7 步加上 app/ocam/net/Net.kt（检查更新、盖时间戳）时，这一条要跟着改成“只有 Net.kt 能联网”。
 */
@RunWith(AndroidJUnit4::class)
class PermissionsTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun app_doesNotAskForNetwork_yet() {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        val asked = info.requestedPermissions.orEmpty().toList()
        assertTrue("清单里一个权限都没读到", asked.contains(Manifest.permission.CAMERA))
        assertFalse("现在不该有联网权限：$asked", asked.contains(Manifest.permission.INTERNET))
        assertFalse("也不该能查网络状态：$asked", asked.contains(Manifest.permission.ACCESS_NETWORK_STATE))
    }

    /** ONNX Runtime 的安卓包自带一个上报使用情况的启动组件，我们在清单里去掉了。库一升级它可能换名字，所以按“来自这个库的组件一个都不能有”来查。 */
    @Test fun onnxRuntime_bringsNoComponentsOfItsOwn() {
        val flags = PackageManager.GET_PROVIDERS or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or PackageManager.GET_ACTIVITIES
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        val all = info.providers.orEmpty().map { it.name } + info.services.orEmpty().map { it.name } + info.receivers.orEmpty().map { it.name } + info.activities.orEmpty().map { it.name }
        assertTrue("一个组件都没读到", all.any { it.endsWith("MainActivity") })
        assertTrue("ONNX Runtime 带进来的组件：${all.filter { it.contains("onnxruntime") }}", all.none { it.contains("onnxruntime", ignoreCase = true) || it.contains("telemetry", ignoreCase = true) })
    }

    @Test fun selfTestPage_isNotExported_exceptTheLauncherIconOfTestBuilds() {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong()))
        val page = info.activities.orEmpty().first { it.name == "app.ocam.ui.SelfTestActivity" }
        assertFalse("自检页不能对外", page.exported)
    }
}
