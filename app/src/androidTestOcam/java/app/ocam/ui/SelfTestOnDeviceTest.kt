package app.ocam.ui

import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grapheneos.camera.R
import app.grapheneos.camera.ScreenAwakeRule
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 自检页（F20-1）：点“开始”，跑得完，写出报告；报告里每张都能还原、能读水印。用小图、少跑几张，流程和正式的一样。 */
@RunWith(AndroidJUnit4::class)
class SelfTestOnDeviceTest {
    @get:Rule val screenAwake = ScreenAwakeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** 上一条测试要是中途失败，它开的那一轮可能还在收尾。先等它停干净，免得一条失败带红后面的。 */
    @Before fun noRunLeftOver() {
        SelfTestActivity.Run.cancel()
        waitUntilStopped(60)
    }

    @Test fun selfTest_runsToTheEnd_andWritesReport() {
        val dir = File(context.getExternalFilesDir(null), "reports")
        val before = dir.listFiles().orEmpty().map { it.name }.toSet()
        val intent = Intent(context, SelfTestActivity::class.java).putExtra(SelfTestActivity.EXTRA_QUICK, true)
        ActivityScenario.launch<SelfTestActivity>(intent).use { scenario ->
            scenario.onActivity { a ->
                assertEquals(View.GONE, a.findViewById<View>(R.id.ocam_selftest_result_card).visibility)
                assertTrue(a.findViewById<View>(R.id.ocam_selftest_start).performClick())           // 点“开始”
                assertTrue(SelfTestActivity.Run.running)
                assertEquals(View.VISIBLE, a.findViewById<View>(R.id.ocam_selftest_progress_card).visibility)
                assertEquals(a.getString(R.string.ocam_selftest_preparing), a.findViewById<TextView>(R.id.ocam_selftest_progress_text).text.toString())
            }
            while (SelfTestActivity.Run.running && !SelfTestActivity.Run.drawn) Thread.sleep(20)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { a ->                                  // 样张画完，开始处理第 1 张：字要跟着换，不能一直写“正在准备”
                if (SelfTestActivity.Run.done == 0) assertEquals(a.getString(R.string.ocam_selftest_progress, 1, 5), a.findViewById<TextView>(R.id.ocam_selftest_progress_text).text.toString())
            }
            val deadline = System.currentTimeMillis() + 10 * 60_000
            while (SelfTestActivity.Run.running && System.currentTimeMillis() < deadline) Thread.sleep(500)
            assertTrue("10 分钟还没跑完", !SelfTestActivity.Run.running)
            assertEquals(null, SelfTestActivity.Run.error)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { a ->
                assertEquals(View.VISIBLE, a.findViewById<View>(R.id.ocam_selftest_result_card).visibility)
                assertEquals(View.VISIBLE, a.findViewById<View>(R.id.ocam_selftest_save).visibility)
                assertEquals(View.GONE, a.findViewById<View>(R.id.ocam_selftest_progress_card).visibility)
            }
        }
        val made = dir.listFiles().orEmpty().filter { it.name !in before && it.name.startsWith("selftest-") && it.name.endsWith(".json") }
        assertEquals("应该正好多出一份报告", 1, made.size)
        val json = JSONObject(made[0].readText())
        val s = json.getJSONObject("summary")
        assertEquals(5, s.getInt("photos"))
        assertEquals(0, s.getInt("wrong"))
        assertTrue(s.getLong("median_ms") > 0 && s.getInt("peak_total_mb") > 0)
        assertNotNull(json.getJSONObject("device").getString("model"))
        assertEquals(2, json.getJSONArray("first").length())
        // 报告里要有钥匙和签名这一块（第 3 步加的）：钥匙放在哪里、每张签名用了多久、签完验得过
        val signing = json.getJSONObject("signing")
        assertFalse("自检里签名出错了：" + signing.optString("error"), signing.has("error"))
        assertTrue(signing.getString("ec_where") in setOf("STRONGBOX", "TEE", "KEYSTORE"))
        assertTrue(signing.getString("pq_where") in setOf("STRONGBOX", "TEE", "KEYSTORE", "WRAPPED", "NONE"))
        assertTrue(signing.getString("c2pa").isNotEmpty())
        assertTrue("没记下签名用了多久", s.getLong("sign_median_ms") > 0)
        val first = json.getJSONArray("first")
        for (i in 0 until first.length()) first.getJSONObject(i).let { assertTrue(it.getBoolean("signed_right")); assertTrue(it.getLong("sign_ms") > 0 && it.getInt("signed_bytes") > 0) }
    }

