package app.ocam.mark

import app.ocam.Fixtures
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 作者手机拍的原图（F5-1）：每一张都要能逐字节还原。照片在 testdata/phone/，只留在本地，不进 Git；
 * 文件夹是空的时候这一条跳过，并且在输出里写明，不能当成“通过”。输出里不写文件名。
 */
class PhonePhotosTest {
    private val k = Fixtures.fakeKeys

    @Test fun `手机原图：全部逐字节还原，前 3 张用真网络并读回水印`() {
        val photos = File(Fixtures.root, "testdata/phone").listFiles { f -> f.isFile && f.extension.lowercase() in setOf("jpg", "jpeg") && !f.name.startsWith("wechat-") && !f.name.startsWith("ins-") }.orEmpty().sortedBy { it.name }      // 转发过的样本不是原图
        println("手机原图：${photos.size} 张" + if (photos.isEmpty()) "。文件夹是空的，这一条没有测" else "")
        assumeTrue("testdata/phone/ 里还没有照片", photos.isNotEmpty())
        assertTrue("F5-1 要 30 张，现在只有 ${photos.size} 张", photos.size >= 30)
        val ct = Mark128.pack(k, Mark128.EPOCH + 1234, 31.2304, 121.4737, 1, 77)
        for ((i, f) in photos.withIndex()) {
            val jpg = f.readBytes()
            val real = i < 3
            val out = Photo.protect(jpg, k, ct, mapOf("note" to "\"phone\""), if (real) Fixtures.model.embedder else Fixtures.goldenEmbed)
            val back = Photo.restore(out.final, k)
            assertTrue("第 ${i + 1} 张还原以后的 SHA-256 对不上", back.same)
            assertArrayEquals("第 ${i + 1} 张还原出来的和标准原图不一样", out.original, back.original)
            assertEquals(Segments.meta(jpg).orientation, Segments.meta(out.final).orientation)
            if (real) assertEquals("第 ${i + 1} 张读不出水印", 77, Photo.read(out.final, k, Fixtures.model.extractor)?.no)
        }
    }
}
