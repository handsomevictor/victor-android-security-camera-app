package app.ocam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import app.grapheneos.camera.R

/**
 * 工具排：一排 7 个，不滚动。圆 42，名字在下面（design/DESIGN.md“尺寸”）。上滑才出现，占模式条的位置。
 */
class ToolRow @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    /** [lit]：这个功能开着（“安全”：保护开着），圆是暗的玉色。[usable] 是 false 时画得淡，点了没反应。 */
    class Tool(val id: String, val icon: Int, val name: String, val usable: Boolean = true, val lit: Boolean = false, val description: String = name)

    var onPick: ((String) -> Unit)? = null
    private var ids: List<String> = emptyList()

    init {
        orientation = HORIZONTAL
        val side = (6 * resources.displayMetrics.density).toInt()
        setPadding(side, 0, side, 0)
    }

    fun set(tools: List<Tool>, selected: String?) {
        if (ids != tools.map { it.id }) {
            ids = tools.map { it.id }
            removeAllViews()
            for (t in tools) addView(ToolButton(context).also { b -> b.setOnClickListener { if (b.usable) onPick?.invoke(b.id) } }, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        }
        for ((i, t) in tools.withIndex()) (getChildAt(i) as ToolButton).show(t, t.id == selected)
        val now = tools.map { it.name }
        if (now != names) { names = now; labelSize = 0f; for (i in 0 until childCount) getChildAt(i).invalidate() }
    }

    private var names: List<String> = emptyList()
    private var labelSize = 0f
    private var labelFor = 0
    private val measure = Paint().apply { isFakeBoldText = true }

    /**
     * 一排的名字用同一个字号。跟着系统字体放大，最多到 1.5 倍（再大就顶到下面的快门了）；
     * 最长的那个名字放不下自己的格子时，整排一起缩小，不会有的大有的小、互相顶在一起。
     */
    private fun labelSize(cell: Int): Float {
        if (labelSize > 0f && labelFor == cell) return labelSize
        val d = resources.displayMetrics.density
        val base = minOf(12f * d * resources.configuration.fontScale, 18f * d)
        measure.textSize = base
        val widest = names.maxOfOrNull { measure.measureText(it) } ?: 0f
        val room = cell - 6f * d
        labelSize = if (widest > room && widest > 0f) base * room / widest else base
        labelFor = cell
        return labelSize
    }

    private inner class ToolButton(context: Context) : View(context) {
        var id = ""
        var usable = true
        private var icon: Drawable? = null
        private var iconRes = 0
        private var name = ""
        private var on = false
        private var lit = false
        private val d = resources.displayMetrics.density
        private val circle = Paint(Paint.ANTI_ALIAS_FLAG)
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        private val press = Press(this)

        init { isClickable = true; isFocusable = true }

        fun show(t: Tool, selected: Boolean) {
            if (id == t.id && iconRes == t.icon && name == t.name && on == selected && lit == t.lit && usable == t.usable) return
            id = t.id; name = t.name; on = selected; lit = t.lit; usable = t.usable
            if (iconRes != t.icon) { iconRes = t.icon; icon = context.getDrawable(t.icon)?.mutate() }
            contentDescription = t.description
            isSelected = selected
            alpha = if (usable) 1f else 0.38f
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = 30f * d
            circle.color = context.getColor(if (on) R.color.ocam_camera_jade else if (lit) R.color.ocam_camera_jade_dim else R.color.ocam_camera_button)
            canvas.drawCircle(cx, cy, 21f * d, circle)
            icon?.let {
                val h = (11f * d).toInt()
                it.setBounds((cx - h).toInt(), (cy - h).toInt(), (cx + h).toInt(), (cy + h).toInt())
                it.setTint(context.getColor(if (on) R.color.ocam_camera_on_jade else if (lit) R.color.ocam_camera_jade else R.color.ocam_camera_text))
                it.draw(canvas)
            }
            text.color = context.getColor(if (on) R.color.ocam_camera_jade else R.color.ocam_camera_text_secondary)
            text.isFakeBoldText = on
            text.textSize = labelSize(width)
            canvas.drawText(name, cx, 63f * d - (text.descent() + text.ascent()) / 2f, text)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean { if (usable) press.touch(event); return super.onTouchEvent(event) }
        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
    }
}
