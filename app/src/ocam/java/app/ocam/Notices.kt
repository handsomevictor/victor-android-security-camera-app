package app.ocam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import app.grapheneos.camera.R
import app.grapheneos.camera.ui.activities.MainActivity

/**
 * 系统通知。整个 App 只发两种（F21 第 2 条）：有照片没保护成功（这里）；每周检查发现文件被改过（第 5 步做）。
 * 通知里只写张数，不写文件名、位置、原因：锁屏上别人也看得到。
 */
object Notices {
    const val UNPROTECTED_CHANNEL = "ocam-unprotected"
    const val UNPROTECTED_ID = 7102
    private const val COUNT = "ocam.count"

    /**
     * 有一张照片没保护成功：它按相机拍的原样进了相册。通知栏里那一条还没被划掉时，张数接着往上加。
     * 用户没给通知权限时系统不显示，缩略图角上的感叹号照样有。哪个线程上叫都行。
     */
    fun unprotected(app: Context) {
        try {
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(UNPROTECTED_CHANNEL, app.getString(R.string.ocam_unprotected_channel), NotificationManager.IMPORTANCE_DEFAULT))
            val n = 1 + (manager.activeNotifications.firstOrNull { it.id == UNPROTECTED_ID }?.notification?.extras?.getInt(COUNT, 0) ?: 0)
            val open = PendingIntent.getActivity(app, 0,
                Intent(app, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val text = app.resources.getQuantityString(R.plurals.ocam_unprotected_text, n)
            manager.notify(UNPROTECTED_ID, Notification.Builder(app, UNPROTECTED_CHANNEL)
                .setSmallIcon(R.drawable.ocam_ic_work)
                .setContentTitle(app.resources.getQuantityString(R.plurals.ocam_unprotected_title, n, n))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setNumber(n)
                .addExtras(Bundle().apply { putInt(COUNT, n) })
                .build())
        } catch (e: RuntimeException) { /* 通知发不出去不影响照片：照片已经在相册里，缩略图上也标着 */ }
    }
}
