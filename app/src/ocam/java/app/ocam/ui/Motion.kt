package app.ocam.ui

import android.animation.ValueAnimator
import android.content.Context
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.abs

/**
 * 动作的规矩都在这里（design/DESIGN.md“动作”）：凡是手指能碰到的东西都用弹簧，随时能改目标，从现在的位置和速度接着走。
 */
object Motion {
    /** 到位就停，不回弹：工具排、面板、按钮、换模式。 */
    const val SETTLE_STIFFNESS = 320f
    const val SETTLE_DAMPING = 1f
    /** 手指甩出去的：面板、照片翻页、变焦条。 */
    const val FLING_STIFFNESS = 440f
    const val FLING_DAMPING = 0.8f

    /** 松手时按这个速度会滑到哪：现在的位置 + 速度 ÷ 1000 × 499（速度是每秒像素）。 */
    fun project(position: Float, velocity: Float): Float = position + velocity / 1000f * 499f

    /** 拉过头时的橡皮筋：超出量 × 高度 × 0.55 ÷ (高度 + 0.55 × 超出量)。 */
    fun rubber(over: Float, size: Float): Float = if (size <= 0f) 0f else Math.signum(over) * (abs(over) * size * 0.55f / (size + 0.55f * abs(over)))

    /** 系统关了动画：全部换成 0.15 秒的淡入淡出。 */
    fun reduced(): Boolean = !ValueAnimator.areAnimatorsEnabled()

    fun dp(context: Context, v: Float): Float = v * context.resources.displayMetrics.density
}

/**
 * 一个由弹簧带着走的数。[onChange] 每一帧叫一次，里面只许改位移、缩放、透明度，不许引起重新排版。
 * [unit] 是这个数最小看得出来的变化：进度（0 到 1）用 0.002，像素用 1。
 */
class Spring(start: Float, unit: Float = 0.002f, private val onChange: (Float) -> Unit) {
    private val holder = FloatValueHolder(start)
    private val anim = SpringAnimation(holder).apply {
        spring = SpringForce(start).setDampingRatio(Motion.SETTLE_DAMPING).setStiffness(Motion.SETTLE_STIFFNESS)
        minimumVisibleChange = unit
        addUpdateListener { _, value, _ -> onChange(value) }
    }
    private var fade: Choreographer.FrameCallback? = null

    val value: Float get() = holder.value
    var target: Float = start
        private set
    val running: Boolean get() = anim.isRunning || fade != null

    /** 手指拖着的时候：直接放到这个值，弹簧停下。 */
    fun set(v: Float) {
        stop()
        target = v
        if (holder.value != v) { holder.value = v; onChange(v) }
    }

    /** 走到 [to]。[velocity] 是松手时的速度（这个数的单位每秒）；[flung] 是手指甩出去的，用带一点回弹的那一组参数。 */
    fun go(to: Float, velocity: Float = 0f, flung: Boolean = false) {
        target = to
        if (Motion.reduced()) return fadeTo(to)
        cancelFade()
        anim.spring.setDampingRatio(if (flung) Motion.FLING_DAMPING else Motion.SETTLE_DAMPING).setStiffness(if (flung) Motion.FLING_STIFFNESS else Motion.SETTLE_STIFFNESS)
        if (velocity != 0f) anim.setStartVelocity(velocity)
        anim.animateToFinalPosition(to)                                  // 正在走就改目标，速度接着用
    }

    fun stop() { cancelFade(); if (anim.isRunning) anim.cancel() }

    private fun cancelFade() { fade?.let { Choreographer.getInstance().removeFrameCallback(it) }; fade = null }

    /** 系统关了动画时：0.15 秒，匀速。自己数帧，不用 ValueAnimator（它在这种时候会一步到位）。 */
    private fun fadeTo(to: Float) {
        stop()
        val from = holder.value
        var began = 0L
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(now: Long) {
                if (began == 0L) began = now
                val t = ((now - began) / 150_000_000f).coerceIn(0f, 1f)
                holder.value = from + (to - from) * t
                onChange(holder.value)
                if (t < 1f) Choreographer.getInstance().postFrameCallback(this) else fade = null
            }
        }
        fade = cb
        Choreographer.getInstance().postFrameCallback(cb)
    }
}

/**
 * 按下就有反应：手指碰到的那一帧缩到 0.96，松手或移开弹回去。不拦事件，点击照常由控件自己处理。
 * 给自己画的控件用：在 onTouchEvent 开头叫 [touch]。
 */
class Press(private val view: View) {
    private val spring = Spring(1f) { view.scaleX = it; view.scaleY = it }

    fun touch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> spring.set(0.96f)
            MotionEvent.ACTION_MOVE -> if (event.x < 0 || event.y < 0 || event.x > view.width || event.y > view.height) release()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release()
        }
    }

    private fun release() { if (spring.target != 1f || spring.value != 1f) spring.go(1f) }
}
