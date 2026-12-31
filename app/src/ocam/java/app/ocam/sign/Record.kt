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
        fun realTime(y: Int, mo: Int, d: Int, h: Int, mi: Int, sec: Int): Boolean {
            val days = intArrayOf(31, if (y % 4 == 0 && (y % 100 != 0 || y % 400 == 0)) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
            return mo in 1..12 && d in 1..days[mo - 1] && h <= 23 && mi <= 59 && sec <= 59
        }

        private fun real(m: MatchResult): Boolean = m.groupValues.subList(1, 7).map { it.toInt() }.let { v -> realTime(v[0], v[1], v[2], v[3], v[4], v[5]) }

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
            // 两句固定的说明一个字都不能改：不查的话，别人换成“已由第三方证明”，界面照着显示就出事了
            if (o.opt("note_zh") != NOTE_ZH || o.opt("note_en") != NOTE_EN) throw bad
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
        // 没有清单：没有记录。写了但不是“名字 → 声明”的样子，或者哪个声明不是对象：格式不对
        val all = store.opt("manifests")
        if (all == null || all == JSONObject.NULL) return null
        val manifests = all as? JSONObject ?: throw IllegalArgumentException("清单的格式不对")
        require(manifests.keys().asSequence().all { manifests.opt(it) is JSONObject }) { "清单的格式不对" }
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

    const val SIGNER_MOST = 4096                                        // signer 最多这么多个字符

    // 空白只认空格、制表符、回车、换行这四种：三处的“空白”各有各的范围，写死才一样
    private val ONE_CERT = Regex("[ \t\r\n]*-----BEGIN CERTIFICATE-----([A-Za-z0-9+/= \t\r\n]+)-----END CERTIFICATE-----[ \t\r\n]*")

    /**
     * 记录里的 signer 必须是正好一张证书的 PEM，除了空白一个字都不能多。返回这张证书的 DER；不是就抛 IllegalArgumentException。
     * 和 sign_demo.py 的 der() 一样。为什么这么严：C2PA 的库读信任锚时不看标签，任何 -----BEGIN xxx----- 段都算一张证书。
     * 只数“BEGIN CERTIFICATE”有几个的话，别人在后面夹一段标签不一样的，指纹照旧算第一张，信任锚却两张都认，等于谁都能冒充。
     * 交给库当信任锚的，永远是拿这里返回的 DER 重新写出来的那一份（[Certs.pem]），不是记录里的原文。
     */
    fun signerDer(signer: String): ByteArray {
        // 最长 SIGNER_MOST 个字符，和 sign_demo.py 一样：这种根证书连空白不到一千个字符，再长的不用看
        val m = (if (signer.length <= SIGNER_MOST) ONE_CERT.matchEntire(signer) else null) ?: throw IllegalArgumentException("signer 不是正好一张证书")
        val text = m.groupValues[1].filterNot { it in " \t\r\n" }
        val der = try { Base64.getDecoder().decode(text) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("signer 不是正好一张证书") }
        // base64 不能有第二种写法；证书要是这个 App 做出来的那种，后面不能跟着别的字节
        require(Base64.getEncoder().encodeToString(der) == text && rootShape(der)) { "signer 不是正好一张证书" }
        return der
    }

    /** DER 里的一项：标签、内容、连头带内容。 */
    private class Tlv(val tag: Int, val body: ByteArray, val all: ByteArray)

    /** 严格的 DER：把一层里的各项拆出来。长度的写法不是最短的、对不上，抛 IllegalArgumentException。 */
    private fun tlv(b: ByteArray): List<Tlv> {
        val out = ArrayList<Tlv>()
        var p = 0
        while (p < b.size) {
            require(p + 2 <= b.size)
            var n = b[p + 1].toInt() and 0xFF
            var head = 2
            if (n >= 0x80) {
                val k = n - 0x80
                require(k in 1..3 && p + 2 + k <= b.size && b[p + 2].toInt() != 0)
                n = (0 until k).fold(0) { acc, i -> acc * 256 + (b[p + 2 + i].toInt() and 0xFF) }
                head += k
                require(n >= 0x80)
            }
            require(p + head + n <= b.size)
            out += Tlv(b[p].toInt() and 0xFF, b.copyOfRange(p + head, p + head + n), b.copyOfRange(p, p + head + n))
            p += head + n
        }
        return out
    }

    /** DER 里的正整数：不是 0，写法最短，不超过 most 个字节。 */
    private fun uint(x: Tlv, most: Int): Boolean {
        val c = x.body
        return x.tag == 2 && c.size in 1..most && c[0] >= 0 && (c[0].toInt() != 0 || (c.size > 1 && c[1] < 0))
    }

    private val CERT_TIME = Regex("([0-9]{2,4})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})Z")

    /** 证书里的时间：2049 年以前 YYMMDDHHMMSSZ，2050 年以后 YYYYMMDDHHMMSSZ，真有这一刻。 */
    private fun certTime(x: Tlv): Boolean {
        if ((x.tag != 0x17 || x.body.size != 13) && (x.tag != 0x18 || x.body.size != 15)) return false
        val m = CERT_TIME.matchEntire(String(x.body, Charsets.ISO_8859_1)) ?: return false
        val v = m.groupValues.drop(1).map { it.toInt() }
        val y = if (x.tag == 0x17) v[0] + (if (v[0] >= 50) 1900 else 2000) else v[0]
        return (x.tag == 0x17 || y >= 2050) && TimeStatement.realTime(y, v[1], v[2], v[3], v[4], v[5])
    }

    private fun hexBytes(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private val ALG = hexBytes("300a06082a8648ce3d040303")                                               // ecdsa-with-SHA384
    private val NAME = hexBytes("3016311430120603550403") + byteArrayOf(0x0c, 0x0b) + Certs.ROOT_NAME.toByteArray()     // CN=Device Root
    private val SPKI = hexBytes("3076301006072a8648ce3d020106052b8104002203620004")                      // P-384 的公钥，后面跟 96 个字节
    private val EXTS = listOf("30120603551d130101ff040830060101ff020100",                                // 能签发证书，下面不能再有一级
        "300e0603551d0f0101ff040403020106",                                                              // 用途：签证书、签吊销表
        "301d0603551d0e04160414", "301f0603551d23041830168014").map(::hexBytes)                          // 自己的钥匙编号、签发者的钥匙编号，后面各跟 20 个字节

    /**
     * der 是不是这个 App 做出来的那种根证书，逐字节照模板对：版本、序号、算法、名字、有效期、P-384 公钥、四个扩展项、签名，一项不多一项不少。
     * 和 sign_demo.py 的 root_shape()、网页的 rootShape 是同一个模板。不靠各家的证书解析库来判断“是不是一张证书”：
     * 手机、电脑、浏览器里的库松紧不一样，同一个文件会得出不同的结论（第三轮验收时查出来的）。
     */
    fun rootShape(der: ByteArray): Boolean = try {
        val top = tlv(der).single()
        val (tbs, alg, sig) = tlv(top.body).also { require(it.size == 3) }
        val f = tlv(tbs.body).also { require(it.size == 8) }                    // 版本、序号、算法、签发者、有效期、主体、公钥、扩展项
        val times = tlv(f[4].body).also { require(it.size == 2) }
        require(sig.body.isNotEmpty())
        val pair = tlv(sig.body.copyOfRange(1, sig.body.size)).single()
        val rs = tlv(pair.body).also { require(it.size == 2) }
        val box = tlv(f[7].body).single()
        val e = tlv(box.body).map { it.all }.also { require(it.size == 4) }
        fun starts(x: ByteArray, head: ByteArray, more: Int) = x.size == head.size + more && head.indices.all { x[it] == head[it] }
        top.tag == 0x30 && tbs.tag == 0x30 && f[0].all.contentEquals(hexBytes("a003020102")) && uint(f[1], 20) && f[2].all.contentEquals(ALG) && f[3].all.contentEquals(NAME) &&
            f[4].tag == 0x30 && certTime(times[0]) && certTime(times[1]) && f[5].all.contentEquals(NAME) && starts(f[6].all, SPKI, 96) &&
            f[7].tag == 0xA3 && box.tag == 0x30 && e[0].contentEquals(EXTS[0]) && e[1].contentEquals(EXTS[1]) && starts(e[2], EXTS[2], 20) && starts(e[3], EXTS[3], 20) &&
            e[2].copyOfRange(e[2].size - 20, e[2].size).contentEquals(e[3].copyOfRange(e[3].size - 20, e[3].size)) &&
            alg.all.contentEquals(ALG) && sig.tag == 3 && sig.body[0].toInt() == 0 && pair.tag == 0x30 && uint(rs[0], 49) && uint(rs[1], 49)
    } catch (e: IllegalArgumentException) {
        false
    } catch (e: NoSuchElementException) {
        false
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
