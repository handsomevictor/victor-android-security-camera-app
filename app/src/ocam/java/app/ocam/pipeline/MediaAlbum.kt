package app.ocam.pipeline

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import app.grapheneos.camera.CamConfig
import app.grapheneos.camera.capturer.DEFAULT_MEDIA_STORE_CAPTURE_PATH
import app.ocam.crypto.hex
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * 真的相册（F2 第 5、8 条）。默认是系统相册的 DCIM/Camera，和上游存的地方一样；用户在上游的设置里选了别的文件夹，就存到那里。
 * 那个文件夹用不了了（被删了、权限收回了），存回系统相册：照片不能因为这个留在暂存里出不来。
 */
class MediaAlbum(context: Context) : Album {
    private val resolver: ContentResolver = context.applicationContext.contentResolver

    override fun publish(name: String, storage: String, file: File, sha256: String): String {
        if (storage.isNotEmpty()) {
            try {
                return toFolder(Uri.parse(storage), name, file, sha256).toString()
            } catch (e: SecurityException) { /* 权限收回了 */ } catch (e: IllegalArgumentException) { /* 文件夹不在了 */ } catch (e: java.io.FileNotFoundException) { /* 同上 */ } catch (e: UnsupportedOperationException) { /* 那个存储不让这样写 */ }
        }
        return try { toMediaStore(name, file, sha256).toString() } catch (e: RuntimeException) { throw IOException("相册写不了", e) }       // 相册自己出错时抛的多半不是 IOException；一律当成“以后再试”
    }

    override fun remove(uri: String) {
        val u = Uri.parse(uri)
        try {
            if (u.authority == MediaStore.AUTHORITY) resolver.delete(u, null, null) else DocumentsContract.deleteDocument(resolver, u)
        } catch (e: Exception) { /* 本来就不在了，或者没权限：不管 */ }
    }

    /**
     * 断电以后补一步，进程启动时叫一次。我们是先把照片写进相册、取消 pending，再记索引、删暂存；可是“取消 pending”记在系统相册自己的库里，
     * 它什么时候落盘我们管不了。照片刚进相册就断电，开机后会看到：索引里这张已经做完，系统那边却退回成 pending。
     * pending 的别的 App 都看不到，放一周系统还会删掉。所以对索引里已经做完的照片：
     * 内容还在而且对得上的，把 pending 取消掉；文件已经不在那个位置的（改名落了盘、登记没落盘，系统开机时把文件重新登记了一遍），把这条空的登记删掉。
     * 别的情况一律不动。[done] 按文件名查索引，返回 (地址, SHA-256)，索引里没有就返回 null。返回补了几条。
     */
    fun mend(done: (String) -> Pair<String, String>?): Int {
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) return 0      // 存储还没挂上时读不到文件，不能当成“文件不在了”
        val collection = CamConfig.imageCollectionUri
        val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY) }
        val left = ArrayList<Pair<Uri, String>>()
        try {
            resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH), args, null)?.use { c ->
                while (c.moveToNext()) if (c.getString(2).orEmpty().trimEnd('/') == DEFAULT_MEDIA_STORE_CAPTURE_PATH) left += Uri.withAppendedPath(collection, c.getLong(0).toString()) to c.getString(1).orEmpty()
            }
        } catch (e: RuntimeException) { return 0 }
        var mended = 0
        for ((uri, shown) in left) {
            val (at, sha256) = done(shown.replace(PENDING_PREFIX, "")) ?: continue
            if (at != uri.toString()) continue
            try {
                val same = try { (resolver.openInputStream(uri) ?: continue).use { hash(it) == sha256 } } catch (e: java.io.FileNotFoundException) { null }
                if (same == true) { if (resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1) mended++ }
                else if (same == null) { resolver.delete(uri, null, null); mended++ }
            } catch (e: IOException) { /* 读不了：不动，下次再看 */ } catch (e: RuntimeException) { /* 相册自己出错：同上 */ }
        }
        return mended
    }

    private fun toMediaStore(name: String, file: File, sha256: String): Uri {
        val collection = CamConfig.imageCollectionUri
        // 上次留下的同名的：写完了而且内容对的就用它；写到一半的（pending）、内容不对的删掉
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DISPLAY_NAME} = ? OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(name, "%-$name"))        // pending 的文件在盘上叫 .pending-时间-名字，有的系统版本列里也是这个名字
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        val old = ArrayList<Pair<Uri, Boolean>>()
        resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.RELATIVE_PATH), args, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(2).orEmpty().trimEnd('/') == DEFAULT_MEDIA_STORE_CAPTURE_PATH) old += Uri.withAppendedPath(collection, c.getLong(0).toString()) to (c.getInt(1) != 0)
        }
        var have: Uri? = null
        for ((uri, pending) in old) {
            if (have == null && !pending && same(uri, sha256)) have = uri else resolver.delete(uri, null, null)
        }
        have?.let { return it }

        val uri = resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, DEFAULT_MEDIA_STORE_CAPTURE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw IOException("相册里建不了文件")
        try {
            write(uri, file)
            if (!same(uri, sha256)) throw IOException("写进相册的和成品不一样")
            if (resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) != 1) throw IOException("取消不了 pending")
            return uri
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (e2: Exception) { /* 下次重做时再清 */ }
            throw e
        }
    }

    /** 用户选的文件夹（Storage Access Framework）。它没有 pending：靠“同名的先核对内容，不对就删掉重写”保证只有一份。 */
    private fun toFolder(tree: Uri, name: String, file: File, sha256: String): Uri {
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId)
        var have: Uri? = null
        val old = ArrayList<Uri>()
        resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name) old += DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
        }
        for (uri in old) if (have == null && same(uri, sha256)) have = uri else DocumentsContract.deleteDocument(resolver, uri)
        have?.let { return it }

        val uri = DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, treeId), MIME, name) ?: throw java.io.FileNotFoundException("文件夹里建不了文件")
        try {
            write(uri, file)
            if (!same(uri, sha256)) throw IOException("写进文件夹的和成品不一样")
            return uri
        } catch (e: Exception) {
            try { DocumentsContract.deleteDocument(resolver, uri) } catch (e2: Exception) { /* 下次重做时再清 */ }
            throw if (e is IOException && e !is java.io.FileNotFoundException) e else IOException("文件夹写不了", e)      // 已经开始写了才出的错：不改存到相册，以后再试
        }
    }

    private fun write(uri: Uri, file: File) {
        (resolver.openFileDescriptor(uri, "w") ?: throw IOException("打不开")).use { pfd ->
            FileOutputStream(pfd.fileDescriptor).use { out ->
                file.inputStream().use { it.copyTo(out, 1 shl 16) }
                out.fd.sync()
            }
        }
    }

    private fun same(uri: Uri, sha256: String): Boolean = try {
        (resolver.openInputStream(uri) ?: return false).use { hash(it) == sha256 }
    } catch (e: IOException) { false } catch (e: SecurityException) { false }

    private fun hash(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        return md.digest().hex()
    }

    companion object {
        const val MIME = "image/jpeg"
        private val PENDING_PREFIX = Regex("^\\.pending-\\d+-")      // pending 的文件在盘上叫 .pending-时间-名字，有的系统版本列里也是这个名字
    }
}
