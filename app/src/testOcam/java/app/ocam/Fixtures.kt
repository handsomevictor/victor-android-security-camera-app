package app.ocam

import app.ocam.crypto.Keys
import app.ocam.crypto.Lockbox
import app.ocam.mark.Embedder
import app.ocam.mark.Model
import app.ocam.mark.SIDE
import app.ocam.mark.Segments
import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.tukaani.xz.XZInputStream

/** 测试共用的东西。 */
object Fixtures {
    val root = File(checkNotNull(System.getProperty("ocam.root")) { "要从 Gradle 里跑" })

    /** 假的恢复密钥，只用于测试：字节 0 到 15，谁都能算出来，不保护任何东西。现算，不写成字面值。 */
    val FAKE_TEST_RECOVERY_KEY = ByteArray(16) { it.toByte() }
    val fakeKeys: Keys = Keys.derive(FAKE_TEST_RECOVERY_KEY)

    val vectors: JSONObject by lazy { JSONObject(File(root, "tools/vectors.json").readText()) }
    val golden: JSONObject by lazy { JSONObject(File(root, "testdata/golden/golden.json").readText()) }
    fun goldenFile(name: String): ByteArray = File(root, "testdata/golden/$name").readBytes()

    /** 假网络，和 tools/golden.py 的 golden_embed 算出一模一样的数：只用整数，不看画面。 */
    val goldenEmbed = Embedder { _, m ->
        val s = m.indices.sumOf { (it + 1) * m[it] } % 65521
        FloatArray(SIDE * SIDE) { i -> (((i / SIDE * 31 + i % SIDE * 17 + s).toLong() * 2654435761L % 4294967296L shr 24).toFloat() - 127.5f) / 64f }
    }

    /** 真网络。文件由 tools/models.py fetch 下载到 .local/models/。 */
    val model: Model by lazy {
        val map = { name: String -> FileChannel.open(File(root, ".local/models/$name").toPath(), StandardOpenOption.READ).use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) as ByteBuffer } }
        Model({ map(Model.EMBED) }, { map(Model.EXTRACT) })
    }

    /** 成品里的补丁：头 72 个字节，和解压以后的正文。 */
    fun patchOf(final: ByteArray, k: Keys = fakeKeys): Pair<ByteArray, ByteArray> {
        val patch = Lockbox.unseal(k, Segments.get(final)).patch
        return patch.copyOf(72) to XZInputStream(ByteArrayInputStream(patch, 72, patch.size - 72)).use { it.readBytes() }
    }

    fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    /** 随机测试都包在这里面跑。发现反例时 Kotest 会打印种子，照着它能重现。 */
    fun prop(block: suspend () -> Unit) = runBlocking { block() }

    val raw16: Arb<ByteArray> = Arb.byteArray(Arb.constant(16), Arb.byte())

    /** 各种文字：英文、中文、表情、控制字符、引号和反斜杠。没有不成对的代理字符。 */
    fun text(max: Int): Arb<String> = Arb.list(Arb.choice(Arb.int(0x20..0x7E), Arb.int(0x4E00..0x4E80), Arb.int(0x1F600..0x1F64F), Arb.int(0..0x1F), Arb.int(0xA0..0x2FF)), 0..max)
        .map { cps -> buildString { cps.forEach(::appendCodePoint) }.let { if (it.length > max) it.substring(0, it.offsetByCodePoints(0, it.codePointCount(0, max) - 1)) else it } }

    /** 锁盒的内容：随便挑几项，值是一段 JSON 文字。 */
    val fields: Arb<Map<String, String>> = Arb.map(Arb.element(Lockbox.FIELDS), text(700).map { JSONObject.quote(it) }, 0, 8)
}
