package app.ocam.sign

import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

// 对应 tools/sign_demo.py 的第 2 节“时间说明”和 tools/ocam_ref.py 的 7b“第二签名和指纹”，格式见 PLAN.md 5.4。
// 那两个文件是标准，这里要和它们算出一样的结果。这个文件不碰安卓的接口，电脑上也能测。

/**
 * 时间说明（F7）。时间来自手机时钟，可以被更改；另外记两样能核对的：系统自己对时得到的网络时间、卫星时间，拿不到就是 null。
 * phone 带时区，写成 2026-12-25T11:02:33+01:00；另外两个是 UTC，写成 2026-12-25T10:02:33Z。
 */
class TimeStatement(val phone: String, val phoneAuto: Boolean, val osNetwork: String?, val gnss: String?) {
    /** 第二签名里用的哈希：SHA-256("phone|1 或 0|os_network|gnss")，空值写成空字符串。 */
    fun hash(): ByteArray = sha256(listOf(phone, if (phoneAuto) "1" else "0", osNetwork ?: "", gnss ?: "").joinToString("|").toByteArray())

    fun json(): JSONObject = JSONObject()
        .put("source", "phone_clock").put("changeable", true)
        .put("phone", phone).put("phone_auto", phoneAuto)
        .put("os_network", osNetwork ?: JSONObject.NULL).put("gnss", gnss ?: JSONObject.NULL)
        .put("note_zh", NOTE_ZH).put("note_en", NOTE_EN)

    /**
     * 手机时间比核对时间快多少秒（慢就是负数）。先用系统网络时间，没有再用卫星时间；两个都没有返回 null。
     * 相差超过 [GAP_LIMIT_SECONDS] 时，信息页、验证网页和证据报告都要写出差了多少（F7 第 4 条）。
     */
    fun gapSeconds(): Long? {
        val other = osNetwork ?: gnss ?: return null
        return Duration.between(Instant.parse(other), OffsetDateTime.parse(phone).toInstant()).seconds
    }

    companion object {
        const val NOTE_ZH = "这个时间来自手机时钟，可以被更改，不能单独证明拍摄时间。只有另外带有第三方时间戳时，才能证明照片最晚在那个时间已经存在。"
        const val NOTE_EN = "This time comes from the phone's clock. It can be changed, so on its own it does not prove when the photo was taken. " +
            "Only a separate third-party timestamp proves that the photo existed by that time."

        /** 写进 EXIF 的 UserComment 的那一句。 */
        const val EXIF_NOTE = "Time from phone clock; it can be changed. 时间来自手机时钟，可以被更改。"
        const val GAP_LIMIT_SECONDS = 120L

        private val LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")

        /** 按下快门那一刻。network 和 gnss 是系统已经有的数，App 不用联网。 */
        fun of(shutter: Instant, zone: ZoneId, auto: Boolean, network: Instant?, gnss: Instant?) = TimeStatement(
            LOCAL.format(shutter.truncatedTo(ChronoUnit.SECONDS).atZone(zone).toOffsetDateTime()), auto, network?.let(::utc), gnss?.let(::utc))

        private fun utc(t: Instant): String = DateTimeFormatter.ISO_INSTANT.format(t.truncatedTo(ChronoUnit.SECONDS).atOffset(ZoneOffset.UTC).toInstant())

        private const val CLOCK = "([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})"
        private val PHONE_TIME = Regex("$CLOCK([+-])([0-9]{2}):([0-9]{2})")      // 手机时间：到秒，带时区
        private val UTC_TIME = Regex(CLOCK + "Z")                                // 系统网络时间、卫星时间：到秒，UTC

        /** 真有这一天、这一刻。 */
        private fun real(m: MatchResult): Boolean {
            val (y, mo, d, h, mi) = m.groupValues.subList(1, 6).map { it.toInt() }
            val sec = m.groupValues[6].toInt()
            val days = intArrayOf(31, if (y % 4 == 0 && (y % 100 != 0 || y % 400 == 0)) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
            return mo in 1..12 && d in 1..days[mo - 1] && h <= 23 && mi <= 59 && sec <= 59
        }

        /**
         * 从公开记录里读回来。格式不对就抛 IllegalArgumentException。
         * 每一项的写法都是定死的，和 sign_demo.py 的 good_time()、网页的 goodTime 是同一个规矩：外来的照片里写什么的都有，
         * 三处对同一个文件的结论必须相同，后面算相差多少时也不能出错。
         */
        fun parse(o: JSONObject): TimeStatement {
            val bad = IllegalArgumentException("时间说明的格式不对")
            if (o.opt("source") != "phone_clock" || o.opt("changeable") != true) throw bad
            val auto = o.opt("phone_auto") as? Boolean ?: throw bad
            val phone = o.opt("phone") as? String ?: throw bad
            val m = PHONE_TIME.matchEntire(phone) ?: throw bad
            val (oh, om) = m.groupValues.subList(8, 10).map { it.toInt() }
            if (!real(m) || om > 59 || oh * 60 + om > 18 * 60) throw bad         // 时区最多差 18 小时
            val utc = { name: String ->
                if (o.isNull(name)) null else (o.opt(name) as? String)?.takeIf { x -> UTC_TIME.matchEntire(x)?.let(::real) == true } ?: throw bad
            }
            return TimeStatement(phone, auto, utc("os_network"), utc("gnss"))
        }
    }
}

/** 第二签名（ML-DSA-65）在公开记录里的样子。sig 只有视频可以是 null。 */
class PqPart(val pub: ByteArray, val sig: ByteArray?)

/** 公开记录 app.ocam.record（PLAN.md 5.4）：放进 C2PA 声明，谁都看得到。 */
object Record {
    const val LABEL = "app.ocam.record"                                 // 标签别以 .v1 结尾，会被当成版本号去掉
    const val PQ_ALG = "ML-DSA-65"
    private val PQ_TAG = "ocam/pq/1".toByteArray()
    private val ID_TAG = "ocam/id/1".toByteArray()

