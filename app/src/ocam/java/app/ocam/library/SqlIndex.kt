package app.ocam.library

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.ocam.pipeline.Index
import app.ocam.pipeline.Kept
import app.ocam.pipeline.Row

/**
 * 索引（F14）：这部手机拍过的每张照片一行。不存位置和名字；水印编码是加密过的 16 个字节，没有恢复密钥读不出里面的东西。
 * 数据库在 App 的私有目录里，不进备份（res/xml/ocam_data_extraction_rules.xml）：里面的地址换了手机就不对了。
 * tsa 是时间戳状态、checked 是每周检查的状态，第 7、8 步才用，现在都是 0。
 */
class SqlIndex(context: Context, name: String? = FILE) : SQLiteOpenHelper(context.applicationContext, name, null, 1), Index {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE photos (name TEXT PRIMARY KEY NOT NULL, uri TEXT NOT NULL, sha256 TEXT NOT NULL, no INTEGER NOT NULL, key_no INTEGER NOT NULL, fingerprint TEXT NOT NULL, " +
                "taken INTEGER NOT NULL, mark TEXT, kept TEXT NOT NULL, signed INTEGER NOT NULL, readable INTEGER, error TEXT, tsa INTEGER NOT NULL DEFAULT 0, checked INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX photos_taken ON photos (taken)")
    }

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) { /* 现在只有第 1 版 */ }

    /** 同一个文件名再记一次，只改处理结果那几列；时间戳状态和检查状态留着。 */
    override fun put(row: Row) {
        writableDatabase.execSQL(
            "INSERT INTO photos (name, uri, sha256, no, key_no, fingerprint, taken, mark, kept, signed, readable, error) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(name) DO UPDATE SET uri = excluded.uri, sha256 = excluded.sha256, no = excluded.no, key_no = excluded.key_no, fingerprint = excluded.fingerprint, " +
                "taken = excluded.taken, mark = excluded.mark, kept = excluded.kept, signed = excluded.signed, readable = excluded.readable, error = excluded.error",
            arrayOf<Any?>(row.name, row.uri, row.sha256, row.no, row.keyNo, row.fingerprint, row.taken, row.mark, row.kept.name, if (row.signed) 1 else 0, row.readable?.let { if (it) 1 else 0 }, row.error))
    }

    override fun get(name: String): Row? = readableDatabase.rawQuery("SELECT $COLUMNS FROM photos WHERE name = ?", arrayOf(name)).use { if (it.moveToFirst()) row(it) else null }

    override fun all(): List<Row> = readableDatabase.rawQuery("SELECT $COLUMNS FROM photos ORDER BY taken, name", null).use { c -> ArrayList<Row>(c.count).also { while (c.moveToNext()) it += row(c) } }

    /** 照片不在了（用户删掉了），把它那一行拿掉。没有这一行返回 false。编号不回收：下一张的编号由 Counter 接着数。 */
    fun remove(name: String): Boolean = writableDatabase.delete("photos", "name = ?", arrayOf(name)) > 0

    /** 照片在相册里的地址 -> 那一行。缩略图和相册用它查一张照片保护得怎么样。 */
    fun byUri(uri: String): Row? = readableDatabase.rawQuery("SELECT $COLUMNS FROM photos WHERE uri = ?", arrayOf(uri)).use { if (it.moveToFirst()) row(it) else null }

    /** 这把签名钥匙用过的最大编号。编号文件坏了的时候，从它接着数，不会重号。 */
    fun maxNo(fingerprint: String): Int = readableDatabase.rawQuery("SELECT MAX(no) FROM photos WHERE fingerprint = ?", arrayOf(fingerprint)).use { if (it.moveToFirst() && !it.isNull(0)) it.getInt(0) else 0 }

    private fun row(c: Cursor) = Row(c.getString(1), c.getString(0), c.getString(2), c.getInt(3), c.getInt(4), c.getString(5), c.getLong(6), if (c.isNull(7)) null else c.getString(7),
        try { Kept.valueOf(c.getString(8)) } catch (e: IllegalArgumentException) { Kept.UNPROTECTED }, c.getInt(9) == 1, if (c.isNull(10)) null else c.getInt(10) == 1, if (c.isNull(11)) null else c.getString(11))

    companion object {
        const val FILE = "ocam-index.db"
        private const val COLUMNS = "name, uri, sha256, no, key_no, fingerprint, taken, mark, kept, signed, readable, error"
    }
}
