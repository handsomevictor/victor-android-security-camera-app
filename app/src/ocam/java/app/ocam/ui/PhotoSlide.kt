package app.ocam.ui

import android.view.View
import androidx.viewpager2.widget.ViewPager2
import app.grapheneos.camera.ui.activities.InAppGallery

/**
 * 看照片时从一张换到另一张：左右平移，跟着手指走，两张之间留一条缝。
 *
 * 上游的做法是下一张停在原地、从底下淡出来再放大。作者 2026-12-31 在手机上看了说不像平常用的那样，要左右移。
 * 上游的文件不改：它在 onCreate 里装上自己的那一个，我们在它后面换成这一个。
 */
class PhotoSlide(private val gap: Float) : ViewPager2.PageTransformer {
    override fun transformPage(page: View, position: Float) {
        // 页面是循环用的：上游那一个可能在它身上留过透明度和缩放，这里每次都写回原样
        page.alpha = 1f
        page.scaleX = 1f
        page.scaleY = 1f
        page.visibility = View.VISIBLE
        val offset = gap * position
        page.translationX = if (page.layoutDirection == View.LAYOUT_DIRECTION_RTL) -offset else offset
    }

    companion object {
        /** 两张之间的缝，dp。 */
        const val GAP_DP = 16f

        fun attach(a: InAppGallery) {
            a.gallerySlider.setPageTransformer(PhotoSlide(GAP_DP * a.resources.displayMetrics.density))
            // 左右各多备一张：手指还没动，旁边那张就已经解好了（解的是缩小过的图，在后台），拖过去不会先看到一页空白。
            // 上游淡出的那种做法里，旁边那张是叠在这一张上面的，所以一直留着；改成平移以后要自己说留着
            a.gallerySlider.offscreenPageLimit = 1
        }
    }
}
