package app.ocam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.Bundle
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import app.grapheneos.camera.R
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * 变焦的刻度盘。在变焦那一排上左右拖，几个档位展开成一条带刻度的尺子：尺子跟着手指走，倍数连续地变；
 * 松手以后带着速度再滑一段，离 1×、3×、10× 很近就吸过去；停一会儿自己收回成几个档位。
 *
 * 尺子上的位置是倍数的对数：从 1 到 2 和从 5 到 10 一样宽，手指走同样的距离，画面放大同样的比例。
 * 这个视图一直占着整排的宽度，只画、不排版：展开、收起、拖动都只是重画（F25 第 3 条）。
 * 位置由 [Chrome] 的弹簧定（[at]），这里只管画和把手指的动作报出去。
 */
class ZoomDial @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    /** 手指的动作。[Chips] 上起头的拖动和这里的拖动报给同一个人。 */
    interface Drag {
        fun begin()
        /** [dx] 从按下的位置算起，往右为正，像素。 */
        fun move(dx: Float)
        /** 松手。[velocityX] 每秒像素，往右为正。 */
        fun end(velocityX: Float)
    }

    var drag: Drag? = null
    /** 无障碍：往前、往后一档。 */
    var onStep: ((Int) -> Unit)? = null

    private val d = resources.displayMetrics.density
    /** 倍数的对数每变 1，尺子走这么多像素。1 倍到 10 倍大约是一屏宽。 */
    val pxPerLn = 85f * d              // 从 1× 拖到 10× 是 196 dp，一下就到。原来是 150，作者在手机上要拖两三下（2026-12-31）

    /** 展开了多少：0 是几个档位（这里什么都不画），1 是整条尺子。 */
    var open = 0f
        set(v) { if (field != v) { field = v; isClickable = v > 0.5f; invalidate() } }
    /** 尺子现在停在哪：倍数的对数。拉过头时会超出 [lo]、[hi] 一点（橡皮筋）。 */
    var at = 0f
        set(v) { if (field != v) { field = v; if (open > 0f) invalidate() } }
    /** 收起时那条圆角条有多宽（就是几个档位的宽度）：展开时从它长到整排。 */
    var pill = 0f

    var lo = 0f
        private set
    var hi = 0f
        private set
    private var majors: List<Float> = emptyList()                    // 写数字的长刻度，对数
    private var labels: List<String> = emptyList()
    private var minors: FloatArray = FloatArray(0)                     // 短刻度，对数

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.ocam_camera_float_text) }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.ocam_camera_text); strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.ocam_camera_text); textAlign = Paint.Align.CENTER; fontFeatureSettings = "tnum"; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val now = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.ocam_camera_jade); textAlign = Paint.Align.CENTER; fontFeatureSettings = "tnum"; typeface = Typeface.DEFAULT_BOLD; strokeCap = Paint.Cap.ROUND }
    private val clip = Path()

    private var downX = 0f
    private var tracker: VelocityTracker? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO     // 收起时不算一个控件：那几个档位才是
        contentDescription = context.getString(R.string.ocam_zoom_dial)
    }

    /** 这台相机能变到多大多小（倍数），和要吸过去的那几档。范围变了才重算刻度。 */
    fun range(min: Float, max: Float) {
        val a = ln(min.coerceAtLeast(0.1f)); val b = ln(max.coerceAtLeast(min))
        if (a == lo && b == hi && majors.isNotEmpty()) return
        lo = a; hi = b
        val round = listOf(0.5f, 1f, 2f, 3f, 5f, 10f, 20f, 30f, 50f, 100f).filter { it > min * 1.08f && it < max / 1.08f }
        val marks = (listOf(min) + round + listOf(max)).distinct()
        majors = marks.map { ln(it) }
        labels = marks.map(::number)
        val between = ArrayList<Float>()
        for (i in 0 until majors.size - 1) {
            val from = majors[i]; val to = majors[i + 1]
            val n = ((to - from) * pxPerLn / (13f * d)).roundToInt().coerceAtLeast(1)
            for (k in 1 until n) between.add(from + (to - from) * k / n)
        }
        minors = between.toFloatArray()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (open <= 0f || width == 0) return
        val cx = width / 2f; val cy = height / 2f
        val full = width - 24f * d
        val w = (pill + (full - pill) * open).coerceAtMost(full)
        val top = cy - 22f * d; val bottom = cy + 22f * d
        val a = open.coerceIn(0f, 1f)
        bg.alpha = (a * 0xB8).toInt()
        canvas.drawRoundRect(cx - w / 2f, top, cx + w / 2f, bottom, 22f * d, 22f * d, bg)

        clip.rewind()
        clip.addRoundRect(cx - w / 2f, top, cx + w / 2f, bottom, 22f * d, 22f * d, Path.Direction.CW)
        val saved = canvas.save()
        canvas.clipPath(clip)
        val base = bottom - 8f * d
        val edge = 30f * d
        fun fade(x: Float): Float = ((w / 2f - abs(x - cx)) / edge).coerceIn(0f, 1f)
        tick.strokeWidth = 1f * d
        for (m in minors) {
            val x = cx + (m - at) * pxPerLn
            if (abs(x - cx) > w / 2f) continue
            tick.alpha = (a * fade(x) * 0x70).toInt()
            canvas.drawLine(x, base, x, base - 6f * d, tick)
        }
        tick.strokeWidth = 1.5f * d
        text.textSize = sp(11f)
        for ((i, m) in majors.withIndex()) {
            val x = cx + (m - at) * pxPerLn
            if (abs(x - cx) > w / 2f + 20f * d) continue
            val f = fade(x)
            tick.alpha = (a * f * 0xE6).toInt()
            canvas.drawLine(x, base, x, base - 11f * d, tick)
            // 中间写着现在的倍数：走到它底下的数字让开
            val clear = ((abs(x - cx) - 22f * d) / (16f * d)).coerceIn(0f, 1f)
            text.alpha = (a * f * clear * 0xB3).toInt()
            if (text.alpha > 0) canvas.drawText(labels[i], x, top + 17f * d, text)
        }
        canvas.restoreToCount(saved)

        // 正中间：一根玉色的线，上面是现在的倍数
        now.alpha = (a * 255).toInt()
        now.strokeWidth = 2f * d
        canvas.drawLine(cx, base + 1f * d, cx, base - 15f * d, now)
        now.textSize = sp(13f)
        canvas.drawText(number(exp(at.coerceIn(lo, hi))) + "×", cx, top + 17.5f * d, now)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (open <= 0.5f && event.actionMasked == MotionEvent.ACTION_DOWN) return false      // 收起时不接手：让给底下的档位
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                tracker?.recycle()
                tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                parent?.requestDisallowInterceptTouchEvent(true)
                drag?.begin()
            }
            MotionEvent.ACTION_MOVE -> { tracker?.addMovement(event); drag?.move(event.x - downX) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                tracker?.addMovement(event)
                val v = tracker?.let { it.computeCurrentVelocity(1000); it.xVelocity } ?: 0f
                tracker?.recycle(); tracker = null
                drag?.end(if (event.actionMasked == MotionEvent.ACTION_CANCEL) 0f else v)
            }
        }
        return true
    }

    // ---------- 无障碍：展开时是一个滑块，往前往后各一档 ----------

    override fun getAccessibilityClassName(): CharSequence = SeekBar::class.java.name

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.stateDescription = number(exp(at.coerceIn(lo, hi))) + "×"
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = when (action) {
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { onStep?.invoke(1); true }
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { onStep?.invoke(-1); true }
        else -> super.performAccessibilityAction(action, arguments)
    }

    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    companion object {
        /** 倍数怎么写：一位小数，整数不带小数点，不到 1 的不写前面的 0（.6）。和档位上的写法一样。 */
        fun number(v: Float): String {
            val r = (v * 10).roundToInt() / 10f
            return if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString().removePrefix("0")
        }
    }
}
