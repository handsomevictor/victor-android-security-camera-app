package app.ocam.mark

import app.ocam.Fixtures
import app.ocam.Fixtures.prop
import app.ocam.TestPhotos
import app.ocam.crypto.Lockbox
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.pair
import io.kotest.property.checkAll
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Random
import javax.crypto.AEADBadTagException
import javax.imageio.ImageIO
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** JPEG 这一层：方向、系数、补丁、附加段、整条链路、坏文件。规则和 tools/test_ref.py 的一样。 */
class JpegTest {
    private val k = Fixtures.fakeKeys
    private val ct = Mark128.pack(k, Mark128.EPOCH + 9, 48.85, 2.35, 1, 7)
    private val zig = (0 until 64).sortedWith(compareBy({ it / 8 + it % 8 }, { it / 8 }))        // 补丁里 64 个频率的顺序

    /** 和 test_ref.py 的 shots 一样：17 到 260 的各种尺寸，8 种方向，三种采样，灰度，带色彩配置。 */
    private class Shot(val jpg: ByteArray, val o: Int, val gray: Boolean, val icc: Boolean, val note: String) { override fun toString() = note }
    private val shots = arbitrary {
        val seed = Arb.long().bind(); val h = Arb.int(17..260).bind(); val w = Arb.int(17..260).bind(); val o = Arb.int(1..8).bind()
        val sub = Arb.element(0, 1, 2).bind(); val gray = Arb.boolean().bind(); val icc = Arb.boolean().bind(); val progressive = Arb.int(0..4).bind() == 0
        Shot(TestPhotos.photo(seed, h, w, o, sub, gray, icc, progressive = progressive), o, gray, icc, "photo($seed, $h, $w, o=$o, sub=$sub, gray=$gray, icc=$icc, progressive=$progressive)")
    }

    private fun bytes(b: ByteBuffer) = ByteArray(b.remaining()).also { b.duplicate().get(it) }
    private fun luma(jpg: ByteArray, o: Int) = Jpg(jpg).use { it.decode(1, o); val p = it.pixels(); Triple(bytes(p.data), p.height, p.width) }
    private fun pixels(jpg: ByteArray) = ImageIO.read(ByteArrayInputStream(jpg)).let { it.getRGB(0, 0, it.width, it.height, null, 0, it.width) }      // 用 JDK 的解码器看画面

    /** numpy 的写法：方向 2、4、5、7 先左右翻，再逆时针转 0 到 3 次。 */
    private fun upright(a: ByteArray, h: Int, w: Int, o: Int): Triple<ByteArray, Int, Int> {
        var cur = if (o in setOf(2, 4, 5, 7)) ByteArray(h * w) { a[it / w * w + (w - 1 - it % w)] } else a
        var ch = h; var cw = w
        repeat(mapOf(1 to 0, 2 to 0, 3 to 2, 4 to 2, 5 to 1, 6 to 3, 7 to 3, 8 to 1).getValue(o)) {
            val src = cur; val sh = ch; val sw = cw
            cur = ByteArray(sh * sw) { src[it % sh * sw + (sw - 1 - it / sh)] }            // 新图 sw 行 sh 列：new[i][j] = old[j][sw-1-i]
            ch = sw; cw = sh
        }
        return Triple(cur, ch, cw)
    }

    @Test fun `转正：8 种方向都和 numpy 的写法一样`() = prop {
        checkAll(200, Arb.long(), Arb.int(17..60), Arb.int(17..60), Arb.int(1..8)) { seed, h, w, o ->
            val jpg = TestPhotos.photo(seed, h, w, o, gray = seed % 2 == 0L)
            val (flat, fh, fw) = luma(jpg, 1)
            val (want, wh, ww) = upright(flat, fh, fw, o)
            val (got, gh, gw) = luma(jpg, o)
            assertEquals(wh to ww, gh to gw)
            assertArrayEquals(want, got)
            assertEquals(o, Segments.meta(jpg).orientation)
        }
    }

