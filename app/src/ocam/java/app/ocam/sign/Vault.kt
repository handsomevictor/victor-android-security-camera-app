package app.ocam.sign

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import app.ocam.crypto.Wrap
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

/** 钥匙放在哪里。 */
enum class Where {
    STRONGBOX,      // 独立安全芯片
    TEE,            // 处理器安全区
    KEYSTORE,       // 钥匙库里，但不在安全硬件里（模拟器是这样）
    WRAPPED,        // 软件钥匙：私钥用钥匙库里的 AES 钥匙加密后存在 App 私有目录
    NONE,           // 没有这把钥匙
}

/**
 * 这部手机的签名身份（F8）。两把私钥都取不出来；这里只有公开的东西和“拿去签”的入口。
 * 指纹由根证书和第二把公钥一起算出，见 [Record.fingerprint]。
 */
class Identity internal constructor(
    val certs: Certs.Pair,
    val pqPub: ByteArray?,                              // 第二把公钥（原始字节）；这台设备没有第二签名就是 null
    val ecWhere: Where,
    val pqWhere: Where,
    val created: Long,
    val ecBirth: List<ByteArray>,                       // P-384 钥匙的出生证明：一串证书（DER），从钥匙自己到厂商的根
    val pqBirth: List<ByteArray>,
    val pqNote: String?,                                // 第二把钥匙没放进钥匙库的原因；放进去了就是 null
    private val ecKey: PrivateKey,
    private val pq: ((ByteArray) -> ByteArray)?,
) {
    val rootDer: ByteArray get() = certs.root.encoded
    val fingerprint: String = Record.fingerprint(certs.root.encoded, pqPub)

    /** 钥匙号：指纹的第一个字节，写进隐形水印（PLAN.md 5.1）。 */
    val keyNo: Int = fingerprint.substring(0, 2).toInt(16)

    /** ES384 签名，写成 C2PA 要的 96 字节。 */
    fun signEc(data: ByteArray): ByteArray = EcdsaSig.raw(Signature.getInstance("SHA384withECDSA").run { initSign(ecKey); update(data); sign() }, 48)

    /** 第二签名（ML-DSA-65）。没有第二把钥匙返回 null。 */
    fun signPq(message: ByteArray): ByteArray? = pq?.invoke(message)
}

/**
 * 钥匙的保管（F8、A11）。第一次用时生成，以后一直是这一套：
 * - P-384：安卓钥匙库，放处理器安全区。不放独立安全芯片，它只保证支持 P-256（A9）。
 * - ML-DSA-65：先试钥匙库；不支持就用软件钥匙，私钥用钥匙库里的 AES 钥匙加密保存；系统低于 Android 17 就没有第二签名。
 * - 生成时申请出生证明（Key Attestation），只有这一次机会，证书链存进 identity.json。
 * - 不要求每次按指纹，否则锁屏时拍的照片签不了名。
 * dir 是 App 私有目录里的一个文件夹。name、sdk 和 keystorePq 只有测试才改：后两个用来走“系统不支持”和“钥匙库不支持”两条路。
 */
class Vault(private val dir: File, name: String = "ocam", private val sdk: Int = Build.VERSION.SDK_INT, private val keystorePq: Boolean = true, private val random: SecureRandom = SecureRandom()) {
    // 钥匙库里的名字。name 只有测试才改：测试用自己的一套，不碰 App 真的那一套
    private val ALIAS_EC = "$name.sign.ec"
    private val ALIAS_PQ = "$name.sign.pq"
    private val ALIAS_WRAP = "$name.wrap"

    private val store: KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
    private val file = File(dir, "identity.json")
    private val lostFile = File(dir, "identity.lost.json")
    private var cached: Identity? = null

    /** 给恢复密钥和软件钥匙加密用的 AES 钥匙，在钥匙库里，取不出来。 */
    val wrap: Wrap = object : Wrap {
        private fun key(): SecretKey {
            (store.getKey(ALIAS_WRAP, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
                init(KeyGenParameterSpec.Builder(ALIAS_WRAP, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        }

        override fun seal(plain: ByteArray): ByteArray = synchronized(this@Vault) {
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }      // nonce 由钥匙库自己随机生成
            c.iv + c.doFinal(plain)
        }

        override fun open(sealed: ByteArray): ByteArray = synchronized(this@Vault) {
            if (sealed.size < 12 + 16) throw IOException("解不开")
            val key = store.getKey(ALIAS_WRAP, null) as? SecretKey ?: throw IOException("加密用的钥匙不在了")
            try {
                Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12)); doFinal(sealed, 12, sealed.size - 12) }
            } catch (e: java.security.GeneralSecurityException) {
                throw IOException("解不开", e)
            }
        }
    }