    /** 第二签名签的内容。core 是去掉 C2PA 段的文件，也就是签名前的成品。 */
    fun pqMessage(core: ByteArray, commitments: List<ByteArray>, timeHash: ByteArray, rootDer: ByteArray): ByteArray {
        require(commitments.size == 8 && commitments.all { it.size == 32 } && timeHash.size == 32) { "承诺是 8 个，每个 32 字节" }
        return PQ_TAG + sha256(core) + commitments.reduce { a, b -> a + b } + timeHash + sha256(rootDer)
    }

    /** 指纹：由根证书和第二把公钥一起算出，发到区块链的就是它。没有第二签名时最后一段用 32 个 0。 */
    fun fingerprint(rootDer: ByteArray, pqPub: ByteArray?): String =
        sha256(ID_TAG, sha256(rootDer), if (pqPub == null || pqPub.isEmpty()) ByteArray(32) else sha256(pqPub)).hex()

    /** 指纹给人看的样子：4 个字符一组。 */
    fun groups(fingerprint: String): String = fingerprint.uppercase().chunked(4).joinToString(" ")

    /**
     * 从 C2PA 的库读出来的清单里找公开记录。和 tools/sign_demo.py 的 find_record() 一样。
     * 只认一条：在当前声明里，或者在当前声明经 parentOf 一路指到的那个声明里（补时间戳会在外面再套一层）。
     * 不能“从所有声明里找”：签名只管当前声明这一串，别人可以往文件里多塞一个声明，里面放一条假的记录（假的时间、假的承诺）。
     * 没有记录返回 null；这一串以外还有别的声明、一个声明里两条记录、格式不对，抛 IllegalArgumentException。
     */
    fun find(store: JSONObject): JSONObject? {
        val manifests = store.optJSONObject("manifests") ?: return null
        val seen = LinkedHashSet<String>()
        var label: String? = (store.opt("active_manifest") as? String)?.ifEmpty { null }
        var record: JSONObject? = null
        while (label != null && manifests.has(label) && seen.add(label)) {
            val m = manifests.optJSONObject(label) ?: break
            val got = records(m)
            if (got.isNotEmpty()) {
                require(got.size == 1) { "一个声明里有两条公开记录" }
                record = got[0]
                break
            }
            val up = m.optJSONArray("ingredients")
            label = if (up != null && up.length() == 1 && up.optJSONObject(0)?.opt("relationship") == "parentOf") (up.optJSONObject(0)?.opt("active_manifest") as? String)?.ifEmpty { null } else null
        }
        if (record == null) {
            require(manifests.keys().asSequence().none { k -> manifests.optJSONObject(k)?.let(::records)?.isNotEmpty() == true }) { "公开记录不在签名管着的声明里" }
            return null
        }
        require(manifests.length() == seen.size) { "照片里有多余的声明" }
        val v = (record.opt("v") as? Number)?.toDouble() ?: throw IllegalArgumentException("公开记录的格式不对")
        if (v > 1) throw NewerRecord()
        require(v == 1.0 && good(record)) { "公开记录的格式不对" }
        return record
    }

    /** 记录里的 base64 只认标准写法（有补位、没有空白），解出来的长度要正好。不是就抛 IllegalArgumentException。 */
    fun raw(text: Any?, size: Int): ByteArray {
        val bytes = Base64.getDecoder().decode(text as? String ?: throw IllegalArgumentException("公开记录的格式不对"))
        require(bytes.size == size && Base64.getEncoder().encodeToString(bytes) == text) { "公开记录的格式不对" }
        return bytes
    }