    @Test fun `补丁压缩再解开不变，数字很大时也一样`() = prop {
        checkAll(60, Arb.long(), Arb.int(1..9), Arb.int(1..9), Arb.element(1, 100, 127, 128, 2000)) { seed, h, w, top ->
            val g = Random(seed)
            val jpg = TestPhotos.photo(seed, h * 8, w * 8, 1, gray = true)
            val e = IntArray(h * w * 64) { g.nextInt(2 * top + 1) - top }.also { it[0] = top }      // 保证最大值正好是 top：127 和 128 是分界线
            val step = ByteArray(64) { (1 + g.nextInt(8)).toByte() }
            val wide = top > 127
            val (patch, before) = Jpg(jpg).use { j ->
                assertEquals(h to w, j.blocksH to j.blocksW)
                val body = j.newBody(64L * h * w * (if (wide) 2 else 1))
                for (i in zig) for (b in 0 until h * w) if (wide) body.putShort(e[b * 64 + i].toShort()) else body.put(e[b * 64 + i].toByte())
                Photo.packPatch(j, Jpg.Step(wide, step)) to j.coefficients()
            }
            Jpg(jpg).use { j ->
                Photo.unpackPatch(patch, j)
                assertArrayEquals(ShortArray(before.size) { (before[it] - e[it] * step[it % 64]).toShort() }, j.coefficients())
            }
        }
    }

    @Test fun `改动不会超出 JPEG 允许的范围，本来就在边上的系数也一样；减掉补丁就变回原样`() = prop {
        checkAll(60, Arb.long(), Arb.int(0..3)) { seed, kind ->
            val g = Random(seed)
            val jpg = TestPhotos.blocks(seed, 3, 4, intArrayOf(1, 2, 128, 253, 254))
            Jpg(jpg).use { j ->
                assertTrue("量化表应该全是 1", j.quant.all { it == 1 })
                val c0 = j.coefficients()
                assertTrue("样张里要有压在边上的系数", c0.any { it >= 1000 } && c0.any { it <= -1000 })
                j.decode(1, 1)
                val res = j.residual()
                val scale = doubleArrayOf(60.0, 5.0, 300.0, 60.0)[kind]
                for (i in 0 until res.capacity()) res.put(i, (g.nextGaussian() * scale).toFloat())
                val step = j.embed()
                val c1 = j.coefficients()
                assertTrue("超出范围了", c1.all { it in -1023..1023 })
                assertFalse(c1.contentEquals(c0))
                assertTrue("量化表是 1，步长要放大到 3", step.k.all { it.toInt() == 3 })
                assertTrue("改动要是步长的整数倍", (c0.indices).all { (c1[it] - c0[it]) % 3 == 0 })
                val body = bytes(j.body())
                val e = IntArray(c0.size) { val p = zig.indexOf(it % 64) * 12 + it / 64; if (step.wide) ByteBuffer.wrap(body).getShort(2 * p).toInt() else body[p].toInt() }
                assertEquals(step.wide, e.any { it > 127 || it < -127 })
                assertArrayEquals(c1, ShortArray(c0.size) { (c0[it] + 3 * e[it]).toShort() })
                val patch = Photo.packPatch(j, step)
                Jpg(Segments.canonical(j.write(), 1, ByteArray(0))).use { again -> Photo.unpackPatch(patch, again); assertArrayEquals(c0, again.coefficients()) }
            }
        }
    }

    @Test fun `改动刚好是 127 和 128 的时候：128 要用两个字节，两种都能还原`() {
        val jpg = TestPhotos.blocks(1, 2, 2, intArrayOf(128))
        val seen = HashSet<Int>()
        for (sign in listOf(1f, -1f)) for (tenth in 470..490) {
            Jpg(jpg).use { j ->
                val c0 = j.coefficients()
                j.decode(1, 1)
                val res = j.residual()
                for (y in 0 until 8) for (x in 0 until 8) res.put(y * 16 + x, sign * tenth / 10f)       // 左上的方块整块抬高：直流系数是 8 倍
                val step = j.embed()
                val e = (j.coefficients()[0] - c0[0]) / 3
                seen += e
                assertEquals("$e", Math.abs(e) > 127, step.wide)
                val patch = Photo.packPatch(j, step)
                assertEquals(if (step.wide) 1 else 0, patch[3].toInt())
                Jpg(Segments.canonical(j.write(), 1, ByteArray(0))).use { again -> Photo.unpackPatch(patch, again); assertArrayEquals(c0, again.coefficients()) }
            }
        }
        assertTrue("$seen", seen.containsAll(listOf(126, 127, 128, 129, -126, -127, -128, -129)))
    }

