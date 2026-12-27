package app.ocam.ui

import app.ocam.crypto.Keys
import app.ocam.mark.Lap
import app.ocam.mark.Embedder
import app.ocam.mark.Extractor
import app.ocam.mark.Mark128
import app.ocam.mark.Model
import app.ocam.mark.Photo
import app.ocam.mark.Segments
import java.security.SecureRandom
import org.json.JSONArray
import org.json.JSONObject

// 自检（F20）的逻辑，不碰安卓的接口，所以在电脑上也能测。页面在 SelfTestActivity。
// 报告里只有：机型和系统版本、每一步的时间、温控、内存、钥匙放在哪一类地方、系统有没有网络时间和卫星时间。
// 没有照片、位置、名字、IMEI、密钥，也没有指纹和证书。

/** 自检要问这台设备的几件事。 */
interface Probe {
    /** 机型、系统版本、安全补丁日期这一类，名字 -> 值。只能是 [SelfTest.DEVICE_KEYS] 里的名字。 */
    fun device(): Map<String, String>

    /** 温控状态，0（正常）到 6；读不到返回 -1。3 是“严重”，系统已经在降速。 */
    fun thermal(): Int

    /** 现在占的内存，MB：native、Java、总共（PSS）。 */
    fun memory(): IntArray

    /** 钥匙和时间的情况，名字 -> 值。只能是 [SelfTest.SIGNING_KEYS] 里的名字。 */
    fun signing(): Map<String, String> = emptyMap()

    /** 给一张成品签名（两个签名），验证通过才返回；core 是签名前的成品。这台设备上签不了就抛异常。返回 null 表示这次自检不测签名。 */
    fun sign(core: ByteArray, commitments: List<String>): ByteArray? = null
}

