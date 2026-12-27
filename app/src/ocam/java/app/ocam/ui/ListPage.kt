package app.ocam.ui

import android.animation.ArgbEvaluator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.grapheneos.camera.R

/**
 * 列表页的搭法（“安全”、第一次打开、钥匙）：返回、大标题、一句说明，下面是一组一组的卡片。照 design/ 的图 09 到 11。
 * 深浅色跟随系统（颜色在 values/ 和 values-night/ 的 ocam_colors.xml）。字都用 sp，行高不写死：字放到 200% 也不截断。
 */
class ListPage(private val a: AppCompatActivity, title: CharSequence, subtitle: CharSequence? = null, back: Boolean = true, install: Boolean = true) {
    private val d = a.resources.displayMetrics.density
    private fun dp(v: Float) = (v * d).toInt()
    private fun color(id: Int) = a.getColor(id)

    val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(color(R.color.ocam_page)) }
    val scroll = ScrollView(a).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS; id = R.id.ocam_page_scroll }
    val column = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(4f), dp(16f), dp(28f)) }

    /** 钉在页面底部的东西（“开始使用”）。没放东西时不占地方。 */
    val bottom = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(12f)); visibility = View.GONE }

    /** [install] 是 false 时不占用整个界面：只借这里的卡片和行，放进别人的页面（“设置”页）。 */
    init { if (install) install(title, subtitle, back) }

    private fun install(title: CharSequence, subtitle: CharSequence?, back: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(a.window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
        if (back) column.addView(ImageButton(a).apply {
            setImageResource(R.drawable.ocam_ic_back)
            imageTintList = android.content.res.ColorStateList.valueOf(color(R.color.ocam_text))
            background = ripple(24f)
            contentDescription = a.getString(R.string.ocam_back)
            id = R.id.ocam_page_back
            setOnClickListener { a.onBackPressedDispatcher.onBackPressed() }
        }, LinearLayout.LayoutParams(dp(48f), dp(48f)).also { it.marginStart = -dp(10f); it.topMargin = dp(4f) })
        column.addView(TextView(a).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(color(R.color.ocam_text))
            letterSpacing = -0.01f
            ViewCompat.setAccessibilityHeading(this, true)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(if (back) 2f else 44f); it.marginStart = dp(4f) })
        if (subtitle != null) column.addView(body(subtitle), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(8f); it.marginStart = dp(4f); it.marginEnd = dp(4f) })
        scroll.addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        a.setContentView(root)
        root.requestApplyInsets()                                        // 同一个界面里换页时，系统不会自己再发一次
        // 浅色底上用深色的状态栏图标。要等页面放上去以后才拿得到窗口的控制器
        val night = a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(a.window, root).apply { isAppearanceLightStatusBars = !night; isAppearanceLightNavigationBars = !night }
    }

    private fun ripple(radiusDp: Float): android.graphics.drawable.Drawable {
        val mask = GradientDrawable().apply { cornerRadius = radiusDp * d; setColor(-1) }
        return android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(color(R.color.ocam_press)), null, mask)
    }

    /** 一段说明文字（次要色）。 */
    fun body(text: CharSequence): TextView = TextView(a).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(color(R.color.ocam_text_secondary))
        setLineSpacing(0f, 1.2f)
    }

    /** 一组：上面一行小字，下面一张卡片。[into] 是放到哪里，平时就是这一页。 */
    fun group(label: CharSequence?, into: LinearLayout = column): Group {
        val column = into
        if (label != null) column.addView(TextView(a).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(color(R.color.ocam_text_secondary))
            ViewCompat.setAccessibilityHeading(this, true)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(24f); it.bottomMargin = dp(8f); it.marginStart = dp(4f); it.marginEnd = dp(4f) })
        val card = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = 18f * d; setColor(color(R.color.ocam_card)) }
            outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, 18f * d) } }
            clipToOutline = true                                          // 按下去的水波不出圆角
        }
        column.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { if (label == null) it.topMargin = dp(20f) })
        return Group(card)
    }

    /** 底部的大按钮。 */
    fun button(text: CharSequence, primary: Boolean = true, onClick: () -> Unit): Button {
        val b = com.google.android.material.button.MaterialButton(a).apply {
            this.text = text
            isAllCaps = false
            letterSpacing = 0f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minHeight = dp(54f)
            insetTop = 0; insetBottom = 0
            cornerRadius = dp(18f)
            backgroundTintList = android.content.res.ColorStateList.valueOf(color(if (primary) R.color.ocam_jade else R.color.ocam_button_secondary))
            setTextColor(color(if (primary) R.color.ocam_on_jade else R.color.ocam_text))
            rippleColor = android.content.res.ColorStateList.valueOf(color(R.color.ocam_press))
            stateListAnimator = null
            val press = Press(this)
            setOnTouchListener { _, e -> press.touch(e); false }          // 按下那一帧就缩一点
            setOnClickListener { onClick() }
        }
        bottom.visibility = View.VISIBLE
        bottom.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(8f) })
        return b
    }

    /** 底部按钮上面的一行小字。 */
    fun footnote(text: CharSequence) {
        bottom.visibility = View.VISIBLE
        bottom.addView(body(text).apply { gravity = Gravity.CENTER_HORIZONTAL; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.bottomMargin = dp(4f) })
    }

    inner class Group(val card: LinearLayout) {
        private fun divider() {
            if (card.childCount == 0) return
            card.addView(View(a).apply { setBackgroundColor(color(R.color.ocam_divider)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(0.75f))).also { it.marginStart = dp(18f); it.marginEnd = dp(18f) })
        }

        private fun add(row: Row): Row { divider(); card.addView(row.view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)); return row }

        /** 只有字的一行。[warning] 为真时第二行用提醒色（时间那一行）。 */
        fun note(title: CharSequence, text: CharSequence?, warning: Boolean = false): Row = add(Row(title, text).also { if (warning) it.second.setTextColor(color(R.color.ocam_warning)) })

        /** 点了进下一页的一行，右边一个箭头。 */
        fun nav(title: CharSequence, text: CharSequence?, onClick: () -> Unit): Row = add(Row(title, text).also { r ->
            r.view.addView(android.widget.ImageView(a).apply {
                setImageResource(R.drawable.ocam_ic_chevron)
                imageTintList = android.content.res.ColorStateList.valueOf(color(R.color.ocam_text_secondary))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(20f), dp(20f)).also { it.marginStart = dp(12f) })
            r.view.background = ripple(0f)
            r.view.isClickable = true; r.view.isFocusable = true
            r.view.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) { super.onInitializeAccessibilityNodeInfo(host, info); info.className = Button::class.java.name }
            }
            r.view.setOnClickListener { onClick() }
        })

        /**
         * 带开关的一行。平时点整行就是拨开关。给了 [onEdit]（手填的那几项）：点字是填写，点右边才是拨开关，两处各自不小于 48 dp。
         */
        fun toggle(title: CharSequence, text: CharSequence?, checked: Boolean, onEdit: (() -> Unit)? = null, onChange: (Boolean) -> Unit): Toggle {
            val t = Toggle(title, text, checked, onEdit, onChange)
            add(t)
            return t
        }

        /** 几选一：一句标题、一句说明，下面一条分段的按钮。 */
        fun segments(title: CharSequence, text: CharSequence, labels: List<String>, selected: Int, onPick: (Int) -> Unit): Segments {
            val row = Row(title, text)
            divider()
            val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            box.addView(row.view)
            val bar = SegmentBar(a, labels, selected, onPick)
            box.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.marginStart = dp(16f); it.marginEnd = dp(16f); it.bottomMargin = dp(16f) })
            card.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            return Segments(row, bar)
        }

        /** 放一个自己做的东西进卡片（钥匙页的指纹）。 */
        fun custom(view: View) { divider(); card.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
    }

    class Segments(val row: Row, val bar: SegmentBar)

    /** 一行：左边两行字。 */
    open inner class Row(title: CharSequence, text: CharSequence?) {
        val view = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(64f); setPadding(dp(18f), dp(12f), dp(18f), dp(12f)) }
        val texts = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
        val first = TextView(a).apply { this.text = title; setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); setTextColor(color(R.color.ocam_text)); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        val second = TextView(a).apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setTextColor(color(R.color.ocam_text_secondary)); setLineSpacing(0f, 1.15f) }

        var title: CharSequence
            get() = first.text
            set(v) { first.text = v }

        var subtitle: CharSequence?
            get() = second.text
            set(v) { second.text = v ?: ""; second.visibility = if (v.isNullOrEmpty()) View.GONE else View.VISIBLE }

        init {
            texts.addView(first)
            texts.addView(second, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(2f) })
            view.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            subtitle = text
        }
    }

    inner class Toggle(title: CharSequence, text: CharSequence?, checked: Boolean, onEdit: (() -> Unit)?, private val onChange: (Boolean) -> Unit) : Row(title, text) {
        val switch = SwitchView(a)
        private val hit = FrameLayout(a)

        init {
            switch.set(checked, animate = false)
            hit.addView(switch, FrameLayout.LayoutParams(dp(52f), dp(32f), Gravity.CENTER_VERTICAL or Gravity.END))
            view.addView(hit, LinearLayout.LayoutParams(dp(64f), ViewGroup.LayoutParams.MATCH_PARENT).also { it.marginStart = dp(8f) })
            val asSwitch = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Switch::class.java.name
                    info.isCheckable = true
                    info.isChecked = switch.checked
                    info.isEnabled = enabled
                }
            }
            val flip = View.OnClickListener { v ->
                if (!enabled) return@OnClickListener
                switch.set(!switch.checked, animate = true)
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onChange(switch.checked)
            }
            if (onEdit == null) {
                view.background = ripple(0f)
                view.isClickable = true; view.isFocusable = true
                view.accessibilityDelegate = asSwitch
                view.setOnClickListener(flip)
            } else {
                // 左边的字：点了填写。它一直撑到行的上下边，够 48 高
                view.setPadding(0, 0, dp(18f), 0)
                texts.setPadding(dp(18f), dp(12f), 0, dp(12f))
                texts.minimumHeight = dp(64f)
                texts.background = ripple(0f)
                texts.isClickable = true; texts.isFocusable = true
                texts.contentDescription = null
                texts.accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = Button::class.java.name
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, a.getString(R.string.ocam_edit_of, first.text)))
                    }
                }
                texts.setOnClickListener { onEdit() }
                (texts.layoutParams as LinearLayout.LayoutParams).height = ViewGroup.LayoutParams.MATCH_PARENT
                hit.minimumHeight = dp(64f)
                hit.isClickable = true; hit.isFocusable = true
                hit.contentDescription = a.getString(R.string.ocam_switch_of, title)
                hit.accessibilityDelegate = asSwitch
                hit.setOnClickListener(flip)
            }
        }

        var checked: Boolean
            get() = switch.checked
            set(v) { switch.set(v, animate = true) }

        /** 用不了的时候（要先开别的）：画得淡，点了没反应。 */
        var enabled: Boolean = true
            set(v) { field = v; switch.alpha = if (v) 1f else 0.4f; first.alpha = if (v) 1f else 0.55f }
    }
}

