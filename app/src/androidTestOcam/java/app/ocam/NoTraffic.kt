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
    private var packets = 0L
    private var received = 0L

    override fun starting(description: Description) {
        val uid = Process.myUid()
        before = TrafficStats.getUidTxBytes(uid); packets = TrafficStats.getUidTxPackets(uid); received = TrafficStats.getUidRxBytes(uid)
    }

    override fun succeeded(description: Description) {
        val uid = Process.myUid()
        val now = TrafficStats.getUidTxBytes(uid)
        // 不过的时候把包数和收到的字节数也写出来：是几个空包，还是真的在和谁说话，一看就知道
        assertEquals("${description.methodName}：这个 App 往外发了数据（发了 ${TrafficStats.getUidTxPackets(uid) - packets} 个包，收到 ${TrafficStats.getUidRxBytes(uid) - received} 字节）", before, now)
    }
}
