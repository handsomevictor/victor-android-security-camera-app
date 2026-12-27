package app.ocam

import app.ocam.Fixtures.prop
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** F25 第 2 条：后台处理给界面让路。用假的钟和假的“睡”，不真的等。 */
class BusyTest {
    private var time = 10_000L
    private val naps = ArrayList<Long>()
    /** 每睡一觉以后发生的事：第几毫秒时手指抬起来、之类。 */
    private var during: (Long) -> Unit = {}

    @Before fun fake() {
        time = 10_000; naps.clear(); during = {}
        Busy.touching = false; Busy.recording = false; Busy.asked = 0
        Busy.clock = { -1_000_000L }; Busy.shutter()                     // Busy 是全程序一份的：上一条测试按过的快门，算成很久以前的事
        Busy.clock = { time }
        Busy.sleep = { ms -> naps.add(ms); time += ms; during(time) }
        time += 5_000                                                    // 离上一次按快门很久了
    }

    @After fun real() {
        Busy.touching = false; Busy.recording = false
        Busy.clock = { System.nanoTime() / 1_000_000 }
        Busy.sleep = { Thread.sleep(it) }
    }

    @Test fun whenNothingIsHappening_itDoesNotWait() {
        assertFalse(Busy.now())
        assertEquals(0L, Busy.giveWay())
        assertEquals(emptyList<Long>(), naps)
        assertEquals("问了一次", 1, Busy.asked)
    }

    @Test fun whileAFingerIsDown_itWaits_andGoesOnAsSoonAsTheFingerLifts() {
        Busy.touching = true
        val start = time
        during = { now -> if (now - start >= 300) Busy.touching = false }
        assertEquals(300L, Busy.giveWay())
        assertTrue("一小觉一小觉地睡，手指一抬马上知道", naps.all { it == 20L })
    }

    @Test fun aFingerThatNeverLifts_doesNotStopThePhotoForever() {
        Busy.touching = true
        val waited = Busy.giveWay()
        assertTrue("最多等 ${Busy.AT_MOST} 毫秒，等了 $waited", waited in Busy.AT_MOST until Busy.AT_MOST + 20)
        // 一张照片 16 块：最坏的情况也有个头
        var total = waited
        repeat(15) { total += Busy.giveWay() }
        assertTrue("16 块一共多等了 $total 毫秒", total <= 16 * (Busy.AT_MOST + 20))
    }

    @Test fun rightAfterTheShutter_itWaitsForTheScreenToReact_andNoLonger() {
        Busy.shutter()
        assertTrue(Busy.now())
        val waited = Busy.giveWay()
        assertTrue("按快门以后让 ${Busy.AFTER_SHUTTER} 毫秒，等了 $waited", waited in Busy.AFTER_SHUTTER until Busy.AFTER_SHUTTER + 20)
        assertEquals("过了就不再等", 0L, Busy.giveWay())
    }

    @Test fun whileRecording_itSlowsDownButKeepsGoing() {
        Busy.recording = true
        assertEquals(Busy.WHILE_RECORDING, Busy.giveWay())
        assertEquals("歇一下，不是一直等到录完", listOf(Busy.WHILE_RECORDING), naps)
        // 录像时又按了快门（边录边拍）：照按快门的规矩等
        naps.clear(); Busy.shutter()
        assertTrue(Busy.giveWay() >= Busy.AFTER_SHUTTER)
    }

    /** 随便什么时候按下、抬起、按快门、开始和停止录像：每次都有上限；没到上限就回来的，回来那一刻界面一定不忙。 */
    @Test fun whateverTheUserDoes_theWaitIsBounded_andItOnlyReturnsEarlyWhenTheScreenIsFree() = prop {
        checkAll(300, Arb.list(Arb.int(0..3), 0..30), Arb.list(Arb.int(1..400), 30..30), Arb.boolean(), Arb.boolean()) { what, gaps, touching, recording ->
            fake()
            Busy.touching = touching; Busy.recording = recording
            var k = 0
            var next = time + gaps[0]
            during = { now ->
                while (k < what.size && now >= next) {
                    when (what[k]) { 0 -> Busy.touching = true; 1 -> Busy.touching = false; 2 -> Busy.shutter(); 3 -> Busy.recording = !Busy.recording }
                    k++; next += gaps[k % gaps.size]
                }
            }
            repeat(16) {
                val wasRecording = Busy.recording
                val waited = Busy.giveWay()
                assertTrue("等了 $waited 毫秒", waited < Busy.AT_MOST + 20)
                if (waited < Busy.AT_MOST && !(wasRecording && waited == Busy.WHILE_RECORDING)) assertFalse("界面还忙着就回来了（等了 $waited）", Busy.now())
            }
            assertEquals(16, Busy.asked)
        }
    }
}
