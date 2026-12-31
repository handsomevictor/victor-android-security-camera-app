package app.ocam.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * 放上游那些用不到、大小是 0 的控件（竖着的变焦条和曝光条）。上游每次变焦、每次点画面都会把它们显示再藏起来，
 * 每次都要求整页重新排版。它们看不见，排不排都一样：要求到这里为止，不往上传（F25 第 3 条）。
 */
class Still @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    private var placed = false

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        placed = true
    }

    override fun requestLayout() {
        if (!placed) super.requestLayout()
    }
}
