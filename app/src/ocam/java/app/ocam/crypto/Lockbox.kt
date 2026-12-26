package app.ocam.crypto

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONException
import org.json.JSONObject

// 对应 tools/ocam_ref.py 的第 6 节：锁盒（AES-256-GCM，一张照片一把密钥）和逐项承诺。

/** 锁盒的格式不对。密钥不对或者内容被改过，抛的是 javax.crypto.AEADBadTagException。 */
class BadLockbox(message: String, cause: Throwable? = null) : IOException(message, cause)

object Lockbox {
    /** 锁盒里固定有这 8 项，顺序不变。关掉的项值是 "null"，从外面看不出关了哪几项。 */
    val FIELDS = listOf("name", "user", "place", "phone", "hwid", "note", "camera", "origin")
    private val MAGIC = "OC01".toByteArray()
    private val AAD = "ocam/1".toByteArray()
    private const val MAX = 1 shl 30

    /** 一项的随机数和值。值是一段 JSON 文字。 */
    class Field(val r: ByteArray, val value: String)

    /** 公开的那部分，放进 C2PA 声明。 */
    class Record(val payloadSha256: String, val commitments: List<String>)

    class Sealed(val blob: ByteArray, val record: Record)
    class Opened(val box: Map<String, Field>, val patch: ByteArray)

    /** 一项的承诺：公开它不会泄露别的项，拿到随机数和值的人能验证。 */
    fun commit(r: ByteArray, name: String, value: ByteArray): ByteArray {
        val n = name.toByteArray()
        require(n.size <= 0xFFFF) { "名字太长" }
        return sha256(byteArrayOf(1), r, ByteBuffer.allocate(2).putShort(n.size.toShort()).array(), n, ByteBuffer.allocate(4).putInt(value.size).array(), value)
    }

    /** fields：名称 -> JSON 文字；没给的项当作关掉。每张照片换盐，所以每把密钥只用一次，随机数可以固定是 0。 */
    fun seal(k: Keys, fields: Map<String, String>, patch: ByteArray, random: SecureRandom = SecureRandom()): Sealed {
        require(FIELDS.containsAll(fields.keys)) { "锁盒里没有这一项" }
        val salt = ByteArray(16).also(random::nextBytes)
        val rows = FIELDS.map { n -> Triple(n, ByteArray(32).also(random::nextBytes), utf8(fields[n] ?: "null")) }
        val b64 = Base64.getEncoder()
        val json = rows.joinToString(", ", "{\"v\": 1, \"f\": [", "]}") { (n, r, v) -> "[${quote(n)}, ${quote(b64.encodeToString(r))}, ${quote(String(v, Charsets.UTF_8))}]" }.toByteArray()
        val box = json.copyOf(json.size + (1024 - json.size % 1024) % 1024).also { it.fill(' '.code.toByte(), json.size) }      // 补齐长度
        val a = gcm(Cipher.ENCRYPT_MODE, photoKey(k, salt, "box/photo"), salt, box)
        val b = gcm(Cipher.ENCRYPT_MODE, photoKey(k, salt, "patch/photo"), salt, patch)
        val blob = ByteArrayOutputStream(28 + a.size + b.size).apply {
            write(MAGIC); write(salt); write(ByteBuffer.allocate(4).putInt(a.size).array()); write(a); write(ByteBuffer.allocate(4).putInt(b.size).array()); write(b)
        }.toByteArray()
        return Sealed(blob, Record(sha256(blob).hex(), rows.map { (n, r, v) -> b64.encodeToString(commit(r, n, v)) }))
    }

    fun unseal(k: Keys, blob: ByteArray): Opened {
        if (blob.size < 28 + 16 + 16 || !blob.copyOf(4).contentEquals(MAGIC)) throw BadLockbox("锁盒的格式不对")
        val salt = blob.copyOfRange(4, 20)
        val n = ByteBuffer.wrap(blob, 20, 4).int
        if (n < 16 || n > MAX || 28L + n > blob.size) throw BadLockbox("锁盒的格式不对")
        val m = ByteBuffer.wrap(blob, 24 + n, 4).int
        if (m < 16 || 28L + n + m != blob.size.toLong()) throw BadLockbox("锁盒的格式不对")           // 两个长度都要核对
        val box = gcm(Cipher.DECRYPT_MODE, photoKey(k, salt, "box/photo"), salt, blob.copyOfRange(24, 24 + n))
        val patch = gcm(Cipher.DECRYPT_MODE, photoKey(k, salt, "patch/photo"), salt, blob.copyOfRange(28 + n, blob.size))
        try {
            val o = JSONObject(String(box, Charsets.UTF_8))
            if (o.getInt("v") != 1) throw BadLockbox("锁盒的版本不认识")
            val f = o.getJSONArray("f")
            val out = LinkedHashMap<String, Field>()
            for (i in 0 until f.length()) {
                val row = f.getJSONArray(i)
                val r = Base64.getDecoder().decode(row.get(1) as String)
                if (row.length() != 3 || r.size != 32) throw BadLockbox("锁盒的内容不对")
                out[row.get(0) as String] = Field(r, row.get(2) as String)
            }
            if (out.keys.toList() != FIELDS) throw BadLockbox("锁盒的内容不对")
            return Opened(out, patch)
        } catch (e: JSONException) {
            throw BadLockbox("锁盒的内容不对", e)
        } catch (e: ClassCastException) {
            throw BadLockbox("锁盒的内容不对", e)
        } catch (e: IllegalArgumentException) {
            throw BadLockbox("锁盒的内容不对", e)
        }
    }

    /** 一张照片自己的密钥：由主密钥和这张照片的盐推出来。 */
    internal fun photoKey(k: Keys, salt: ByteArray, info: String): ByteArray = hkdf(k.boxMaster, salt, info.toByteArray(), 32)

    internal fun gcm(mode: Int, key: ByteArray, salt: ByteArray, data: ByteArray): ByteArray = aesGcm(mode, key, ByteArray(12), AAD + salt, data)

    /** AES-256-GCM，12 字节的 nonce，16 字节的标签。单独拿出来，是为了用 Wycheproof 的攻击样本直接测这一段。 */
    internal fun aesGcm(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray): ByteArray {
        require(key.size == 32 && nonce.size == 12) { "密钥要 32 字节，nonce 要 12 字节" }
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
            doFinal(data)
        }
    }

    private fun utf8(s: String): ByteArray = try {                      // 不成对的代理字符会被悄悄换成问号，所以先查
        Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(s)).let { b -> ByteArray(b.remaining()).also(b::get) }
    } catch (e: CharacterCodingException) {
        throw IllegalArgumentException("文字的编码不对", e)
    }

    /** 和 Python 的 json.dumps(ensure_ascii=False) 写出来的一样。 */
    internal fun quote(s: String): String = buildString(s.length + 2) {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c == '\b' -> append("\\b")
            c == '\u000c' -> append("\\f")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }
}

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