/** 开关。开着是玉色的底、深色的钮，关着是灰底白钮。钮由弹簧带着滑过去。 */
class SwitchView(context: Context) : View(context) {
    var checked = false
        private set
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val on = context.getColor(R.color.ocam_jade)
    private val off = context.getColor(R.color.ocam_switch_off)
    private val knobOn = context.getColor(R.color.ocam_on_jade)
    private val knobOff = context.getColor(R.color.ocam_switch_knob)
    private val mix = ArgbEvaluator()
    private val at = Spring(0f) { invalidate() }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun set(value: Boolean, animate: Boolean) {
        if (value == checked && !at.running) { if (!animate) at.set(if (value) 1f else 0f); return }
        checked = value
        if (animate && isLaidOut) at.go(if (value) 1f else 0f) else { at.set(if (value) 1f else 0f); invalidate() }
    }

    override fun onDraw(canvas: Canvas) {
        val p = at.value.coerceIn(0f, 1f)
        val h = height.toFloat()
        paint.color = mix.evaluate(p, off, on) as Int
        canvas.drawRoundRect(0f, 0f, width.toFloat(), h, h / 2f, h / 2f, paint)
        val r = h / 2f - 3f * d
        val x = h / 2f + (width - h) * at.value.coerceIn(-0.05f, 1.05f)
        paint.color = mix.evaluate(p, knobOff, knobOn) as Int
        canvas.drawCircle(x, h / 2f, r, paint)
    }
}

