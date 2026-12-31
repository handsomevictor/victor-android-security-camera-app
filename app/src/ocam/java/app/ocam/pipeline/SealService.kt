package app.ocam.pipeline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.work.Worker
import androidx.work.WorkerParameters
import app.grapheneos.camera.R
import java.util.concurrent.ExecutionException

/**
 * 处理照片时的前台服务（F2 第 6 条）。类型是 shortService：系统给大约 3 分钟，够处理刚拍的几张。
 * 到时限就自己停下（不停会被系统判成没响应）；没做完的，进程还在就接着做，不在了由 [SealWorker] 做。
 */
class SealService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.ocam_work_channel), NotificationManager.IMPORTANCE_LOW))
        val notice = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ocam_ic_work).setContentTitle(getString(R.string.ocam_work_title)).setOngoing(true).build()
        try {
            startForeground(1, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
        } catch (e: RuntimeException) {                                 // App 已经退到后台，系统不让变成前台服务：交给 WorkManager
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val latest = startId
        Thread({
            try { Engine.get(this).drain() } catch (e: ExecutionException) { /* 没做完的下次接着做 */ } catch (e: InterruptedException) { /* 同上 */ }
            stopSelf(latest)                                             // 这期间又拍了新的，startId 变了，这一句不会把服务停掉
        }, "ocam-seal-wait").start()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) = stopSelf()

    companion object { const val CHANNEL = "ocam_work" }
}

/**
 * 开机（解锁）以后接着做（F2-3）。照片刚拍完手机就断电时，WorkManager 交给系统的那个任务可能还没存盘，
 * 开机后就没人来叫我们，照片会一直停在暂存里，直到用户下次打开相机（docs/LESSONS.md 第 103 条）。所以自己也听一下开机。
 * 不对外，只有系统发得进来。暂存里没有东西就什么都不做。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending: PendingResult? = goAsync()                          // 测试里直接叫这个函数时没有它
        Thread({
            try { Engine.get(context.applicationContext).resume() } catch (e: RuntimeException) { /* 下次打开相机时还会接着做 */ } finally { pending?.finish() }
        }, "ocam-boot").start()
    }
}

/** 前台服务没做完的（到时限、进程被杀、重启手机），由它接着做。不加网络条件。 */
class SealWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result = try {
        if (Engine.get(applicationContext).drain() == 0) Result.success() else Result.retry()
    } catch (e: ExecutionException) { Result.retry() } catch (e: InterruptedException) { Result.retry() }
}
