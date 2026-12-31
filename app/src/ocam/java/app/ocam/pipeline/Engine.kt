package app.ocam.pipeline

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import app.grapheneos.camera.BuildConfig
import app.grapheneos.camera.CamConfig
import app.grapheneos.camera.IMAGE_NAME_PREFIX
import app.grapheneos.camera.capturer.ImageSaver
import app.ocam.Busy
import app.ocam.Notices
import app.ocam.mark.Embedder
import app.ocam.Prefs
import app.ocam.crypto.Keys
import app.ocam.crypto.hex
import app.ocam.library.SqlIndex
import app.ocam.mark.Model
import app.ocam.sign.C2pa
import app.ocam.sign.Clocks
import app.ocam.sign.Keychain
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * 后台处理在安卓上的那一半：把 [Stage]、[Pipeline]、[PhotoMaker] 和真的钥匙、网络、相册、索引接起来。整个 App 只有一个。
 * 处理都在一条线程上做，后台优先级，一次一张（F2 第 3 条）。
 */
class Engine private constructor(private val app: Context) {
    // 下面这几样第一次用到时才建：建它们要碰磁盘（找目录、建目录），而这个类是进程启动时在主线程上建的（F25 第 1 条）。
    // 第一个用到它们的是处理线程上的 start()。
    val stage by lazy { Stage(File(app.filesDir, DIR)) }
    val index by lazy { SqlIndex(app) }
    private val counter by lazy { Counter(stage.dir) }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "ocam-seal") }
    private var model: Model? = null
    private val modelHash: String by lazy {
        val md = MessageDigest.getInstance("SHA-256")
        app.assets.open("models/${Model.EMBED}").use { s -> val buf = ByteArray(1 shl 16); while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        md.digest().hex()
    }

    /** 收拾完上次留下的东西才能收新照片：不然会把相机正在写的那张当成“上次没写完的”删掉。 */
    private val recovered = java.util.concurrent.CountDownLatch(1)

    /** 一张照片处理完了：编号、它在相册里的地址、处理成什么样。在主线程上叫。 */
    fun interface Listener { fun done(id: String, row: Row) }
    val listeners = CopyOnWriteArrayList<Listener>()

    private fun net(): Model = model ?: Model.open(app.assets).also { model = it }

    private val maker by lazy { PhotoMaker(
        keys = { Keys.derive(Keychain.ring(app).current()) },
        signing = { Keychain.vault(app).identity().let { id -> Signing(id.fingerprint, id.keyNo) { core, commitments, time, work -> C2pa.sign(id, core, commitments, time, work) } } },
        embed = { net().embedder.let { e -> Embedder { y, msg -> Busy.giveWay(); e.embed(y, msg) } } },      // 每一块之前看一眼界面忙不忙（F25 第 2 条）
        extract = { net().extractor }, model = { modelHash },
        work = File(app.cacheDir, "seal"), appVersion = BuildConfig.VERSION_NAME)
        .also { m ->
            // 调试版：哪一步出的错，在日志里留下异常的类名和代码位置。异常里的文字不记：可能带着路径和照片里的内容
            if (BuildConfig.DEBUG) m.trace = { e -> android.util.Log.w("ocam", e.javaClass.name + e.stackTrace.take(8).joinToString("") { "\n  at " + it.className + "." + it.methodName + ":" + it.lineNumber }) }
        } }

    private val album by lazy { MediaAlbum(app) }
    private val pipeline by lazy { Pipeline(stage, maker, album, index, at = ::crashAt, done = ::published).also { it.trace = maker.trace } }

    /** 进程启动时做一次：收拾上次留下的，有没处理完的就接着做。在处理线程上跑，不占主线程。 */
    private fun start() = worker.execute {
        try {
            stage.recover()
            try { album.mend { name -> index.get(name)?.let { it.uri to it.sha256 } } } catch (e: Exception) { /* 补不了不耽误别的：下次启动再补 */ }
            // 不让上游在拍完以后清掉 EXIF（PLAN.md 6.2）：曝光、ISO 这几项要留给白名单挑。上游“更多设置”里的这一项在我们的界面里藏掉了
            val commons = app.getSharedPreferences(CamConfig.COMMON_SHARED_PREFS_NAME, Context.MODE_PRIVATE)
            if (commons.getBoolean(CamConfig.SettingValues.Key.REMOVE_EXIF_AFTER_CAPTURE, true)) commons.edit().putBoolean(CamConfig.SettingValues.Key.REMOVE_EXIF_AFTER_CAPTURE, false).apply()
        } finally { recovered.countDown() }
        if (!diedOfCrash()) pipeline.forgive()
        try { Keychain.vault(app).identity(); Keychain.ring(app).current() } catch (e: Exception) { /* 钥匙出了问题：拍照时照 F2 的表处理，钥匙页会说明 */ }
        if (stage.ready().isNotEmpty()) kick()
    }

    /** 开机以后叫一次（[BootReceiver]）：等收拾完上次留下的，暂存里还有没处理的就接着做。重复叫没有关系。 */
    fun resume() {
        recovered.await()
        if (stage.ready().isNotEmpty()) kick()
    }

    /** 上一次进程是不是崩溃死的。查不到就当成不是。 */
    private fun diedOfCrash(): Boolean = try {
        val last = app.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 1).firstOrNull()?.reason
        last == ApplicationExitInfo.REASON_CRASH || last == ApplicationExitInfo.REASON_CRASH_NATIVE || last == ApplicationExitInfo.REASON_ANR
    } catch (e: RuntimeException) { false }

    /**
     * 接口 1：相机要一个地方放刚拍的 JPEG。记下这一刻的拍摄信息和设置，返回暂存目录里的地址。
     * 返回 null 表示这张不经过我们（空间不够、暂存出了错），上游照原样直接存进相册，标“未保护”。
     * 在上游写文件的线程上叫，不在主线程。
     */
    fun shoot(saver: ImageSaver): Uri? = open(saver.captureTime, saver.imageFileFormat, saver.storageLocation, saver.imageCaptureMetadata.location,
        try { saver.imageCapturer.mActivity.camConfig } catch (e: RuntimeException) { null })

    /** [shoot] 做的事。单独列出来，测试不用真的相机也能送一张照片进来。 */
    fun open(taken: Date, format: String, storage: String, where: Location?, cam: CamConfig?): Uri? {
        Busy.shutter()
        val id = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(taken)                      // 和上游文件名里的那一段一样
        val name = IMAGE_NAME_PREFIX + id + format
        try {
            recovered.await()
            if (stage.dir.usableSpace < minFree) { bare(name, taken.time, "space"); return null }
            val prefs = Prefs(app)
            val meta = JSONObject().put("name", name).put("taken", taken.time).put("storage", storage).put("state", Pipeline.STAGED)
            meta.put("time", Clocks.statement(app, taken.toInstant(), ZoneId.systemDefault()).let {
                JSONObject().put("phone", it.phone).put("phone_auto", it.phoneAuto).put("os_network", it.osNetwork ?: JSONObject.NULL).put("gnss", it.gnss ?: JSONObject.NULL)
            })
            meta.put("recipe", JSONObject().put("sign", prefs.sign).put("watermark", prefs.watermark).put("restore", prefs.restore))
            val location = where.takeIf { prefs.item("place") }
            meta.put("fields", Fields.of(prefs, location, cam))
            if (location != null && location.latitude in -90.0..90.0 && location.longitude in -180.0..180.0) meta.put("mark_place", JSONObject().put("lat", location.latitude).put("lon", location.longitude))
            // 编号：每把签名钥匙从 1 开始（F2 第 2 条）。钥匙拿不到时记在“没有钥匙”名下，照片照 F2 的表处理
            val me = try { Keychain.vault(app).identity() } catch (e: Exception) { null }
            val key = me?.fingerprint ?: ""
            meta.put("key", key).put("key_no", me?.keyNo ?: 0).put("no", counter.next(key, index.maxNo(key)))
            if (!stage.create(id, meta)) return null
            return uri(app, id)
        } catch (e: Exception) {
            stage.remove(id)
            bare(name, taken.time, "stage:" + e.javaClass.simpleName)
            return null
        }
    }

    /** 没经过我们、上游直接存进相册的照片：在索引里记一行“未保护”。地址以后按文件名找。 */
    private fun bare(name: String, taken: Long, why: String) {
        try { index.put(Row("", name, "", 0, 0, "", taken, null, Kept.UNPROTECTED, false, null, why)) } catch (e: Exception) { /* 空间不够时索引也可能写不进去 */ }
        Notices.unprotected(app)
    }

    /** 相机写完了一张（关掉了文件，或者上游来“取消 pending”）：落盘，开始处理。重复叫没关系。 */
    fun written(id: String): Boolean {
        val ok = try { stage.finish(id, trust = true) } catch (e: java.io.IOException) { false }
        if (ok) kick()
        return ok
    }

    /**
     * 让后台开始处理。三样一起：
     * - 这个进程自己马上做（处理线程上排一个任务）。进程活着，照片就一定会被处理，不靠下面两样。
     * - 前台服务：让系统在 App 切走以后也先别回收这个进程（F2 第 6 条）。App 已经在后台时系统不让起，那就不起。
     * - WorkManager：进程被杀、重启手机以后，由系统把 App 叫起来接着做。已经排着一个就不再排（KEEP）：
     *   连拍时每张都换一个新的，会把正在跑的那个取消掉，白折腾。
     */
    fun kick() {
        if (paused) return
        try {
            WorkManager.getInstance(app).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SealWorker>().setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build())
        } catch (e: RuntimeException) { /* 排不上也还有这个进程自己和下次启动 */ }
        try { app.startForegroundService(Intent(app, SealService::class.java)) } catch (e: RuntimeException) { /* App 在后台时不让起 */ }
        if (queued.compareAndSet(false, true)) worker.execute {
            queued.set(false)
            try { work() } catch (e: Exception) { /* 没做完的留在暂存里，下次接着做 */ }
        }
    }
    private val queued = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 在处理线程上：把能处理的都处理掉，返回还剩几张要以后再试。 */
    private fun work(): Int = try { if (paused) stage.ready().size else pipeline.drain() } finally { model?.close(); model = null }      // 两个网络占内存，做完就放掉

    /** 只有测试才用：先别处理，让照片停在“处理中”。改回 false 以后要自己叫一次 [kick]。 */
    @Volatile var paused = false

    /** 暂存所在的盘剩得比这个少就不收。能改是为了测试：不用真的把盘写满。 */
    @Volatile var minFree = MIN_FREE

    /** 把能处理的都处理掉，等它做完。返回还剩几张要以后再试。不能在主线程上叫。 */
    fun drain(): Int = worker.submit(Callable { work() }).get()

    /** 等着处理的有几张（缩略图角上的数字，F1 第 2 条）。 */
    fun waiting(): Int = stage.all().size

    private fun published(id: String, row: Row) {
        // 上游记着“最后拍的一张”的地址，还是暂存里的那个：换成相册里的
        val from = uri(app, id).toString()
        val commons = app.getSharedPreferences(CamConfig.COMMON_SHARED_PREFS_NAME, Context.MODE_PRIVATE)
        if (commons.getString(CamConfig.SettingValues.Key.LAST_CAPTURED_ITEM_URI, null) == from) commons.edit().putString(CamConfig.SettingValues.Key.LAST_CAPTURED_ITEM_URI, row.uri).apply()
        if (row.kept == Kept.UNPROTECTED) Notices.unprotected(app)       // F2 的表：没保护成功，原图进了相册，告诉用户一声
        main.post { for (l in listeners) l.done(id, row) }
    }

    /** 只有调试版才有：`files/crash-at` 里写着第几步，做完那一步就把自己杀掉（F2-2 的测试用）。 */
    private fun crashAt(step: Int) {
        if (!BuildConfig.DEBUG) return
        android.util.Log.i("ocam", "step $step done")                   // 只有第几步，没有照片的任何信息。测试脚本靠它看“还在往前做”
        val f = File(app.filesDir, "crash-at")
        if (!f.exists() || f.readText().trim().toIntOrNull() != step) return
        f.delete()
        android.util.Log.i("ocam", "crash-at $step")                    // 测试脚本靠这一行分清：是照这里写的自己杀的，还是系统杀的
        Process.killProcess(Process.myPid())
    }

    companion object {
        const val DIR = "stage"
        const val WORK = "ocam-seal"

        /** 暂存目录所在的盘至少要剩这么多才收：一张照片要放原图、成品、签名时的临时文件，再加相册里的那一份。 */
        const val MIN_FREE = 100L shl 20

        @Volatile private var one: Engine? = null

        fun get(context: Context): Engine = one ?: synchronized(this) { one ?: Engine(context.applicationContext).also { one = it; it.start() } }

        fun authority(context: Context) = context.packageName + ".stage"
        fun uri(context: Context, id: String): Uri = Uri.Builder().scheme("content").authority(authority(context)).appendPath("p").appendPath(id).build()

        /** 暂存目录里的地址 -> 编号。不是我们的地址返回 null。 */
        fun id(context: Context, uri: Uri): String? = uri.takeIf { it.scheme == "content" && it.authority == authority(context) && it.pathSegments.size == 2 && it.pathSegments[0] == "p" }
            ?.pathSegments?.get(1)?.takeIf(Stage.ID::matches)
    }
}
