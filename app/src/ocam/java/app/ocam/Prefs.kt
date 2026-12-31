package app.ocam

import android.content.Context
import android.content.SharedPreferences

/**
 * “安全”页的设置（F9）。存在 App 私有目录的 ocam.xml 里，不进备份（上游的规则把所有设置都排除了）。
 * 开关从下一张照片起生效：按快门那一刻读一次，记进暂存的拍摄信息里，以后处理这张照片只看那份记录。
 */
class Prefs(context: Context) {
    private val p: SharedPreferences = open(context)

    /** 保护。默认都开。 */
    var sign: Boolean
        get() = p.getBoolean("sign", true)
        set(v) = p.edit().putBoolean("sign", v).apply()
    var watermark: Boolean
        get() = p.getBoolean("watermark", true)
        set(v) = p.edit().putBoolean("watermark", v).apply()

    /** 原图还原。关掉隐形水印时它一起关（F9 第 1 条）：没有水印就没有要还原的改动。 */
    var restore: Boolean
        get() = watermark && p.getBoolean("restore", true)
        set(v) = p.edit().putBoolean("restore", v).apply()

    /** 联网盖时间戳。默认关。关掉签名时它不能用（F9 第 1 条）。功能在第 7 步接上。 */
    var stamp: Boolean
        get() = sign && p.getBoolean("net_stamp", false)
        set(v) = p.edit().putBoolean("net_stamp", v).apply()

    /** 打开 App 时自动检查更新。默认关。 */
    var updates: Boolean
        get() = p.getBoolean("net_updates", false)
        set(v) = p.edit().putBoolean("net_updates", v).apply()

    /** 可见水印：[VISIBLE] 里的一个。默认关。 */
    var visible: String
        get() = p.getString("visible", VISIBLE[0]).takeIf { it in VISIBLE } ?: VISIBLE[0]
        set(v) { require(v in VISIBLE) { "没有这种可见水印" }; p.edit().putString("visible", v).apply() }

    /** 每周检查。默认开。 */
    var weekly: Boolean
        get() = p.getBoolean("weekly", true)
        set(v) = p.edit().putBoolean("weekly", v).apply()

    /**
     * 用户须知点过“开始使用”了（F19）。要联网的功能变了，就把 [NOTICE] 加一，须知再出现一次。
     * 点过之前两个要联网的开关读出来都是关的。
     */
    var noticed: Boolean
        get() = p.getBoolean("notice_$NOTICE", false)
        set(v) = p.edit().putBoolean("notice_$NOTICE", v).apply()

    /** 第一次打开的第二页（名字、恢复密钥）走过了：填了，或者跳过了。 */
    var welcomed: Boolean
        get() = p.getBoolean("welcomed", false)
        set(v) = p.edit().putBoolean("welcomed", v).apply()

    /**
     * 写进锁盒的 7 项各一个开关（origin 不能关）。默认都关，要记哪一项就单独开哪一项（作者 2026-12-30 定的）。
     * 签名和隐形水印不在这里面，它们默认开着。
     */
    fun item(name: String): Boolean {
        require(name in ITEMS) { "锁盒里没有这个开关" }
        return p.getBoolean("box_$name", false)
    }

    fun setItem(name: String, on: Boolean) {
        require(name in ITEMS) { "锁盒里没有这个开关" }
        p.edit().putBoolean("box_$name", on).apply()
    }

    /** 手填的几样：名字、用户名、自定义文字、IMEI 1、IMEI 2、序列号。没填是空的。 */
    fun text(name: String): String {
        require(name in TEXTS) { "没有这一项" }
        return p.getString("text_$name", "").orEmpty()
    }

    fun setText(name: String, value: String) {
        require(name in TEXTS) { "没有这一项" }
        p.edit().putString("text_$name", value.take(LIMITS.getValue(name))).apply()
    }

    companion object {
        const val FILE = "ocam"
        const val NOTICE = 1
        val VISIBLE = listOf("off", "share", "embed")

        private val loaded = java.util.concurrent.CountDownLatch(1)
        @Volatile private var warming = false

        /**
         * 进程一启动就在后台线程把设置文件读进内存。以后在主线程上读它，读的是内存，不碰磁盘（F25 第 1 条）。
         * 万一主线程比它还早，就等它读完（几毫秒），不自己去读。
         */
        fun warm(context: Context) {
            if (warming) return
            warming = true
            val app = context.applicationContext
            Thread({ try { app.getSharedPreferences(FILE, Context.MODE_PRIVATE).all } finally { loaded.countDown() } }, "ocam-prefs").start()
        }

        private fun open(context: Context): SharedPreferences {
            if (warming && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) loaded.await()
            return context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        }
        val ITEMS = listOf("name", "user", "place", "phone", "hwid", "note", "camera")
        val TEXTS = listOf("name", "user", "note", "imei1", "imei2", "serial")

        /** 每一项最多多少个字。自定义文字是 F4 定的 500；别的够用就行，锁盒不该被撑得很大。 */
        val LIMITS = mapOf("name" to 100, "user" to 100, "note" to 500, "imei1" to 20, "imei2" to 20, "serial" to 40)
    }
}
