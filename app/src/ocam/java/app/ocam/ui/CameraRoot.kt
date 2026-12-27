package app.ocam.ui

import app.ocam.Busy
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.widget.RelativeLayout
import kotlin.math.abs

/**
 * 拍照界面的根（上游布局里 id 是 root 的那个 RelativeLayout，换成这个子类，PLAN.md 6.2）。
 * 只多做一件事：在画面和模式条上的上下滑先归我们（开、收工具排），左右滑、点、双指照旧交给上游。
 */
class CameraRoot @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : RelativeLayout(context, attrs) {
    interface Drag {
        /** 手指按在 (x, y)：这里的上下滑归不归我们。 */
        fun canStart(x: Float, y: Float): Boolean
        fun begin()
        /** [dy] 从手指按下的位置算起，往下为正。 */
        fun move(dy: Float)
        /** 松手。[velocityY] 每秒像素，往下为正。 */
        fun end(velocityY: Float)
    }

    var drag: Drag? = null
    /** 排版的次数。动画过程中它不能变（F25-3）。 */
    var measures = 0
        private set
    /** 手指离开屏幕以后叫一次：上游可能刚改了什么（变焦、对焦），界面要跟上。 */
    var onTouchEnd: (() -> Unit)? = null
    /** 手指是不是还在屏幕上。后台处理看这个给界面让路（F25 第 2 条）。 */
    var touching = false
        private set

    private val slop = 8f * resources.displayMetrics.density           // 超过 8 dp 才判断方向
    private var downX = 0f
    private var downY = 0f
    private var eligible = false
    private var decided = false
    private var dragging = false
    private var tracker: VelocityTracker? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        measures++
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { touching = true; Busy.touching = true }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { touching = false; Busy.touching = false; post { onTouchEnd?.invoke() } }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y
                decided = false; dragging = false
                eligible = drag?.canStart(ev.x, ev.y) == true
                tracker?.recycle()
                tracker = VelocityTracker.obtain().also { it.addMovement(ev) }
            }
            MotionEvent.ACTION_POINTER_DOWN -> eligible = false           // 两根手指：是缩放，不是我们的
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(ev)
                if (eligible && !decided) {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (abs(dx) > slop || abs(dy) > slop) {
                        decided = true
                        if (abs(dy) > abs(dx)) {
                            dragging = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            drag?.begin()
                            drag?.move(dy)
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finish(ev)
        }
        return dragging
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!dragging) return super.onTouchEvent(ev)
        tracker?.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> drag?.move(ev.y - downY)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finish(ev)
        }
        return true
    }

    private fun finish(ev: MotionEvent) {
        if (dragging) {
            dragging = false
            val v = tracker?.let { it.computeCurrentVelocity(1000); it.yVelocity } ?: 0f
            drag?.end(if (ev.actionMasked == MotionEvent.ACTION_CANCEL) 0f else v)
        }
        tracker?.recycle()
        tracker = null
    }
}
