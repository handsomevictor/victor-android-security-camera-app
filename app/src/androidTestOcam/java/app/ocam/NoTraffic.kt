package app.ocam

import android.net.TrafficStats
import android.os.Process
import org.junit.Assert.assertEquals
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/**
 * F7-3：一条测试从头到尾，这个 App 一个字节都没往外发。挂在把功能走一遍的那些测试上。
 * 系统数的是这个 App 的用户号（uid）发出去的字节，测试代码和 App 在同一个进程里，也算在内。
 */
class NoTraffic : TestWatcher() {
    private var before = 0L

    override fun starting(description: Description) { before = TrafficStats.getUidTxBytes(Process.myUid()) }

    override fun succeeded(description: Description) {
        val now = TrafficStats.getUidTxBytes(Process.myUid())
        assertEquals("${description.methodName}：这个 App 往外发了数据", before, now)
    }
}
