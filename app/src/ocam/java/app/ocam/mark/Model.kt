package app.ocam.mark

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.res.AssetManager
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.FloatBuffer

// Pixel Seal 的两个网络（半精度 ONNX），用 ONNX Runtime 在 CPU 上跑。文件怎么来的见 tools/models.py 和 docs/TESTS.md 第 1 步。

/**
 * 两个网络。各自第一次用到时才加载：只拍照不读水印的时候，不用加载读的那个。
 * embed 和 extract 是模型文件的内容；用直接缓冲区（比如把文件映射进来）就不占 Java 的内存。
 */
class Model(private val embed: () -> ByteBuffer, private val extract: () -> ByteBuffer, threads: Int = minOf(MAX_THREADS, Runtime.getRuntime().availableProcessors())) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment().apply { setTelemetry(false) }      // 不许它上报使用情况；安装包里它的上报组件和联网权限也去掉了
    private val options = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads.coerceIn(1, MAX_THREADS))
        setInterOpNumThreads(1)
    }
    private val writer = lazy { env.createSession(embed(), options) }
    private val reader = lazy { env.createSession(extract(), options) }

    val embedder = Embedder { y, msg ->
        require(y.size == SIDE * SIDE && msg.size == 256) { "输入的大小不对" }
        val bits = FloatArray(256) { msg[it].toFloat() }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(y), longArrayOf(1, 1, SIDE.toLong(), SIDE.toLong())).use { a ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(bits), longArrayOf(1, 256)).use { b ->
                synchronized(writer) { writer.value.run(mapOf("y" to a, "msg" to b)) }.use { out -> floats(out[0] as OnnxTensor, SIDE * SIDE) }
            }
        }
    }

    val extractor = Extractor { rgb ->
        require(rgb.size == 3 * SIDE * SIDE) { "输入的大小不对" }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(rgb), longArrayOf(1, 3, SIDE.toLong(), SIDE.toLong())).use { a ->
            synchronized(reader) { reader.value.run(mapOf("rgb" to a)) }.use { out -> floats(out[0] as OnnxTensor, 256) }
        }
    }

    private fun floats(t: OnnxTensor, n: Int): FloatArray {
        val b = t.floatBuffer
        check(b.remaining() == n) { "网络的输出大小不对" }
        return FloatArray(n).also(b::get)
    }

    override fun close() {
        if (writer.isInitialized()) writer.value.close()
        if (reader.isInitialized()) reader.value.close()
        options.close()
    }

    companion object {
        /** 从安装包里取模型。文件在包里不压缩，所以能直接映射进来，不占 Java 的内存。 */
        fun open(assets: AssetManager): Model {
            val map = { name: String -> assets.openFd("models/$name").use { fd -> FileInputStream(fd.fileDescriptor).use { it.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength) as ByteBuffer } } }       // 映射好了就可以把流关掉，映射还在
            return Model({ map(EMBED) }, { map(EXTRACT) })
        }

        const val MAX_THREADS = 4                                       // 再多，手机发热更快，也快不了多少
        const val EMBED = "pixelseal-embed.fp16.onnx"
        const val EXTRACT = "pixelseal-extract.fp16.onnx"
    }
}