    /**
     * 公开记录里每一项的类型、写法、长度都对。和 sign_demo.py 的 good_record()、网页的 goodRecord 是同一个规矩：
     * 同一个文件，三处的结论必须相同，所以哪一处都不能比别处松。
     */
    private fun good(record: JSONObject): Boolean = try {
        val com = record.opt("commitments") as? JSONArray
        val pq = record.opt("pq")
        when {
            com == null || com.length() != 8 -> false
            !(record.isNull("pq") || pq is JSONObject) -> false
            else -> {
                (0 until 8).forEach { raw(com.opt(it), 32) }
                if (pq is JSONObject) {
                    require(pq.opt("alg") == PQ_ALG)
                    raw(pq.opt("pub"), SoftPq.PUB_BYTES)
                    if (!pq.isNull("sig")) raw(pq.opt("sig"), SoftPq.SIG_BYTES)
                }
                TimeStatement.parse(record.opt("time") as? JSONObject ?: throw IllegalArgumentException())
                true
            }
        }
    } catch (e: IllegalArgumentException) {
        false
    }

    /** 记录是比这一版更新的 App 写的。不是伪造，只是这一版读不了，要分开说。 */
    class NewerRecord : IllegalArgumentException("公开记录是新版本写的，这一版读不了")

    // 空白只认空格、制表符、回车、换行这四种：三处的“空白”各有各的范围，写死才一样
    private val ONE_CERT = Regex("[ \t\r\n]*-----BEGIN CERTIFICATE-----([A-Za-z0-9+/= \t\r\n]+)-----END CERTIFICATE-----[ \t\r\n]*")

    /**
     * 记录里的 signer 必须是正好一张证书的 PEM，除了空白一个字都不能多。返回这张证书的 DER；不是就抛 IllegalArgumentException。
     * 和 sign_demo.py 的 der() 一样。为什么这么严：C2PA 的库读信任锚时不看标签，任何 -----BEGIN xxx----- 段都算一张证书。
     * 只数“BEGIN CERTIFICATE”有几个的话，别人在后面夹一段标签不一样的，指纹照旧算第一张，信任锚却两张都认，等于谁都能冒充。
     * 交给库当信任锚的，永远是拿这里返回的 DER 重新写出来的那一份（[Certs.pem]），不是记录里的原文。
     */
    fun signerDer(signer: String): ByteArray {
        val m = ONE_CERT.matchEntire(signer) ?: throw IllegalArgumentException("signer 不是正好一张证书")
        val text = m.groupValues[1].filterNot { it in " \t\r\n" }
        val der = try { Base64.getDecoder().decode(text) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("signer 不是正好一张证书") }
        val same = try { Certs.parse(der).encoded.contentEquals(der) } catch (e: java.security.cert.CertificateException) { false }
        // 证书后面不能跟着别的字节，base64 也不能有第二种写法
        require(same && Base64.getEncoder().encodeToString(der) == text) { "signer 不是正好一张证书" }
        return der
    }

    private fun records(manifest: JSONObject): List<JSONObject> {
        val a = manifest.optJSONArray("assertions") ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optString("label") == LABEL }.map { it.optJSONObject("data") ?: throw IllegalArgumentException("公开记录的格式不对") }
    }

    /** commitments 是 8 个 base64，顺序固定（Lockbox.FIELDS）；rootPem 是根证书。 */
    fun build(time: TimeStatement, commitments: List<String>, rootPem: String, pq: PqPart?): JSONObject {
        require(commitments.size == 8) { "承诺是 8 个" }
        val b64 = Base64.getEncoder()
        return JSONObject().put("v", 1).put("time", time.json()).put("commitments", JSONArray(commitments)).put("signer", rootPem)
            .put("pq", if (pq == null) JSONObject.NULL else JSONObject().put("alg", PQ_ALG).put("pub", b64.encodeToString(pq.pub)).put("sig", pq.sig?.let(b64::encodeToString) ?: JSONObject.NULL))
    }
}

/** ECDSA 签名的两种写法。安卓钥匙库给的是 DER，C2PA 要的是 r 和 s 各占固定长度、接在一起。 */
object EcdsaSig {
    /** DER -> r||s，各 n 个字节（P-384 是 48）。格式不对就抛 IllegalArgumentException。 */
    fun raw(der: ByteArray, n: Int): ByteArray {
        var p = 0
        fun u8() = if (p < der.size) der[p++].toInt() and 0xFF else throw IllegalArgumentException("签名的格式不对")
        fun len(): Int {
            val a = u8()
            if (a < 0x80) return a
            require(a == 0x81) { "签名的格式不对" }                     // P-521 的签名也不到 256 字节
            return u8()
        }
        fun int(out: ByteArray, at: Int) {
            require(u8() == 0x02) { "签名的格式不对" }
            var m = len()
            require(m >= 1 && p + m <= der.size) { "签名的格式不对" }
            while (m > 1 && der[p] == 0.toByte()) { p++; m-- }           // 最高位是 1 时，前面垫了一个 0
            require(m <= n) { "签名的格式不对" }
            System.arraycopy(der, p, out, at + n - m, m)
            p += m
        }
        require(u8() == 0x30) { "签名的格式不对" }
        require(len() == der.size - p) { "签名的格式不对" }
        val out = ByteArray(2 * n)
        int(out, 0); int(out, n)
        require(p == der.size) { "签名的格式不对" }
        return out
    }
}
