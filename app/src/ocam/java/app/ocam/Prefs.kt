package app.ocam

import android.content.Context
import android.content.SharedPreferences

/**
 * “安全”页的设置（F9）。存在 App 私有目录的 ocam.xml 里，不进备份（上游的规则把所有设置都排除了）。
 * 开关从下一张照片起生效：按快门那一刻读一次，记进暂存的拍摄信息里，以后处理这张照片只看那份记录。
 */
class Prefs(context: Context) {
    private val p: SharedPreferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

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

    /** 写进锁盒的 7 项各一个开关（origin 不能关）。默认都开。 */
    fun item(name: String): Boolean {
        require(name in ITEMS) { "锁盒里没有这个开关" }
        return p.getBoolean("box_$name", true)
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
        val ITEMS = listOf("name", "user", "place", "phone", "hwid", "note", "camera")
        val TEXTS = listOf("name", "user", "note", "imei1", "imei2", "serial")

        /** 每一项最多多少个字。自定义文字是 F4 定的 500；别的够用就行，锁盒不该被撑得很大。 */
        val LIMITS = mapOf("name" to 100, "user" to 100, "note" to 500, "imei1" to 20, "imei2" to 20, "serial" to 40)
    }
}