/** 分段的按钮：几选一。选中的那一块是玉色的，换的时候滑过去。 */
class SegmentBar(context: Context, labels: List<String>, selected: Int, private val onPick: (Int) -> Unit) : LinearLayout(context) {
    var selected = selected
        private set
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val at = Spring(selected.toFloat()) { invalidate() }
    private var stacked = false

    init {
        orientation = HORIZONTAL
        minimumHeight = (48f * d).toInt()
        setWillNotDraw(false)
        for ((i, label) in labels.withIndex()) addView(TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 1
            minHeight = (48f * d).toInt()
            isClickable = true; isFocusable = true
            accessibilityDelegate = object : AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.RadioButton::class.java.name
                    info.isCheckable = true
                    info.isChecked = this@SegmentBar.selected == i
                }
            }
            val press = Press(this)
            setOnTouchListener { _, e -> press.touch(e); false }
            setOnClickListener { pick(i, tell = true) }
        }, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        mark()
    }

    fun pick(i: Int, tell: Boolean = false) {
        if (i == selected || i !in 0 until childCount) return
        selected = i
        if (isLaidOut) at.go(i.toFloat()) else at.set(i.toFloat())
        mark()
        if (tell) { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onPick(i) }
    }

    /** 字放大以后一排放不下，就从上到下排：每一项占一整行，字不会被截掉。 */
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val n = childCount.coerceAtLeast(1)
        val each = (MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight) / n
        val need = (0 until childCount).maxOfOrNull { k -> (getChildAt(k) as TextView).let { it.paint.measureText(it.text.toString()) } } ?: 0f
        val stack = MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED && need * 1.06f + 20f * d > each         // 选中的字会加粗，留一点余量
        if (stack != stacked) {
            stacked = stack
            orientation = if (stack) VERTICAL else HORIZONTAL
            for (k in 0 until childCount) (getChildAt(k).layoutParams as LayoutParams).let {
                it.width = if (stack) LayoutParams.MATCH_PARENT else 0
                it.height = if (stack) LayoutParams.WRAP_CONTENT else LayoutParams.MATCH_PARENT
                it.weight = if (stack) 0f else 1f
            }
        }
        super.onMeasure(widthSpec, heightSpec)
    }

    private fun mark() {
        for (k in 0 until childCount) (getChildAt(k) as TextView).let {
            it.setTextColor(context.getColor(if (k == selected) R.color.ocam_on_jade else R.color.ocam_text))
            it.paint.isFakeBoldText = k == selected
            it.invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        paint.color = context.getColor(R.color.ocam_page)
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 14f * d, 14f * d, paint)
        if (childCount == 0) return
        val inset = 4f * d
        paint.color = context.getColor(R.color.ocam_jade)
        if (stacked) {
            val h = height / childCount.toFloat()
            val y = h * at.value
            canvas.drawRoundRect(inset, y + inset, width - inset, y + h - inset, 10f * d, 10f * d, paint)
        } else {
            val w = width / childCount.toFloat()
            val x = w * at.value
            canvas.drawRoundRect(x + inset, inset, x + w - inset, height - inset, 10f * d, 10f * d, paint)
        }
    }
}