    private fun waitUntilStopped(seconds: Int) {
        val deadline = System.currentTimeMillis() + seconds * 1000
        while (SelfTestActivity.Run.running && System.currentTimeMillis() < deadline) Thread.sleep(200)
        assertTrue("$seconds 秒还没停下来", !SelfTestActivity.Run.running)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        Thread.sleep(300)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    /** 验收时发现的：跑到一半按返回，马上再打开，页面不能卡在“正在跑”。 */
    @Test fun leavingWhileRunning_stopsTheRun_andTheReopenedPageStillWorks() {
        val intent = Intent(context, SelfTestActivity::class.java).putExtra(SelfTestActivity.EXTRA_QUICK, true)
        val first = ActivityScenario.launch<SelfTestActivity>(intent)
        first.onActivity { it.findViewById<View>(R.id.ocam_selftest_start).performClick() }
        assertTrue(SelfTestActivity.Run.running)
        Thread.sleep(3000)
        first.onActivity { it.finish() }                                // 相当于按返回
        ActivityScenario.launch<SelfTestActivity>(intent).use { second ->
            waitUntilStopped(60)
            second.onActivity { a ->
                val button = a.findViewById<TextView>(R.id.ocam_selftest_start)
                assertTrue(button.isEnabled)
                assertEquals(a.getString(R.string.ocam_selftest_again), button.text.toString())
                assertEquals(View.GONE, a.findViewById<View>(R.id.ocam_selftest_progress_card).visibility)
                assertEquals(a.getString(R.string.ocam_selftest_stopped), a.findViewById<TextView>(R.id.ocam_selftest_verdict).text.toString())
                button.performClick()                                   // 新页面上再开始一次
            }
            assertTrue(SelfTestActivity.Run.running)
            Thread.sleep(2000)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            second.onActivity { a ->
                val button = a.findViewById<TextView>(R.id.ocam_selftest_start)
                assertEquals(View.VISIBLE, a.findViewById<View>(R.id.ocam_selftest_progress_card).visibility)
                assertEquals(a.getString(R.string.ocam_selftest_stop), button.text.toString())
                button.performClick()                                   // 点“停下”：马上有反应，而且不能再点
                assertEquals(a.getString(R.string.ocam_selftest_stopping), button.text.toString())
                assertTrue(!button.isEnabled)
            }
            waitUntilStopped(60)
            second.onActivity { a -> assertTrue(a.findViewById<View>(R.id.ocam_selftest_start).isEnabled) }
        }
        first.close()
    }

    /** 复验时发现的：同时有两个自检页时，关掉后开的那个，不能把先开的那个的自检停掉，先开的那个也不能卡在旧的画面上。 */
    @Test fun twoPages_closingOneKeepsTheRun_theOtherFollowsIt_andTheLastOneLeavingStopsIt() {
        val inst = InstrumentationRegistry.getInstrumentation()
        fun separate() = Intent(context, SelfTestActivity::class.java).putExtra(SelfTestActivity.EXTRA_QUICK, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val a = inst.startActivitySync(separate()) as SelfTestActivity
        inst.runOnMainSync { a.findViewById<View>(R.id.ocam_selftest_start).performClick() }
        assertTrue(SelfTestActivity.Run.running)
        inst.runOnMainSync { a.startActivity(Intent(a, SelfTestActivity::class.java)) }        // 页面在最上面时，在同一个任务里再打开它：回到同一页，不新开（清单里的 singleTop）
        Thread.sleep(1500)
        inst.waitForIdleSync()
        assertEquals("页面已经在最上面，再打开却新开了一个", 1, SelfTestActivity.Run.pages.get())
        // 中间隔着别的页面时才开得出第二个（以后“安全”页和桌面图标并存就会这样）。这里用测试库自带的空白页垫在中间
        context.startActivity(Intent().setClassName(inst.context.packageName, "androidx.test.core.app.InstrumentationActivityInvoker\$EmptyActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(1500)
        inst.waitForIdleSync()
        val b = inst.startActivitySync(separate()) as SelfTestActivity
        assertNotSame(a, b)
        assertEquals(2, SelfTestActivity.Run.pages.get())
        Thread.sleep(1500)
        inst.runOnMainSync { b.finish() }
        Thread.sleep(1500)
        inst.waitForIdleSync()
        assertEquals(1, SelfTestActivity.Run.pages.get())
        assertTrue("关掉后开的那一页，把先开的那一页的自检停掉了", SelfTestActivity.Run.running && !SelfTestActivity.Run.stopping)
        context.startActivity(Intent(context, SelfTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))       // 回到先开的那一页
        Thread.sleep(1000)
        inst.waitForIdleSync()
        assertEquals("再打开应该回到原来那一页，不是新开一个", 1, SelfTestActivity.Run.pages.get())
        inst.runOnMainSync {
            val button = a.findViewById<TextView>(R.id.ocam_selftest_start)
            assertEquals(a.getString(R.string.ocam_selftest_stop), button.text.toString())
            button.performClick()
            assertEquals(a.getString(R.string.ocam_selftest_stopping), button.text.toString())
        }
        waitUntilStopped(60)
        inst.runOnMainSync {                                            // 先开的那一页跟上了：不再显示“停下”
            val button = a.findViewById<TextView>(R.id.ocam_selftest_start)
            assertTrue(button.isEnabled)
            assertEquals(a.getString(R.string.ocam_selftest_again), button.text.toString())
            assertEquals(View.GONE, a.findViewById<View>(R.id.ocam_selftest_progress_card).visibility)
        }
        Thread.sleep(800)                                               // 过了“连点”的那一小段时间
        inst.runOnMainSync { a.findViewById<View>(R.id.ocam_selftest_start).performClick() }
        assertTrue(SelfTestActivity.Run.running)
        inst.runOnMainSync { a.finish() }                               // 最后一页离开：停
        waitUntilStopped(60)
        assertEquals(0, SelfTestActivity.Run.pages.get())
    }

    /** 第三轮复验发现的：页面看不见的时候状态变了，回来要马上换成新的，不能停在旧画面上（那时再点会悄悄开新一轮）。 */
    @Test fun comingBackAfterTheRunEndedBehindAnotherPage_showsTheNewState() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val a = inst.startActivitySync(Intent(context, SelfTestActivity::class.java).putExtra(SelfTestActivity.EXTRA_QUICK, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SelfTestActivity
        try {
            inst.runOnMainSync { a.findViewById<View>(R.id.ocam_selftest_start).performClick() }
            assertTrue(SelfTestActivity.Run.running)
            context.startActivity(Intent().setClassName(inst.context.packageName, "androidx.test.core.app.InstrumentationActivityInvoker\$EmptyActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val covered = System.currentTimeMillis() + 10_000
            while (SelfTestActivity.Run.listeners.isNotEmpty() && System.currentTimeMillis() < covered) Thread.sleep(100)
            assertEquals("页面被盖住以后，它的监听应该摘掉", 0, SelfTestActivity.Run.listeners.size)
            assertEquals(1, SelfTestActivity.Run.pages.get())           // 只是看不见，页面还在，所以自检不停
            assertTrue(SelfTestActivity.Run.running && !SelfTestActivity.Run.stopping)
            SelfTestActivity.Run.cancel()                               // 页面看不见的这段时间里，自检结束了
            waitUntilStopped(60)
            inst.runOnMainSync { assertEquals(a.getString(R.string.ocam_selftest_stop), a.findViewById<TextView>(R.id.ocam_selftest_start).text.toString()) }     // 没人通知它，画面还是旧的
            context.startActivity(Intent(context, SelfTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))       // 回到这一页
            val back = System.currentTimeMillis() + 10_000
            while (SelfTestActivity.Run.listeners.isEmpty() && System.currentTimeMillis() < back) Thread.sleep(100)
            inst.waitForIdleSync()
            assertEquals(1, SelfTestActivity.Run.listeners.size)
            assertEquals(1, SelfTestActivity.Run.pages.get())
            inst.runOnMainSync {
                val button = a.findViewById<TextView>(R.id.ocam_selftest_start)
                assertEquals(a.getString(R.string.ocam_selftest_again), button.text.toString())
                assertEquals(View.GONE, a.findViewById<View>(R.id.ocam_selftest_progress_card).visibility)
                assertEquals(a.getString(R.string.ocam_selftest_stopped), a.findViewById<TextView>(R.id.ocam_selftest_verdict).text.toString())
            }
        } finally {
            inst.runOnMainSync { a.finish() }
            waitUntilStopped(60)
        }
    }

    @Test fun tappingStartTwiceInARow_startsOnce_andDoesNotStop() {
        val intent = Intent(context, SelfTestActivity::class.java).putExtra(SelfTestActivity.EXTRA_QUICK, true)
        ActivityScenario.launch<SelfTestActivity>(intent).use { scenario ->
            scenario.onActivity { a ->
                val button = a.findViewById<TextView>(R.id.ocam_selftest_start)
                button.performClick(); button.performClick()
                assertTrue(SelfTestActivity.Run.running && !SelfTestActivity.Run.stopping)
                assertEquals(a.getString(R.string.ocam_selftest_stop), button.text.toString())
            }
            Thread.sleep(800)
            scenario.onActivity { a -> a.findViewById<View>(R.id.ocam_selftest_start).performClick() }
            waitUntilStopped(60)
        }
    }

    @Test fun drawingASample_stopsAtTheNextRow_whenToldTo() {
        var asked = 0
        try {
            SelfTestActivity.Run.samplePhoto(1, 4080, 3060) { ++asked > 100 }      // 画到第 101 行时叫停
            throw AssertionError("应该停下")
        } catch (e: SelfTest.Cancelled) { /* 对 */ }
        assertEquals("叫停以后还在画", 101, asked)
        assertTrue(SelfTestActivity.Run.samplePhoto(1, 64, 48).size > 100)          // 不叫停就画完
    }

    @Test fun stoppingWhileASampleIsBeingDrawn_doesNotWaitForTheWholeSample() {
        ActivityScenario.launch(SelfTestActivity::class.java).use { scenario ->
            scenario.onActivity { a -> a.findViewById<View>(R.id.ocam_selftest_start).performClick() }
            while (SelfTestActivity.Run.running && SelfTestActivity.Run.sampleRows == 0) Thread.sleep(5)
            SelfTestActivity.Run.cancel()                               // 第 1 张样张刚开始画
            waitUntilStopped(60)
            assertTrue("点了停下，这张样张还是画完了：${SelfTestActivity.Run.sampleRows} 行", SelfTestActivity.Run.sampleRows in 1 until 3060)      // 一张样张 3060 行
        }
    }

    @Test fun verdict_saysWhyItFailed() {
        fun summary(wrong: Int, pass: Boolean, thermal: Int) = JSONObject().put("wrong", wrong).put("pass", pass).put("thermal_max", thermal)
        ActivityScenario.launch(SelfTestActivity::class.java).use { scenario ->
            scenario.onActivity { a ->
                assertEquals(R.string.ocam_selftest_verdict_ok, a.verdict(summary(0, true, 0)))
                assertEquals(R.string.ocam_selftest_verdict_wrong, a.verdict(summary(1, false, 0)))
                assertEquals(R.string.ocam_selftest_verdict_no_thermal, a.verdict(summary(0, false, -1)))       // 读不到温控：不能说“达标”，也不说“太慢”
                assertEquals(R.string.ocam_selftest_verdict_slow, a.verdict(summary(0, false, 4)))
            }
        }
    }
}
