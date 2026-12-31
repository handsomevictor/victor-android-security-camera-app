package app.ocam.pipeline

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import org.json.JSONException
import org.json.JSONObject

/**
 * 暂存目录（F2 第 1 条）：拍到的 JPEG 和拍摄信息先放在这里，处理完、进了相册才删。在 App 的私有目录里，不进备份。
 * 一张照片最多四个文件，名字都是它的编号（拍摄时间，和上游的文件名里那一段一样）：
 * - `编号.json`：拍摄信息和处理到哪一步了。有它才算有这张照片。
 * - `编号.part`：相机正在往里写的 JPEG。写完、落盘以后改名成 `编号.jpg`。
 * - `编号.jpg`：相机给的原图，完整的。
 * - `编号.out`：处理好的成品，等着进相册。
 * 每次改 json 都是写到旁边再改名，所以断电、被杀以后看到的要么是旧的，要么是新的，不会是半截。
 */
class Stage(val dir: File) {
    init { dir.mkdirs() }

    fun meta(id: String) = File(dir, "$id.json")
    fun part(id: String) = File(dir, "$id.part")
    fun jpg(id: String) = File(dir, "$id.jpg")
    fun out(id: String) = File(dir, "$id.out")

    /** 新开一张。已经有了就不动，返回 false。 */
    @Synchronized fun create(id: String, meta: JSONObject): Boolean {
        require(ID.matches(id)) { "编号不对" }
        if (meta(id).exists()) return false
        write(meta(id), meta.toString().toByteArray())
        return true
    }

    /** 这张照片的拍摄信息。没有这张，或者文件坏了，返回 null。 */
    @Synchronized fun read(id: String): JSONObject? = try {
        if (ID.matches(id) && meta(id).exists()) JSONObject(meta(id).readText()) else null
    } catch (e: JSONException) { null } catch (e: IOException) { null }

    /** 改拍摄信息：读出来，改，落盘。没有这张就什么都不做，返回 null。 */
    @Synchronized fun update(id: String, change: (JSONObject) -> Unit): JSONObject? {
        val m = read(id) ?: return null
        change(m)
        write(meta(id), m.toString().toByteArray())
        return m
    }

    /**
     * 相机写完了：落盘，改名成 `编号.jpg`。做过了再调一次没关系。返回 true 表示这张可以开始处理了。
     * trust 是 true：相机自己说写完了（关掉了文件），给什么收什么，有的手机拍出来的 JPEG 就是少个结尾，上游也照存。
     * trust 是 false：进程重启后捡到的，不知道当时写完没有，要是一张完整的 JPEG 才收，不完整的删掉。
     */
    @Synchronized fun finish(id: String, trust: Boolean = false): Boolean {
        if (!ID.matches(id) || !meta(id).exists()) return false
        if (jpg(id).exists()) return true
        val p = part(id)
        if (!p.exists()) return false
        if (!trust && !complete(p)) { remove(id); return false }
        sync(p)
        if (!p.renameTo(jpg(id))) throw IOException("暂存目录里改不了名")
        sync(dir)
        return true
    }

    /** 成品写进暂存目录并落盘。这张已经不在了（处理到一半被用户删了）就不写，返回 false。 */
    @Synchronized fun putOut(id: String, bytes: ByteArray): Boolean {
        if (!ID.matches(id) || !meta(id).exists()) return false
        write(out(id), bytes)
        return true
    }

    /** 这张处理完了，或者不要了。最后才删 json：中途被杀的话，下次还知道有这张。 */
    @Synchronized fun remove(id: String) {
        if (!ID.matches(id)) return
        for (f in listOf(part(id), out(id), jpg(id), File(dir, "$id.tmp"), meta(id))) f.delete()
        sync(dir)
    }

