package app.ocam.debug

import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import android.system.Os
import app.grapheneos.camera.CamConfig
import app.grapheneos.camera.util.removePendingFlagFromUri
import app.ocam.Prefs
import app.ocam.crypto.hex
import app.ocam.pipeline.Engine
import java.io.File
import java.security.MessageDigest
import java.util.Date
import org.json.JSONArray
import org.json.JSONObject

/**
 * 只有调试版才有。电脑上的测试脚本（tools/kill_test.py）通过它把照片送进后台处理、让处理在指定的一步之后把进程杀掉、把结果列出来。
 * 清单里要求发广播的一方有 DUMP 权限：只有连着电脑的调试命令行有，手机上别的 App 发不了。
 *
 *   INJECT   把 App 外部文件夹里 inject/ 下的 JPEG 按名字顺序当成刚拍的送进来；base 是第一张的拍摄时间（毫秒），一张比一张晚一秒
 *   CRASH_AT 写下 step：处理做完第 step 步就把进程杀掉（只管一次）
 *   DUMP     把索引、暂存里还有哪几张、相册里名字带 prefix 的照片，写进外部文件夹的 debug/state.json
 *   CLEAN    把名字带 prefix 的照片从相册和索引里删掉，暂存清空
 *   DEFAULTS “安全”页的设置全部回到默认（测试要从一样的起点开始）
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                when (intent.action) {
                    "app.ocam.debug.INJECT" -> inject(app, intent.getLongExtra("base", 1_925_000_000_000L))
                    "app.ocam.debug.CRASH_AT" -> File(app.filesDir, "crash-at").writeText(intent.getIntExtra("step", 0).toString())
                    "app.ocam.debug.DUMP" -> dump(app, intent.getStringExtra("prefix") ?: "IMG_2031")
                    "app.ocam.debug.CLEAN" -> clean(app, intent.getStringExtra("prefix") ?: "IMG_2031")
                    "app.ocam.debug.DEFAULTS" -> app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit().clear().commit()
                }
            } finally { pending.finish() }
        }.start()
    }

    /** 照上游 ImageSaver 的做法：要一个地址、打开、写、关、取消 pending。 */
    private fun inject(app: Context, base: Long) {
        val engine = Engine.get(app)
        val files = File(app.getExternalFilesDir(null), "inject").listFiles { f -> f.name.endsWith(".jpg") }.orEmpty().sortedBy { it.name }
        for ((i, f) in files.withIndex()) {
            val jpg = f.readBytes()
            val uri = engine.open(Date(base + i * 1000L), ".jpg", "", null, null) ?: continue
            app.contentResolver.openAssetFileDescriptor(uri, "w")!!.use { var off = 0; while (off != jpg.size) off += Os.write(it.fileDescriptor, jpg, off, jpg.size - off) }
            removePendingFlagFromUri(app.contentResolver, uri)
            android.util.Log.i("ocam", "inject ${i + 1}/${files.size}")       // 测试脚本没等到照片时，靠这一行分清是“没送进来”还是“送进来以后丢了”
        }
    }

    private fun matching(prefix: String) = Bundle().apply {
        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?")
        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("%$prefix%"))
        putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, MediaStore.MediaColumns._ID)
    }

    private fun dump(app: Context, prefix: String) {
        val engine = Engine.get(app)
        val album = JSONArray()
        app.contentResolver.query(CamConfig.imageCollectionUri, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.IS_PENDING), matching(prefix), null)?.use { c ->
            while (c.moveToNext()) {
                val uri = android.net.Uri.withAppendedPath(CamConfig.imageCollectionUri, c.getLong(0).toString())
                val hash = try { app.contentResolver.openInputStream(uri)!!.use { MessageDigest.getInstance("SHA-256").digest(it.readBytes()).hex() } } catch (e: java.io.IOException) { "" }
                album.put(JSONObject().put("name", c.getString(1)).put("pending", c.getInt(2)).put("uri", uri.toString()).put("sha256", hash))
            }
        }
        val index = JSONArray()
        for (r in engine.index.all()) if (prefix in r.name) index.put(JSONObject().put("name", r.name).put("uri", r.uri).put("sha256", r.sha256).put("no", r.no).put("kept", r.kept.name)
            .put("signed", r.signed).put("error", r.error ?: JSONObject.NULL).put("fingerprint", r.fingerprint))
        val out = File(app.getExternalFilesDir(null), "debug").apply { mkdirs() }
        File(out, "state.json.tmp").writeText(JSONObject().put("album", album).put("index", index).put("stage", JSONArray(engine.stage.all()))
            .put("stage_info", JSONArray(engine.stage.all().map { id -> engine.stage.read(id).let { m -> "$id:${m?.optString("state", "staged")}:tries=${m?.optInt("tries", 0)}:jpg=${engine.stage.jpg(id).exists()}" } }))
            .put("pid", android.os.Process.myPid()).toString())
        File(out, "state.json.tmp").renameTo(File(out, "state.json"))
    }

    private fun clean(app: Context, prefix: String) {
        val engine = Engine.get(app)
        for (id in engine.stage.all()) engine.stage.remove(id)
        File(app.filesDir, "crash-at").delete()
        for (r in engine.index.all()) if (prefix in r.name) engine.index.remove(r.name)
        app.contentResolver.delete(CamConfig.imageCollectionUri, matching(prefix))
        File(app.getExternalFilesDir(null), "debug/state.json").delete()
    }
}
