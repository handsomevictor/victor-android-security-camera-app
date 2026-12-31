package app.ocam.mark

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.ocam.crypto.Keys
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.hypot
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 裁剪定位（A6）：只剩 25% 画面、再缩小一半、JPEG 60 的图，要能认出是哪张照片裁出来的，位置误差不到一块宽度的 0.2%。
 * 没有水印的同一个画面、别的照片、一片灰，都不能认成“同一张”。
 * 用到的图存到 files/golden-out/，电脑上的 `uv run tools/golden.py check` 用参考代码再判一遍。
 */
@RunWith(AndroidJUnit4::class)
class LocateOnDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val doc = JSONObject(inst.context.assets.open("golden.json").use { String(it.readBytes()) })

    /** 假的恢复密钥，只用于测试：字节 0 到 15。现算，不写成字面值。 */
    private val fakeKeys = Keys.derive(ByteArray(16) { it.toByte() })
    private val ct = doc.getString("encrypted").let { s -> ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() } }
    private val out = File(inst.targetContext.getExternalFilesDir(null), "golden-out").apply { mkdirs() }

    /** 画一张有细节的图：渐变的底，上面是随机的方块、圆、线和字，再加一点噪点。 */
    private fun scene(seed: Long, w: Int, h: Int): Bitmap {
        val g = Random(seed)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        c.drawColor(Color.rgb(90 + g.nextInt(80), 90 + g.nextInt(80), 90 + g.nextInt(80)))
        repeat(900) {
            p.color = Color.rgb(g.nextInt(256), g.nextInt(256), g.nextInt(256))
            val x = g.nextFloat() * w; val y = g.nextFloat() * h; val s = 20 + g.nextFloat() * w / 12
            when (g.nextInt(4)) {
                0 -> c.drawRect(x, y, x + s, y + s * (.4f + g.nextFloat()), p)
                1 -> c.drawCircle(x, y, s / 2, p)
                2 -> { p.strokeWidth = 3 + g.nextFloat() * 14; c.drawLine(x, y, x + (g.nextFloat() - .5f) * 6 * s, y + (g.nextFloat() - .5f) * 6 * s, p) }
                else -> { p.textSize = s; c.drawText("图${g.nextInt(100000)}", x, y, p) }
            }
        }
        val line = IntArray(w)
        for (y in 0 until h) {                                          // 噪点：真照片不会有大片一模一样的颜色
            b.getPixels(line, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val n = g.nextInt(13) - 6; val v = line[x]
                line[x] = Color.rgb((Color.red(v) + n).coerceIn(0, 255), (Color.green(v) + n).coerceIn(0, 255), (Color.blue(v) + n).coerceIn(0, 255))
            }
            b.setPixels(line, 0, w, 0, y, w, 1)
        }
        return b
    }

    private fun jpeg(b: Bitmap, quality: Int) = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()

    /** 裁出四分之一，再缩小一半，存成 JPEG 60。 */
    private fun crop(b: Bitmap, x0: Int, y0: Int): ByteArray {
        val part = Bitmap.createBitmap(b, x0, y0, b.width / 2, b.height / 2)
        val small = Bitmap.createScaledBitmap(part, b.width / 4, b.height / 4, true)
        return jpeg(small, 60).also { part.recycle(); small.recycle() }
    }

    private fun <T> pixels(jpg: ByteArray, use: (Jpg.Pixels) -> T): T = Jpg(jpg).use { j -> j.decode(3, Segments.meta(jpg).orientation); use(j.pixels()) }

    private fun at(h: DoubleArray, x: Double, y: Double): Pair<Double, Double> {
        val w = h[6] * x + h[7] * y + h[8]
        return (h[0] * x + h[1] * y + h[2]) / w to (h[3] * x + h[4] * y + h[5]) / w
    }

    @Test fun crop_isFoundInTheRightPlace_andOnlyTheMarkedPhotoCounts() {
        val w = 2448; val h = 3264
        val plain = scene(1, w, h)
        val made = Photo.protect(jpeg(plain, 92), fakeKeys, ct, emptyMap(), model.embedder)
        val marked = BitmapFactory.decodeByteArray(made.final, 0, made.final.size)
        val code = Bch.encode(ct)
        val pads = Pads(fakeKeys)
        File(out, "locate-full.jpg").writeBytes(made.final)
        val crops = JSONArray()
        pixels(made.final) { Locate.features(it) }.use { original ->
            assertTrue("原图的特征点太少：${original.count}", original.count > 1000)
            val g = Random(7)
            var worst = 0.0
            for (i in 0 until 5) {
                val x0 = g.nextInt(w / 2 + 1); val y0 = g.nextInt(h / 2 + 1)
                val q = crop(marked, x0, y0)
                val m = pixels(q) { Locate.match(it, original, code, pads, model.extractor) }
                assertNotNull("第 $i 张没找到位置", m)
                assertTrue("第 $i 张错了 ${m!!.errors} 位", m.same)
                assertTrue(m.cells.isNotEmpty() && m.cells.all { it in 0..15 })
                for ((x, y) in listOf(0.0 to 0.0, w / 4.0 to 0.0, 0.0 to h / 4.0, w / 4.0 to h / 4.0, w / 8.0 to h / 8.0)) {
                    val (px, py) = at(m.h, x - .5, y - .5)                // 像素的中心在 x+0.5；缩小一半以后，新图的 x 对着旧图的 2x
                    worst = maxOf(worst, hypot(px - (x0 + 2 * x - .5), py - (y0 + 2 * y - .5)))
                }
                File(out, "locate-$i.jpg").writeBytes(q)
                crops.put(JSONObject().put("file", "locate-$i.jpg").put("x0", x0).put("y0", y0).put("errors", m.errors).put("cells", JSONArray(m.cells.sorted())).put("h", JSONArray(m.h.toList())))
            }
            val cell = w / 4.0
            File(out, "locate.json").writeText(JSONObject().put("full", "locate-full.jpg").put("crops", crops).put("unmarked", "locate-unmarked.jpg").put("other", "locate-other.jpg").put("worst_px", worst).toString(1))
            assertTrue("位置最多差了 $worst 个点，一块宽 $cell", worst < .002 * cell)

            val unmarked = crop(plain, 300, 500)                        // 同一个画面，但没有水印：位置找得到，不算同一张
            File(out, "locate-unmarked.jpg").writeBytes(unmarked)
            val m = pixels(unmarked) { Locate.match(it, original, code, pads, model.extractor) }
            assertNotNull(m)
            assertFalse("没有水印的图错了 ${m!!.errors} 位，不该算同一张", m.same)

            val other = crop(scene(2, w, h), 300, 500)                  // 别的照片
            File(out, "locate-other.jpg").writeBytes(other)
            val o = pixels(other) { Locate.match(it, original, code, pads, model.extractor) }
            assertTrue("别的照片被认成了同一张", o == null || !o.same)

            val gray = Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }       // 一片灰：没有特征点
            assertNull(pixels(jpeg(gray, 90)) { Locate.match(it, original, code, pads, model.extractor) })
            val tiny = Bitmap.createBitmap(marked, 100, 100, 9, 7)      // 小到没法比
            assertNull(pixels(jpeg(tiny, 90)) { Locate.match(it, original, code, pads, model.extractor) })

            val wrong = Pads(Keys.derive(ByteArray(16) { (it + 1).toByte() }))     // 另一把假密钥的密码本
            val k = pixels(crop(marked, 0, 0)) { Locate.match(it, original, code, wrong, model.extractor) }
            assertTrue("换了密钥还认成同一张", k == null || !k.same)
        }
    }

    @Test fun wrongArguments_areRejected_notCrashed() {
        val data = ByteBuffer.allocateDirect(64 * 64 * 3)
        val p = Jpg.Pixels(data, 64, 64, 3)
        val identity = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
        assertEquals(16, Locate.visibleCells(p, identity, 64, 64).size)                         // 原样放回去：16 块都露出来
        assertEquals(0, Locate.visibleCells(p, doubleArrayOf(1.0, 0.0, 9999.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0), 64, 64).size)       // 放到画面外面
        assertEquals(0, Locate.visibleCells(p, DoubleArray(9), 64, 64).size)                    // 全 0 的矩阵
        for (bad in listOf<() -> Any?>(
            { Locate.visibleCells(p, DoubleArray(8), 64, 64) },
            { Locate.visibleCells(p, identity.clone().also { it[2] = Double.NaN }, 64, 64) },
            { Locate.visibleCells(p, identity, 0, 64) },
            { Locate.visibleCells(p, identity, 70000, 64) },
            { Locate.features(Jpg.Pixels(data, 64, 65, 3)) },                                   // 说的比给的大
            { Locate.features(Jpg.Pixels(data, 64, 64, 2)) },
            { Locate.features(Jpg.Pixels(ByteBuffer.allocate(64 * 64 * 3), 64, 64, 3)) },       // 不是直接缓冲区
            { Locate.features(p).use { f -> Locate.match(p, f, ByteArray(255), Pads(fakeKeys), model.extractor) } },
            { Locate.features(p).use { f -> Locate.match(p, f, ByteArray(256) { 2 }, Pads(fakeKeys), model.extractor) } },
        )) {
            try { bad(); throw AssertionError("该拒绝的没拒绝") } catch (e: IllegalArgumentException) { assertTrue(true) }
        }
        val small = scene(3, 96, 96)
        val jpg = jpeg(small, 90).also { small.recycle() }
        Jpg(jpg).use { j ->                                             // 已经失效的图（后面又 decode 过）：拦下，不去读那块内存
            j.decode(3, 1)
            val old = j.pixels()
            j.decode(3, 1)
            try { Locate.features(old); throw AssertionError("失效的图还能用") } catch (e: IllegalStateException) { assertTrue(true) }
            Locate.features(j.pixels()).close()
        }
        Locate.features(p).use { f -> assertEquals(0, f.count); assertNull(Locate.homography(f, f)) }
    }

    companion object {
        private lateinit var model: Model
        @BeforeClass @JvmStatic fun open() { model = Model.open(InstrumentationRegistry.getInstrumentation().targetContext.assets) }
        @AfterClass @JvmStatic fun close() = model.close()
    }
}
