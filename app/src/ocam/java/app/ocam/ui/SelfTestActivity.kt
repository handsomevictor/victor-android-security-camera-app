package app.ocam.ui

import app.ocam.sign.C2pa
import app.ocam.sign.Clocks
import app.ocam.sign.Keychain
import org.contentauth.c2pa.C2PA
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.grapheneos.camera.BuildConfig
import app.grapheneos.camera.R
import app.grapheneos.camera.databinding.OcamSelftestBinding
import app.ocam.mark.Model
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import org.json.JSONObject

/**
 * 自检页（F20）。点“开始”，用程序画的样张把整套处理跑 25 遍，写一份报告到这个 App 自己的文件夹（reports/）。
 * 跑的过程放在 [Run] 里，页面重建（比如切换深浅色）不会打断它。
 */
class SelfTestActivity : AppCompatActivity() {
    private lateinit var ui: OcamSelftestBinding
    private val main = Handler(Looper.getMainLooper())
    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val file = Run.report
        if (uri != null && file != null) {
            val ok = runCatching { contentResolver.openOutputStream(uri)!!.use { it.write(file.readBytes()) } }.isSuccess
            ui.ocamSelftestPath.text = getString(if (ok) R.string.ocam_selftest_saved else R.string.ocam_selftest_not_saved)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        Run.pages.incrementAndGet(); counted = true
        ui = OcamSelftestBinding.inflate(layoutInflater)
        setContentView(ui.root)
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, ui.root).apply { isAppearanceLightStatusBars = !night; isAppearanceLightNavigationBars = !night }      // 浅色底上用深色的状态栏图标
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { v, insets ->                  // 让开状态栏、导航条和刘海
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
        ui.ocamSelftestStart.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastTap < 700) return@setOnClickListener         // 连点两下不能变成“开了又停”
            lastTap = now
            if (Run.running) { Run.cancel(); show() } else start()      // 按下就有反应：马上变成“正在停下”
        }
        ui.ocamSelftestSave.setOnClickListener { Run.report?.let { saver.launch(it.name) } }
        show()
        if (BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_START, false) && state == null && !Run.running) start()
    }

    /**
     * 这一页自己的监听。同一时间可能不止一个页面（桌面图标点两次、从别处再进来），所以监听是一组，各管各的：
     * 看得见的时候挂上并刷新一次，看不见就摘掉。
     */
    private val listener: () -> Unit = { main.post { if (!isDestroyed) show() } }
    private var lastTap = 0L
    private var counted = false                                         // 这一页算没算进 Run.pages

    /** 这一页不在了。最后一页离开才叫停：不能把别的页面开的那一轮停掉。 */
    private fun leave(stop: Boolean) {
        if (!counted) return
        counted = false
        if (Run.pages.decrementAndGet() == 0 && stop) Run.cancel()
    }

    override fun onStart() {
        super.onStart()
        Run.listeners += listener
        show()                                                          // 回到前台时状态可能早就变了
    }

    override fun onPause() {
        if (isFinishing) leave(stop = true)                             // 按返回离开。放在 onPause：它一定比下一个页面的 onCreate 早
        super.onPause()
    }

    override fun onStop() {
        Run.listeners -= listener
        super.onStop()
    }

    override fun onDestroy() {
        leave(stop = isFinishing)                                       // 只是重建（比如切深浅色）不停
        super.onDestroy()
    }

    private fun start() {
        val quick = BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_QUICK, false)
        Run.start(applicationContext, if (quick) 2048 to 1536 else 4080 to 3060, if (quick) 2 to 3 else 5 to 20)
        show()
    }

    private fun show() {
        window.setFlags(if (Run.running) WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else 0, WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ui.ocamSelftestStart.isEnabled = !Run.stopping                  // 正在停下的时候不能点：那时点下去会被当成“开始”
        ui.ocamSelftestStart.alpha = if (Run.stopping) .5f else 1f
        ui.ocamSelftestStart.setText(if (Run.stopping) R.string.ocam_selftest_stopping else if (Run.running) R.string.ocam_selftest_stop else if (Run.result != null || Run.error != null) R.string.ocam_selftest_again else R.string.ocam_selftest_start)
        ui.ocamSelftestStart.backgroundTintList = ColorStateList.valueOf(getColor(if (Run.running) R.color.ocam_button_secondary else R.color.ocam_jade))
        ui.ocamSelftestStart.setTextColor(getColor(if (Run.running) R.color.ocam_text else R.color.ocam_on_jade))
        ui.ocamSelftestProgressCard.visibility = if (Run.running) View.VISIBLE else View.GONE
        if (Run.running) {
            ui.ocamSelftestProgress.isIndeterminate = Run.done == 0
            ui.ocamSelftestProgress.max = Run.total
            ui.ocamSelftestProgress.setProgressCompat(Run.done, true)
            ui.ocamSelftestProgressText.text = if (!Run.drawn) getString(R.string.ocam_selftest_preparing) else getString(R.string.ocam_selftest_progress, minOf(Run.done + 1, Run.total), Run.total)
            ui.ocamSelftestProgressDetail.text = if (Run.done == 0) "" else getString(R.string.ocam_selftest_last, seconds(Run.lastMs))
            ui.ocamSelftestProgressDetail.visibility = if (Run.done == 0) View.GONE else View.VISIBLE       // 没有字的时候不留一行空白
        }
        val s = Run.result?.getJSONObject("summary")
        ui.ocamSelftestResultCard.visibility = if (s != null && !Run.running) View.VISIBLE else View.GONE
        ui.ocamSelftestSave.visibility = if (Run.report != null && !Run.running) View.VISIBLE else View.GONE
        ui.ocamSelftestVerdict.visibility = if (!Run.running && (s != null || Run.error != null)) View.VISIBLE else View.GONE
        ui.ocamSelftestPath.visibility = if (Run.report != null && !Run.running) View.VISIBLE else View.GONE
        if (Run.running) return
        if (s != null) {
            val heat = resources.getStringArray(R.array.ocam_thermal).getOrNull(s.getInt("thermal_max")) ?: getString(R.string.ocam_thermal_unknown)
            val wrong = s.getInt("wrong")
            val keys = Run.result!!.optJSONObject("signing")
            val signMs = if (s.isNull("sign_median_ms")) null else s.getLong("sign_median_ms")
            rows(*listOfNotNull(
                getString(R.string.ocam_selftest_result_time) to getString(R.string.ocam_selftest_result_time_value, seconds(s.getLong("median_ms")), seconds(s.getLong("min_ms")), seconds(s.getLong("max_ms"))),
                getString(R.string.ocam_selftest_result_heat) to heat,
                getString(R.string.ocam_selftest_result_memory) to getString(R.string.ocam_selftest_result_memory_value, s.getInt("peak_total_mb")),
                getString(R.string.ocam_selftest_result_check) to if (wrong == 0) getString(R.string.ocam_selftest_result_check_ok, Run.result!!.getJSONArray("first").length())
                else getString(R.string.ocam_selftest_result_check_bad, Run.result!!.getJSONArray("first").length(), wrong),
                signMs?.let { getString(R.string.ocam_selftest_result_sign) to getString(R.string.ocam_selftest_result_sign_value, it) },
                keys?.optString("ec_where")?.takeIf { it.isNotEmpty() }?.let { getString(R.string.ocam_selftest_result_key1) to getString(where(it)) },
                keys?.optString("pq_where")?.takeIf { it.isNotEmpty() }?.let { getString(R.string.ocam_selftest_result_key2) to getString(where(it)) }).toTypedArray())
            ui.ocamSelftestVerdict.setText(verdict(s))
            ui.ocamSelftestVerdict.setTextColor(getColor(if (s.getBoolean("pass")) R.color.ocam_text else R.color.ocam_warning))
            ui.ocamSelftestPath.text = Run.report?.let { getString(R.string.ocam_selftest_report_at, it.name) }
        } else if (Run.error != null) {
            ui.ocamSelftestVerdict.text = Run.error
            ui.ocamSelftestVerdict.setTextColor(getColor(R.color.ocam_warning))
        }
    }

    /** 钥匙放在哪里，给人看的说法。 */
    internal fun where(name: String): Int = when (name) {
        "STRONGBOX" -> R.string.ocam_key_strongbox
        "TEE" -> R.string.ocam_key_tee
        "KEYSTORE" -> R.string.ocam_key_keystore
        "WRAPPED" -> R.string.ocam_key_wrapped
        "NONE" -> R.string.ocam_key_none
        else -> R.string.ocam_key_unknown
    }

    private fun rows(vararg items: Pair<String, String>) {
        ui.ocamSelftestResult.removeAllViews()
        for ((name, value) in items) {
            val row = LayoutInflater.from(this).inflate(R.layout.ocam_selftest_row, ui.ocamSelftestResult, false)
            row.findViewById<TextView>(R.id.ocam_row_name).text = name
            row.findViewById<TextView>(R.id.ocam_row_value).text = value
            ui.ocamSelftestResult.addView(row)
        }
    }

    private fun seconds(ms: Long) = String.format(Locale.US, "%.1f", ms / 1000.0)

    /** 结论是哪一句。s 是报告里的 summary。 */
    internal fun verdict(s: JSONObject): Int =
        if (s.getInt("wrong") > 0) R.string.ocam_selftest_verdict_wrong
        else if (s.getBoolean("pass")) R.string.ocam_selftest_verdict_ok
        else if (s.getInt("thermal_max") < 0) R.string.ocam_selftest_verdict_no_thermal
        else R.string.ocam_selftest_verdict_slow

    /** 正在跑的那一次。整个 App 里同一时间只有一次。 */
    object Run {
        @Volatile var running = false; private set
        @Volatile var stopping = false; private set                     // 已经叫停，还在等手上这一步做完
        @Volatile var drawn = false; private set                        // 样张画完了，已经在处理第 1 张
        @Volatile var done = 0; private set
        @Volatile var total = 0; private set
        @Volatile var lastMs = 0L; private set
        @Volatile var result: JSONObject? = null; private set
        @Volatile var report: File? = null; private set
        @Volatile var error: String? = null; private set
        @Volatile var sampleRows = 0; private set                             // 这一轮画了多少行样张。只有测试看它：点了停下，样张有没有画到一半就停
        val listeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()
        val pages = java.util.concurrent.atomic.AtomicInteger()        // 现在有几个自检页（没关掉的）
        private fun changed() = listeners.forEach { it() }
        private var test: SelfTest? = null

        @Synchronized fun cancel() {
            if (!running) return
            stopping = true
            test?.cancel()
        }

        @Synchronized fun start(app: android.content.Context, size: Pair<Int, Int>, count: Pair<Int, Int>) {
            if (running) return
            running = true; drawn = false; sampleRows = 0; done = 0; total = count.first + count.second; result = null; report = null; error = null
            Thread({
                try {
                    Model.open(app.assets).use { model ->
                        val sample = { i: Int -> samplePhoto(i.toLong(), size.first, size.second) { sampleRows++; stopping }.also { if (i == count.first - 1) { drawn = true; changed() } } }
                        val t = SelfTest(model, probe(app), sample) { d, n, ms -> done = d; total = n; lastMs = ms; changed() }
                        synchronized(this) { test = t; if (stopping) t.cancel() }           // 还在装模型的时候就叫停了
                        val json = t.run(count.first, count.second)
                        val dir = File(app.getExternalFilesDir(null), "reports").apply { mkdirs() }
                        val file = File(dir, "selftest-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".json")
                        file.writeText(json.toString(2))
                        result = json; report = file
                    }
                } catch (e: SelfTest.Cancelled) {
                    error = app.getString(R.string.ocam_selftest_stopped)
                } catch (e: Throwable) {                                // 自检就是为了发现问题：出什么错都显示出来，不让 App 崩掉
                    error = app.getString(R.string.ocam_selftest_failed, e.javaClass.simpleName + (e.message?.let { "：$it" } ?: ""))
                } finally {
                    synchronized(this) { test = null; running = false; stopping = false }
                    changed()
                }
            }, "ocam-selftest").apply { priority = Thread.NORM_PRIORITY - 1 }.start()
        }

        private fun probe(app: android.content.Context) = object : Probe {
            private val power = app.getSystemService(PowerManager::class.java)
            override fun device() = mapOf("maker" to Build.MANUFACTURER, "model" to Build.MODEL, "soc" to Build.SOC_MODEL, "android" to Build.VERSION.RELEASE, "sdk" to Build.VERSION.SDK_INT.toString(),
                "patch" to Build.VERSION.SECURITY_PATCH, "cores" to Runtime.getRuntime().availableProcessors().toString(), "abi" to Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
                "app" to BuildConfig.VERSION_NAME, "build" to BuildConfig.BUILD_TYPE)
            override fun thermal() = power?.currentThermalStatus ?: -1

            // 钥匙用 App 真的那一套：第一次用时生成，以后拍照签名也是它。报告里只写放在哪一类地方，不写指纹和证书。
            override fun signing(): Map<String, String> = try {
                val me = Keychain.vault(app).identity()
                mapOf("ec_where" to me.ecWhere.name, "pq_where" to me.pqWhere.name, "pq_note" to (me.pqNote ?: ""),
                    "ec_birth_certs" to me.ecBirth.size.toString(), "pq_birth_certs" to me.pqBirth.size.toString(),
                    "network_time" to (Clocks.network() != null).toString(), "gnss_time" to (Clocks.gnss() != null).toString(),
                    "auto_time" to Clocks.statement(app).phoneAuto.toString(), "c2pa" to C2PA.version())
            } catch (e: Exception) {
                mapOf("error" to e.javaClass.simpleName)
            }

            override fun sign(core: ByteArray, commitments: List<String>): ByteArray =
                C2pa.sign(Keychain.vault(app).identity(), core, commitments, Clocks.statement(app), File(app.cacheDir, "selftest-sign"))
            override fun memory(): IntArray {
                val info = Debug.MemoryInfo().also(Debug::getMemoryInfo)
                val java = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
                return intArrayOf((Debug.getNativeHeapAllocatedSize() shr 20).toInt(), (java shr 20).toInt(), info.totalPss / 1024)
            }
        }

        /** 程序画的样张：粗的色块放大，加一点噪声，存成 JPEG。画法和测试里的 TestPhotos 一样，每个 seed 一张不同的。 */
        /** stop 每画一行问一次：一张 1200 万像素的样张要画一两秒（调试版冷启动更久），点了“停下”不能等它画完。 */
        fun samplePhoto(seed: Long, w: Int, h: Int, stop: () -> Boolean = { false }): ByteArray {
            val g = Random(seed)
            val gw = maxOf(2, w / 24); val gh = maxOf(2, h / 24)
            val small = Array(3) { FloatArray(gw * gh) { g.nextFloat() * 255 } }
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val line = IntArray(w)
                for (y in 0 until h) {
                    if (stop()) throw SelfTest.Cancelled()
                    val fy = (y + .5f) * gh / h - .5f; val y0 = fy.toInt().coerceIn(0, gh - 2); val ty = (fy - y0).coerceIn(0f, 1f)
                    for (x in 0 until w) {
                        val fx = (x + .5f) * gw / w - .5f; val x0 = fx.toInt().coerceIn(0, gw - 2); val tx = (fx - x0).coerceIn(0f, 1f)
                        val noise = g.nextInt(25) - 12
                        var rgb = 0xFF
                        for (c in 0 until 3) {
                            val s = small[c]
                            val v = (s[y0 * gw + x0] * (1 - tx) + s[y0 * gw + x0 + 1] * tx) * (1 - ty) + (s[(y0 + 1) * gw + x0] * (1 - tx) + s[(y0 + 1) * gw + x0 + 1] * tx) * ty
                            rgb = rgb shl 8 or (v.toInt() + noise).coerceIn(0, 255)
                        }
                        line[x] = rgb
                    }
                    bitmap.setPixels(line, 0, w, 0, y, w, 1)
                }
                return ByteArrayOutputStream(w * h / 4).also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
            } finally {
                bitmap.recycle()
            }
        }
    }

    companion object {
        // 这两个只在调试版里认：试用版的桌面图标是对外的入口，不能让别的 App 靠它悄悄开跑
        const val EXTRA_START = "start"                                 // 一打开就开始（测试用）
        const val EXTRA_QUICK = "quick"                                 // 小图、少跑几张（测试用）
    }
}