    /** 这部手机的身份。第一次调用时生成，要几秒，别在主线程上调。 */
    @Synchronized fun identity(): Identity {
        cached?.let { return it }
        val id = if (!file.exists()) create() else load() ?: run {
            // 原来那一套确实没有了。把旧的身份文件留在旁边（里面只有公开的东西），钥匙页好告诉用户“签名身份换过”
            lostFile.delete()
            file.renameTo(lostFile)
            create()
        }
        cached = id
        return id
    }

    val exists: Boolean get() = file.exists()

    /** 这部手机的签名身份换过：原来那一套坏了或者不在了，现在用的是后来重新生成的。新照片的指纹和以前公布的不一样，要让用户知道。 */
    val lost: Boolean get() = lostFile.exists()

    private fun create(): Identity {
        // 走到这里说明没有完整的身份：上次生成到一半被打断留下的钥匙没有签过任何照片，可以放心删掉重来
        for (a in listOf(ALIAS_EC, ALIAS_PQ)) if (store.containsAlias(a)) store.deleteEntry(a)
        val challenge = ByteArray(32).also(random::nextBytes)
        val ec = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).apply {
            initialize(KeyGenParameterSpec.Builder(ALIAS_EC, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp384r1")).setDigests(KeyProperties.DIGEST_SHA384)
                .setAttestationChallenge(challenge).build())
        }.generateKeyPair()
        val ecBirth = store.getCertificateChain(ALIAS_EC).orEmpty().map { it.encoded }
        val certs = Certs.make(ec.public, ec.private, random = random)
        val now = System.currentTimeMillis()

        var pqPub: ByteArray? = null
        var pqWhere = Where.NONE
        var pqBirth = emptyList<ByteArray>()
        var wrapped: ByteArray? = null
        var pqNote: String? = "系统低于 Android 17"
        if (sdk >= ML_DSA_SDK) {
            // 钥匙库这条路要从头到尾走通才算数：生成、取出公钥、试签一次、用软件验得过。
            // 哪一步不行都退到软件钥匙；不然等到拍照时才发现签不了，那时已经没有退路
            val tried = runCatching {
                check(keystorePq) { "测试里关掉了" }
                val pair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_ML_DSA_65, PROVIDER).apply {
                    initialize(KeyGenParameterSpec.Builder(ALIAS_PQ, KeyProperties.PURPOSE_SIGN).setAttestationChallenge(challenge).build())
                }.generateKeyPair()
                val pub = SoftPq.raw(pair.public.encoded)
                val probe = "ocam".toByteArray()
                val sig = Signature.getInstance(KeyProperties.KEY_ALGORITHM_ML_DSA).run { initSign(pair.private); update(probe); sign() }
                check(SoftPq.verify(pub, probe, sig)) { "试签验不过" }
                pair to pub
            }
            val hard = tried.getOrNull()
            pqNote = tried.exceptionOrNull()?.let { "钥匙库不支持：" + it.javaClass.simpleName }     // 只记是哪一类错，不记错误里的字
            if (hard != null) {
                pqPub = hard.second
                pqWhere = where(hard.first.private)
                pqBirth = store.getCertificateChain(ALIAS_PQ).orEmpty().map { it.encoded }
            } else {
                runCatching { store.deleteEntry(ALIAS_PQ) }
                val soft = SoftPq.generate(random)
                pqPub = soft.pub
                pqWhere = Where.WRAPPED
                wrapped = wrap.seal(soft.pkcs8)
                soft.pkcs8.fill(0)
            }
        }
        val b64 = Base64.getEncoder()
        val chain = { c: List<ByteArray> -> JSONArray(c.map(b64::encodeToString)) }
        val o = JSONObject().put("v", 1).put("created", now)
            .put("root", b64.encodeToString(certs.root.encoded)).put("leaf", b64.encodeToString(certs.leaf.encoded))
            .put("ec_where", where(ec.private).name).put("ec_birth", chain(ecBirth))
            .put("pq_where", pqWhere.name).put("pq_birth", chain(pqBirth)).put("pq_note", pqNote ?: JSONObject.NULL)
            .put("pq_pub", pqPub?.let(b64::encodeToString) ?: JSONObject.NULL).put("pq_wrapped", wrapped?.let(b64::encodeToString) ?: JSONObject.NULL)
        dir.mkdirs()
        val tmp = File(dir, "identity.json.tmp")
        tmp.outputStream().use { it.write(o.toString().toByteArray()); it.fd.sync() }       // 这个文件最后才写，而且是改名换上去的：有它就说明整套都齐了
        if (!tmp.renameTo(file)) throw IOException("身份存不进去")
        return checkNotNull(load()) { "刚生成的身份读不回来" }
    }

    /**
     * 确实没有了（文件坏了、证书或第二把公钥和钥匙对不上，或者钥匙库里的钥匙不在了）返回 null，调用的地方会重新生成一套。
     * 钥匙还在、只是这一次没取出来，或者文件是新版本写的：抛 IOException。这两种不能当成没有，否则会把还能用的钥匙删掉。
     * “钥匙不在了”只看 getKey 返回 null：钥匙库出错时它会抛异常，而 containsAlias 出错时也返回 false，不能拿来判断。
     */
    private fun load(): Identity? {
        // 嵌套几十万层的文件会把解析器的栈撑爆：也是坏了，不能让它每次打开都崩
        val o = try { JSONObject(file.readText()) } catch (e: org.json.JSONException) { return null } catch (e: StackOverflowError) { return null }
        try {
            if (o.getInt("v") > 1) throw IOException("钥匙的文件是新版本写的，这一版读不了")
            if (o.getInt("v") != 1) return null                         // 0、负数：不是哪个版本写的，文件坏了
            val d = Base64.getDecoder()
            // 出生证明、生成时间、钥匙在哪：只是给人看的，不参与签名。这几项坏了或者没了，钥匙和证书还好就接着用，不能为了它们把身份换掉
            val list = { name: String -> runCatching { o.getJSONArray(name).let { a -> (0 until a.length()).map { d.decode(a.getString(it)) } } }.getOrDefault(emptyList()) }
            val ecKey = store.getKey(ALIAS_EC, null) as? PrivateKey ?: return null
            val pqWhere = Where.valueOf(o.getString("pq_where"))
            val pqPub = if (o.isNull("pq_pub")) null else d.decode(o.getString("pq_pub"))
            val pq: ((ByteArray) -> ByteArray)? = when (pqWhere) {
                Where.NONE -> null
                Where.WRAPPED -> {
                    if (store.getKey(ALIAS_WRAP, null) == null) return null
                    val sealed = d.decode(o.getString("pq_wrapped"));
                    { m: ByteArray -> wrap.open(sealed).let { key -> try { SoftPq.sign(key, m) } finally { key.fill(0) } } }
                }
                else -> {
                    val key = store.getKey(ALIAS_PQ, null) as? PrivateKey ?: return null;
                    { m: ByteArray -> Signature.getInstance(KeyProperties.KEY_ALGORITHM_ML_DSA).run { initSign(key); update(m); sign() } }
                }
            }
            if ((pqWhere == Where.NONE) != (pqPub == null) || (pqPub != null && pqPub.size != SoftPq.PUB_BYTES)) return null
            // 两张证书要和钥匙库里那把钥匙对得上，签名都要对。文件里哪怕只坏一个字节，指纹就不是原来公布的那个了，不能悄悄接着用
            val certs = try { Certs.Pair(Certs.parse(d.decode(o.getString("root"))), Certs.parse(d.decode(o.getString("leaf")))) } catch (e: java.security.cert.CertificateException) { return null }
            // 用钥匙库里的钥匙试签一次，拿证书里的公钥去验。不去问钥匙库“这把钥匙的公钥是什么”：它出错时也回答“没有”，
            // 那样会把只是暂时取不出来的钥匙当成没了。试签失败会抛异常，走到下面的“暂时取不出来”
            val probe = "ocam".toByteArray()
            val sig = Signature.getInstance("SHA384withECDSA").run { initSign(ecKey); update(probe); sign() }
            val pub = certs.leaf.publicKey
            val sound = try {
                certs.root.verify(pub); certs.leaf.verify(pub)
                certs.root.publicKey.encoded.contentEquals(pub.encoded) &&
                    // 根证书得是这个 App 做出来的那一种写法，一个字节都不能换：照片的指纹是照它的字节算的。
                    // 只验签名不够：签名里的 s 换成 n − s 照样验得过，字节却变了，指纹就悄悄换了
                    Record.rootShape(certs.root.encoded) && Certs.lowS(certs.root) && Certs.lowS(certs.leaf) &&
                    certs.root.basicConstraints >= 0 && certs.leaf.basicConstraints < 0 &&          // 根证书是能签发证书的那张，签名证书不是：两张不能放反、不能是同一张
                    Signature.getInstance("SHA384withECDSA").run { initVerify(pub); update(probe); verify(sig) }
            } catch (e: java.security.GeneralSecurityException) { false }
            if (!sound) return null
            // 第二把钥匙也试签一次。包起来的软件钥匙解不开（文件里那一段坏了）、签出来的和公钥对不上，都是原来那一套没了；
            // 钥匙库自己出错不算，照样抛出去，下次再试
            if (pq != null) {
                val s = try {
                    pq(probe)
                } catch (e: IOException) {
                    if (e.cause == null || e.cause is javax.crypto.AEADBadTagException) return null else throw e
                }
                if (!SoftPq.verify(pqPub!!, probe, s)) return null
            }
            val ecWhere = Where.entries.firstOrNull { it.name == o.optString("ec_where") && it != Where.NONE && it != Where.WRAPPED } ?: where(ecKey)
            return Identity(certs, pqPub, ecWhere, pqWhere, o.optLong("created", 0), list("ec_birth"), list("pq_birth"),
                (o.opt("pq_note") as? String), ecKey, pq)
        } catch (e: org.json.JSONException) {
            return null
        } catch (e: IllegalArgumentException) {
            return null
        } catch (e: android.security.keystore.KeyPermanentlyInvalidatedException) {
            return null                                                 // 系统说这把钥匙永远不能用了：就是没了
        } catch (e: java.security.GeneralSecurityException) {
            throw IOException("签名钥匙暂时取不出来", e)
        } catch (e: java.security.ProviderException) {
            throw IOException("签名钥匙暂时取不出来", e)                 // 钥匙库的后台服务出错时抛的是这一种，不是上面那种
        }
    }

    private fun where(key: PrivateKey): Where = try {
        when (KeyFactory.getInstance(key.algorithm, PROVIDER).getKeySpec(key, KeyInfo::class.java).securityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> Where.STRONGBOX
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT, KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE -> Where.TEE
            else -> Where.KEYSTORE
        }
    } catch (e: java.security.GeneralSecurityException) {
        Where.KEYSTORE
    }

    /** 把这一套全部删掉，相当于清除 App 数据。只给测试用：删了以后旧照片的签名还能验，但再也签不出同一个指纹。 */
    @Synchronized internal fun wipe() {
        cached = null
        for (a in listOf(ALIAS_EC, ALIAS_PQ, ALIAS_WRAP)) if (store.containsAlias(a)) store.deleteEntry(a)
        dir.deleteRecursively()
    }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        const val ML_DSA_SDK = 37                                       // Android 17 起钥匙库支持 ML-DSA
    }
}

/** App 里唯一的一套钥匙：签名身份和恢复密钥，都在 App 私有目录的 keys/ 里。 */
object Keychain {
    private var vault: Vault? = null
    private var ring: app.ocam.crypto.KeyRing? = null

    /** 钥匙文件都在这个文件夹里。它不进系统的备份和换机迁移（res/xml/ocam_data_extraction_rules.xml 里写的就是这个名字）。 */
    fun dir(context: android.content.Context): File = File(context.filesDir, "keys")

    @Synchronized fun vault(context: android.content.Context): Vault = vault ?: Vault(dir(context)).also { vault = it }

    /** 恢复密钥。文件坏了、加密它的钥匙不在了，抛 IOException：不能悄悄换一把新的。 */
    @Synchronized fun ring(context: android.content.Context): app.ocam.crypto.KeyRing =
        ring ?: app.ocam.crypto.KeyRing(File(dir(context), "recovery.json"), vault(context).wrap).also { ring = it }
}
