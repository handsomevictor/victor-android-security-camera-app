package app.ocam.pipeline

import app.ocam.crypto.Keys
import app.ocam.crypto.Lockbox
import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import app.ocam.mark.Embedder
import app.ocam.mark.Exif
import app.ocam.mark.Extractor
import app.ocam.mark.Lap
import app.ocam.mark.Mark128
import app.ocam.mark.Photo
import app.ocam.mark.Segments
import app.ocam.sign.Shots
import app.ocam.sign.TimeStatement
import java.io.File
import org.json.JSONObject

/** 签名用的那一套，[PhotoMaker] 只要这三样。真的是 Identity 和 C2pa.sign；测试时换成假的。 */
class Signing(val fingerprint: String, val keyNo: Int, val sign: (core: ByteArray, commitments: List<String>, time: TimeStatement, work: File) -> ByteArray)

/**
 * 把一张照片从相机给的原图做成成品，照拍的那一刻的设置（都记在暂存的拍摄信息里）。F2 的表在这里落实：
 * - 隐形水印那一步失败：不加水印，接着做后面的，在锁盒的 origin 里写明。
 * - 签名或读回验证失败、钥匙拿不到、照片本身处理不了：交回相机给的原图，标“未保护”。
 * - “安全”页里全部关掉：只写 EXIF，别的不动（F9-2）。
 * 这里不会抛异常：出了什么事都有一个结果，照片不会丢。
 *
 * keys：当前的恢复密钥派生出来的钥匙。signing：签名身份。两个都可能抛异常（钥匙文件坏了、钥匙库出错）。
 * embed 和 extract 是两个网络。model 是写水印那个网络文件的 SHA-256。work 是放临时文件的文件夹。
 */
