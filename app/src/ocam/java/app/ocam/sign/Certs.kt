package app.ocam.sign

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

// 对应 tools/sign_demo.py 的 Identity.cert。C2PA 不接受单张自签证书，所以用同一把钥匙签两张：一张根证书，一张签名证书。
// 证书里不写名字（F6 第 5 条）：只有 “Device Root”、“Device Signing Key” 两个固定的称呼和 App 的代号。
// 这个文件不碰安卓的接口：私钥只要能拿来做 SHA384withECDSA 就行，安卓钥匙库里取不出来的那种也可以。

object Certs {
    const val ROOT_NAME = "Device Root"
    const val LEAF_NAME = "Device Signing Key"

    /**
     * 签名证书的主题里要有一个“组织名”。没有的话，内置旧版库（0.90）的验证工具（c2patool 0.27.23 就是）会把签名判成不对，
     * 新版库（0.92）才认。验证工具把它显示成“签发者”。写的是 App 的代号，每台手机都一样，不是人名。
     */
    const val ORG_NAME = "ocam"
    private const val ROOT_DAYS = 9000L                                 // 约 24 年，以后不换（F8 第 4 条）
    private const val LEAF_DAYS = 8900L

    /**
     * 证书从这一天起有效，不是从生成那一刻起。原因：C2PA 的库签名时要求“现在”在证书的有效期里，而“现在”是手机的钟。
     * 用户把钟调到过去（F7-2 试的是 2020 年），或者手机断电以后钟回到很早，从生成那一刻起有效的证书就签不了名。
     * 这两张证书是手机自己签的，可信靠的是公布的指纹，不是有效期，所以往前写不损失什么。
     * 这一点和 tools/sign_demo.py 不一样（它在电脑上跑，钟是对的，写的是“现在往前 5 分钟”）。
     */
    val VALID_FROM: Instant = Instant.parse("2000-01-01T00:00:00Z")

    class Pair(val root: X509Certificate, val leaf: X509Certificate) {
        val rootPem: String get() = pem(root)
        /** 给 C2PA 的证书链：签名证书在前，根证书在后。 */
        val chainPem: String get() = pem(leaf) + pem(root)
    }

    fun make(pub: PublicKey, key: PrivateKey, now: Instant = Instant.now(), random: SecureRandom = SecureRandom()): Pair =
        Pair(one(pub, key, true, now, random), one(pub, key, false, now, random))

    private fun one(pub: PublicKey, key: PrivateKey, ca: Boolean, now: Instant, random: SecureRandom): X509Certificate {
        val serial = BigInteger(159, random).setBit(158)                // 正数，不到 20 个字节，够随机
        val from = Date.from(VALID_FROM)
        val to = Date.from(now.plus(Duration.ofDays(if (ca) ROOT_DAYS else LEAF_DAYS)))
        val ids = JcaX509ExtensionUtils()
        val b = X509v3CertificateBuilder(X500Name("CN=$ROOT_NAME"), serial, from, to, X500Name(if (ca) "CN=$ROOT_NAME" else "O=$ORG_NAME,CN=$LEAF_NAME"), SubjectPublicKeyInfo.getInstance(pub.encoded))
        b.addExtension(Extension.basicConstraints, true, if (ca) BasicConstraints(0) else BasicConstraints(false))
        b.addExtension(Extension.keyUsage, true, KeyUsage(if (ca) KeyUsage.keyCertSign or KeyUsage.cRLSign else KeyUsage.digitalSignature))
        b.addExtension(Extension.subjectKeyIdentifier, false, ids.createSubjectKeyIdentifier(pub))
        b.addExtension(Extension.authorityKeyIdentifier, false, ids.createAuthorityKeyIdentifier(pub))
        if (!ca) b.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_emailProtection))
        val der = b.build(JcaContentSignerBuilder("SHA384withECDSA").build(key)).encoded
        return parse(der)
    }

    fun parse(der: ByteArray): X509Certificate = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    fun pem(c: X509Certificate): String = pem(c.encoded)

    fun pem(der: ByteArray): String =
        "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END CERTIFICATE-----\n"

    /** 一串 PEM 里的每一张证书，按出现的顺序。 */
    fun fromPem(text: String): List<X509Certificate> =
        Regex("-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----", RegexOption.DOT_MATCHES_ALL).findAll(text)
            .map { parse(Base64.getMimeDecoder().decode(it.groupValues[1])) }.toList()
}
