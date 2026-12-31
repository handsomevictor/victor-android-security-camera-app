package app.ocam.ui

import android.app.Application
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import android.view.View
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.viewpager2.widget.ViewPager2
import app.grapheneos.camera.CapturedItem
import app.grapheneos.camera.GallerySliderAdapter
import app.grapheneos.camera.ITEM_TYPE_IMAGE
import app.grapheneos.camera.R
import app.grapheneos.camera.ScreenAwakeRule
import app.grapheneos.camera.StalledMediaScan
import app.grapheneos.camera.ui.activities.InAppGallery
import app.grapheneos.camera.waitUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 看照片的那一页里我们改的地方。 */
@RunWith(AndroidJUnit4::class)
class PhotoViewerOnDeviceTest {
    @get:Rule val screenAwake = ScreenAwakeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as Application
    private val resolver = instrumentation.targetContext.contentResolver
    private val stall = StalledMediaScan()
    private val images = ArrayList<Uri>()

    @After fun cleanUp() {
        stall.gate.countDown()
        app.unregisterActivityLifecycleCallbacks(stall)
        images.forEach { resolver.delete(it, null, null) }
    }

    /**
     * 从一张换到另一张是左右平移（作者 2026-12-31 要的），不是上游那样“下一张停在原地淡出来”。
     * 拖到一半时：两张都不透明、不缩小，下一张在这一张的右边，隔着一页的宽度加一条缝。
     */
    @Test fun goingFromOnePhotoToTheNext_slidesSideways_withoutFading() {
        app.registerActivityLifecycleCallbacks(stall)                    // 不让它去列手机里别的照片：只看下面这两张
        val items = arrayListOf(
            CapturedItem(ITEM_TYPE_IMAGE, "20261231_000001", insertImage("newer", Color.GRAY)),
            CapturedItem(ITEM_TYPE_IMAGE, "20261231_000000", insertImage("older", Color.DKGRAY)),
        )
        ActivityScenario.launch(InAppGallery::class.java).use { scenario ->
            scenario.onActivity { a -> GallerySliderAdapter(a, items).let { a.gallerySliderAdapter = it; a.gallerySlider.adapter = it } }
            waitUntil(scenario, "第一张出来了") { a -> a.gallerySlider.currentItem == 0 && a.gallerySlider.scrollState == ViewPager2.SCROLL_STATE_IDLE && page(a, 0) != null }
            // 手指还没动，下一张就已经备好了（图也解出来了）：拖过去不会先看到一页空白
            waitUntil(scenario, "下一张已经备好") { a -> page(a, 1)?.findViewById<ImageView>(R.id.slide_preview)?.drawable != null }
            var width = 0
            scenario.onActivity { a ->
                width = a.gallerySlider.width
                assertTrue(a.gallerySlider.beginFakeDrag())
                a.gallerySlider.fakeDragBy(-width * 0.6f)                // 往左拖过一半多
            }
            waitUntil(scenario, "拖到一半，下一张已经露出来") { a -> page(a, 1) != null }
            scenario.onActivity { a ->
                val gap = PhotoSlide.GAP_DP * a.resources.displayMetrics.density
                val now = page(a, 0)!!; val next = page(a, 1)!!
                for ((name, p) in listOf("这一张" to now, "下一张" to next)) {
                    assertEquals("$name 不透明", 1f, p.alpha, 0.001f)
                    assertEquals("$name 不缩小", 1f, p.scaleX, 0.001f)
                    assertEquals("$name 不缩小", 1f, p.scaleY, 0.001f)
                    assertEquals("$name 看得见", View.VISIBLE, p.visibility)
                }
                assertTrue("这一张往左出去了一半多：${now.x}", now.x < -width * 0.5f)
                assertEquals("下一张紧跟在右边，隔一页宽加一条缝", width + gap, next.x - now.x, 2f)
                a.gallerySlider.endFakeDrag()
            }
            waitUntil(scenario, "松手以后停在第二张") { a -> a.gallerySlider.currentItem == 1 && a.gallerySlider.scrollState == ViewPager2.SCROLL_STATE_IDLE }
            scenario.onActivity { a -> assertEquals("停稳以后第二张在正中", 0f, page(a, 1)!!.x, 1f) }
        }
    }

    /** 第 [position] 张那一页的视图；还没建出来就是 null。 */
    private fun page(a: InAppGallery, position: Int): View? =
        (a.gallerySlider.getChildAt(0) as RecyclerView).findViewHolderForAdapterPosition(position)?.itemView

    private fun insertImage(name: String, color: Int): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "ocam_photo_slide_test_$name.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        images += uri
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        resolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        return uri
    }
}
