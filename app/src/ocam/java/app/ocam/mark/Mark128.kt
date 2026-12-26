package app.ocam.mark

import app.ocam.crypto.Keys
import app.ocam.crypto.hmacSha256
import java.math.BigInteger
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

// 对应 tools/ocam_ref.py 的第 2 节：隐形水印里的 128 位。
// 版本 4 位、时间 32 位、纬度 20 位、经度 20 位、钥匙编号 8 位、照片编号 20 位，再加 24 位校验，整块用 AES 加密。

/** 水印里读出来的内容。位置在 toString 里不显示：日志里不能出现位置。 */
data class Mark(val ver: Int, val t: Long, val keyId: Int, val no: Int, val lat: Double?, val lon: Double?) {
    override fun toString() = "Mark(ver=$ver, keyId=$keyId, no=$no)"
}

object Mark128 {
    const val EPOCH = 1767225600L                                       // 2026-01-01 UTC
    private const val NONE20 = (1 shl 20) - 1                           // 表示“没有位置”

    /** t 是 Unix 秒。没有位置时 lat 和 lon 都传 null。 */
    fun pack(k: Keys, t: Long, lat: Double?, lon: Double?, keyId: Int, no: Int): ByteArray {
        require(t - EPOCH in 0..0xFFFFFFFFL) { "时间超出范围" }
        require(keyId in 0..255 && no >= 0) { "编号超出范围" }
        require((lat == null) == (lon == null)) { "纬度和经度要么都有，要么都没有" }
        require(lat == null || (lat >= -90 && lat <= 90 && lon!! >= -180 && lon <= 180)) { "位置超出范围" }
        val q = { v: Double, lo: Double, span: Double -> minOf(NONE20 - 1, ((v - lo) / span * NONE20).toInt()) }
        val (la, lg) = if (lat == null) NONE20 to NONE20 else q(lat, -90.0, 180.0) to q(lon!!, -180.0, 360.0)
        var x = BigInteger.ZERO
        for ((v, n) in listOf(1L to 4, t - EPOCH to 32, la.toLong() to 20, lg.toLong() to 20, keyId.toLong() to 8, (no and 0xFFFFF).toLong() to 20)) x = x.shiftLeft(n).or(BigInteger.valueOf(v))
        val head = fixed(x, 13)
        val tag = hmacSha256(k.wmMac, head).copyOf(3)
        return aes(Cipher.ENCRYPT_MODE, k, head + tag)                  // 只有一个块，等于一次置换
    }

    /** 校验不过（钥匙不对，或者读错了）返回 null。 */
    fun unpack(k: Keys, ct: ByteArray): Mark? {
        require(ct.size == 16) { "密文是 16 个字节" }
        val b = aes(Cipher.DECRYPT_MODE, k, ct)
        if (!MessageDigest.isEqual(hmacSha256(k.wmMac, b.copyOf(13)).copyOf(3), b.copyOfRange(13, 16))) return null
        var x = BigInteger(1, b.copyOf(13))
        val take = { w: Int -> x.and(BigInteger.ONE.shiftLeft(w).subtract(BigInteger.ONE)).toLong().also { x = x.shiftRight(w) } }
        val no = take(20); val keyId = take(8); val lg = take(20); val la = take(20); val t = take(32); val ver = take(4)
        val none = la == NONE20.toLong()
        return Mark(ver.toInt(), t + EPOCH, keyId.toInt(), no.toInt(), if (none) null else (la + .5) / NONE20 * 180 - 90, if (none) null else (lg + .5) / NONE20 * 360 - 180)
    }

    private fun aes(mode: Int, k: Keys, block: ByteArray): ByteArray =
        Cipher.getInstance("AES/ECB/NoPadding").run { init(mode, SecretKeySpec(k.wmEnc, "AES")); doFinal(block) }

    private fun fixed(x: BigInteger, n: Int): ByteArray {
        val raw = x.toByteArray()
        val out = ByteArray(n)
        val m = minOf(n, raw.size)
        System.arraycopy(raw, raw.size - m, out, n - m, m)
        return out
    }
}