class PhotoMaker(private val keys: () -> Keys, private val signing: () -> Signing, private val embed: () -> Embedder, private val extract: () -> Extractor,
                 private val model: () -> String, private val work: File, private val appVersion: String = "") : Maker {

    /** 出了错时叫一下，查问题用。只有调试版接了它；接的人只许记异常的类名和代码位置，不许记异常里的文字。 */
    var trace: ((Throwable) -> Unit)? = null

    override fun make(jpg: ByteArray, meta: JSONObject, at: (Int) -> Unit): Outcome {
        fun unprotected(why: String) = Outcome(jpg, Kept.UNPROTECTED, false, null, null, why)
        fun name(e: Throwable): String { trace?.invoke(e); return e.javaClass.simpleName }      // 只记是哪一类错：异常里的文字可能带着路径、照片里的内容
        try {
            val recipe = meta.optJSONObject("recipe") ?: JSONObject()
            val sign = recipe.optBoolean("sign", true)
            val watermark = recipe.optBoolean("watermark", true)
            val restore = watermark && recipe.optBoolean("restore", true)
            val t = meta.getJSONObject("time")
            val time = TimeStatement(t.getString("phone"), t.getBoolean("phone_auto"), t.optString("os_network").takeIf { !t.isNull("os_network") }, t.optString("gnss").takeIf { !t.isNull("gnss") })
            val given = meta.optJSONObject("fields") ?: JSONObject()
            val fields = LinkedHashMap<String, String>()
            for (n in given.keys()) if (n in Lockbox.FIELDS && n != "origin") fields[n] = given.getString(n)

            if (!sign && !watermark && fields.isEmpty()) {
                val out = try { Shots.plain(jpg, time) } catch (e: Exception) { return unprotected("plain:" + name(e)) }
                for (i in 1..5) at(i)
                return Outcome(out, Kept.PLAIN, false, null, null, null)
            }

            val k = try { keys() } catch (e: Exception) { return unprotected("keys:" + name(e)) }
            val me = if (sign) try { signing() } catch (e: Exception) { return unprotected("identity:" + name(e)) } else null
            val shot = Exif.shot(jpg)
            fields["camera"]?.let { fields["camera"] = camera(it, shot) }
            val place = meta.optJSONObject("mark_place")
            val ct = Mark128.pack(k, (meta.optLong("taken", 0) / 1000).coerceIn(Mark128.EPOCH, Mark128.EPOCH + 0xFFFFFFFFL),
                place?.getDouble("lat"), place?.getDouble("lon"), meta.optInt("key_no", 0), meta.optInt("no", 0))

            var failed: String? = null
            fun protect(wm: Boolean): Photo.Protected {
                val origin = LinkedHashMap<String, String>()
                origin["no"] = meta.optInt("no", 0).toString()
                origin["watermark"] = if (wm) JSONObject().put("alg", ALG).put("strength", Photo.STRENGTH.toDouble()).put("model", model()).toString() else "null"
                origin["errors"] = if (failed == null) "[]" else "[" + JSONObject.quote(failed) + "]"
                val lap = Lap { step -> if (step == Photo.STEPS[3]) at(1) else if (step == Photo.STEPS[5]) at(2) }
                return Shots.protect(jpg, k, ct, fields, if (wm) embed() else Embedder { _, _ -> error("没有要加水印") }, time, lap,
                    Photo.Extras(watermark = wm, restorable = wm && restore, origin = origin, psnr = wm, verify = if (wm) extract() else null))
            }
            val p = try {
                protect(watermark)
            } catch (e: Throwable) {
                if (!recoverable(e)) throw e
                if (!watermark) return unprotected("protect:" + name(e))
                failed = "watermark:" + name(e)
                try { protect(false) } catch (e2: Throwable) {
                    if (!recoverable(e2)) throw e2
                    return unprotected("protect:" + name(e2))
                }
            }
            val marked = watermark && failed == null

            val out = if (me == null) p.final else try {
                me.sign(p.final, p.record.commitments, time, work)
            } catch (e: Exception) {
                return unprotected("sign:" + name(e))
            }
            at(3)
            at(4)                                                       // 联网时间戳：第 7 步才有
            // 读回验证。签名的那一半（两个签名、指纹、去掉 C2PA 段和签名前逐字节相同）在签的时候已经验过；这里再看锁盒：用这把钥匙打得开，和公开记录里的哈希对得上
            try {
                if (me != null && !Segments.stripC2pa(out).contentEquals(p.final)) return unprotected("verify:changed")
                val blob = Segments.get(out)
                if (sha256(blob).hex() != p.record.payloadSha256) return unprotected("verify:lockbox")
                Lockbox.unseal(k, blob)
            } catch (e: Exception) {
                return unprotected("verify:" + name(e))
            }
            at(5)
            return Outcome(out, Kept.PROTECTED, me != null, if (marked) ct else null, p.readable, failed)
        } catch (e: Exception) {
            return unprotected("make:" + name(e))
        }
    }

    /** 锁盒的 camera 那一项：拍的时候记下的（镜头、变焦、闪光灯、模式），加上相机写在 EXIF 里的。 */
    private fun camera(given: String, shot: Exif.Shot): String {
        val o = try { JSONObject(given) } catch (e: org.json.JSONException) { return given }
        fun ratio(r: Exif.Ratio?) = r?.let { "${it.num}/${it.den}" } ?: JSONObject.NULL
        o.put("iso", shot.iso ?: JSONObject.NULL).put("exposure", ratio(shot.exposure)).put("f_number", ratio(shot.fNumber)).put("focal_mm", ratio(shot.focal))
        o.put("focal_35mm", shot.focal35 ?: JSONObject.NULL).put("focus_distance_m", ratio(shot.distance)).put("flash_fired", shot.flash?.let { it and 1 == 1 } ?: JSONObject.NULL)
        if (appVersion.isNotEmpty()) o.put("app", appVersion)
        return o.toString()
    }

    /** 处理照片时出的这些事，照片照样要留下：普通的异常、内存不够、native 库装不上。别的（比如测试里模拟的“进程被杀”）不拦。 */
    private fun recoverable(e: Throwable) = e is Exception || e is OutOfMemoryError || e is LinkageError

    companion object {
        /** 水印的做法：Pixel Seal 的网络，JND 调强度，4x4 块各写一遍。写在 origin 里，以后换做法时读的人知道是哪一版。 */
        const val ALG = "pixelseal-jnd-4x4/1"
    }
}