    /** 所有照片的编号，先拍的在前。 */
    @Synchronized fun all(): List<String> = dir.list().orEmpty().filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }.filter(ID::matches).sorted()

    /** 可以处理的：原图已经完整地在暂存目录里了。 */
    @Synchronized fun ready(): List<String> = all().filter { jpg(it).exists() }

    /**
     * 进程刚启动时调一次（这时候不会有相机正在写）：上次没写完的 `.part`，完整的收下，不完整的连同它的 json 删掉；没人要的文件清掉。
     */
    @Synchronized fun recover() {
        for (id in all()) if (!jpg(id).exists()) {
            if (part(id).exists()) try { finish(id) } catch (e: IOException) { /* 下次再试 */ } else remove(id)
        }
        val ids = all().toSet()
        for (f in dir.listFiles().orEmpty()) {
            val known = f.name.substringBeforeLast('.') in ids && f.extension in KINDS
            if (!known && f.isFile && f.name != Counter.NAME && !f.name.startsWith(Counter.NAME)) f.delete()
        }
    }

    companion object {
        /** 编号就是上游文件名里的时间：年月日_时分秒_毫秒。只认这个样子，别的字符（比如斜杠）进不来。 */
        val ID = Regex("""\d{8}_\d{6}_\d{3}""")
        private val KINDS = setOf("json", "part", "jpg", "out")

        /** 一个文件是不是一张完整的 JPEG：FFD8 开头，FFD9 结尾（后面可以跟着 0）。 */
        fun complete(f: File): Boolean = try {
            RandomAccessFile(f, "r").use { r ->
                val n = r.length()
                if (n < 4) return false
                val head = ByteArray(2).also(r::readFully)
                if (head[0] != 0xFF.toByte() || head[1] != 0xD8.toByte()) return false
                // 从后往前找最后一个不是 0 的字节（相机有时在末尾补很多 0），它和前一个字节应该是 FF D9
                val buf = ByteArray(4096)
                var to = n
                while (to > 2) {
                    val from = maxOf(2L, to - buf.size)
                    val len = (to - from).toInt()
                    r.seek(from)
                    r.readFully(buf, 0, len)
                    val end = (len - 1 downTo 0).firstOrNull { buf[it] != 0.toByte() }
                    if (end != null) {
                        if (buf[end] != 0xD9.toByte()) return false
                        val before = if (end > 0) buf[end - 1] else { r.seek(from - 1); r.readByte() }
                        return before == 0xFF.toByte() && from + end - 1 >= 2
                    }
                    to = from
                }
                false
            }
        } catch (e: IOException) { false }

        /** 写一个文件：先写到旁边，落盘，再改名。 */
        fun write(to: File, bytes: ByteArray) {
            val tmp = File(to.parentFile, to.name.substringBeforeLast('.') + ".tmp")
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            if (!tmp.renameTo(to)) { tmp.delete(); throw IOException("暂存目录里改不了名") }
            sync(to.parentFile!!)
        }

        /** 让一个文件或文件夹落盘。文件夹在有的系统上不让这样做，那就算了。 */
        fun sync(f: File) {
            try {
                FileChannel.open(f.toPath(), StandardOpenOption.READ).use { it.force(true) }
            } catch (e: IOException) {
                if (!f.isDirectory) throw e
            }
        }
    }
}

/**
 * 照片编号（F2 第 2 条）：每把签名钥匙从 1 开始，一张加 1，不回收。存在暂存目录里的 counter.json：指纹 -> 上一张的编号。
 * 文件坏了就从记得的最大值接着数：宁可跳号，不能重号。
 */
class Counter(private val dir: File) {
    private val file = File(dir, NAME)

    @Synchronized fun next(fingerprint: String, floor: Int = 0): Int {
        val all = try { if (file.exists()) JSONObject(file.readText()) else JSONObject() } catch (e: JSONException) { JSONObject() }
        val no = maxOf(all.optInt(fingerprint, 0), floor) + 1
        all.put(fingerprint, no)
        dir.mkdirs()
        val tmp = File(dir, "$NAME.tmp")
        FileOutputStream(tmp).use { it.write(all.toString().toByteArray()); it.fd.sync() }
        if (!tmp.renameTo(file)) { tmp.delete(); throw IOException("编号存不下") }
        Stage.sync(dir)
        return no
    }

    companion object { const val NAME = "counter.json" }
}
