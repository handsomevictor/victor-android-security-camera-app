package app.ocam

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import app.grapheneos.camera.CapturedItem
import app.grapheneos.camera.ITEM_TYPE_IMAGE
import app.grapheneos.camera.capturer.ImageSaver
import app.grapheneos.camera.ui.activities.CaptureActivity
import app.grapheneos.camera.ui.activities.MainActivity
import app.grapheneos.camera.ui.activities.SecureMainActivity
import app.ocam.pipeline.Engine
import app.ocam.pipeline.Row
import app.ocam.ui.Chrome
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

    /** 进程启动时登记一次（从 StageProvider.onCreate，比上游的 App.onCreate 早）。 */
    fun install(context: Context) {
        val app = context.applicationContext as Application
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, state: Bundle?) { if (a is MainActivity) screens.add(a) }
            override fun onActivityPostCreated(a: Activity, state: Bundle?) { if (a is MainActivity) try { Chrome.attach(a) } catch (e: RuntimeException) { /* 样子接不上，相机照样能用 */ } }
            override fun onActivityDestroyed(a: Activity) { screens.remove(a) }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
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
