package app.ocam.sign

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import app.ocam.crypto.Keys
import app.ocam.crypto.Lockbox
import app.ocam.mark.Embedder
import app.ocam.mark.Lap
import app.ocam.mark.Photo
import app.ocam.mark.Segments
import java.io.File
import java.io.IOException
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import org.contentauth.c2pa.Builder
import org.contentauth.c2pa.BuilderIntent
import org.contentauth.c2pa.C2PAContext
import org.contentauth.c2pa.C2PAError
import org.contentauth.c2pa.C2PAContextBuilder
import org.contentauth.c2pa.C2PASettings
import org.contentauth.c2pa.DigitalSourceType
import org.contentauth.c2pa.FileStream
import org.contentauth.c2pa.HttpResolver
import org.contentauth.c2pa.HttpResponse
import org.contentauth.c2pa.Reader
import org.contentauth.c2pa.Signer
import org.contentauth.c2pa.SigningAlgorithm
import org.json.JSONArray
import org.json.JSONObject

/** 手机上现在的几个时间（F7 第 1、2 条）。后两个是系统已经有的数，App 不用联网；拿不到就是 null。 */
object Clocks {
    fun statement(context: Context, shutter: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): TimeStatement {
        val auto = Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME, 0) == 1
        return TimeStatement.of(shutter, zone, auto, network(), gnss())
    }

    /** 安卓自己对时得到的网络时间。没对过时就是 null。 */
    fun network(): Instant? = try { SystemClock.currentNetworkTimeClock().instant() } catch (e: DateTimeException) { null }

    /** 定位芯片给的卫星时间。开机后没定位过就是 null。 */
    fun gnss(): Instant? = try { SystemClock.currentGnssTimeClock().instant() } catch (e: DateTimeException) { null } catch (e: SecurityException) { null }
}

/** 一张照片从拍到的 JPEG 到成品：加隐形水印、装锁盒、写时间说明、签名。第 4 步接进相机时调用的就是它。 */
object Sealer {
    class Sealed(val bytes: ByteArray, val signed: Boolean, val original: ByteArray, val record: Lockbox.Record, val psnr: Double? = null, val readable: Boolean? = null)

    /**
     * me 是 null 表示关掉了签名（F6 第 6 条）：锁盒和隐形水印照常，时间说明只留在 EXIF 里。
     * 成品的 EXIF 照白名单写（PLAN.md 5.2）：方向、拍摄时间、相机写的曝光这几项、时间说明。
     * 别的参数见 [Photo.protect]；work 是放临时文件的文件夹。
     */
    fun photo(jpg: ByteArray, k: Keys, ct: ByteArray, fields: Map<String, String>, embed: Embedder, time: TimeStatement, me: Identity?, work: File, lap: Lap = Lap { },
              extras: Photo.Extras = Photo.Extras()): Sealed {
        val p = Shots.protect(jpg, k, ct, fields, embed, time, lap, extras)
        return if (me == null) Sealed(p.final, false, p.original, p.record, p.psnr, p.readable)
        else Sealed(C2pa.sign(me, p.final, p.record.commitments, time, work), true, p.original, p.record, p.psnr, p.readable)
    }
}

/** 手机的钟不在证书的有效期里（早于 2000 年，或者比钥匙生成的时间晚了 24 年以上），签不了名。[Sealer.photo] 会把它抛出去，接相机的地方按 F2 的“签名失败”处理。 */
class ClockOutOfRange : IOException("手机时间不在证书的有效期里，签不了名")

/**
 * 验证的结果。
 * - intact：从签名那一刻起没改过。signerOk：确实是照片里写的那张根证书的主人签的。pq：第二签名对不对；照片里本来就没有第二把钥匙时是 null。
 * - ok：上面三样都没问题。**它不管这张根证书是谁的**：要知道是不是某个人拍的，调用的地方还得拿 fingerprint 和那个人公布的指纹比。
 * - time 是照片里写的手机时间，可以被更改。
 */
