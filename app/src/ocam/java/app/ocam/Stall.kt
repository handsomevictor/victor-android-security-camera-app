package app.ocam

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * 只在试用版里：主线程超过 [LIMIT] 毫秒没空，就每隔 [EVERY] 毫秒记一次它正在干什么（一串类名、方法名、行号），直到它有空。
 *
 * 为什么要它：F25 的掉帧只能在手机上量，手机上又只读得到这个 App 自己的日志和 `files/reports/` 里的文件
 * （`tools/phone.py log`、`report`），接不了分析工具。量出来卡了，要知道卡在哪一行，只能自己记。
 * 记的只有代码位置和毫秒数，没有照片、位置、名字、号码、密钥。正式版和调试版都不开。
 */
object Stall {
    private const val LIMIT = 32L                            // 120 Hz 的四帧。再短的就不算卡了
    private const val EVERY = 25L                            // 卡住期间每隔这么久看一眼
    private const val KEEP = 3_000_000L                       // 文件最多留这么大，满了就重新开始
    @Volatile private var seen = 0L
    @Volatile private var file: File? = null
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "ocam-note").apply { isDaemon = true } }

    /** 往同一个文件里记一笔“什么时候发生了什么”（换模式、预览出来了、设了一次变焦用了多久）。没开探针时什么都不做。 */
    fun note(text: String) {
        val f = file ?: return
        val at = SystemClock.uptimeMillis()
        writer.execute { try { f.appendText("note $at $text\n") } catch (e: java.io.IOException) { /* 记不下来就算了 */ } }
    }

    fun install(context: Context) {
        val main = Looper.getMainLooper()
        val handler = Handler(main)
        val out = context.getExternalFilesDir("reports")?.let { File(it, "stall.txt") }
        file = out
        note("start")
        Thread({
            var n = 0
            while (true) {
                val sent = SystemClock.uptimeMillis()
                handler.post { seen = sent }
                try { Thread.sleep(LIMIT) } catch (e: InterruptedException) { return@Thread }
                var shots = 0
                while (seen != sent && shots < 80) {         // 还没轮到：主线程被占着。隔一会儿看一眼它在哪
                    val stack = main.thread.stackTrace.take(30).joinToString(" < ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                    val line = "stall ${++n} @$sent +${SystemClock.uptimeMillis() - sent} ms: $stack"
                    Log.w("ocam", line.take(3500))
                    try {
                        if (out != null) { if (out.length() > KEEP) out.delete(); out.appendText(line + "\n") }
                    } catch (e: java.io.IOException) { /* 记不下来就只留日志 */ }
                    shots++
                    try { Thread.sleep(EVERY) } catch (e: InterruptedException) { return@Thread }
                }
            }
        }, "ocam-stall").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }
}
