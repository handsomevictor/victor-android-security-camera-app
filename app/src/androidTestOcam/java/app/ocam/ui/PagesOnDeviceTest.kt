package app.ocam.ui

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.TrafficStats
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Button
import android.widget.EditText
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.grapheneos.camera.R
import app.grapheneos.camera.ScreenAwakeRule
import app.grapheneos.camera.ui.activities.CaptureActivity
import app.grapheneos.camera.ui.activities.MainActivity
import app.grapheneos.camera.ui.activities.SecureMainActivity
import app.ocam.Hooks
import app.ocam.NoMainThreadWork
import app.ocam.NoTraffic
import app.ocam.Notices
import app.ocam.Prefs
import app.ocam.Strict
import app.ocam.pipeline.Engine
import app.ocam.pipeline.Kept
import app.ocam.sign.Keychain
import app.ocam.sign.Record
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * “安全”页（F9）、第一次打开（F19）、钥匙页：开关的规矩、设置存得住、须知什么时候出现，
 * 每个能点的东西都有读屏名称、不小于 48 dp（F21 第 3 条），从头到尾一个字节都不往外发（F7-3）。
 */
@RunWith(AndroidJUnit4::class)
class PagesOnDeviceTest {
    @get:Rule val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
    @get:Rule val screenAwake = ScreenAwakeRule()
    @get:Rule val noMainThreadWork = NoMainThreadWork()
    @get:Rule val noTraffic = NoTraffic()

    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext
    private val resolver: ContentResolver = app.contentResolver
    private val engine = Engine.get(app)
    private val stored = app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
    private var saved: Map<String, *> = emptyMap<String, Any>()
    private var rowsBefore: Set<String> = emptySet()
    private var startedS = 0L
    private val d = app.resources.displayMetrics.density
    private val opened = ArrayList<Activity>()

    @Before fun before() {
        saved = HashMap(stored.all)
        assertTrue(stored.edit().clear().commit())                       // 像刚装上一样
        engine.paused = false
        rowsBefore = engine.index.all().map { it.name }.toSet()
        startedS = System.currentTimeMillis() / 1000 - 1
    }

    @After fun after() {
        Hooks.welcome = false
        for (a in opened) instrumentation.runOnMainSync { if (!a.isFinishing) a.finish() }
        instrumentation.waitForIdleSync()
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

    private fun <T> onMain(block: () -> T): T { var r: T? = null; instrumentation.runOnMainSync { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }

    private fun until(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            if (onMain(condition)) return
            if (SystemClock.uptimeMillis() > end) throw AssertionError("等了 $timeoutMs 毫秒：$what")
            Thread.sleep(100)
        }
    }

    /** 设置已经落盘了的样子：直接读磁盘上的文件，不看内存里的。等于“重启以后还在”。 */
    private fun onDisk(): String {
        assertTrue(stored.edit().commit())                               // 排在前面的写入都落盘以后它才返回
        return File(app.dataDir, "shared_prefs/${Prefs.FILE}.xml").readText()
    }

    private fun children(v: View): List<View> = if (v is ViewGroup) (0 until v.childCount).map(v::getChildAt) else emptyList()
    private fun all(v: View): List<View> = listOf(v) + children(v).flatMap(::all)
    private fun texts(v: View): List<String> = all(v).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }

    /** 页面上每个能点的东西：有读屏名称（自己的，或者里面的字），宽高都不小于 48 dp。 */
    private fun checkTargets(where: String, a: Activity): List<String> {
        val problems = ArrayList<String>()
        val min = (48f * d).toInt() - 1
        val root = a.findViewById<View>(android.R.id.content)
        val clickable = all(root).filter { it.isClickable && it.isShown }
        if (clickable.isEmpty()) problems.add("$where：一个能点的东西都没找到")
        for (v in clickable) {
            val name = v.contentDescription?.toString()?.takeUnless(String::isBlank) ?: texts(v).firstOrNull { it.isNotBlank() }
            if (name == null) problems.add("$where：有个 ${v.javaClass.simpleName} 没有读屏名称")
            if (v.width < min || v.height < min) problems.add("$where：“$name”触摸范围 ${(v.width / d).toInt()}×${(v.height / d).toInt()} dp，不到 48")
        }
        // 字没有被截断：每个文字控件都放得下自己的字
        for (t in all(root).filterIsInstance<TextView>().filter { it.isShown && it.layout != null }) {
            val l = t.layout
            if ((0 until l.lineCount).any { l.getEllipsisCount(it) > 0 }) problems.add("$where：“${t.text}”被截断了")
        }
        return problems
    }

