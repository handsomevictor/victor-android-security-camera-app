package app.ocam.mark

import app.ocam.crypto.Keys
import app.ocam.crypto.hmacSha256
import java.nio.ByteBuffer

// 对应 tools/ocam_ref.py 的第 3 节：纠错码和 16 块密码本。
// 128 位密文 -> BCH(255,131) 加 1 位奇偶 = 256 位。读的时候用软判决译码（OSD，2 阶）。

object Bch {
    private const val K = 131
    private const val N = 256
    private const val PARITY = 255 - K                                  // 124 位校验

    /** 生成多项式，g[i] 是 x^i 的系数。和 galois.BCH(255, 131) 的一样：GF(256) 用 x^8+x^4+x^3+x^2+1，根是 α^1 到 α^36。 */
    private val gen: BooleanArray = run {
        val exp = IntArray(510)
        val log = IntArray(256)
        var v = 1
        for (i in 0 until 255) { exp[i] = v; log[v] = i; v = v shl 1; if (v and 0x100 != 0) v = v xor 0x11D }
        for (i in 255 until 510) exp[i] = exp[i - 255]
        val mul = { a: Int, b: Int -> if (a == 0 || b == 0) 0 else exp[log[a] + log[b]] }
        val roots = sortedSetOf<Int>()
        for (r in 1..36) { var e = r; do { roots += e; e = e * 2 % 255 } while (e != r) }     // 连同共轭根
        var g = intArrayOf(1)
        for (r in roots) {                                              // 乘上 (x + α^r)
            val next = IntArray(g.size + 1)
            for (i in g.indices) { next[i + 1] = next[i + 1] xor g[i]; next[i] = next[i] xor mul(g[i], exp[r]) }
            g = next
        }
        check(g.size == PARITY + 1 && g.all { it == 0 || it == 1 }) { "BCH 的生成多项式不对" }
        BooleanArray(g.size) { g[it] == 1 }
    }

    /** 131 位信息 -> 256 位：信息在前，接 124 位校验，最后 1 位是整体的奇偶。 */
    private fun encodeBits(m: BooleanArray): BooleanArray {
        val rem = BooleanArray(PARITY)                                  // rem[i] 是 x^i 的系数
        for (bit in m) {
            val top = rem[PARITY - 1] != bit
            for (i in PARITY - 1 downTo 1) rem[i] = rem[i - 1] != (top && gen[i])
            rem[0] = top && gen[0]
        }
        val c = BooleanArray(N)
        m.copyInto(c)
        for (i in 0 until PARITY) c[K + i] = rem[PARITY - 1 - i]
        c[N - 1] = c.count { it } % 2 == 1
        return c
    }

    /** 16 字节密文 -> 256 位编码，每个元素是 0 或 1。 */
    fun encode(ct: ByteArray): ByteArray {
        require(ct.size == 16) { "密文是 16 个字节" }
        val c = encodeBits(BooleanArray(K) { it < 128 && ct[it / 8].toInt() shr (7 - it % 8) and 1 == 1 })
        return ByteArray(N) { if (c[it]) 1 else 0 }
    }

    /** 生成矩阵，131 行，每行 256 位存成 4 个 Long。 */
    private val rows: Array<LongArray> = Array(K) { r ->
        val c = encodeBits(BooleanArray(K) { it == r })
        LongArray(4).also { w -> for (i in 0 until N) if (c[i]) w[i shr 6] = w[i shr 6] or (1L shl (i and 63)) }
    }

