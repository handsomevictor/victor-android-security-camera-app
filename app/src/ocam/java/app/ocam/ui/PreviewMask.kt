package app.ocam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * 盖在相机画面上的一层：四个角画成圆的（半径 18）；16:9 和录像时画面伸到控件后面，那一段加一层从半透明到全黑的渐变。
 * 相机画面是 SurfaceView，自己不能裁圆角，所以用黑色把角盖住。
 */
class PreviewMask @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val d = resources.displayMetrics.density
    private val radius = 18f * d
    private val rect = RectF()
    private var scrimTop = -1f
    private val corners = Path()
    private val black = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val scrim = Paint()

    /** 画面在这个控件里的位置；[controlsTop] 是模式条的上边，画面伸到它下面时从那里开始加渐变，不伸过去就传负数。 */
    fun set(left: Float, top: Float, right: Float, bottom: Float, controlsTop: Float) {
        val s = if (controlsTop >= 0f && bottom > controlsTop + 1f) controlsTop else -1f
        if (rect.left == left && rect.top == top && rect.right == right && rect.bottom == bottom && scrimTop == s) return
        rect.set(left, top, right, bottom)
        scrimTop = s
        corners.rewind()
        corners.fillType = Path.FillType.EVEN_ODD
        corners.addRect(rect, Path.Direction.CW)
        corners.addRoundRect(rect, radius, radius, Path.Direction.CW)
        if (s >= 0f) {
            val lead = 28f * d
            val full = minOf(bottom, s + 150f * d)
            scrim.shader = LinearGradient(0f, s - lead, 0f, full, intArrayOf(0x00000000, 0x59000000, Color.BLACK.toInt()),
                floatArrayOf(0f, lead / (full - s + lead), 1f), Shader.TileMode.CLAMP)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (rect.isEmpty) return
        if (scrimTop >= 0f) canvas.drawRect(rect.left, scrimTop - 28f * d, rect.right, rect.bottom, scrim)
        canvas.drawPath(corners, black)
    }
}