    @Test fun `随便多长的数据，装进 JPEG 再取出来不变，画面不动，别的软件照样打得开`() = prop {
        checkAll(80, shots, Arb.int(0..200000), Arb.long()) { shot, n, seed ->
            val blob = ByteArray(n).also(Random(seed)::nextBytes)
            val out = Segments.put(shot.jpg, blob)
            assertArrayEquals(blob, Segments.get(out))
            for (full in listOf(65523, 65524)) {                        // 每次都压在边界上：一段刚好装满，和多出 1 个字节
                val edge = ByteArray(full) { seed.toByte() }
                val packed = Segments.put(shot.jpg, edge)
                assertArrayEquals(edge, Segments.get(packed))
                assertEquals(if (full == 65523) 1 else 2, Segments.walk(packed).count { it.marker == 0xEA })
            }
            assertArrayEquals(luma(shot.jpg, shot.o).first, luma(out, shot.o).first)
            if (!shot.icc) assertArrayEquals(pixels(shot.jpg), pixels(out))           // 假的色彩配置 JDK 不认，所以只在没有它的时候用 JDK 看
            assertEquals(0, Segments.get(shot.jpg).size)
        }
    }

    @Test fun `锁盒的段少一段、多一段、重复，都读得出来不对`() {
        val jpg = TestPhotos.photo(3, 40, 40, 1)
        val out = Segments.put(jpg, ByteArray(150000) { it.toByte() })
        val segs = Segments.walk(out).filter { it.marker == 0xEA }
        assertEquals(3, segs.size)
        val second = segs[1]
        for (bad in listOf(out.copyOf(second.start) + out.copyOfRange(second.end, out.size),                         // 少一段
            out.copyOf(second.end) + out.copyOfRange(second.start, out.size))) {                                    // 重复一段
            try { Segments.get(bad); throw AssertionError("应该报错") } catch (e: IOException) { /* 对 */ }
        }
    }

    @Test fun `JPEG 标记前面垫几个 FF（标准允许），照样能读`() = prop {
        checkAll(60, shots, Arb.int(1..5)) { shot, n ->
            val segs = Segments.walk(shot.jpg)
            val padded = shot.jpg.copyOf(2) + segs.map { s -> (if (s.marker != 0xDA) ByteArray(n) { -1 } else ByteArray(0)) + shot.jpg.copyOfRange(s.start, s.end) }.reduce(ByteArray::plus)
            val a = Segments.meta(shot.jpg); val b = Segments.meta(padded)
            assertEquals(shot.o, b.orientation)
            assertArrayEquals(a.icc, b.icc)
            assertEquals(segs.map { it.marker }, Segments.walk(padded).map { it.marker })
            assertArrayEquals(luma(shot.jpg, shot.o).first, luma(padded, shot.o).first)
        }
    }

    @Test fun `整条链路：加水印、装锁盒，再还原，和拍摄时逐字节相同；读回来的内容也对`() = prop {
        checkAll(60, shots, Fixtures.fields) { shot, all ->
            val fields = all - "origin"
            val out = Photo.protect(shot.jpg, k, ct, fields, Fixtures.goldenEmbed)
            val back = Photo.restore(out.final, k)
            assertTrue(back.same)
            assertArrayEquals(out.original, back.original)
            for ((n, v) in fields) assertEquals(v, back.box.getValue(n).value)
            assertEquals(Lockbox.FIELDS, back.box.keys.toList())
            if (!shot.icc) assertArrayEquals(pixels(shot.jpg), pixels(out.original))          // “标准原图”的画面和相机给的一样
            assertArrayEquals(luma(shot.jpg, shot.o).first, luma(out.original, shot.o).first)
            assertEquals(shot.o, Segments.meta(out.final).orientation)
            assertEquals(shot.o, Segments.meta(out.original).orientation)
            assertArrayEquals(Segments.meta(shot.jpg).icc, Segments.meta(out.final).icc)
            assertFalse(Segments.walk(out.original).any { it.marker == 0xEA })
            if (!shot.icc) ImageIO.read(ByteArrayInputStream(out.final)).let { assertTrue(it.width > 0) }           // 成品别的软件打得开
            val again = Photo.protect(shot.jpg, k, ct, fields, Fixtures.goldenEmbed)                               // 再处理一次：盐必须不同
            assertFalse(Segments.get(again.final).copyOfRange(4, 20).contentEquals(Segments.get(out.final).copyOfRange(4, 20)))
            assertArrayEquals(out.original, again.original)
        }
    }

