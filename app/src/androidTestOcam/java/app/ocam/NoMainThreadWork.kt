package app.ocam

import org.junit.Assert.assertEquals
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/**
 * F25-1：一条测试从头到尾，我们的代码没有在主线程上读写磁盘，也没有联网（调试版开着 StrictMode，见 [Strict]）。
 * 挂在把功能走一遍的那些测试上。测试自己在主线程上做的不算：看的是调用栈里最近的那一层是不是 App 的代码。
 */
class NoMainThreadWork : TestWatcher() {
    private fun fromATest(frame: String): Boolean {
        val cls = frame.substringBeforeLast('.').substringBefore('$')
        return cls.endsWith("Test") || cls.substringAfterLast('.') in setOf("TestSetup", "NoTraffic", "NoMainThreadWork", "Fixtures", "TestPhotos")
    }

    override fun starting(description: Description) { Strict.seen.clear() }

    override fun succeeded(description: Description) {
        val ours = Strict.seen.filterNot { fromATest(it.nearest) }.map { it.toString() }.distinct()
        assertEquals("${description.methodName}：我们的代码在主线程上做了重活", emptyList<String>(), ours)
    }
}
