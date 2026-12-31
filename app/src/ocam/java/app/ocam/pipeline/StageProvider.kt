package app.ocam.pipeline

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import app.ocam.Hooks
import java.io.FileNotFoundException

/**
 * 暂存目录对上游的门面（PLAN.md 第 6 节）。上游以为自己在往相册里写：拿到一个地址，打开，写，关，取消 pending，以后还会查它在不在、删它。
 * 这里把这几样都接住，文件其实落在 App 私有的暂存目录里。
 * 不对外（清单里 exported 是 false），也不给别的 App 临时授权：还没处理的原图不能从这里分享出去。
 */
class StageProvider : ContentProvider() {
    private val closer by lazy { Handler(HandlerThread("ocam-stage").apply { start() }.looper) }
    private fun engine() = Engine.get(context!!)
    private fun id(uri: Uri): String? = Engine.id(context!!, uri)

    /** 进程一启动就会走到这里，比上游的 App.onCreate 还早。只做登记，重活在后台线程上。 */
    override fun onCreate(): Boolean {
        Hooks.install(context!!)
        return true
    }

    override fun getType(uri: Uri): String? = if (id(uri) != null) MediaAlbum.MIME else null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val id = id(uri) ?: throw FileNotFoundException("不是暂存里的地址")
        val stage = engine().stage
        if (stage.read(id) == null) throw FileNotFoundException("没有这张")
        if ('w' !in mode) {
            val f = stage.jpg(id).takeIf { it.exists() } ?: throw FileNotFoundException("还没写完")
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        if (stage.jpg(id).exists()) throw FileNotFoundException("这张已经写完了，不能再改")
        val flags = ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
        // 相机关掉文件的那一刻：落盘，开始处理。出错关的（e 不是 null）不算写完，等上游来删
        return ParcelFileDescriptor.open(stage.part(id), flags, closer) { e -> if (e == null) engine().written(id) }
    }

    /** 上游写完以后来“取消 pending”。对我们来说就是又一次“写完了”的通知。 */
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        val id = id(uri) ?: return 0
        if (values == null || values.size() != 1 || values.getAsInteger(MediaStore.MediaColumns.IS_PENDING) != 0) return 0
        return if (engine().written(id)) 1 else 0
    }

    /** 上游写到一半出了错，或者用户在相册里删掉一张还在处理的。 */
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val id = id(uri) ?: return 0
        val stage = engine().stage
        if (stage.read(id) == null && !stage.meta(id).exists()) return 0
        stage.remove(id)
        return 1
    }

    /** 这张在不在。在就给一行，上游要哪几列给哪几列，不认识的列是空的。 */
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val columns = projection ?: arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
        val out = MatrixCursor(columns, 1)
        val id = id(uri) ?: return out
        val stage = engine().stage
        val meta = stage.read(id) ?: return out
        val file = stage.jpg(id).takeIf { it.exists() } ?: stage.part(id)
        val taken = meta.optLong("taken", 0)
        out.addRow(columns.map { c ->
            when (c) {
                MediaStore.MediaColumns._ID, DocumentsContract.Document.COLUMN_DOCUMENT_ID -> id
                MediaStore.MediaColumns.DISPLAY_NAME -> meta.optString("name")
                MediaStore.MediaColumns.SIZE -> file.length()
                MediaStore.MediaColumns.MIME_TYPE -> MediaAlbum.MIME
                MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.DATE_MODIFIED -> taken / 1000
                MediaStore.MediaColumns.DATE_TAKEN, DocumentsContract.Document.COLUMN_LAST_MODIFIED -> taken
                MediaStore.MediaColumns.IS_PENDING -> 1
                else -> null
            }
        })
        return out
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("暂存里的照片只能由相机拍进来")
}
