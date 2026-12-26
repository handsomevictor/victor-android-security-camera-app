package app.ocam.crypto

import java.math.BigInteger
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// 对应 tools/ocam_ref.py 的第 1 节“密钥”。那个文件是标准，这里要和它算出一样的结果。

fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }

fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); parts.forEach(::update); doFinal() }

/** HKDF-SHA256（RFC 5869）。 */
fun hkdf(key: ByteArray, salt: ByteArray, info: ByteArray, n: Int): ByteArray {
    require(n in 1..255 * 32) { "长度不对" }
    val prk = hmacSha256(if (salt.isEmpty()) ByteArray(32) else salt, key)     // 没有盐就用 32 个 0，标准这么定的
    var block = ByteArray(0)
    var out = ByteArray(0)
    var i = 1
    while (out.size < n) {
        block = hmacSha256(prk, block, info, byteArrayOf(i.toByte()))
        out += block
        i++
    }
    return out.copyOf(n)
}

/** 从恢复密钥推出来的四把钥匙。不是 data class：不能让它被顺手打印出来。 */
class Keys private constructor(internal val wmEnc: ByteArray, internal val wmMac: ByteArray, internal val wmPads: ByteArray, internal val boxMaster: ByteArray) {
    override fun toString() = "Keys(不显示)"

    companion object {
        private val SALT = "ocam/v1".toByteArray()

        fun derive(recovery: ByteArray): Keys {
            require(recovery.size == 16) { "恢复密钥是 16 个字节" }
            val k = { name: String, n: Int -> hkdf(recovery, SALT, name.toByteArray(), n) }
            return Keys(k("wm/enc", 16), k("wm/mac", 32), k("wm/pads", 32), k("box/master", 32))
        }
    }
}

/** 恢复密钥写成人能抄的文字：OCK1- 加 28 个字符（16 字节加 12 位校验），4 个一组。 */
object RecoveryText {
    private const val B32 = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"         // 没有 I、L、O、U：抄的时候不会看错

    fun of(rk: ByteArray): String {
        require(rk.size == 16) { "恢复密钥是 16 个字节" }
        val check = BigInteger(1, sha256(rk).copyOf(2)).shiftRight(4)
        val x = BigInteger(1, rk).shiftLeft(12).or(check)
        val s = (27 downTo 0).map { B32[x.shiftRight(5 * it).toInt() and 31] }.joinToString("")
        return "OCK1-" + s.chunked(4).joinToString("-")
    }

    /** 认大小写、空格、横线，把 O 当 0，把 I 和 L 当 1。写错了返回 null。 */
    fun parse(text: String): ByteArray? {
        val t = text.trim().uppercase().replace("-", "").replace(" ", "")
        if (!t.startsWith("OCK1") || t.length != 32) return null
        val s = t.substring(4).replace('O', '0').replace('I', '1').replace('L', '1')
        var x = BigInteger.ZERO
        for (c in s) {
            val v = B32.indexOf(c)
            if (v < 0) return null
            x = x.shiftLeft(5).or(BigInteger.valueOf(v.toLong()))
        }
        val raw = x.shiftRight(12).toByteArray()                        // 可能多一个符号字节，也可能不足 16 个
        val rk = ByteArray(16)
        val n = minOf(16, raw.size)
        System.arraycopy(raw, raw.size - n, rk, 16 - n, n)
        return if (of(rk).substring(5).replace("-", "") == s) rk else null
    }
}
