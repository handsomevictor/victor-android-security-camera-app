package app.ocam

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import app.grapheneos.camera.CapturedItem
import app.grapheneos.camera.ITEM_TYPE_IMAGE
import app.grapheneos.camera.capturer.ImageSaver
import app.grapheneos.camera.ui.activities.CaptureActivity
import app.grapheneos.camera.ui.activities.InAppGallery
import app.grapheneos.camera.ui.activities.MainActivity
import app.grapheneos.camera.ui.activities.SecureMainActivity
import app.ocam.pipeline.Engine
import app.ocam.pipeline.Row
import app.ocam.ui.Chrome
import app.grapheneos.camera.BuildConfig
import app.grapheneos.camera.ui.activities.MoreSettings
import app.ocam.ui.MorePage
import app.ocam.ui.PhotoSlide
import app.ocam.ui.WelcomeActivity
import java.util.Collections
import java.util.WeakHashMap

/**
 * 上游的代码里插的那几行，调的都是这里（PLAN.md 6.1）。每个函数都不能让上游出错：自己这边出了事，就退回上游原来的做法。
 */
object Hooks {
    /** 现在开着的相机界面。照片处理完时要告诉它们：缩略图指着的地址换了。 */
    private val screens: MutableSet<MainActivity> = Collections.newSetFromMap(WeakHashMap())

    /**
     * 接口 1（capturer/ImageSaver.kt 的 obtainOutputUri 第一行）：刚拍的照片先放进我们的暂存目录，处理好了再进相册。
     * 返回 null 时上游照原样做。别的 App 调相机拍的（CaptureActivity）不保护，原样返回（F1 第 3 条）。
     */
    @JvmStatic fun photoUri(saver: ImageSaver): Uri? = try {
        if (saver.imageCapturer.mActivity is CaptureActivity) null else Engine.get(saver.appContext).shoot(saver)
    } catch (e: RuntimeException) { null }

    /**
     * 接口 5（CapturedItems.kt 的 list() 开头）：还在处理的照片也要出现在 App 自己的相册里（F2 第 7 条）。
     * 它们还不在系统相册里，上游列不到，这里补上。
     */
    @JvmStatic fun addPending(ctx: Context, list: ArrayList<CapturedItem>) {
        try {
            val engine = Engine.get(ctx)
            for (id in engine.stage.ready()) list.add(CapturedItem(ITEM_TYPE_IMAGE, id, Engine.uri(ctx, id)))
        } catch (e: RuntimeException) { /* 列不出来就不列：照片还在暂存里，处理完会进相册 */ }
    }

    /**
     * 第一次打开时出不出用户须知。只有测试会把它关掉（androidTestOcam 的 TestSetup）：
     * 上游自带的测试也是照“从桌面图标打开”的样子开相机的，不关的话每一条都会被须知挡住。
     */
    @JvmField @Volatile var welcome = true

    /** 从进程启动到画出第一帧、到相机画面出来，各用了多少毫秒。0 是还没到。只在进程里第一次打开相机时量。 */
    @Volatile @JvmField var firstFrameMs = 0L
    @Volatile @JvmField var previewMs = 0L
    private var timing = false

    /**
     * F25-6 要在手机上量冷启动。手机上只读得到这个 App 自己的日志，所以自己记：试用版和调试版各写一行，只有毫秒数。正式版不写。
     * 从进程启动算起，比“手指点图标”晚几十毫秒（系统起进程之前的那一段），几次之间比较、和目标比都够用。
     */
    private fun timeStart(a: MainActivity) {
        if (timing) return
        timing = true
        val born = android.os.Process.getStartUptimeMillis()
        val say = BuildConfig.BUILD_TYPE != "release"
        try {
            android.view.Choreographer.getInstance().postFrameCallback {
                firstFrameMs = android.os.SystemClock.uptimeMillis() - born
                if (say) android.util.Log.i("ocam", "start: first frame $firstFrameMs ms")
            }
            a.previewView.previewStreamState.observe(a) { state ->
                Stall.note("preview $state")
                if (previewMs == 0L && state == androidx.camera.view.PreviewView.StreamState.STREAMING) {
                    previewMs = android.os.SystemClock.uptimeMillis() - born
                    if (say) android.util.Log.i("ocam", "start: preview $previewMs ms")
                }
            }
        } catch (e: RuntimeException) { /* 量不了就不量，相机照样能用 */ }
    }

    /** 进程启动时登记一次（从 StageProvider.onCreate，比上游的 App.onCreate 早）。 */
    fun install(context: Context) {
        val app = context.applicationContext as Application
        if (BuildConfig.DEBUG) Strict.install()
        if (BuildConfig.BUILD_TYPE == "trial") Stall.install(app)
        Prefs.warm(app)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            // 第一次从桌面图标打开：先出用户须知（F19）。这个相机界面不往下走了，须知点完再重新打开一个
            override fun onActivityPreCreated(a: Activity, state: Bundle?) {
                try {
                    if (welcome && state == null && WelcomeActivity.wanted(a, Prefs(a))) {
                        a.startActivity(Intent(a, WelcomeActivity::class.java))
                        a.finish()
                        a.overridePendingTransition(0, 0)
                    }
                } catch (e: RuntimeException) { /* 须知出不来，相机照样能用；下次再出 */ }
            }
            override fun onActivityCreated(a: Activity, state: Bundle?) { if (a is MainActivity) screens.add(a) }
            override fun onActivityPostCreated(a: Activity, state: Bundle?) {
                if (a.isFinishing) return
                try {
                    if (a is MainActivity) Chrome.attach(a)
                    if (a is MoreSettings) MorePage.attach(a)
                    if (a is InAppGallery) PhotoSlide.attach(a)
                } catch (e: RuntimeException) { /* 样子接不上，相机照样能用 */ }
            }
            override fun onActivityDestroyed(a: Activity) { screens.remove(a) }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {
                if (a is MainActivity) { MorePage.back(a); timeStart(a) }
                if (a is MoreSettings) MorePage.resumed(a)
            }
            override fun onActivityPaused(a: Activity) { if (a is MainActivity) { Busy.touching = false; Busy.recording = false } }      // 离开相机：手指抬没抬、录像停没停，都不用再让路
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, out: Bundle) {}
        })
        Engine.get(app).listeners.add(Engine.Listener { id, row -> published(app, id, row) })
    }

    /** 一张照片进了相册（主线程）：开着的相机界面里，凡是还指着暂存地址的，换成相册里的地址。 */
    private fun published(app: Context, id: String, row: Row) {
        val from = Engine.uri(app, id)
        val to = Uri.parse(row.uri)
        for (a in screens.toList()) {
            try {
                val last = a.camConfig.lastCapturedItem
                if (last != null && last.uri == from) a.camConfig.replaceLastCapturedItem(CapturedItem(last.type, last.dateString, to), save = false)
                if (a is SecureMainActivity) {
                    val i = a.capturedItems.indexOfFirst { it.uri == from }
                    if (i >= 0) a.capturedItems[i] = CapturedItem(a.capturedItems[i].type, a.capturedItems[i].dateString, to)
                }
            } catch (e: RuntimeException) { /* 界面正在关：不管 */ }
        }
    }
}