    private fun row(a: Activity, id: Int): View = a.findViewById(id) ?: throw AssertionError("页面上没有这一行")
    private fun switchOf(row: View): SwitchView = all(row).filterIsInstance<SwitchView>().single()
    private fun item(a: Activity, name: String): View = all(a.findViewById(android.R.id.content)).first { it.id == R.id.ocam_row_item && it.tag == name }

    // ---------- F9 ----------

    @Test fun securityPage_switchesFollowTheRules_andSurviveARestart() {
        ActivityScenario.launch(SecurityActivity::class.java).use { scenario ->
            val prefs = Prefs(app)
            scenario.onActivity { a ->
                // 刚装上：保护三项开着，每周检查开着；锁盒七项都关着（一项一项单独开），联网盖时间戳、可见水印关着
                for (id in listOf(R.id.ocam_row_sign, R.id.ocam_row_watermark, R.id.ocam_row_restore, R.id.ocam_row_weekly)) assertTrue(switchOf(row(a, id)).checked)
                for (n in Prefs.ITEMS) { assertFalse(n, switchOf(item(a, n)).checked); assertFalse(n, prefs.item(n)) }
                assertFalse(switchOf(row(a, R.id.ocam_row_stamp)).checked)
                assertEquals(0, a.findViewById<SegmentBar>(R.id.ocam_row_visible).selected)
                assertTrue("两个要联网的都关着：写“现在完全不联网”", texts(row(a, R.id.ocam_row_stamp)).contains(a.getString(R.string.ocam_stamp_offline)))
                // 时间那一行是写死的，用提醒色
                val time = all(row(a, R.id.ocam_row_time)).filterIsInstance<TextView>()
                assertEquals(a.getString(R.string.ocam_time_title), time[0].text.toString())
                assertEquals(a.getString(R.string.ocam_time_warning), time[1].text.toString())
                assertEquals(a.getColor(R.color.ocam_warning), time[1].currentTextColor)
                // 每个开关下面都有一句说明
                for (id in listOf(R.id.ocam_row_sign, R.id.ocam_row_watermark, R.id.ocam_row_restore, R.id.ocam_row_stamp, R.id.ocam_row_weekly)) assertEquals("标题和一句说明", 2, texts(row(a, id)).size)
                for (n in Prefs.ITEMS) assertEquals(n, 2, texts(item(a, n)).size)
            }

            // 打开联网盖时间戳，再关掉签名：时间戳用不了，读出来是关的；签名开回来，它还是开的
            scenario.onActivity { a -> row(a, R.id.ocam_row_stamp).performClick() }
            assertTrue(prefs.stamp)
            scenario.onActivity { a -> assertTrue(texts(row(a, R.id.ocam_row_stamp)).contains(a.getString(R.string.ocam_stamp_on))) }
            scenario.onActivity { a -> row(a, R.id.ocam_row_sign).performClick() }
            assertFalse(prefs.sign); assertFalse("关掉签名时，联网盖时间戳不能用", prefs.stamp)
            scenario.onActivity { a ->
                assertFalse(switchOf(row(a, R.id.ocam_row_stamp)).checked)
                assertTrue(texts(row(a, R.id.ocam_row_stamp)).contains(a.getString(R.string.ocam_stamp_needs)))
                row(a, R.id.ocam_row_stamp).performClick()                // 点了没反应
            }
            assertFalse(prefs.stamp)
            scenario.onActivity { a -> row(a, R.id.ocam_row_sign).performClick() }
            assertTrue(prefs.sign); assertTrue(prefs.stamp)
            scenario.onActivity { a -> row(a, R.id.ocam_row_stamp).performClick() }
            assertFalse(prefs.stamp)

            // 关掉隐形水印：原图还原一起关，点了没反应；开回来，它也回来
            scenario.onActivity { a -> row(a, R.id.ocam_row_watermark).performClick() }
            assertFalse(prefs.watermark); assertFalse("关掉隐形水印时，原图还原一起关", prefs.restore)
            scenario.onActivity { a ->
                assertFalse(switchOf(row(a, R.id.ocam_row_restore)).checked)
                assertTrue(texts(row(a, R.id.ocam_row_restore)).contains(a.getString(R.string.ocam_restore_needs)))
                row(a, R.id.ocam_row_restore).performClick()
            }
            assertFalse(prefs.restore)
            scenario.onActivity { a -> row(a, R.id.ocam_row_watermark).performClick() }
            assertTrue(prefs.watermark); assertTrue(prefs.restore)

            // 每一项都拨一下，看存进去的和界面上的一样
            scenario.onActivity { a ->
                row(a, R.id.ocam_row_restore).performClick()
                row(a, R.id.ocam_row_weekly).performClick()
                for (n in listOf("place", "phone", "camera")) item(a, n).performClick()                    // 整行就是开关
                for (n in listOf("name", "user", "hwid", "note")) switchOf(item(a, n)).let { (it.parent as View).performClick() }      // 手填的：点右边才是开关
                a.findViewById<SegmentBar>(R.id.ocam_row_visible).getChildAt(2).performClick()
            }
            assertFalse(prefs.restore); assertFalse(prefs.weekly)
            for (n in Prefs.ITEMS) assertTrue("点了一下，$n 开了", prefs.item(n))
            assertEquals("embed", prefs.visible)
            scenario.onActivity { a -> assertTrue(texts(a.findViewById(android.R.id.content)).contains(a.getString(R.string.ocam_visible_embed_sub))) }
            prefs.setText("name", "测试用的名字")

            // 落盘了：重启以后还在（F9-3）
            val file = onDisk()
            for (want in listOf("name=\"restore\" value=\"false\"", "name=\"weekly\" value=\"false\"", "name=\"box_place\" value=\"true\"", "name=\"box_hwid\" value=\"true\"", "name=\"sign\" value=\"true\"", ">embed<", "测试用的名字"))
                assertTrue("磁盘上的设置里没有 $want", file.contains(want))

            // 页面重建（切换深浅色、转屏）：照设置画
            scenario.recreate()
            scenario.onActivity { a ->
                assertFalse(switchOf(row(a, R.id.ocam_row_restore)).checked)
                assertFalse(switchOf(row(a, R.id.ocam_row_weekly)).checked)
                for (n in Prefs.ITEMS) assertTrue(n, switchOf(item(a, n)).checked)
                assertEquals(2, a.findViewById<SegmentBar>(R.id.ocam_row_visible).selected)
                assertTrue("填过的名字显示在那一行", texts(item(a, "name")).contains("测试用的名字"))
                assertEquals(emptyList<String>(), checkTargets("安全页", a))
            }
        }
    }

