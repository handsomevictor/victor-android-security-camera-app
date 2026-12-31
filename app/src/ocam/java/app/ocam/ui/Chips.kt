package app.ocam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import app.grapheneos.camera.R

/**
 * 浮在画面底部的一排选项，底下是一条半透明的圆角条：变焦的几档，或者一个工具的几个选法。
 * 画出来高 44，控件自己高 48：触摸范围不小于 48（design/DESIGN.md“尺寸”）。
 */
class Chips @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    class Item(val label: String, val description: String = label)

    var onPick: ((Int) -> Unit)? = null
    /** 在这一排上左右拖（变焦用）：超过 8 dp 而且横着多，这次触摸就归它，里面的格子不算点了。 */
    var drag: ZoomDial.Drag? = null
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var tracker: VelocityTracker? = null
    var selected = -1
        private set
    private val d = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setWillNotDraw(false)
        setPadding((6 * d).toInt(), 0, (6 * d).toInt(), 0)
        setWide(false)
    }

    /** 放文字选项时底色深一点（.72），只放数字时浅一点（.58）。 */
    fun setWide(text: Boolean) { bg.color = context.getColor(if (text) R.color.ocam_camera_float_text else R.color.ocam_camera_float); invalidate() }

    /**
     * [chipDp] 大于 0 时每一格固定这么宽：变焦的数字一直在变，宽度固定了，改字就只是重画，不会重新排版（F25 第 3 条）。
     */
    fun set(items: List<Item>, selected: Int, chipDp: Float = 0f) {
        if (childCount != items.size) {
            removeAllViews()
            for (i in items.indices) addView(Chip(context).also { c -> c.setOnClickListener { onPick?.invoke(indexOfChild(c)) } }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        }
        for ((i, item) in items.withIndex()) (getChildAt(i) as Chip).show(item.label, item.description, i == selected, chipDp * d)
        this.selected = selected
    }

    fun select(i: Int) {
        selected = i
        for (k in 0 until childCount) (getChildAt(k) as Chip).mark(k == i)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        val drag = drag ?: return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y; dragging = false
                tracker?.recycle()
                tracker = VelocityTracker.obtain().also { it.addMovement(ev) }
            }
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(ev)
                val dx = ev.x - downX
                if (!dragging && kotlin.math.abs(dx) > 8 * d && kotlin.math.abs(dx) > kotlin.math.abs(ev.y - downY)) {
                    dragging = true
                    downX = ev.x                                         // 从这里算起：不然一开始就跳 8 dp
                    parent?.requestDisallowInterceptTouchEvent(true)
                    drag.begin()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { tracker?.recycle(); tracker = null }
        }
        return dragging
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!dragging) return super.onTouchEvent(ev)
        tracker?.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> drag?.move(ev.x - downX)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                val v = tracker?.let { it.computeCurrentVelocity(1000); it.xVelocity } ?: 0f
                tracker?.recycle(); tracker = null
                drag?.end(if (ev.actionMasked == MotionEvent.ACTION_CANCEL) 0f else v)
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val inset = (height - 44 * d) / 2f
        canvas.drawRoundRect(0f, inset, width.toFloat(), height - inset, 22 * d, 22 * d, bg)
    }

    /** 一格。字是自己画的：换字、换选中都只重画；只有宽度真的变了才重新排版。 */
    private class Chip(context: Context) : View(context) {
        private val press = Press(this)
        private val d = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; fontFeatureSettings = "tnum" }
        private val regular = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        private var label = ""
        private var on = false
        private var fixed = 0f
        private var wanted = 0

        init { isClickable = true; isFocusable = true }

        private fun size() = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)

        /** 这一格要多宽：固定的，或者照最宽的样子（粗体）量出来，两边各留 12，不小于 48。 */
        private fun width(): Int {
            if (fixed > 0f) return fixed.toInt()
            paint.textSize = size(); paint.typeface = Typeface.DEFAULT_BOLD
            return maxOf(48f * d, paint.measureText(label) + 24f * d).toInt()
        }

        fun show(text: String, description: String, selected: Boolean, fixedPx: Float) {
            if (contentDescription != description) contentDescription = description
            if (text == label && on == selected && fixed == fixedPx) return
            label = text; on = selected; fixed = fixedPx
            isSelected = selected
            if (width() != wanted) requestLayout()
            invalidate()
        }

        fun mark(selected: Boolean) {
            if (on == selected) return
            on = selected; isSelected = selected
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            wanted = width()
            setMeasuredDimension(wanted, getDefaultSize(suggestedMinimumHeight, heightMeasureSpec))
        }

        override fun onDraw(canvas: Canvas) {
            paint.textSize = size()
            paint.typeface = if (on) Typeface.DEFAULT_BOLD else regular
            paint.color = context.getColor(if (on) R.color.ocam_camera_jade else R.color.ocam_camera_text)
            // 固定宽度里放不下（字放得很大时）就缩到放得下
            val w = paint.measureText(label)
            val room = width - 8f * d
            if (w > room && w > 0f) paint.textSize = paint.textSize * room / w
            canvas.drawText(label, width / 2f, height / 2f - (paint.descent() + paint.ascent()) / 2f, paint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean { press.touch(event); return super.onTouchEvent(event) }
        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
    }
}
