package app.ocam.ui

import android.content.Intent
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grapheneos.camera.R
import app.grapheneos.camera.ScreenAwakeRule
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 自检页（F20-1）：点“开始”，跑得完，写出报告；报告里每张都能还原、能读水印。用小图、少跑几张，流程和正式的一样。 */
@RunWith(AndroidJUnit4::class)
class SelfTestOnDeviceTest {
    @get:Rule val screenAwake = ScreenAwakeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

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
    }
}