    @Test fun `锁盒被搬到另一张照片上：还原得出东西，但和记下的原图哈希对不上`() {
        val a = Photo.protect(TestPhotos.photo(1, 96, 128, 1), k, ct, emptyMap(), Fixtures.goldenEmbed, 1f)
        val b = Photo.protect(TestPhotos.photo(2, 96, 128, 1), k, ct, emptyMap(), Fixtures.goldenEmbed, 1f)
        assertTrue(Photo.restore(a.final, k).same)
        val moved = Photo.restore(Segments.put(b.original, Segments.get(a.final)), k)      // 画面是 b 的，锁盒是 a 的
        assertFalse("画面被换过，还说和原图一样", moved.same)
        assertFalse(moved.original.contentEquals(a.original))
    }

    @Test fun `截断的照片不处理，报“照片文件不完整”`() {
        val jpg = TestPhotos.photo(3, 200, 160, 1)
        for (keep in listOf(jpg.size * 9 / 10, jpg.size * 6 / 10)) {
            try {
                Photo.protect(jpg.copyOf(keep), k, ct, emptyMap(), Fixtures.goldenEmbed)
                throw AssertionError("只剩 $keep 个字节的照片也处理了")
            } catch (e: IOException) {
                assertEquals("照片文件不完整", e.message)
            }
        }
    }

    @Test fun `解开的图在 embed、再 decode、close 之后就失效，再用会被拦下`() {
        val jpg = TestPhotos.photo(4, 64, 64, 1)
        fun gone(p: Jpg.Pixels, why: String) = try { p.requireValid(); throw AssertionError("$why 之后，原来的图还能用") } catch (e: IllegalStateException) { /* 对 */ }
        lateinit var last: Jpg.Pixels
        Jpg(jpg).use { j ->                                             // 每一种都在文件还开着的时候查：关了以后什么都失效，查不出区别
            j.decode(1, 1); val first = j.pixels(); first.requireValid()
            j.decode(3, 1); gone(first, "再 decode")
            val second = j.pixels(); second.requireValid()
            j.decode(1, 1); gone(second, "再 decode")
            val third = j.pixels()
            j.place(FloatArray(SIDE * SIDE) { .5f }, 0, 0, 64, 64); j.jnd(1f); third.requireValid()      // 这两步不动这块内存
            j.embed(); gone(third, "embed")
            j.decode(1, 1); last = j.pixels(); last.requireValid()
        }
        gone(last, "close")
    }

