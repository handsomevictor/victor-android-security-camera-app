package app.ocam.pipeline

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grapheneos.camera.CamConfig
import app.grapheneos.camera.capturer.DEFAULT_MEDIA_STORE_CAPTURE_PATH
import app.ocam.crypto.hex
import app.ocam.crypto.sha256
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 断电以后补“取消 pending”这一步（[MediaAlbum.mend]），用真的系统相册。
 * 断电本身在 tools/kill_test.py 的“照片刚进相册就重启”里测；这里把断电后会看到的样子直接摆出来：
 * 相册里一条 pending 的登记，内容是完整的，索引里这张已经做完。
 * 文件名都是 2031 年的，不会和真拍的撞上，测完删掉。
 */
@RunWith(AndroidJUnit4::class)
class MediaAlbumOnDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver
    private val album = MediaAlbum(context)
    private val made = ArrayList<Uri>()

    @After fun clean() { for (u in made) try { resolver.delete(u, null, null) } catch (e: Exception) { /* 已经不在了 */ } }

    /** 照断电后的样子放一条：写完了、内容完整，但还是 pending。 */
    private fun leftPending(name: String, bytes: ByteArray): Uri {
        val uri = resolver.insert(CamConfig.imageCollectionUri, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, MediaAlbum.MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, DEFAULT_MEDIA_STORE_CAPTURE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        })!!
        made += uri
        resolver.openOutputStream(uri)!!.use { it.write(bytes) }
        return uri
    }

    private fun pending(uri: Uri): Int? {
        val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE) }
        return resolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_PENDING), args, null)?.use { if (it.moveToFirst()) it.getInt(0) else null }
    }

    private fun bytes(seed: Int) = ByteArray(5000) { (it * 31 + seed).toByte() }

    @Test fun afterAPowerCut_aFinishedPhotoLeftPending_isMadeVisibleAgain_andNothingElseIsTouched() {
        val good = bytes(1)
        val finished = leftPending("IMG_20310101_050001_000.jpg", good)          // 索引里做完了，内容对得上：要补
        val unknown = leftPending("IMG_20310101_050002_000.jpg", bytes(2))       // 索引里没有：是做到一半的，留给重做时处理
        val other = leftPending("IMG_20310101_050003_000.jpg", bytes(3))         // 索引里记的是另一个地址：不是同一条登记
        val changed = leftPending("IMG_20310101_050004_000.jpg", bytes(4))       // 内容和索引里记的不一样：不动

        val index = mapOf(
            "IMG_20310101_050001_000.jpg" to (finished.toString() to sha256(good).hex()),
            "IMG_20310101_050003_000.jpg" to (other.toString() + "9" to sha256(bytes(3)).hex()),
            "IMG_20310101_050004_000.jpg" to (changed.toString() to sha256(bytes(5)).hex()),
        )
        assertEquals("只补了该补的那一条", 1, album.mend { index[it] })

        assertEquals("做完的那张不再是 pending", 0, pending(finished))
        assertArrayEquals("内容一个字节没变", good, resolver.openInputStream(finished)!!.use { it.readBytes() })
        assertEquals("索引里没有的不动", 1, pending(unknown))
        assertEquals("地址对不上的不动", 1, pending(other))
        assertEquals("内容对不上的不动", 1, pending(changed))

        assertEquals("再叫一次什么都不做", 0, album.mend { index[it] })
        assertEquals(0, pending(finished))
    }
}
