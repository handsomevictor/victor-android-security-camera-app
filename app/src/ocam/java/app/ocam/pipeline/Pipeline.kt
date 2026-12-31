package app.ocam.pipeline

import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import java.io.IOException
import org.json.JSONObject

/** 一张照片处理成什么样了。 */
enum class Kept {
    /** 照设置处理好了。 */
    PROTECTED,

    /** 没保护成功，相册里是相机给的原图（F2 的表）。 */
    UNPROTECTED,

    /** “安全”页里全部关掉了：照片和上游拍的一样，只多 EXIF 里的时间说明（F9-2）。 */
    PLAIN,
}

/**
 * 处理一张照片的结果：成品，和要记进索引的几样。
 * error 是出过的错，只写是哪一步、哪一类，不带照片里的任何内容。
 */
class Outcome(val bytes: ByteArray, val kept: Kept, val signed: Boolean, val mark: ByteArray?, val readable: Boolean?, val error: String?)

/** 把一张照片从原图做成成品（水印、锁盒、签名、读回验证）。at 是做完一步报一次（见 [Pipeline.STEPS]），测试用它在指定的位置把进程杀掉。 */
fun interface Maker { fun make(jpg: ByteArray, meta: JSONObject, at: (Int) -> Unit): Outcome }

/** 相册。storage 是上游设置里的存储位置：空的是系统相册，别的是用户选的文件夹。 */
interface Album {
    /**
     * 把成品放进相册，返回它的地址。同一个名字重做多少次，相册里都只有一份，内容就是 file（F2 第 8 条）。
     * 做法：先看有没有同名的；有，而且内容一样、已经不是 pending，就用它；别的情况删掉重写。写的时候先 pending，写完落盘、读回来核对过，再取消 pending。
     */
    fun publish(name: String, storage: String, file: java.io.File, sha256: String): String

    /** 从相册里拿掉一张。本来就不在也算成功。 */
    fun remove(uri: String)
}

/** 索引里的一行（F14）。不存位置和名字。 */
class Row(val uri: String, val name: String, val sha256: String, val no: Int, val keyNo: Int, val fingerprint: String, val taken: Long,
          val mark: String?, val kept: Kept, val signed: Boolean, val readable: Boolean?, val error: String?)

interface Index {
    /** 记一行。同一个文件名再记一次是覆盖，不会多出一行。 */
    fun put(row: Row)
    fun get(name: String): Row?
    fun all(): List<Row>
}

/**
 * 后台处理（F2）。一次一张，先拍先处理。每一步做完都落盘，所以在哪里被杀都能接着做，相册里不会多一张也不会少一张：
 * - staged：原图在暂存目录里。成品还没做，或者做到一半（没落盘，重做）。
 * - sealed：成品在暂存目录里（`编号.out`），连同要记进索引的几样。
 * - published：成品进了相册，地址记下了。
 * - 记了索引以后删暂存。删到一半被杀，下次看到 published，再记一次索引（覆盖）、再删。
 */
