package app.ocam.ui

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import app.grapheneos.camera.R
import app.grapheneos.camera.ui.activities.MainActivity
import app.ocam.Prefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * 第一次打开（F19），照 design/ 的图 11。第一页是用户须知：标题“默认不联网”，两个要联网的功能都关着，可以在这里打开；
 * 只有一个按钮“开始使用”。第二页是名字、用户名和恢复密钥，都能跳过。权限照上游的做法，进了相机它自己会问。
 * 只在从桌面图标打开时出现（见 Hooks）；从锁屏、相机键、别的 App 进来时不出现。
 */
class WelcomeActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private var about = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        about = state?.getBoolean("about") ?: prefs.noticed
        if (about) showAbout() else showNotice()
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putBoolean("about", about) }

    private fun showNotice() {
        val page = ListPage(this, getString(R.string.ocam_notice_title), getString(R.string.ocam_notice_sub), back = false)
        val net = page.group(getString(R.string.ocam_notice_group_net))
        net.toggle(getString(R.string.ocam_updates), getString(R.string.ocam_updates_sub), prefs.updates) { prefs.updates = it }.view.id = R.id.ocam_row_updates
        net.toggle(getString(R.string.ocam_stamp), getString(R.string.ocam_stamp_notice_sub), prefs.stamp) { prefs.stamp = it }.view.id = R.id.ocam_row_stamp
        val more = page.group(getString(R.string.ocam_notice_group_more))
        more.note(getString(R.string.ocam_time_title), getString(R.string.ocam_time_warning), warning = true).view.id = R.id.ocam_row_time
        more.note(getString(R.string.ocam_notice_signed), getString(R.string.ocam_notice_signed_sub))
        page.footnote(getString(R.string.ocam_notice_later))
        page.button(getString(R.string.ocam_notice_start)) {
            prefs.noticed = true
            if (prefs.welcomed) camera() else { about = true; showAbout() }
        }.id = R.id.ocam_notice_start
    }

    private fun showAbout() {
        val page = ListPage(this, getString(R.string.ocam_about_title), getString(R.string.ocam_about_sub), back = false)
        fun filled(name: String) = prefs.text(name).ifBlank { getString(R.string.ocam_fill_in) }
        val who = page.group(null)
        lateinit var button: android.widget.Button
        fun label() { button.text = getString(if (prefs.text("name").isBlank() && prefs.text("user").isBlank()) R.string.ocam_skip else R.string.ocam_continue) }
        for ((name, title) in listOf("name" to R.string.ocam_item_name, "user" to R.string.ocam_item_user)) {
            lateinit var row: ListPage.Row
            row = who.nav(getString(title), filled(name)) {
                // 在这里填了名字，就是要记进照片：把锁盒里的这一项打开（别的项默认都关着）
                ask(name, getString(title)) { row.subtitle = filled(name); if (prefs.text(name).isNotBlank()) prefs.setItem(name, true); label() }
            }
        }
        val key = page.group(getString(R.string.ocam_about_group_key))
        key.nav(getString(R.string.ocam_about_key), getString(R.string.ocam_about_key_sub)) { startActivity(Intent(this, KeysActivity::class.java)) }
        key.nav(getString(R.string.ocam_about_old), getString(R.string.ocam_about_old_sub)) { startActivity(Intent(this, KeysActivity::class.java).putExtra(KeysActivity.EXTRA_IMPORT, true)) }
        button = page.button("") { prefs.welcomed = true; camera() }
        button.id = R.id.ocam_about_continue
        label()
    }

    private fun ask(name: String, title: String, done: () -> Unit) {
        val d = resources.displayMetrics.density
        val layout = TextInputLayout(this).apply { hint = title }
        val input: EditText = TextInputEditText(layout.context).apply {
            setText(prefs.text(name))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            filters = arrayOf(android.text.InputFilter.LengthFilter(Prefs.LIMITS.getValue(name)))
        }
        layout.addView(input)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((24 * d).toInt(), (12 * d).toInt(), (24 * d).toInt(), 0); addView(layout, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        MaterialAlertDialogBuilder(this).setTitle(title).setView(box)
            .setNegativeButton(R.string.ocam_cancel, null)
            .setPositiveButton(R.string.ocam_save) { _, _ -> prefs.setText(name, input.text.toString().trim()); done() }
            .show()
    }

    /** 进相机。相机、麦克风、位置的权限由上游自己问。 */
    private fun camera() {
        startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
        finish()
    }

    companion object {
        /** 这次打开要不要先出须知：只在从桌面图标打开主界面、而且还没点过“开始使用”（或者第二页还没走过）时。 */
        fun wanted(a: android.app.Activity, prefs: Prefs): Boolean {
            if (a.javaClass != MainActivity::class.java) return false                  // 锁屏、只录像、别的 App 调用，都是它的子类
            val i = a.intent ?: return false
            if (i.action != Intent.ACTION_MAIN || !i.hasCategory(Intent.CATEGORY_LAUNCHER)) return false      // 相机键走的是 STILL_IMAGE_CAMERA
            return !prefs.noticed || !prefs.welcomed
        }
    }
}