    /**
     * 软判决译码：soft > 0 表示 1，绝对值越大越有把握。
     * 总会得到一个码字，所以对不对要靠末尾 3 个 0（不对返回 null）和 [Mark128.unpack] 里的校验。
     */
    fun decode(soft: FloatArray): ByteArray? {
        require(soft.size == N) { "要 256 个数" }
        require(soft.none { it.isNaN() }) { "读出来的不是正常的数" }
        val order = (0 until N).sortedByDescending { kotlin.math.abs(soft[it]) }          // 稳定排序，和 numpy 一样
        val t = DoubleArray(N) { soft[order[it]].toDouble() }
        val a = Array(K) { r -> LongArray(4).also { w -> for (c in 0 until N) if (rows[r][order[c] shr 6] ushr (order[c] and 63) and 1L == 1L) w[c shr 6] = w[c shr 6] or (1L shl (c and 63)) } }
        val bit = { w: LongArray, c: Int -> w[c shr 6] ushr (c and 63) and 1L == 1L }
        val xor = { w: LongArray, v: LongArray -> for (i in 0 until 4) w[i] = w[i] xor v[i] }
        val piv = IntArray(K)
        var row = 0
        var c = 0
        while (row < K && c < N) {                                      // 高斯消元：挑出最有把握而且互相独立的 131 位
            val q = (row until K).firstOrNull { bit(a[it], c) }
            if (q != null) {
                val swap = a[row]; a[row] = a[q]; a[q] = swap
                for (x in 0 until K) if (x != row && bit(a[x], c)) xor(a[x], a[row])
                piv[row++] = c
            }
            c++
        }
        check(row == K) { "生成矩阵不满秩" }
        val c0 = LongArray(4)                                           // 先按这 131 位还原出一个码字
        for (i in 0 until K) if (t[piv[i]] > 0) xor(c0, a[i])
        val g = DoubleArray(N) { (if (bit(c0, it)) 1.0 else -1.0) * t[it] }
        val masked = Array(K) { i -> DoubleArray(N) { if (bit(a[i], it)) g[it] else 0.0 } }
        val one = DoubleArray(K) { i -> masked[i].sum() }               // 翻转第 i 位以后，和读到的数差多少
        var best = 0.0
        var flipA = -1
        var flipB = -1
        for (i in 0 until K) if (one[i] < best) { best = one[i]; flipA = i }
        var bestTwo = Double.POSITIVE_INFINITY
        var twoA = -1
        var twoB = -1
        for (i in 0 until K) for (j in i + 1 until K) {                 // 再试同时翻转两位
            var both = 0.0
            val mi = masked[i]
            val wj = a[j]
            for (x in 0 until N) if (wj[x shr 6] ushr (x and 63) and 1L == 1L) both += mi[x]
            val v = one[i] + one[j] - 2 * both
            if (v < bestTwo) { bestTwo = v; twoA = i; twoB = j }
        }
        if (bestTwo < best) { flipA = twoA; flipB = twoB }
        if (flipA >= 0) xor(c0, a[flipA])
        if (flipB >= 0) xor(c0, a[flipB])
        val out = BooleanArray(N)
        for (i in 0 until N) out[order[i]] = bit(c0, i)
        if (out[128] || out[129] || out[130]) return null
        return ByteArray(16) { b -> (0 until 8).fold(0) { v, i -> v shl 1 or (if (out[b * 8 + i]) 1 else 0) }.toByte() }
    }
}

/** 16 块密码本：256 行 16 列，每一位正好在 8 块里翻转。只有拿着恢复密钥的人才知道哪 8 块。 */
class Pads(k: Keys) {
    private val p = ByteArray(256 * 16)

    init {
        for (j in 0 until 256) {
            val a = ByteArray(16) { if (it < 8) 0 else 1 }
            var buf = ByteArray(0)
            var at = 0
            var ctr = 0
            for (i in 15 downTo 1) {                                    // 洗牌，随机数来自 HMAC；丢掉会让结果不均匀的值
                var v: Int
                do {
                    if (at == buf.size) { buf = hmacSha256(k.wmPads, "pad".toByteArray(), ByteBuffer.allocate(4).putShort(j.toShort()).putShort(ctr.toShort()).array()); at = 0; ctr++ }
                    v = buf[at++].toInt() and 0xFF
                } while (v >= 256 - 256 % (i + 1))
                val s = v % (i + 1)
                val x = a[i]; a[i] = a[s]; a[s] = x
            }
            a.copyInto(p, j * 16)
        }
    }

    /** 第 bit 位在第 cell 块里翻不翻：0 或 1。 */
    operator fun get(bit: Int, cell: Int): Int = p[bit * 16 + cell].toInt()

    /** 整张表，一行一行排。只给测试用。 */
    internal fun bytes(): ByteArray = p.clone()
}
