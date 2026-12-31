package app.ocam.sign

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import org.bouncycastle.jce.provider.BouncyCastleProvider

/**
 * ML-DSA-65（FIPS 204）的软件实现，用包里带的 BouncyCastle。两个用处：
 * 1. 验证第二签名：不管签名的那把钥匙放在哪里，验证只要公钥。
 * 2. 这台设备的钥匙库不支持 ML-DSA 时，退到软件钥匙（F8 第 1 条）：私钥由调用的人用钥匙库里的 AES 钥匙加密保存。
 * 不碰安卓的接口，电脑上也能测。
 */
object SoftPq {
    const val PUB_BYTES = 1952
    const val SIG_BYTES = 3309
    private val bc = BouncyCastleProvider()

    // ML-DSA-65 公钥的标准包装（SubjectPublicKeyInfo）开头固定是这 22 个字节，后面就是 1952 字节的公钥本身
    private val SPKI_HEAD = byteArrayOf(0x30, 0x82.toByte(), 0x07, 0xB2.toByte(), 0x30, 0x0B, 0x06, 0x09, 0x60, 0x86.toByte(), 0x48, 0x01, 0x65, 0x03, 0x04, 0x03, 0x12, 0x03, 0x82.toByte(), 0x07, 0xA1.toByte(), 0x00)

    class Pair(val pub: ByteArray, val pkcs8: ByteArray)

    /** 现生成一把。pub 是原始公钥；pkcs8 是私钥，调用的人要加密以后才能落盘。 */
    fun generate(random: SecureRandom = SecureRandom()): Pair {
        val pair = KeyPairGenerator.getInstance("ML-DSA", bc).apply { initialize(org.bouncycastle.jcajce.spec.MLDSAParameterSpec.ml_dsa_65, random) }.generateKeyPair()
        return Pair(raw(pair.public.encoded), pair.private.encoded)
    }

    fun sign(pkcs8: ByteArray, message: ByteArray): ByteArray {
        val key = KeyFactory.getInstance("ML-DSA", bc).generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        return Signature.getInstance("ML-DSA", bc).run { initSign(key); update(message); sign() }
    }

    /** pub 是原始公钥。长度不对、签名不对，都返回 false。 */
    fun verify(pub: ByteArray, message: ByteArray, sig: ByteArray): Boolean {
        if (pub.size != PUB_BYTES || sig.size != SIG_BYTES) return false
        return try {
            val key = KeyFactory.getInstance("ML-DSA", bc).generatePublic(X509EncodedKeySpec(SPKI_HEAD + pub))
            Signature.getInstance("ML-DSA", bc).run { initVerify(key); update(message); verify(sig) }
        } catch (e: java.security.GeneralSecurityException) {
            false
        }
    }

    /** 标准包装（SubjectPublicKeyInfo）-> 原始公钥。不是 ML-DSA-65 的就抛 IllegalArgumentException。 */
    fun raw(spki: ByteArray): ByteArray {
        require(spki.size == SPKI_HEAD.size + PUB_BYTES && SPKI_HEAD.indices.all { spki[it] == SPKI_HEAD[it] }) { "不是 ML-DSA-65 的公钥" }
        return spki.copyOfRange(SPKI_HEAD.size, spki.size)
    }
}