    @Test fun keysPage_showsTheFingerprintAndWhereTheKeysAre_andKeepsTheRecoveryKeyOffThePage() {
        ActivityScenario.launch(KeysActivity::class.java).use { scenario ->
            var a0: KeysActivity? = null
            scenario.onActivity { a0 = it }
            until("钥匙读出来", 60_000) { a0!!.findViewById<View?>(R.id.ocam_fingerprint) != null }
            val me = Keychain.vault(app).identity()
            scenario.onActivity { a ->
                val shown = a.findViewById<TextView>(R.id.ocam_fingerprint).text.toString()
                assertEquals("指纹 4 个字符一组", Record.groups(me.fingerprint), shown)
                assertTrue(shown.split(" ").all { it.length == 4 })
                val page = texts(a.findViewById(android.R.id.content))
                assertTrue("第一把钥匙放在哪里", page.contains(a.getString(R.string.ocam_selftest_result_key1)))
                assertTrue("第二把钥匙放在哪里", page.contains(a.getString(R.string.ocam_selftest_result_key2)))
                assertTrue("恢复密钥有没有保存过", page.contains(a.getString(R.string.ocam_recovery_state_unsaved)) || page.contains(a.getString(R.string.ocam_recovery_state_saved)))
                assertTrue("恢复密钥本身平时不在页面上", page.none { it.contains("OCK1-") && it.length > 10 })
                assertEquals(emptyList<String>(), checkTargets("钥匙页", a))
            }
        }
    }

