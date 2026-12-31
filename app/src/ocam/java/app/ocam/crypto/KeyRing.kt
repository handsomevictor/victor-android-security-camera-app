package app.ocam.crypto

import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** 把一小段数据加密、解开。手机上用安卓钥匙库里取不出来的 AES 钥匙（见 sign/Vault.kt），测试里用假的。 */
interface Wrap {
    fun seal(plain: ByteArray): ByteArray
    /** 解不开抛 IOException。 */
    fun open(sealed: ByteArray): ByteArray
}

/**
 * 恢复密钥的保管（F8 第 6、8 条）。恢复密钥是 16 字节随机数，锁盒和隐形水印的钥匙都从它推出来。
 * 可以同时有好几把：新照片用“当前”这把，读旧照片时逐把试；导入旧的不会丢掉新的。
 * 文件里存的是用 [Wrap] 加密过的，明文的恢复密钥不落盘、不进日志。
 */
class KeyRing(private val file: File, private val wrap: Wrap, private val random: SecureRandom = SecureRandom()) {
    private class Entry(val rk: ByteArray, val created: Long, val saved: Boolean, val current: Boolean)

    private var entries: List<Entry> = load()

    private fun load(): List<Entry> {
        if (!file.exists()) return emptyList()
        try {
            val o = JSONObject(file.readText())
            if (o.getInt("v") != 1) throw IOException("恢复密钥的文件是新版本写的，这一版读不了")
            val a = o.getJSONArray("keys")
            val out = (0 until a.length()).map { i ->
                val e = a.getJSONObject(i)
                val rk = wrap.open(Base64.getDecoder().decode(e.getString("key")))
                if (rk.size != 16) throw IOException("恢复密钥的文件坏了")
                Entry(rk, e.getLong("created"), e.getBoolean("saved"), e.getBoolean("current"))
            }
            if (out.count { it.current } != 1) throw IOException("恢复密钥的文件坏了")
            return out
        } catch (e: org.json.JSONException) {
            throw IOException("恢复密钥的文件坏了", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("恢复密钥的文件坏了", e)
        }
    }

    private fun store(next: List<Entry>) {
        val a = JSONArray()
        for (e in next) a.put(JSONObject().put("key", Base64.getEncoder().encodeToString(wrap.seal(e.rk))).put("created", e.created).put("saved", e.saved).put("current", e.current))
        val tmp = File(file.path + ".tmp")
        file.parentFile?.mkdirs()
        tmp.outputStream().use { it.write(JSONObject().put("v", 1).put("keys", a).toString().toByteArray()); it.fd.sync() }      // 先写到旁边再改名：写到一半断电，旧文件还在
        if (!tmp.renameTo(file)) throw IOException("恢复密钥存不进去")
        entries = next
    }

    /** 当前这把，新照片用它。一把都没有就现在生成。 */
    @Synchronized fun current(now: Long = System.currentTimeMillis()): ByteArray {
        entries.firstOrNull { it.current }?.let { return it.rk.copyOf() }
        val rk = ByteArray(16).also(random::nextBytes)
        store(entries + Entry(rk, now, saved = false, current = true))
        return rk.copyOf()
    }

    /** 全部，当前的排最前。读旧照片时逐把试。 */
    @Synchronized fun all(): List<ByteArray> = entries.sortedByDescending { it.current }.map { it.rk.copyOf() }

    val size: Int @Synchronized get() = entries.size

    /** 导入一把旧的。已经有了返回 false。不会换掉当前这把；一把都没有时它就成为当前这把。 */
    @Synchronized fun import(rk: ByteArray, now: Long = System.currentTimeMillis()): Boolean {
        require(rk.size == 16) { "恢复密钥是 16 个字节" }
        if (entries.any { it.rk.contentEquals(rk) }) return false
        store(entries + Entry(rk.copyOf(), now, saved = true, current = entries.isEmpty()))     // 能导入，说明用户手里有一份
        return true
    }

    /** 当前这把有没有保存过（存进密码管理器，或者导出过）。 */
    val saved: Boolean @Synchronized get() = entries.firstOrNull { it.current }?.saved ?: false

    @Synchronized fun markSaved() {
        if (entries.none { it.current && !it.saved }) return
        store(entries.map { if (it.current) Entry(it.rk, it.created, true, true) else it })
    }

    class Match(val keys: Keys, val opened: Lockbox.Opened)

    /** 逐把试，返回打得开这只锁盒的那一把和打开的内容；哪一把都打不开返回 null。锁盒的格式不对照常抛 [BadLockbox]。 */
    @Synchronized fun open(blob: ByteArray): Match? {
        for (rk in all()) {
            val k = Keys.derive(rk)
            try {
                return Match(k, Lockbox.unseal(k, blob))
            } catch (e: javax.crypto.AEADBadTagException) {
                // 不是这一把，试下一把
            }
        }
        return null
    }
}