    @Test fun `改动图里不是数的、大得离谱的值，当作没有改动，不会出错`() {
        Jpg(TestPhotos.photo(5, 64, 64, 1)).use { j ->
            j.decode(1, 1)
            val before = j.coefficients()
            val r = j.residual()
            val odd = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 1e30f, -1e30f)
            for (i in 0 until r.capacity()) r.put(i, odd[i % odd.size])
            j.embed()
            assertArrayEquals(before, j.coefficients())
        }
    }

    @Test fun `换一把密钥还原不了`() {
        val out = Photo.protect(TestPhotos.photo(7, 80, 120, 6), k, ct, emptyMap(), Fixtures.goldenEmbed)
        try {
            Photo.restore(out.final, app.ocam.crypto.Keys.derive(ByteArray(16) { 9 }))              // 另一把假密钥
            throw AssertionError("换了密钥还能还原")
        } catch (e: AEADBadTagException) { /* 对 */ }
        try { Photo.restore(out.original, k); throw AssertionError("没有锁盒也能还原") } catch (e: IOException) { /* 对 */ }
    }

    /** 坏文件允许的两种报法。别的异常（越界、空指针……）都算 bug。 */
    private fun clean(f: () -> Unit) = try { f() } catch (e: IOException) { } catch (e: AEADBadTagException) { }

    @Test fun `坏文件：截断的、改乱的，解析时只会干净地报错，不会卡死`() = prop {
        val small = TestPhotos.photo(1, 24, 24, 1, gray = true)
        val zeros = Extractor { FloatArray(256) }
        checkAll(400, shots, Arb.int(0..1_000_000_000), Arb.list(Arb.pair(Arb.int(0..1_000_000_000), Arb.int(0..255)), 0..6)) { shot, cut, changes ->
            val whole = Segments.put(shot.jpg, Lockbox.seal(k, emptyMap(), ByteArray(50) { 'x'.code.toByte() }).blob)
            val b = whole.copyOf(2 + cut % whole.size)
            for ((at, v) in changes) b[at % b.size] = v.toByte()
            clean { Segments.walk(b) }
            clean { Segments.meta(b) }
            clean { Lockbox.unseal(k, Segments.get(b)) }
            clean { Jpg(small).use { Photo.unpackPatch(b.copyOf(minOf(300, b.size)), it) } }
            clean { Jpg(b).use { it.write(); it.decode(1, 1); it.coefficients() } }
            clean { Photo.restore(b, k) }
            clean { Photo.read(b, k, zeros) }
            clean { Photo.protect(b, k, ct, emptyMap(), Fixtures.goldenEmbed) }
        }
    }

    @Test fun `不是 JPEG 的东西、空文件、参数传错，都只会干净地报错`() {
        for (junk in listOf(ByteArray(0), ByteArray(3), ByteArray(100), "GIF89a".toByteArray() + ByteArray(50), byteArrayOf(-1, -40, -1, -39), byteArrayOf(-1, -40, -1, -38, 0, 2))) {
            clean { Segments.walk(junk) }
            clean { Segments.get(junk) }
            for (f in listOf<() -> Unit>({ Jpg(junk).close() }, { Photo.restore(junk, k) }, { Photo.read(junk, k) { FloatArray(256) } }, { Photo.protect(junk, k, ct, emptyMap(), Fixtures.goldenEmbed) })) {
                try { f(); throw AssertionError("应该报错") } catch (e: IOException) { } catch (e: IllegalArgumentException) { }
            }
        }
        val jpg = TestPhotos.photo(2, 40, 56, 1)
        Jpg(jpg).use { j ->
            for (f in listOf<() -> Unit>({ j.decode(2, 1) }, { j.decode(1, 0) }, { j.decode(1, 9) }, { j.pixels() }, { j.cell(0, 0, 1, 1) }, { j.embed() }, { j.body() }, { j.newBody(5) },
                { j.unpatch(false, j.blocksH, j.blocksW, ByteArray(64)) }, { j.place(FloatArray(5), 0, 0, 1, 1) }, { j.jnd(1f) })) {
                try { f(); throw AssertionError("应该报错") } catch (e: IOException) { } catch (e: IllegalArgumentException) { }
            }
            j.decode(1, 1)
            for (f in listOf<() -> Unit>({ j.cell(0, 0, 57, 1) }, { j.cell(-1, 0, 5, 5) }, { j.cell(5, 5, 5, 6) }, { j.cell(0, 0, 5, 5, 1) }, { j.place(FloatArray(SIDE * SIDE), 0, 0, 56, 41) },
                { j.place(FloatArray(SIDE * SIDE) { Float.NaN }, 0, 0, 5, 5) }, { j.jnd(Float.NaN) }, { j.jnd(1f) }, { j.embed() })) {
                try { f(); throw AssertionError("应该报错") } catch (e: IOException) { } catch (e: IllegalArgumentException) { }
            }
            j.close()
            try { j.write(); throw AssertionError("关掉以后还能用") } catch (e: IllegalStateException) { /* 对 */ }
            j.close()                                                   // 关两次不出错
        }
    }
}