class Pipeline(private val stage: Stage, private val maker: Maker, private val album: Album, private val index: Index,
               private val at: (Int) -> Unit = { }, private val done: (id: String, row: Row) -> Unit = { _, _ -> }) {

    /** 只给调试版用：这张这次没做成时，把是哪一类错、出在哪一行告诉它。不给异常的文字（里面可能有路径）。 */
    var trace: ((Throwable) -> Unit)? = null

    /** 把暂存目录里能处理的都处理掉。返回还剩几张没处理完（出了错，下次再试）。 */
    @Synchronized fun drain(): Int {
        var left = 0
        while (true) {
            val ids = stage.ready()
            if (ids.size <= left) return left
            if (!one(ids[left])) left++                                 // 这张这次没做成：留着，先做后面的
        }
    }

    /**
     * 进程刚启动、而且上一次不是崩溃死的（被系统回收、被用户划掉、重启手机）时调：把“做到一半进程没了”的次数清掉。
     * 那几次不是照片的问题，不该算在它头上。
     */
    @Synchronized fun forgive() {
        for (id in stage.all()) if ((stage.read(id)?.optInt("tries", 0) ?: 0) > 0) stage.update(id) { it.remove("tries") }
    }

    /** 处理一张。做完了（或者这张本来就不在了）返回 true；出了错、要以后再试返回 false。 */
    @Synchronized fun one(id: String): Boolean {
        var meta = stage.read(id) ?: return true
        if (!stage.jpg(id).exists()) return true
        try {
            if (meta.optString("state", STAGED) == STAGED) {
                // tries 只在“做到一半进程没了”的时候才留得下来：先加 1 落盘，做完了再去掉。
                // 连着几次都死在这一张上（比如它每次都让处理的代码崩溃）：不再试，原样进相册，标“未保护”
                val tries = meta.optInt("tries", 0)
                meta = stage.update(id) { it.put("tries", tries + 1) } ?: return true
                val jpg = stage.jpg(id).readBytes()
                val o = try {
                    if (tries >= MAX_TRIES) Outcome(jpg, Kept.UNPROTECTED, false, null, null, "retries") else maker.make(jpg, meta, at)
                } catch (e: RuntimeException) {
                    Outcome(jpg, Kept.UNPROTECTED, false, null, null, "make:" + e.javaClass.simpleName)
                }
                try {
                    if (!stage.putOut(id, o.bytes)) return true
                } catch (e: IOException) {
                    stage.update(id) { it.put("tries", tries) }
                    throw e
                }
                meta = stage.update(id) {
                    it.remove("tries")
                    it.put("state", SEALED).put("sha256", sha256(o.bytes).hex()).put("kept", o.kept.name).put("signed", o.signed)
                    it.put("mark", o.mark?.hex() ?: JSONObject.NULL).put("readable", o.readable ?: JSONObject.NULL).put("error", o.error ?: JSONObject.NULL)
                } ?: return true
            }
            if (meta.getString("state") == SEALED) {
                val uri = album.publish(meta.getString("name"), meta.optString("storage", ""), stage.out(id), meta.getString("sha256"))
                at(6)
                meta = stage.update(id) { it.put("state", PUBLISHED).put("uri", uri) } ?: run {
                    album.remove(uri)                                   // 刚放进相册，用户就把这张删了：相册里那份也拿掉
                    return true
                }
            }
            val row = Row(meta.getString("uri"), meta.getString("name"), meta.getString("sha256"), meta.optInt("no", 0), meta.optInt("key_no", 0), meta.optString("key", ""),
                meta.optLong("taken", 0), meta.optString("mark").takeIf { !meta.isNull("mark") }, Kept.valueOf(meta.getString("kept")), meta.getBoolean("signed"),
                if (meta.isNull("readable")) null else meta.getBoolean("readable"), meta.optString("error").takeIf { !meta.isNull("error") })
            index.put(row)
            at(7)
            stage.remove(id)
            at(8)
            done(id, row)
            return true
        } catch (e: IOException) {
            trace?.invoke(e)
            return false                                                // 存储满了、相册暂时写不了：照片还在暂存目录里，下次再试
        } catch (e: org.json.JSONException) {
            trace?.invoke(e)
            // 拍摄信息缺了东西（不该发生）。照片不能丢：当成刚拍的重做
            return stage.update(id) { it.put("state", STAGED) } == null
        }
    }

    companion object {
        const val STAGED = "staged"
        const val SEALED = "sealed"
        const val PUBLISHED = "published"
        const val MAX_TRIES = 3

        /** F2 第 4 条的 8 步，[Maker] 和这里做完一步就报它的号码。 */
        val STEPS = listOf("隐形水印", "锁盒和补丁", "签名", "联网时间戳", "读回验证", "写进相册", "记索引", "删暂存")
    }
}
