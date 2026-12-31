package app.ocam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import app.grapheneos.camera.R
import app.grapheneos.camera.ui.QROverlay
import kotlin.math.min

/**
 * 扫码时画面中间的取景框和下面那句提示（design/04）。只管画。
 * 框的位置和大小跟上游的 [QROverlay] 一样（画面正中，短边的 [QROverlay.RATIO]）：上游只认框里面的码，两边得对得上。
 * 上游自己那一层（框外压暗、框里透亮）在布局里留着，只是不显示。
 */
class ScanFrame @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f * d; color = context.getColor(R.color.ocam_camera_jade) }
    private val words = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ocam_camera_text)
        setShadowLayer(4f * d, 0f, 1f * d, 0x99000000.toInt())           // 画面亮的时候字也看得清
    }
    private val hint: String = context.getString(R.string.ocam_scan_hint)
    private var text: StaticLayout? = null

    private val dusk = Paint()

    /** 取景框，在这个视图自己的坐标里。给测试看的。 */
    val box = RectF()

    /**
     * 画面顶上压暗一小条。上游那排条码格式的开关（白字）摆在这里；它原来靠整页压暗才看得清，
     * 我们不压暗整页，所以开关显示着的时候只压它们底下这一条。
     */
    var shade = false
        set(value) { if (field != value) { field = value; invalidate() } }

    init { contentDescription = hint }

    private companion object { const val SHADE_DP = 112f }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val size = min(w, h) * QROverlay.RATIO
        dusk.shader = LinearGradient(0f, 0f, 0f, SHADE_DP * d, 0x8C000000.toInt(), 0, Shader.TileMode.CLAMP)
        box.set(w / 2f - size / 2, h / 2f - size / 2, w / 2f + size / 2, h / 2f + size / 2)
        // 字跟着系统字体放大，最多 1.5 倍：再大就把画面挡住了。放不下自己换行
        words.textSize = min(15f * d * resources.configuration.fontScale, 22.5f * d)
        val width = (w - 48f * d).toInt().coerceAtLeast(1)
        text = StaticLayout.Builder.obtain(hint, 0, hint.length, words, width).setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(3).build()
    }

    override fun onDraw(canvas: Canvas) {
        if (shade) canvas.drawRect(0f, 0f, width.toFloat(), SHADE_DP * d, dusk)
        canvas.drawRoundRect(box, 28f * d, 28f * d, line)
        val t = text ?: return
        canvas.save()
        canvas.translate(24f * d, min(box.bottom + 18f * d, height - t.height - 8f * d))
        t.draw(canvas)
        canvas.restore()
    }
}