class Verdict(val intact: Boolean, val signerOk: Boolean, val pq: Boolean?, val fingerprint: String, val time: TimeStatement) {
    val ok: Boolean get() = intact && signerOk && pq != false
}

/**
 * 签名和验证（F6、A9）。对应 tools/sign_demo.py 的 c2pa_sign、sign_photo、check，那个文件是标准。
 * - 每张照片两个签名：C2PA 的 ES384，加上放在公开记录里的 ML-DSA-65。
 * - 先签到临时文件，验证通过才交出去（F6 第 4 条）。
 */
object C2pa {
    private const val MIME = "image/jpeg"

    private fun settings(anchorPem: String?): C2PASettings {
        val c = JSONObject()
            .put("verify", JSONObject().put("verify_trust", true).put("verify_timestamp_trust", true).put("remote_manifest_fetch", false).put("ocsp_fetch", false))
            .put("builder", JSONObject().put("thumbnail", JSONObject().put("enabled", false)))      // 不关缩略图，每张多约 100 KB
        if (anchorPem != null) c.put("trust", JSONObject().put("trust_anchors", anchorPem))      // 只认这一张根证书，库自带的名单不算
        return C2PASettings.create().updateFromString(c.toString(), "json")
    }

    /** 库想联网的次数。一直应该是 0：设置里把会联网的几样都关了。 */
    val netAttempts = java.util.concurrent.atomic.AtomicInteger()

    /**
     * 库想联网时走这里，不走它自带的 OkHttp（那个库我们没带进安装包）。现在一律拒绝；
     * 第 7 步盖时间戳时，把它接到 net/Net.kt：能建立连接的代码只有那一个文件。
     */
    private val noNetwork = HttpResolver { netAttempts.incrementAndGet(); HttpResponse(403, ByteArray(0)) }

    private fun <T> context(anchorPem: String?, block: (C2PAContext) -> T): T = settings(anchorPem).use { s ->
        C2PAContextBuilder.create().use { b -> b.setSettings(s).setHttpResolver(noNetwork).build() }.use(block)
    }

    /**
     * core 是还没签名的成品（里面已有锁盒）。返回签好的文件内容。
     * commitments 是锁盒给的 8 个承诺（base64）。
     */
    fun sign(me: Identity, core: ByteArray, commitments: List<String>, time: TimeStatement, work: File): ByteArray {
        val raw = commitments.map { Base64.getDecoder().decode(it) }
        val pq = me.pqPub?.let { pub -> PqPart(pub, me.signPq(Record.pqMessage(core, raw, time.hash(), me.rootDer))) }
        val out = embed(me, core, Record.build(time, commitments, me.certs.rootPem, pq), work)
        // 验证通过才用（F6 第 4 条）：去掉 C2PA 段要和签名前逐字节相同，两个签名都要对，指纹要是自己的
        if (!Segments.stripC2pa(out).contentEquals(core)) throw IOException("签名改动了照片的内容")
        val v = verify(out, work)
        if (!v.ok || v.fingerprint != me.fingerprint || v.pq != (if (pq == null) null else true)) throw IOException("签完验证不过")
        return out
    }

