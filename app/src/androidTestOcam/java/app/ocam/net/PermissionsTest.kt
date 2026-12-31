package app.ocam.net

import android.Manifest
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 默认不联网。到第 3 步为止 App 里还没有任何联网的代码（签名用的库想联网时一律被拒绝），所以安装包不该申请联网权限。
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

    /** 每加一个库都可能带进来权限和组件（ONNX Runtime 带过联网权限，c2pa-android 带过用指纹的权限）。这里按白名单查：多一样就红，逼着人看一眼。 */
    @Test fun librariesBringNoPermissionsOrComponentsOfTheirOwn() {
        val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_PROVIDERS or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or PackageManager.GET_ACTIVITIES
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        val upstream = setOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.DISABLE_KEYGUARD, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.VIBRATE, Manifest.permission.WAKE_LOCK)
        // 我们自己加的两个，都不用用户点同意：FOREGROUND_SERVICE 是拍完马上处理用的（shortService）；RECEIVE_BOOT_COMPLETED 是 WorkManager 带来的，重启以后接着处理没做完的照片
        val ours = setOf(Manifest.permission.FOREGROUND_SERVICE, Manifest.permission.RECEIVE_BOOT_COMPLETED)
        val extra = info.requestedPermissions.orEmpty().filter { it !in upstream && it !in ours && !it.startsWith(context.packageName + ".") }      // 包名开头的那一个是 androidx 给不对外的广播用的
        assertEquals("多出来的权限", emptyList<String>(), extra)
        assertTrue("这两个现在都该在，不在了就把这里的例外删掉", info.requestedPermissions.orEmpty().toSet().containsAll(ours))
        val all = info.providers.orEmpty().map { it.name } + info.services.orEmpty().map { it.name } + info.receivers.orEmpty().map { it.name } + info.activities.orEmpty().map { it.name }
        val strangers = all.filter { n -> listOf("app.grapheneos.camera.", "app.ocam.", "androidx.").none(n::startsWith) }
        assertEquals("不认识的组件", emptyList<String>(), strangers)
    }

    /**
     * 别的 App 能叫得到的组件就这几个：上游的 8 个入口，试用版和调试版桌面上的“自检”图标，androidx 的三个（都要系统才有的权限），
     * 调试版给电脑上的测试脚本用的入口（要 DUMP 权限，只有连着电脑的调试命令行有）。多一个都要先想清楚。
     */
    @Test fun exportedComponents_areExactlyTheKnownOnes() {
        val flags = PackageManager.GET_PROVIDERS or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        val open = HashMap<String, String?>()
        for (a in info.activities.orEmpty()) if (a.exported) open[a.name] = a.permission
        for (a in info.services.orEmpty()) if (a.exported) open[a.name] = a.permission
        for (a in info.receivers.orEmpty()) if (a.exported) open[a.name] = a.permission
        for (a in info.providers.orEmpty()) if (a.exported) open[a.name] = a.readPermission
        val ui = "app.grapheneos.camera.ui.activities."
        val want = HashMap<String, String?>()
        for (n in listOf("MainActivity", "CameraLauncher", "SecureMainActivity", "VideoOnlyActivity", "CaptureActivity", "SecureCaptureActivity", "VideoCaptureActivity", "QrTile")) want[ui + n] = null
        want["androidx.work.impl.background.systemjob.SystemJobService"] = "android.permission.BIND_JOB_SERVICE"
        want["androidx.work.impl.diagnostics.DiagnosticsReceiver"] = Manifest.permission.DUMP
        want["androidx.profileinstaller.ProfileInstallReceiver"] = Manifest.permission.DUMP
        if (app.grapheneos.camera.BuildConfig.BUILD_TYPE != "release") want["app.ocam.ui.SelfTestLauncher"] = null
        if (app.grapheneos.camera.BuildConfig.BUILD_TYPE == "debug") want["app.ocam.debug.DebugReceiver"] = Manifest.permission.DUMP
        assertEquals(want.toSortedMap(), open.toSortedMap())
    }

    /** 暂存的门面不对外，也发不出授权：还没处理的原图只有 App 自己读得到。 */
    @Test fun stageProvider_isPrivate_andCannotGrantAccess() {
        val p = context.packageManager.resolveContentProvider(app.ocam.pipeline.Engine.authority(context), PackageManager.ComponentInfoFlags.of(0))!!
        assertEquals("app.ocam.pipeline.StageProvider", p.name)
        assertFalse(p.exported)
        assertFalse(p.grantUriPermissions)
        assertEquals(context.packageName + ".stage", p.authority)
    }

    /**
     * 钥匙文件夹（files/keys）不进系统的云备份和换机迁移：里面的东西是用这部手机钥匙库里的钥匙加密的，带到别处解不开。
     * 查两样：清单用的是我们的规则；规则里云备份和换机两段都排除了 keys，上游排除的设置也还在。
     */
    @Test fun keysFolder_isLeftOutOfBackupAndDeviceTransfer() {
        val android = "http://schemas.android.com/apk/res/android"
        val rules = context.resources.getIdentifier("ocam_data_extraction_rules", "xml", context.packageName)
        val old = context.resources.getIdentifier("ocam_full_backup_content", "xml", context.packageName)
        assertTrue("找不到我们的备份规则", rules != 0 && old != 0)
        context.assets.openXmlResourceParser("AndroidManifest.xml").use { m ->
            var seen = false
            while (m.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (m.eventType != org.xmlpull.v1.XmlPullParser.START_TAG || m.name != "application") continue
                seen = true
                assertEquals("清单没用我们的备份规则", rules, m.getAttributeResourceValue(android, "dataExtractionRules", 0))
                assertEquals(old, m.getAttributeResourceValue(android, "fullBackupContent", 0))
            }
            assertTrue(seen)
        }
        fun excluded(id: Int): Map<String, Set<String>> {                // 每一段里排除了什么，写成“域:路径”
            val out = HashMap<String, MutableSet<String>>()
            context.resources.getXml(id).use { x ->
                var section = ""
                while (x.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (x.eventType != org.xmlpull.v1.XmlPullParser.START_TAG) continue
                    when (x.name) {
                        "cloud-backup", "device-transfer", "full-backup-content" -> section = x.name
                        "exclude" -> out.getOrPut(section) { HashSet() }.add(x.getAttributeValue(null, "domain") + ":" + (x.getAttributeValue(null, "path") ?: ""))
                        "include" -> throw AssertionError("规则里不该有 include：写了它，没列出来的反而都不备份了，容易看错")
                    }
                }
            }
            return out
        }
        // 暂存里是还没处理的原图，索引里有文件名和拍摄时间，也都不出这部手机
        val want = setOf("sharedpref:", "file:keys", "file:stage", "database:ocam-index.db")
        assertEquals("stage", app.ocam.pipeline.Engine.DIR)
        assertEquals("ocam-index.db", app.ocam.library.SqlIndex.FILE)
        assertEquals(mapOf("cloud-backup" to want, "device-transfer" to want), excluded(rules))
        assertEquals(mapOf("full-backup-content" to want), excluded(old))
        assertEquals("钥匙不在规则写的那个文件夹里", java.io.File(context.filesDir, "keys"), app.ocam.sign.Keychain.dir(context))
    }

    @Test fun selfTestPage_isNotExported_exceptTheLauncherIconOfTestBuilds() {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong()))
        val page = info.activities.orEmpty().first { it.name == "app.ocam.ui.SelfTestActivity" }
        assertFalse("自检页不能对外", page.exported)
    }
}
