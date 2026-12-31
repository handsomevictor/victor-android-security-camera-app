package app.ocam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.View
import app.grapheneos.camera.R

/**
 * 缩略图上的保护状态（F1 第 2 条）：处理中在外面走一圈，完成后右下角一个勾，没保护成功是一个感叹号；
 * 等着处理的超过 3 张时，角上显示数字。别的地方都不提示。
 * 这个控件 72 见方，缩略图（50，圆角 13）在它正中。只画，不接触摸。
 */
class ThumbBadge @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    enum class State { NONE, WORKING, DONE, FAILED }

    var state = State.NONE
        private set
    var count = 0
        private set
    private val d = resources.displayMetrics.density
    private val jade = context.getColor(R.color.ocam_camera_jade)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * d; strokeCap = Paint.Cap.ROUND; color = jade }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f * d; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = 11f * d; isFakeBoldText = true; color = context.getColor(R.color.ocam_camera_on_jade) }
    private val around = Path()
    private val piece = Path()
    private val measure = PathMeasure()
    private val box = RectF()
    private val pop = Spring(0f) { invalidate() }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun show(next: State, waiting: Int) {
        if (next == state && waiting == count) return
        val was = state
        state = next; count = waiting
        if (next == State.DONE || next == State.FAILED) {
            if (was != next) {
                pop.set(0f); pop.go(1f, flung = true)                     // 勾是弹出来的
                if (next == State.DONE && was == State.WORKING) performHapticFeedback(HapticFeedbackConstants.CONFIRM)      // 保护完成，和勾在同一帧
            }
        } else pop.set(0f)
        contentDescription = when (next) {
            State.WORKING -> context.getString(R.string.ocam_badge_working)
            State.DONE -> context.getString(R.string.ocam_badge_done)
            State.FAILED -> context.getString(R.string.ocam_badge_failed)
            State.NONE -> null
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val half = 25f * d + 4.5f * d
        around.rewind()
        around.addRoundRect(w / 2f - half, h / 2f - half, w / 2f + half, h / 2f + half, 17f * d, 17f * d, Path.Direction.CW)
        measure.setPath(around, true)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        if (state == State.WORKING) {
            // 一段玉色的线绕着缩略图走，1.4 秒一圈
            val len = measure.length
            val at = (SystemClock.uptimeMillis() % 1400L) / 1400f * len
            piece.rewind()
            val end = at + len * 0.3f
            measure.getSegment(at, minOf(end, len), piece, true)
            if (end > len) measure.getSegment(0f, end - len, piece, true)
            canvas.drawPath(piece, ring)
            postInvalidateOnAnimation()
        }
        if (state == State.DONE || state == State.FAILED) {
            val s = pop.value.coerceAtLeast(0f)
            val bx = cx + 25f * d - 4f * d
            val by = cy + 25f * d - 4f * d
            val half = 10.5f * d * s
            box.set(bx - half, by - half, bx + half, by + half)
            fill.color = if (state == State.DONE) jade else context.getColor(R.color.ocam_camera_warning)
            canvas.drawRoundRect(box, 6f * d * s, 6f * d * s, fill)
            mark.color = context.getColor(R.color.ocam_camera_on_jade)
            piece.rewind()
            if (state == State.DONE) {
                piece.moveTo(bx - 4.6f * d * s, by + 0.3f * d * s); piece.lineTo(bx - 1.3f * d * s, by + 3.5f * d * s); piece.lineTo(bx + 4.8f * d * s, by - 3.4f * d * s)
            } else {
                piece.moveTo(bx, by - 5f * d * s); piece.lineTo(bx, by + 1.2f * d * s); piece.moveTo(bx, by + 4.6f * d * s); piece.lineTo(bx, by + 4.7f * d * s)
            }
            canvas.drawPath(piece, mark)
        }
        if (count > 3) {
            val bx = cx + 25f * d - 2f * d
            val by = cy - 25f * d + 2f * d
            fill.color = jade
            canvas.drawCircle(bx, by, 9.5f * d, fill)
            canvas.drawText(if (count > 99) "99+" else count.toString(), bx, by - (number.descent() + number.ascent()) / 2f, number)
        }
    }
}
