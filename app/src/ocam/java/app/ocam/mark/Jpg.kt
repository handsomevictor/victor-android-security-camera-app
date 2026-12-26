package app.ocam.mark

import androidx.annotation.Keep
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

// libocam（app/src/ocam/cpp）的入口。别的代码只用 Jpg 这个类，不直接调 native 函数。
// 文件坏了抛 java.io.IOException；参数传错了抛 IllegalArgumentException。

@Keep
private object Native {
    init { System.loadLibrary("ocam") }
    @JvmStatic external fun nOpen(jpg: ByteArray): Long
    @JvmStatic external fun nClose(h: Long)
    @JvmStatic external fun nInfo(h: Long, out: IntArray)
    @JvmStatic external fun nWrite(h: Long): ByteArray?
    @JvmStatic external fun nDecode(h: Long, channels: Int, o: Int)
    @JvmStatic external fun nPixels(h: Long, size: IntArray): ByteBuffer?
    @JvmStatic external fun nCell(h: Long, x0: Int, y0: Int, x1: Int, y1: Int, channel: Int, dst: FloatArray)
    @JvmStatic external fun nPlace(h: Long, q: FloatArray, x0: Int, y0: Int, x1: Int, y1: Int, sigma: Double, taper: Int)
    @JvmStatic external fun nResidual(h: Long): ByteBuffer?
    @JvmStatic external fun nJnd(h: Long, strength: Float)
    @JvmStatic external fun nCoefficients(h: Long, dst: ShortArray)
    @JvmStatic external fun nEmbed(h: Long, k: ByteArray): Int
    @JvmStatic external fun nBody(h: Long, n: Long): ByteBuffer?
    @JvmStatic external fun nUnpatch(h: Long, wide: Boolean, bh: Int, bw: Int, k: ByteArray)
    @JvmStatic external fun nShrink(src: ByteBuffer, w: Int, h: Int, channels: Int, channel: Int, x0: Int, y0: Int, x1: Int, y1: Int, dst: FloatArray)
}

/** 一块图像缩到 256x256 再除以 255，就是网络要的输入。src 必须是直接缓冲区，一个点 channels 个字节。 */
fun shrink(src: ByteBuffer, w: Int, h: Int, channels: Int, channel: Int, x0: Int, y0: Int, x1: Int, y1: Int): FloatArray {
    require(src.isDirect) { "要用直接缓冲区" }
    return FloatArray(SIDE * SIDE).also { Native.nShrink(src, w, h, channels, channel, x0, y0, x1, y1, it) }
}

const val SIDE = 256                                                    // 网络看的图是 256x256

/** 一张打开的 JPEG。系数、解开的图、改动图都放在 native 那边（安卓上 Java 的内存有上限），用完一定要 close。 */
class Jpg(bytes: ByteArray) : AutoCloseable {
    private var h = Native.nOpen(bytes)
    val width: Int
    val height: Int
    val components: Int
    val blocksW: Int
    val blocksH: Int
    val warnings: Int                                                   // libjpeg 报了几次“文件有点问题”
    val quant: IntArray                                                 // 亮度的量化表

    init {
        val v = IntArray(70)
        Native.nInfo(h, v)
        width = v[0]; height = v[1]; components = v[2]; blocksW = v[3]; blocksH = v[4]; warnings = v[5]
        quant = v.copyOfRange(6, 70)
    }

    private fun handle(): Long = h.also { check(it != 0L) { "这张 JPEG 已经关掉了" } }

    /** 照现在的系数写成 JPEG，不带任何附加段。 */
    @Synchronized fun write(): ByteArray = checkNotNull(Native.nWrite(handle()))

    /** 解成正立方向的图：channels 是 1（亮度）或 3（RGB），o 是 EXIF 方向 1 到 8。 */
    @Synchronized fun decode(channels: Int, o: Int) { epoch++; Native.nDecode(handle(), channels, o) }

