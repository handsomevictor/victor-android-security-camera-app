package app.ocam.ui

import android.app.Activity
import android.content.Intent

/** 从拍照界面去别的页面，都从这里走。 */
object Screens {
    fun security(from: Activity) { from.startActivity(Intent(from, SecurityActivity::class.java)) }
}
