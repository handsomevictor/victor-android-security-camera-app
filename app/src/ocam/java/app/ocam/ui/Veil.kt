package app.ocam.ui

import android.content.Context
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RenderEffect
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.appcompat.widget.AppCompatImageView

/**
 * 换模式、换镜头时盖在画面上的那一层（上游的 `main_overlay`）。相机要关掉再重开，零点几秒到一秒多，这段时间画面是停的；
 * 盖一张刚才那一帧的模糊图，人看到的是“在切换”，不是“卡住了”。
 *
 * 上游本来就这么做，只是模糊半径是 4 个像素，在高分辨率的屏幕上等于没有（2026-12-31 真机上作者说“没有模糊”）。
 * 这里不改上游的代码：布局里把这个视图换成这个类，上游照旧调用 `setRenderEffect`、`setVisibility`，我们在里面换成：
 * 模糊半径 [BLUR_DP] dp，再压暗一点；新画面出来、上游让它消失时，用 [FADE] 毫秒淡出去，不是一下子切掉。
 * 出现是立刻的，不做动画：上游紧接着要在主线程上重开相机，动画会停在半路。
 *
 * 这个视图上游还拿来做别的（拍照时的白闪、黑闪，CaptureActivity 里显示拍好的那张）：那些时候原样照做。
 */
class Veil @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : AppCompatImageView(context, attrs) {
    private var blurred = false
    private var leaving = false

    override fun setRenderEffect(effect: RenderEffect?) {
        blurred = effect != null
        if (effect == null) { super.setRenderEffect(null); return }
        val r = BLUR_DP * resources.displayMetrics.density
        super.setRenderEffect(RenderEffect.createChainEffect(
            RenderEffect.createColorFilterEffect(PorterDuffColorFilter(DIM, PorterDuff.Mode.SRC_OVER)),
            RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)))
    }

    /**
     * 连着快速换模式时，上游拿来做模糊图的“刚才那一帧”有时是在相机还没出画面时截的，整张是黑的，盖上去就是一下全黑
     *（2026-12-31 作者在手机上看到的）。黑的那张不用：还用上一张有画面的。镜头真的被盖住时两张都是黑的，没有区别。
     */
    override fun setImageBitmap(bm: android.graphics.Bitmap?) {
        val keep = good
        // 只在已经是模糊图的时候换（正在连着切换）：CaptureActivity 用这个视图显示拍好的照片，那里从来不模糊，黑的照片也要照原样显示
        if (blurred && bm != null && keep != null && !keep.isRecycled && blank(bm) && android.os.SystemClock.uptimeMillis() - goodAt < GOOD_FOR) {
            super.setImageBitmap(keep)
            return
        }
        if (bm != null && !blank(bm)) { good = bm; goodAt = android.os.SystemClock.uptimeMillis() }
        super.setImageBitmap(bm)
    }

    private var good: android.graphics.Bitmap? = null
    private var goodAt = 0L

    /** 整张几乎是纯黑或者全透明：隔着取 64 个点看，够了。读不了像素的（硬件位图）当成有画面。 */
    private fun blank(bm: android.graphics.Bitmap): Boolean {
        if (bm.isRecycled || bm.width < 8 || bm.height < 8) return true
        if (bm.config == android.graphics.Bitmap.Config.HARDWARE) return false
        for (i in 0 until 8) for (j in 0 until 8) {
            val c = bm.getPixel(bm.width * (2 * i + 1) / 16, bm.height * (2 * j + 1) / 16)
            if (android.graphics.Color.alpha(c) > 8 && (android.graphics.Color.red(c) > 10 || android.graphics.Color.green(c) > 10 || android.graphics.Color.blue(c) > 10)) return false
        }
        return true
    }

    override fun setImageResource(resId: Int) {                           // 白闪、黑闪：不是模糊图，照原样
        plain()
        super.setImageResource(resId)
    }

    /** 模糊图正盖在画面上（正在淡出的不算）。 */
    val covering: Boolean get() = blurred && visibility == View.VISIBLE && !leaving

    /** 模糊图盖上去的那一刻叫一声：[Chrome] 从这时起盯着，换到一半没人管了就自己接上。 */
    var onCover: (() -> Unit)? = null

    /** 上游那边已经当它收掉了、其实还盖着的时候，[Chrome] 叫这个把它收掉。 */
    fun drop() { if (covering) setVisibility(View.INVISIBLE) }

    override fun setVisibility(visibility: Int) {
        if (visibility == View.VISIBLE || !blurred || getVisibility() != View.VISIBLE || !isShown) {
            stay()
            super.setVisibility(visibility)
            if (visibility == View.VISIBLE && blurred) onCover?.invoke()
            return
        }
        if (leaving) return
        leaving = true
        animate().alpha(0f).setDuration(FADE).withEndAction {
            leaving = false
            super.setVisibility(visibility)
            alpha = 1f
        }.start()
    }

    /** 正在淡出的话，停下来，回到完全不透明。 */
    private fun stay() {
        if (leaving) { leaving = false; animate().setListener(null).cancel() }
        alpha = 1f
    }

    private fun plain() {
        stay()
        if (blurred) { blurred = false; super.setRenderEffect(null) }
    }

    companion object {
        const val BLUR_DP = 22f
        const val FADE = 220L
        /** 上一张有画面的图最多用这么久：再久就和眼前的东西对不上了。 */
        private const val GOOD_FOR = 8000L
        private const val DIM = 0x24000000
    }
}
