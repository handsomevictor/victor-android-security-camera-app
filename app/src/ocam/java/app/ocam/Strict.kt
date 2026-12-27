package app.ocam

import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import android.os.strictmode.Violation
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * 调试版里盯着主线程（F25 第 1 条）：我们的代码在主线程上读写磁盘或者联网，一碰就崩溃，早点发现。
 * 上游自己的代码在主线程上读设置，那不归我们管：一次违规算谁的，看调用栈里离出事的地方最近的那一层是谁的代码。
 * 试用版和正式版不装这个。
 */
object Strict {
    /** 一次违规：是哪一种，调用栈里属于这个 App 的那几层（最近的在前）。 */
    class Seen(val kind: String, val frames: List<String>) {
        /** 离出事的地方最近的那一层。 */
        val nearest: String get() = frames.first()
        override fun toString() = "$kind：${frames.take(4).joinToString(" ← ")}"
    }

    /** 记下来的违规，只记“最近的一层是我们的代码”的。模拟器测试看这张表。 */
    @JvmField val seen = CopyOnWriteArrayList<Seen>()

    /** 平时一碰就崩溃。模拟器测试里改成只记不崩，测完统一看（不然一条测试会带倒整轮）。 */
    @JvmField @Volatile var crash = true

    private const val OURS = "app.ocam."
    private const val UPSTREAM = "app.grapheneos."

    fun install() {
        val inline = Executor { it.run() }
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().penaltyListener(inline) { v -> report(v) }.build()
        )
    }

    private fun report(v: Violation) {
        val frames = v.stackTrace.filter { it.className.startsWith(OURS) || it.className.startsWith(UPSTREAM) }.map { "${it.className}.${it.methodName}:${it.lineNumber}" }
        if (frames.isEmpty() || !frames.first().startsWith(OURS)) return
        val one = Seen(v.javaClass.simpleName, frames.take(8))
        seen.add(one)
        if (crash) Handler(Looper.getMainLooper()).post { throw IllegalStateException("主线程上做了重活。$one", v) }
    }
}
