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

    override fun setImageResource(resId: Int) {                           // 白闪、黑闪：不是模糊图，照原样
        plain()
        super.setImageResource(resId)
    }

    override fun setVisibility(visibility: Int) {
        if (visibility == View.VISIBLE || !blurred || getVisibility() != View.VISIBLE || !isShown) {
            stay()
            super.setVisibility(visibility)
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
        private const val DIM = 0x24000000
    }
}
