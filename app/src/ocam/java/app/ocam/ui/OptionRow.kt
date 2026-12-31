package app.ocam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import app.grapheneos.camera.R
import kotlin.math.roundToInt

/**
 * 选中的那个工具的选项，放在变焦那一行的位置上：要么是几个选法（[Chips]），要么是一条滑杆（曝光）。
 */
class OptionRow @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    private val d = resources.displayMetrics.density
    val chips = Chips(context).also { it.setWide(true) }
    val slider = Slider(context)
    /** 滑杆右边的“恢复默认值”。现在就是默认值时它变淡、点不动；一直占着位置，出现消失都不重新排版。 */
    val reset = android.widget.ImageView(context).apply {
        setImageResource(R.drawable.ocam_ic_reset)
        scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
        val pad = (13 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad, pad, pad)
        isClickable = true; isFocusable = true
        contentDescription = context.getString(R.string.ocam_exposure_reset)
        val press = Press(this)
        setOnTouchListener { _, e -> press.touch(e); false }
        setOnClickListener { onReset?.invoke() }
    }
    var onReset: (() -> Unit)? = null
    private val name = label(R.color.ocam_camera_text)
    private val value = label(R.color.ocam_camera_jade).also { it.gravity = Gravity.CENTER_VERTICAL or Gravity.END; it.fontFeatureSettings = "tnum" }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.ocam_camera_float_text) }
    private val slide = object : LinearLayout(context) {
        init { setWillNotDraw(false) }
        override fun onDraw(canvas: Canvas) {
            val inset = (height - 44 * d) / 2f
            canvas.drawRoundRect(0f, inset, width.toFloat(), height - inset, 22 * d, 22 * d, bg)
        }
    }

    init {
        clipChildren = false
        addView(chips, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL))
        slide.orientation = LinearLayout.HORIZONTAL
        slide.gravity = Gravity.CENTER_VERTICAL
        slide.setPadding((18 * d).toInt(), 0, (4 * d).toInt(), 0)
        slide.addView(name, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        slide.addView(slider, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).also { it.marginStart = (8 * d).toInt(); it.marginEnd = (4 * d).toInt() })
        slide.addView(value, LinearLayout.LayoutParams((40 * d).toInt(), LayoutParams.MATCH_PARENT))
        slide.addView(reset, LinearLayout.LayoutParams((48 * d).toInt(), LayoutParams.MATCH_PARENT))
        addView(slide, LayoutParams((318 * d).toInt(), LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL))
        showChips()
    }

    private fun label(color: Int) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(context.getColor(color))
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun showChips() { chips.visibility = View.VISIBLE; slide.visibility = View.GONE }

    /** 滑杆：左边是名字，右边是现在的数和“恢复默认值”。[changed]：现在不是默认值。 */
    fun showSlider(title: String, text: String, changed: Boolean) {
        if (reset.isEnabled != changed) { reset.isEnabled = changed; reset.alpha = if (changed) 1f else 0.3f }
        chips.visibility = View.GONE; slide.visibility = View.VISIBLE
        if (name.text != title) name.text = title
        if (value.text != text) value.text = text
        slider.contentDescription = title
        slider.stateDescription = text
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 屏幕窄的时候滑杆那一条跟着变窄，两边各留 16
        val max = MeasureSpec.getSize(widthMeasureSpec) - (32 * d).toInt()
        slide.layoutParams.width = minOf((318 * d).toInt(), max)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** 一条横着的滑杆：整数，从 [min] 到 [max]。从左边到圆点是玉色的。 */
class Slider(context: Context) : View(context) {
    var min = 0
        private set
    var max = 0
        private set
    var value = 0
        private set
    /** 手指拖出来的新值。 */
    var onChange: ((Int) -> Unit)? = null
    private val d = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66F5F5F3 }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.ocam_camera_jade) }
    private val knob = 8f * d

    init { isFocusable = true }

    fun set(min: Int, max: Int, value: Int) {
        if (this.min == min && this.max == max && this.value == value) return
        this.min = min; this.max = max; this.value = value.coerceIn(min, max)
        invalidate()
    }

    private fun x(v: Int): Float = if (max == min) knob else knob + (width - 2 * knob) * (v - min) / (max - min).toFloat()

    override fun onDraw(canvas: Canvas) {
        val cy = height / 2f
        val h = 3f * d
        canvas.drawRoundRect(knob, cy - h, width - knob, cy + h, h, h, track)
        val at = x(value)
        canvas.drawRoundRect(knob, cy - h, at, cy + h, h, h, fill)
        canvas.drawCircle(at, cy, knob, fill)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (max == min) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP -> performClick()
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
            val f = ((event.x - knob) / (width - 2 * knob)).coerceIn(0f, 1f)
            move(min + (f * (max - min)).roundToInt())
        }
        return true
    }

    private fun move(v: Int) {
        val next = v.coerceIn(min, max)
        if (next == value) return
        value = next
        invalidate()
        if (next == 0) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)     // 回到 0 的那一格
        onChange?.invoke(next)
    }

    override fun getAccessibilityClassName(): CharSequence = SeekBar::class.java.name

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, min.toFloat(), max.toFloat(), value.toFloat())
        if (value < max) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (value > min) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = when (action) {
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { move(value + 1); true }
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { move(value - 1); true }
        else -> super.performAccessibilityAction(action, arguments)
    }
}