/** clock 返回纳秒，只有测试才换：用假的钟，结论就不看跑测试的那台电脑快不快。 */
class SelfTest(embed: Embedder, extract: Extractor, private val probe: Probe, private val sample: (Int) -> ByteArray, private val clock: () -> Long = System::nanoTime,
               private val progress: (done: Int, total: Int, lastMs: Long) -> Unit = { _, _, _ -> }) {
    constructor(model: Model, probe: Probe, sample: (Int) -> ByteArray, clock: () -> Long = System::nanoTime, progress: (done: Int, total: Int, lastMs: Long) -> Unit = { _, _, _ -> }) :
        this(model.embedder, model.extractor, probe, sample, clock, progress)

    @Volatile private var stop = false

    /** 两个网络外面各包一层：每一块过网络之前都看一眼要不要停。时间几乎都花在这上面（写 16 块，读 16 块），所以点了“停下”不用等整张处理完。 */
    private val embedder = Embedder { y, m -> if (stop) throw Cancelled(); embed.embed(y, m) }
    private val extractor = Extractor { rgb -> if (stop) throw Cancelled(); extract.extract(rgb) }

    /** 让正在跑的自检尽快停下。 */
    fun cancel() { stop = true }

    class Cancelled : Exception()

    /** 先处理 first 张，每一步分别计时，并且还原、读水印核对；再连续处理 then 张，看时间和温控的变化。返回报告。 */
    fun run(first: Int = 5, then: Int = 20): JSONObject {
        require(first in 1..20 && then in 0..100) { "张数不对" }
        val device = probe.device()
        require(DEVICE_KEYS.containsAll(device.keys)) { "报告里不能有这一项" }
        val signing = probe.signing()
        require(SIGNING_KEYS.containsAll(signing.keys)) { "报告里不能有这一项" }
        // 自检用的临时密钥：现生成，不保存，跑完就没有了
        val k = Keys.derive(ByteArray(16).also(SecureRandom()::nextBytes))
        val peak = IntArray(3)
        val watch = Thread {
            try {
                while (true) { probe.memory().forEachIndexed { i, v -> if (v > peak[i]) peak[i] = v }; Thread.sleep(250) }
            } catch (e: InterruptedException) { /* 跑完了 */ }
        }.apply { isDaemon = true; start() }
        try {
            progress(0, first + then, 0)
            val photos = (0 until first).map { if (stop) throw Cancelled(); sample(it) }
            val detailed = JSONArray()
            val all = ArrayList<Long>()
            val signs = ArrayList<Long>()
            var wrong = 0
            val startThermal = probe.thermal()
            for (i in 0 until first) {
                if (stop) throw Cancelled()
                val jpg = photos[i]
                val steps = JSONObject()
                var t = clock()
                val t0 = t
                val lap = Lap { name -> val now = clock(); steps.put(name, (now - t) / 1_000_000); t = now }
                val out = Photo.protect(jpg, k, Mark128.pack(k, Mark128.EPOCH + i, null, null, 0, i), emptyMap(), embedder, lap = lap)
                val total = (clock() - t0) / 1_000_000
                t = clock()
                val back = Photo.restore(out.final, k)
                val restoreMs = (clock() - t) / 1_000_000
                t = clock()
                val mark = Photo.read(out.final, k, extractor)
                val readMs = (clock() - t) / 1_000_000
                t = clock()
                val signed = probe.sign(out.final, out.record.commitments)
                val signMs = (clock() - t) / 1_000_000
                val signedRight = signed == null || Segments.stripC2pa(signed).contentEquals(out.final)      // 签名不能动照片的内容
                if (signed != null) signs += signMs
                val good = back.same && back.original.contentEquals(out.original) && mark?.no == i && signedRight
                if (!good) wrong++
                all += total
                detailed.put(JSONObject().put("steps_ms", steps).put("total_ms", total).put("restore_ms", restoreMs).put("read_ms", readMs)
                    .put("restored_same", back.same).put("mark_read", mark?.no == i).put("input_bytes", jpg.size).put("final_bytes", out.final.size).put("thermal", probe.thermal())
                    .put("sign_ms", if (signed == null) JSONObject.NULL else signMs).put("signed_bytes", signed?.size ?: JSONObject.NULL).put("signed_right", if (signed == null) JSONObject.NULL else signedRight))
                progress(i + 1, first + then, total)
            }
            val run = JSONArray()
            val heat = JSONArray()
            var hottest = maxOf(startThermal, probe.thermal())
            for (i in 0 until then) {
                if (stop) throw Cancelled()
                val t0 = clock()
                Photo.protect(photos[i % first], k, Mark128.pack(k, Mark128.EPOCH + first + i, null, null, 0, first + i), emptyMap(), embedder)
                val total = (clock() - t0) / 1_000_000
                val th = probe.thermal()
                hottest = maxOf(hottest, th)
                all += total; run.put(total); heat.put(th)
                progress(first + i + 1, first + then, total)
            }
            val sorted = all.sorted()
            val median = sorted[sorted.size / 2].let { if (sorted.size % 2 == 0) (it + sorted[sorted.size / 2 - 1]) / 2 else it }
            val signMedian = signs.sorted().let { if (it.isEmpty()) 0L else it[it.size / 2] }
            return JSONObject().put("report", "selftest").put("format", 1)
                .put("device", JSONObject(device))
                .put("signing", JSONObject(signing))
                .put("settings", JSONObject().put("strength", Photo.STRENGTH.toDouble()).put("cells", Photo.GRID * Photo.GRID).put("threads", Model.MAX_THREADS).put("model", Model.EMBED))
                .put("first", detailed)
                .put("consecutive", JSONObject().put("total_ms", run).put("thermal", heat))
                .put("summary", JSONObject().put("photos", all.size).put("median_ms", median).put("sign_median_ms", if (signs.isEmpty()) JSONObject.NULL else signMedian).put("min_ms", sorted.first()).put("max_ms", sorted.last()).put("wrong", wrong)
                    .put("thermal_start", startThermal).put("thermal_max", hottest)
                    .put("peak_native_mb", peak[0]).put("peak_java_mb", peak[1]).put("peak_total_mb", peak[2])
                    .put("pass", wrong == 0 && median + signMedian <= LIMIT_MS && hottest in 0 until SEVERE))      // 处理加签名一起算；温控读不到（-1）不能算达标
                .put("not_yet", JSONArray(listOf("每个镜头输出的 JPEG（第 4 步）")))
        } finally {
            watch.interrupt()
        }
    }

    companion object {
        const val LIMIT_MS = 10_000L                                    // PLAN.md 第 2 步：处理一张的中位时间不超过 10 秒
        const val SEVERE = 3                                            // PowerManager.THERMAL_STATUS_SEVERE
        val DEVICE_KEYS = setOf("maker", "model", "soc", "android", "sdk", "patch", "cores", "abi", "app", "build")
        /** 两把签名钥匙各放在哪一类地方、各有几张出生证明、第二把没进钥匙库的原因；系统有没有网络时间、卫星时间，自动对时开着没有；C2PA 库的版本；出错时是哪一类错。 */
        val SIGNING_KEYS = setOf("ec_where", "pq_where", "pq_note", "ec_birth_certs", "pq_birth_certs", "network_time", "gnss_time", "auto_time", "c2pa", "error")
    }
}