    /** “我以前用过”：输入的不是恢复密钥时，窗口不关、说明抄错了，钥匙串里什么都没多。窗口不能截屏。 */
    @Test fun keysPage_enteringSomethingThatIsNotARecoveryKey_isRefused_andNothingIsAdded() {
        val before = Keychain.ring(app).size
        ActivityScenario.launch<KeysActivity>(Intent(app, KeysActivity::class.java).putExtra(KeysActivity.EXTRA_IMPORT, true)).use { scenario ->
            var page: KeysActivity? = null
            scenario.onActivity { page = it }
            // 这个 App 现在开着的每个窗口里的每样东西（输入窗口是另一个窗口）。要在主线程上叫；until 里面的那一句本来就在主线程上
            fun everything(): List<View> = android.view.inspector.WindowInspector.getGlobalWindowViews().flatMap(::all)
            fun field(): EditText? = everything().filterIsInstance<EditText>().firstOrNull { it.isShown }
            until("输入旧恢复密钥的窗口出现", 60_000) { field() != null }
            val input = onMain { field()!! }
            val save = onMain { everything().filterIsInstance<Button>().first { it.isShown && it.text.toString() == app.getString(R.string.ocam_save) } }
            onMain { assertTrue("这个窗口不能截屏", (input.rootView.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_SECURE != 0) }
            val fake_wrong_text = "X".repeat(7)                           // 假的，只用于测试：故意不是恢复密钥的样子
            for (typed in listOf("", fake_wrong_text)) {
                onMain { input.setText(typed); save.performClick() }
                until("说这不是恢复密钥") { everything().filterIsInstance<TextView>().any { it.isShown && it.text.toString() == app.getString(R.string.ocam_recovery_bad) } }
                assertTrue("窗口还开着，能接着改", onMain { input.isShown })
            }
            assertEquals("钥匙串里没多东西", before, Keychain.ring(app).size)
            assertFalse(onMain { page!!.isFinishing })
        }
    }

    /** F4：手填的 IMEI 不对（不是 15 位，或者校验位对不上）时，在那一格下面说明，窗口不关，什么都不存；改对了才存。 */
    @Test fun securityPage_aWrongImei_isExplained_andNothingIsSaved_untilItIsRight() {
        val sample = "490154203237518"                                 // 公开文档里常用的示例 IMEI，不是哪台手机的
        val before = listOf(Prefs(app).text("imei1"), Prefs(app).text("serial"))
        ActivityScenario.launch(SecurityActivity::class.java).use { scenario ->
            scenario.onActivity { a -> all(item(a, "hwid")).drop(1).first { it.isClickable }.performClick() }      // 左边的字：点了填写（右边是开关）
            fun everything(): List<View> = android.view.inspector.WindowInspector.getGlobalWindowViews().flatMap(::all)
            fun fields(): List<EditText> = everything().filterIsInstance<EditText>().filter { it.isShown }
            fun said(): Boolean = everything().filterIsInstance<TextView>().any { it.isShown && it.text.toString() == app.getString(R.string.ocam_imei_wrong) }
            until("填硬件号码的窗口出现") { fields().size == 3 }
            val imei1 = onMain { fields().first { it.tag == "imei1" } }
            val serial = onMain { fields().first { it.tag == "serial" } }
            val save = onMain { everything().filterIsInstance<Button>().first { it.isShown && it.text.toString() == app.getString(R.string.ocam_save) } }
            for (wrong in listOf(sample.dropLast(1), sample.dropLast(1) + "9")) {      // 少一位；最后一位校验位不对
                onMain { imei1.setText(wrong); serial.setText("SN-1"); save.performClick() }
                until("说这个 IMEI 不对：$wrong") { said() }
                assertTrue("窗口还开着，能接着改", onMain { imei1.isShown })
                assertEquals("什么都没存，连填对了的序列号也没存", before, listOf(Prefs(app).text("imei1"), Prefs(app).text("serial")))
            }
            onMain { imei1.setText(sample); save.performClick() }
            until("改对了，窗口关了") { fields().isEmpty() }
            assertEquals(listOf(sample, "SN-1"), listOf(Prefs(app).text("imei1"), Prefs(app).text("serial")))
            // 这一项默认关着。原来空着，现在填上了：它跟着打开（填了却没开、结果一张都没记上，是最容易踩的坑）
            assertTrue("填上了，这一项跟着打开", Prefs(app).item("hwid"))
            scenario.onActivity { a -> assertTrue("那一行的开关也跟着变", switchOf(item(a, "hwid")).checked) }
            // 不填也可以：清空以后能存
            scenario.onActivity { a -> all(item(a, "hwid")).drop(1).first { it.isClickable }.performClick() }      // 左边的字：点了填写（右边是开关）
            until("窗口又出现") { fields().size == 3 }
            onMain { fields().first { it.tag == "imei1" }.setText(""); everything().filterIsInstance<Button>().first { it.isShown && it.text.toString() == app.getString(R.string.ocam_save) }.performClick() }
            until("空着能存，窗口关了") { fields().isEmpty() }
            assertEquals("", Prefs(app).text("imei1"))
        }
    }

    // ---------- F19 ----------

    private val launcher: Intent get() = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

    /** 照桌面图标的样子打开，等到 [want] 这种界面出现。 */
    private fun <T : Activity> open(intent: Intent, want: Class<T>, timeoutMs: Long = 20_000): T {
        val monitor = instrumentation.addMonitor(want.name, null, false)
        try {
            app.startActivity(intent)
            val a = monitor.waitForActivityWithTimeout(timeoutMs) ?: throw AssertionError("${want.simpleName} 没出现")
            opened.add(a)
            instrumentation.waitForIdleSync()
            @Suppress("UNCHECKED_CAST") return a as T
        } finally { instrumentation.removeMonitor(monitor) }
    }

    private fun cameraReady(a: MainActivity) = until("相机画面出来、快门能按", 30_000) {
        !a.isFinishing && a.previewView.previewStreamState.value == PreviewView.StreamState.STREAMING && a.captureButton.isEnabled && a.camConfig.camera != null
    }

    @Test fun firstOpen_tapStart_skipTheRest_andPhotosAreStillProtected() {
        Hooks.welcome = true
        val prefs = Prefs(app)
        val welcome = open(launcher, WelcomeActivity::class.java)
        onMain {
            val page = texts(welcome.findViewById(android.R.id.content))
            assertTrue("标题是“默认不联网”", page.contains(welcome.getString(R.string.ocam_notice_title)))
            assertTrue(page.contains(welcome.getString(R.string.ocam_time_title)) && page.contains(welcome.getString(R.string.ocam_time_warning)))
            assertTrue(page.contains(welcome.getString(R.string.ocam_notice_signed)))
            assertEquals("只有一个按钮", 1, all(welcome.findViewById(android.R.id.content)).count { it is android.widget.Button })
            assertFalse(switchOf(row(welcome, R.id.ocam_row_updates)).checked); assertFalse(switchOf(row(welcome, R.id.ocam_row_stamp)).checked)
            assertEquals(emptyList<String>(), checkTargets("须知页", welcome))
        }
        assertFalse(prefs.noticed)

        // 点“开始使用”，到第二页
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        onMain { welcome.findViewById<View>(R.id.ocam_notice_start).performClick() }
        assertTrue(prefs.noticed)
        until("第二页出来") { welcome.findViewById<View?>(R.id.ocam_about_continue) != null }
        onMain {
            assertEquals("什么都没填，按钮是“跳过”", welcome.getString(R.string.ocam_skip), welcome.findViewById<TextView>(R.id.ocam_about_continue).text.toString())
            assertEquals(emptyList<String>(), checkTargets("第二页", welcome))
        }
        // 锁盒里的 7 项默认都关着。在这一页填了名字，就是要记进照片：“名字”那一项跟着打开，别的不动
        for (n in Prefs.ITEMS) assertFalse(n, prefs.item(n))
        onMain { all(welcome.findViewById(android.R.id.content)).first { it.isClickable && texts(it).contains(welcome.getString(R.string.ocam_item_name)) }.performClick() }
        fun windows(): List<View> = android.view.inspector.WindowInspector.getGlobalWindowViews().flatMap(::all)
        until("填名字的窗口出现") { windows().any { it is EditText && it.isShown } }
        onMain {
            windows().filterIsInstance<EditText>().first { it.isShown }.setText("测试用的名字")
            windows().filterIsInstance<Button>().first { it.isShown && it.text.toString() == app.getString(R.string.ocam_save) }.performClick()
        }
        until("名字存下了，按钮变成“继续”") { prefs.text("name") == "测试用的名字" && welcome.findViewById<TextView>(R.id.ocam_about_continue).text.toString() == welcome.getString(R.string.ocam_continue) }
        for (n in Prefs.ITEMS) assertEquals("只有名字那一项开了：$n", n == "name", prefs.item(n))
        onMain { welcome.findViewById<View>(R.id.ocam_about_continue).performClick() }
        val camera = (monitor.waitForActivityWithTimeout(20_000) ?: throw AssertionError("点了“继续”以后没进相机")) as MainActivity
        instrumentation.removeMonitor(monitor)
        opened.add(camera)
        assertTrue(prefs.welcomed)
        cameraReady(camera)

        // 照样能拍，照片照样受保护
        val before = onMain { camera.camConfig.lastCapturedItem?.uri }
        onMain { camera.captureButton.performClick() }
        until("照片拍下来", 40_000) { camera.camConfig.lastCapturedItem?.uri.let { it != null && it != before } }
        val end = SystemClock.uptimeMillis() + 240_000
        while (engine.stage.all().isNotEmpty()) { engine.drain(); assertTrue("等了 240 秒照片还没处理完", SystemClock.uptimeMillis() < end); Thread.sleep(200) }
        val rows = engine.index.all().filter { it.name !in rowsBefore }
        assertEquals("正好多一张", 1, rows.size)
        assertEquals(Kept.PROTECTED, rows[0].kept); assertTrue(rows[0].signed); assertNull(rows[0].error)
    }

    @Test fun firstOpen_theTwoNetworkSwitchesAreOff_andWhatYouTurnOnShowsOnTheSecurityPage_andStays() {
        Hooks.welcome = true
        val prefs = Prefs(app)
        assertFalse("新装的 App：自动检查更新是关的", prefs.updates); assertFalse("新装的 App：联网盖时间戳是关的", prefs.stamp)
        val welcome = open(launcher, WelcomeActivity::class.java)
        onMain { row(welcome, R.id.ocam_row_stamp).performClick() }
        assertTrue(prefs.stamp); assertFalse(prefs.updates)
        assertTrue("落盘了", onDisk().contains("name=\"net_stamp\" value=\"true\""))
        ActivityScenario.launch(SecurityActivity::class.java).use { s ->
            s.onActivity { a ->
                assertTrue("须知页打开的，“安全”页里也是开的", switchOf(row(a, R.id.ocam_row_stamp)).checked)
                assertTrue(texts(row(a, R.id.ocam_row_stamp)).contains(a.getString(R.string.ocam_stamp_on)))
            }
        }
        onMain { row(welcome, R.id.ocam_row_updates).performClick() }
        assertTrue(prefs.updates)
        assertTrue(onDisk().contains("name=\"net_updates\" value=\"true\""))
        onMain { row(welcome, R.id.ocam_row_stamp).performClick() }
        ActivityScenario.launch(SecurityActivity::class.java).use { s ->
            s.onActivity { a ->
                assertFalse(switchOf(row(a, R.id.ocam_row_stamp)).checked)
                assertTrue("检查更新开着，就不能说“完全不联网”", texts(row(a, R.id.ocam_row_stamp)).contains(a.getString(R.string.ocam_stamp_off)))
            }
        }
    }

    @Test fun firstOpen_fromTheLockScreenOrAnotherApp_goesStraightToTheCamera_andTheNoticeWaitsForTheIcon() {
        Hooks.welcome = true
        val prefs = Prefs(app)
        val notice = instrumentation.addMonitor(WelcomeActivity::class.java.name, null, false)
        try {
            // 锁屏上的相机、别的 App 调相机、相机键（STILL_IMAGE_CAMERA）：都直接是相机
            val entries = listOf(
                "锁屏" to Intent(app, SecureMainActivity::class.java).setAction("android.media.action.STILL_IMAGE_CAMERA_SECURE"),
                "别的 App" to Intent(app, CaptureActivity::class.java).setAction(MediaStore.ACTION_IMAGE_CAPTURE),
                "相机键" to Intent(app, MainActivity::class.java).setAction(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
            )
            for ((how, intent) in entries) {
                @Suppress("UNCHECKED_CAST") val want = Class.forName(intent.component!!.className) as Class<MainActivity>
                val a = open(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK), want)
                cameraReady(a)
                assertEquals("$how：须知不该出现", 0, notice.hits)
                assertFalse("$how：还没点过须知", prefs.noticed)
                assertFalse(prefs.updates); assertFalse(prefs.stamp)
                onMain { a.finish() }
                until("$how：相机关掉") { a.isDestroyed }
            }
        } finally { instrumentation.removeMonitor(notice) }

        // 下次从图标打开：出现。点过以后再从图标打开：不出现
        val welcome = open(launcher, WelcomeActivity::class.java)
        val first = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        onMain { welcome.findViewById<View>(R.id.ocam_notice_start).performClick() }
        until("第二页出来") { welcome.findViewById<View?>(R.id.ocam_about_continue) != null }
        onMain { welcome.findViewById<View>(R.id.ocam_about_continue).performClick() }
        val camera = (first.waitForActivityWithTimeout(20_000) ?: throw AssertionError("没进相机")) as MainActivity
        instrumentation.removeMonitor(first)
        opened.add(camera)
        cameraReady(camera)
        onMain { camera.finish() }
        until("相机关掉") { camera.isDestroyed }

        val again = instrumentation.addMonitor(WelcomeActivity::class.java.name, null, false)
        try {
            val second = open(launcher, MainActivity::class.java)
            cameraReady(second)
            assertEquals("点过以后再也不出现", 0, again.hits)
        } finally { instrumentation.removeMonitor(again) }
    }

    // ---------- F2 的表、F21 第 2 条：没保护成功要发通知 ----------

    @Test fun photosThatCouldNotBeProtected_raiseOneNotification_thatCountsUp_andNamesNothing() {
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.cancel(Notices.UNPROTECTED_ID)
        fun shown() = manager.activeNotifications.firstOrNull { it.id == Notices.UNPROTECTED_ID }?.notification
        val camera = open(Intent(app, MainActivity::class.java).setAction(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK), MainActivity::class.java)
        cameraReady(camera)
        engine.minFree = Long.MAX_VALUE                                  // 暂存“放不下”：照片不经过我们，上游直接存进相册（F2-4 的那条路）
        try {
            for (n in 1..2) {
                val before = onMain { camera.camConfig.lastCapturedItem?.uri }
                onMain { camera.captureButton.performClick() }
                until("第 $n 张拍下来", 40_000) { camera.camConfig.lastCapturedItem?.uri.let { it != null && it != before } }
                until("通知里是 $n 张") { shown()?.number == n }
                cameraReady(camera)
            }
            val notice = shown()!!
            assertEquals(Notices.UNPROTECTED_CHANNEL, notice.channelId)
            val title = notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
            val text = notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
            assertEquals(app.resources.getQuantityString(R.plurals.ocam_unprotected_title, 2, 2), title)
            val rows = engine.index.all().filter { it.name !in rowsBefore }
            assertEquals("索引里记了两行“未保护”", listOf(Kept.UNPROTECTED, Kept.UNPROTECTED), rows.map { it.kept })
            for (r in rows) assertFalse("通知里不写文件名", (title + text).contains(r.name.substringBeforeLast('.')))
            assertEquals("只有这一条通知", 1, manager.activeNotifications.count { it.notification.channelId == Notices.UNPROTECTED_CHANNEL })
        } finally {
            engine.minFree = Engine.MIN_FREE
            manager.cancel(Notices.UNPROTECTED_ID)
        }
    }

    /** [NoMainThreadWork] 要管用，调试版得真的在盯着主线程：这里故意在主线程上碰一下磁盘，它得记下来。 */
    @Test fun strictMode_isWatchingTheMainThread() {
        Strict.seen.clear()
        onMain { File(app.filesDir, "没有这个文件").exists() }
        until("记下这一次") { Strict.seen.isNotEmpty() }
        val mine = Strict.seen.filter { it.nearest.contains("PagesOnDeviceTest") }
        assertTrue("主线程上读磁盘没有被记下来：${Strict.seen}", mine.isNotEmpty())
        assertFalse("测试里不该一碰就崩", Strict.crash)
    }

    /** [NoTraffic] 要管用，系统得真的在数这个 App 发了多少。 */
    @Test fun theTrafficCounter_isSupportedHere() {
        assertTrue("这台设备不给数发送的字节，F7-3 就查不了", TrafficStats.getUidTxBytes(Process.myUid()) != TrafficStats.UNSUPPORTED.toLong())
        assertNotNull(app)
    }
}
