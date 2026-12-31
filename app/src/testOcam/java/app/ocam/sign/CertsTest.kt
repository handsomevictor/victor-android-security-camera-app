package app.ocam.sign

import app.ocam.Fixtures.prop
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import java.security.KeyPairGenerator
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 两张 C2PA 证书（F8 第 4 条、F6 第 5 条）。照 tools/sign_demo.py 的 Identity.cert 做，这里逐项核对；只有“从哪天起有效”不一样，原因见 Certs.VALID_FROM。 */
class CertsTest {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
    private val now = Instant.parse("2026-12-26T12:00:00Z")
    private val certs = Certs.make(pair.public, pair.private, now)

    @Test fun `根证书和签名证书：同一把钥匙，名字是固定的两个称呼，有效期约 24 年`() {
        val (root, leaf) = certs.root to certs.leaf
        assertEquals("CN=Device Root", root.subjectX500Principal.name)
        assertEquals("CN=Device Root", root.issuerX500Principal.name)
        assertEquals("CN=Device Signing Key,O=ocam", leaf.subjectX500Principal.name)        // 没有 O，旧版的验证工具不认（见 Certs.ORG_NAME）
        assertEquals("CN=Device Root", leaf.issuerX500Principal.name)
        assertArrayEquals(pair.public.encoded, root.publicKey.encoded)
        assertArrayEquals(pair.public.encoded, leaf.publicKey.encoded)
        assertEquals("SHA384withECDSA", root.sigAlgName)
        assertEquals("SHA384withECDSA", leaf.sigAlgName)
        assertEquals(Instant.parse("2000-01-01T00:00:00Z"), root.notBefore.toInstant())      // 不是从生成那一刻起：手机的钟被调到过去时也要能签（F7-2）
        assertEquals(root.notBefore, leaf.notBefore)
        assertEquals(now.plus(Duration.ofDays(9000)), root.notAfter.toInstant())
        assertEquals(now.plus(Duration.ofDays(8900)), leaf.notAfter.toInstant())
        assertNotEquals(root.serialNumber, leaf.serialNumber)
        for (c in listOf(root, leaf)) assertTrue(c.serialNumber.signum() > 0 && c.serialNumber.toByteArray().size <= 20)
    }

    @Test fun `扩展项和参考代码的一样：根证书能签证书，签名证书只能签名`() {
        val (root, leaf) = certs.root to certs.leaf
        assertEquals(0, root.basicConstraints)                          // 是 CA，下面不能再有 CA
        assertEquals(-1, leaf.basicConstraints)                         // 不是 CA
        // KeyUsage 的 9 位：digitalSignature、nonRepudiation、keyEncipherment、dataEncipherment、keyAgreement、keyCertSign、cRLSign、encipherOnly、decipherOnly
        assertEquals(listOf(false, false, false, false, false, true, true, false, false), root.keyUsage.toList())
        assertEquals(listOf(true, false, false, false, false, false, false, false, false), leaf.keyUsage.toList())
        assertEquals(listOf("1.3.6.1.5.5.7.3.4"), leaf.extendedKeyUsage)   // emailProtection：C2PA 认的用途之一
        assertEquals(null, root.extendedKeyUsage)
        assertEquals(setOf("2.5.29.19", "2.5.29.15"), root.criticalExtensionOIDs)
        assertEquals(setOf("2.5.29.19", "2.5.29.15"), leaf.criticalExtensionOIDs)
        assertEquals(setOf("2.5.29.14", "2.5.29.35"), root.nonCriticalExtensionOIDs)
        assertEquals(setOf("2.5.29.14", "2.5.29.35", "2.5.29.37"), leaf.nonCriticalExtensionOIDs)
        assertArrayEquals(root.getExtensionValue("2.5.29.14"), leaf.getExtensionValue("2.5.29.14"))    // 同一把钥匙，钥匙的标识一样
    }

    @Test fun `签名证书能一路验到根证书；换一张根证书就验不过`() {
        val f = CertificateFactory.getInstance("X.509")
        val validate = { anchor: java.security.cert.X509Certificate ->
            CertPathValidator.getInstance("PKIX").validate(f.generateCertPath(listOf(certs.leaf)), PKIXParameters(setOf(TrustAnchor(anchor, null))).apply {
                isRevocationEnabled = false; date = java.util.Date.from(now.plusSeconds(60)) })
        }
        validate(certs.root)
        certs.root.verify(pair.public)
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        val theirs = Certs.make(other.public, other.private, now)
        try { validate(theirs.root); throw AssertionError("应该验不过") } catch (e: java.security.GeneralSecurityException) { /* 对 */ }
    }