    /** 把公开记录放进 C2PA 声明，用 me 的第一把钥匙签。不验证；除了 [sign]，只有测试直接用它（做“别人的钥匙签的”这类样张）。 */
    internal fun embed(me: Identity, core: ByteArray, record: JSONObject, work: File): ByteArray {
        val manifest = JSONObject()
            .put("claim_generator_info", JSONArray().put(JSONObject().put("name", "ocam").put("version", "0.1")))
            .put("assertions", JSONArray().put(JSONObject().put("label", Record.LABEL).put("data", record)))
        work.mkdirs()
        val src = File.createTempFile("core", ".jpg", work)             // 先写临时文件：签名失败时库会留下半个文件
        val dst = File.createTempFile("signed", ".jpg", work)
        try {
            val now = java.util.Date()
            if (now.before(me.certs.leaf.notBefore) || now.after(me.certs.leaf.notAfter)) throw ClockOutOfRange()      // 库会拒绝，这里先说清楚原因
            src.writeBytes(core)
            context(null) { c ->
                Builder.fromContext(c).use { b ->
                    b.withDefinition(manifest.toString()).setIntent(BuilderIntent.Create(DigitalSourceType.DIGITAL_CAPTURE))
                    Signer.withCallback(SigningAlgorithm.ES384, me.certs.chainPem, null) { data -> me.signEc(data) }.use { signer ->
                        FileStream(src).use { i -> FileStream(dst).use { o -> b.sign(MIME, i, o, signer) } }
                    }
                }
            }
            return dst.readBytes()
        } catch (e: C2PAError) {
            throw IOException("签不了名", e)
        } finally {
            src.delete(); dst.delete()
        }
    }

    /** 验证一张照片。没有签名、不是这个 App 签的、读不出来、是已知的伪造办法做的，都抛 IOException；别的异常不会跑出来。 */
    fun verify(jpg: ByteArray, work: File): Verdict {
        work.mkdirs()
        val f = File.createTempFile("check", ".jpg", work)
        try {
            f.writeBytes(jpg)
            val first = read(f, null)
            val record = try {
                Record.find(first)
            } catch (e: Record.NewerRecord) {
                throw IOException(e.message, e)
            } catch (e: IllegalArgumentException) {
                throw IOException("伪造的：" + e.message, e)
            } ?: throw IOException("不是这个 App 签的")
            // 正好一张根证书，一个字都不能多；信任锚用它重新写出来的那一份，不用记录里的原文（原因见 Record.signerDer）
            val rootDer = try { Record.signerDer(record.optString("signer")) } catch (e: IllegalArgumentException) { throw IOException("伪造的：" + e.message, e) }
            val intact = first.optString("validation_state").let { it == "Valid" || it == "Trusted" }
            // 拿照片自带的根证书当信任锚再验一遍；贴别人的证书会在这里露馅
            val signerOk = read(f, Certs.pem(rootDer)).optString("validation_state") == "Trusted"
            // 记录里每一项的写法和长度，Record.find 已经查过了
            val pqJson = record.optJSONObject("pq")
            val time = TimeStatement.parse(record.getJSONObject("time"))
            val pub = pqJson?.let { Record.raw(it.opt("pub"), SoftPq.PUB_BYTES) }
            val pq: Boolean? = when {
                pqJson == null -> null
                pqJson.isNull("sig") -> false                           // 照片里有第二把公钥，却没有第二签名：被人去掉了
                else -> {
                    val com = record.getJSONArray("commitments").let { a -> (0 until a.length()).map { Record.raw(a.opt(it), 32) } }
                    // 文件的头走不通，就没法知道第二签名签的是什么：算它不对，不算整个文件读不了（三处一样）
                    val core = try { Segments.stripC2pa(jpg) } catch (e: IOException) { null }
                    core != null && SoftPq.verify(pub!!, Record.pqMessage(core, com, time.hash(), rootDer), Record.raw(pqJson.opt("sig"), SoftPq.SIG_BYTES))
                }
            }
            return Verdict(intact, signerOk, pq, Record.fingerprint(rootDer, pub), time)
        } catch (e: org.json.JSONException) {
            throw IOException("公开记录的格式不对", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("公开记录的格式不对", e)
        } finally {
            f.delete()
        }
    }

    private fun read(f: File, anchorPem: String?): JSONObject =
        try {
            context(anchorPem) { c -> FileStream(f).use { i -> Reader.fromContext(c).use { JSONObject(it.withStream(MIME, i).json()) } } }
        } catch (e: C2PAError) {
            throw IOException(if (e.message.orEmpty().contains("ManifestNotFound")) "没有签名" else "签名读不出来", e)
        }

}