    /**
     * 一块图像数据：一个点 channels 个字节，一行一行排。data 是直接缓冲区。
     * 从 [pixels] 拿到的，data 指着 native 的内存：这张 JPEG close、再 decode、或者 embed 之后就失效了，再用会读到别人的内存。
     * 用之前调 [requireValid]。
     */
    class Pixels(val data: ByteBuffer, val width: Int, val height: Int, val channels: Int, private val valid: () -> Boolean = { true }) {
        fun requireValid() = check(valid()) { "这块图像数据已经失效了" }
    }

    private var epoch = 0                                               // 每次 native 那边的内存换了地方就加 1

    /** 解开的图。这块内存在 close、下一次 decode、或者 embed 之后就不能再用（[Pixels.requireValid] 会查）。 */
    @Synchronized fun pixels(): Pixels {
        val s = IntArray(3)
        val b = checkNotNull(Native.nPixels(handle(), s))
        val mine = epoch
        return Pixels(b, s[0], s[1], s[2]) { synchronized(this) { h != 0L && epoch == mine } }
    }

    /** 解开的图里的一块，缩到 256x256 再除以 255。 */
    @Synchronized fun cell(x0: Int, y0: Int, x1: Int, y1: Int, channel: Int = 0): FloatArray =
        FloatArray(SIDE * SIDE).also { Native.nCell(handle(), x0, y0, x1, y1, channel, it) }

    /** 网络对这一块的输出：去掉接缝，放大回原来的大小，放进改动图。 */
    @Synchronized fun place(q: FloatArray, x0: Int, y0: Int, x1: Int, y1: Int, sigma: Double = 13.0, taper: Int = 10) {
        require(q.size == SIDE * SIDE) { "网络的输出要 256x256" }
        Native.nPlace(handle(), q, x0, y0, x1, y1, sigma, taper)
    }

    class Step(val wide: Boolean, val k: ByteArray)

    /** 改动图：和亮度图一样大，一个点一个 Float。要先 decode(1, o)。这块内存在 close、下一次 decode、或者 embed 之后就不能再用。 */
    @Synchronized fun residual(): FloatBuffer = checkNotNull(Native.nResidual(handle())).order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** 改动图乘上人眼能容忍的改动量（JND）和强度。 */
    @Synchronized fun jnd(strength: Float) = Native.nJnd(handle(), strength)

    /** 把改动图改进亮度系数。补丁的正文留在 native，用 [body] 取。 */
    @Synchronized fun embed(): Step {
        val k = ByteArray(64)
        epoch++                                                         // 亮度图和改动图在这一步里还掉了
        return Step(Native.nEmbed(handle(), k) == 1, k)
    }

    /** 亮度系数：一个方块 64 个，一行一行排。 */
    @Synchronized fun coefficients(): ShortArray = ShortArray(blocksW * blocksH * 64).also { Native.nCoefficients(handle(), it) }

    /** 补丁的正文。这块内存在 close、embed、或者 newBody 之后就不能再用。 */
    @Synchronized fun body(): ByteBuffer = checkNotNull(Native.nBody(handle(), -1)).order(ByteOrder.BIG_ENDIAN)

    /** 新开 n 个字节放补丁的正文（还原的时候用）。 */
    @Synchronized fun newBody(n: Long): ByteBuffer {
        require(n >= 0) { "长度不对" }
        return checkNotNull(Native.nBody(handle(), n)).order(ByteOrder.BIG_ENDIAN)
    }

    /** 从亮度系数里减掉补丁。 */
    @Synchronized fun unpatch(wide: Boolean, bh: Int, bw: Int, k: ByteArray) {
        require(k.size == 64) { "步长要 64 个字节" }
        Native.nUnpatch(handle(), wide, bh, bw, k)
    }

    @Synchronized override fun close() {
        epoch++
        if (h != 0L) Native.nClose(h)
        h = 0
    }
}