    @Test fun `证书里不写名字：除了两个固定的称呼，没有别的文字`() {
        for (c in listOf(certs.root, certs.leaf)) {
            assertEquals(null, c.subjectAlternativeNames)
            assertEquals(null, c.issuerAlternativeNames)
            // 公钥、签名、序列号、钥匙的指纹是随机的字节，大约每三十次会碰巧连出六个字母（2026-12-31 推送前的测试里碰上过）。
            // 那不是写进去的字：先把这几块拿掉，剩下的每次都一样
            var der = c.encoded
            for (part in listOf(c.publicKey.encoded, c.signature, c.serialNumber.toByteArray(), c.getExtensionValue("2.5.29.14"), c.getExtensionValue("2.5.29.35"))) {
                if (part == null || part.size < 8) continue
                val at = (0..der.size - part.size).firstOrNull { i -> part.indices.all { der[i + it] == part[it] } } ?: continue
                der = der.copyOfRange(0, at) + der.copyOfRange(at + part.size, der.size)
            }
            assertTrue("随机的几块没拿掉：${c.encoded.size - der.size} 字节", c.encoded.size - der.size >= c.publicKey.encoded.size + c.signature.size)
            val text = String(der, Charsets.ISO_8859_1)
            val words = Regex("[A-Za-z][A-Za-z ]{3,}").findAll(text).map { it.value.trim() }.filter { it.length >= 4 }.toSet()
            assertTrue("证书里多了文字：$words", words.all { w -> Certs.ROOT_NAME.contains(w) || Certs.LEAF_NAME.contains(w) || w == Certs.ORG_NAME || w.length < 6 })
        }
    }

    @Test fun `写成 PEM 再读回来不变，顺序是签名证书在前`() {
        val back = Certs.fromPem(certs.chainPem)
        assertEquals(2, back.size)
        assertArrayEquals(certs.leaf.encoded, back[0].encoded)
        assertArrayEquals(certs.root.encoded, back[1].encoded)
        assertArrayEquals(certs.root.encoded, Certs.fromPem(certs.rootPem).single().encoded)
        assertTrue(certs.rootPem.startsWith("-----BEGIN CERTIFICATE-----\n") && certs.rootPem.endsWith("\n-----END CERTIFICATE-----\n"))
        assertTrue(certs.rootPem.lines().all { it.length <= 64 })
        assertFalse(certs.chainPem.contains("PRIVATE"))
    }

    @Test fun `根证书正好是验证时认的那个样子，签名证书不是；换钥匙、换年份都一样`() = prop {
        // 验证时 signer 只认照模板逐字节对得上的根证书（Record.rootShape）。App 自己做出来的必须每一张都对得上：
        // 年份跨过 2050 年时证书里时间的写法会变，序号和签名的长度每次也不一样
        checkAll(60, Arb.long(946684800L, 4102444800L)) { sec ->
            val k = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
            val c = Certs.make(k.public, k.private, Instant.ofEpochSecond(sec))
            assertTrue(Record.rootShape(c.root.encoded))
            assertFalse(Record.rootShape(c.leaf.encoded))
            assertArrayEquals(c.root.encoded, Record.signerDer(c.rootPem))
            // 签名只有一种写法：s 换成 n − s，证书照样验得过，但认得出不是我们做的那一张
            assertTrue(Certs.lowS(c.root) && Certs.lowS(c.leaf))
            val twin = otherS(c.root)
            twin.verify(k.public)
            assertFalse(java.util.Arrays.equals(twin.encoded, c.root.encoded))
            assertFalse(Certs.lowS(twin))
            assertTrue("换了 s 的那一张，验证别人的照片时照样认（规矩里没有这一条）", Record.rootShape(twin.encoded))
            try { Record.signerDer(c.chainPem); throw AssertionError("两张证书不该认") } catch (e: IllegalArgumentException) { /* 对 */ }
            // 根证书随便改一个字节：要么不认，要么只是换了序号、钥匙、钥匙编号或签名里的数（模板里本来就不固定的地方）
            val der = c.root.encoded
            val at = (sec % der.size).toInt()
            val bad = der.clone().also { it[at] = (it[at].toInt() xor 0x20).toByte() }
            if (Record.rootShape(bad)) free++ else fixed++
        }
        assertTrue("改一个字节以后认的 $free 次、不认的 $fixed 次：两种都要有", free > 5 && fixed > 5)
    }

    /** 同一张证书，签名里的 s 换成 n − s。 */
    private fun otherS(c: java.security.cert.X509Certificate): java.security.cert.X509Certificate {
        val x = org.bouncycastle.asn1.x509.Certificate.getInstance(c.encoded)
        val rs = org.bouncycastle.asn1.ASN1Sequence.getInstance(x.signature.bytes)
        val n = (c.publicKey as java.security.interfaces.ECPublicKey).params.order
        val s = org.bouncycastle.asn1.ASN1Integer.getInstance(rs.getObjectAt(1)).positiveValue
        val sig = org.bouncycastle.asn1.DERSequence(arrayOf(rs.getObjectAt(0), org.bouncycastle.asn1.ASN1Integer(n.subtract(s)))).encoded
        return Certs.parse(org.bouncycastle.asn1.DERSequence(arrayOf(x.tbsCertificate, x.signatureAlgorithm, org.bouncycastle.asn1.DERBitString(sig))).encoded)
    }

    private var free = 0
    private var fixed = 0

    @Test fun `每次做出来的序列号都不一样`() {
        val again = Certs.make(pair.public, pair.private, now)
        assertNotEquals(certs.root.serialNumber, again.root.serialNumber)
        assertNotEquals(certs.leaf.serialNumber, again.leaf.serialNumber)
    }
}
