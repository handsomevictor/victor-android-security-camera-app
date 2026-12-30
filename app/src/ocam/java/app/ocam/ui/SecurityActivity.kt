package app.ocam.ui

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import app.grapheneos.camera.R
import app.ocam.Luhn
import app.ocam.Prefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * “安全”页（F9），照 design/ 的图 09、10。每个开关下面一句话说明它做什么；从下一张照片起生效，不改旧照片。
 * 关掉签名时“联网盖时间戳”不能用；关掉隐形水印时“原图还原”一起关。
 */
class SecurityActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        val page = ListPage(this, getString(R.string.ocam_tool_security), getString(R.string.ocam_security_intro))

        // 保护
        val protect = page.group(getString(R.string.ocam_group_protect))
        lateinit var restore: ListPage.Toggle
        lateinit var stamp: ListPage.Toggle
        fun sync() {
            restore.enabled = prefs.watermark
            restore.checked = prefs.restore
            restore.subtitle = getString(if (prefs.watermark) R.string.ocam_restore_sub else R.string.ocam_restore_needs)
            stamp.enabled = prefs.sign
            stamp.checked = prefs.stamp
            stamp.subtitle = getString(when {
                !prefs.sign -> R.string.ocam_stamp_needs
                prefs.stamp -> R.string.ocam_stamp_on
                prefs.updates -> R.string.ocam_stamp_off
                else -> R.string.ocam_stamp_offline                       // 两个要联网的都关着才说“完全不联网”
            })
        }
        protect.toggle(getString(R.string.ocam_sign), getString(R.string.ocam_sign_sub), prefs.sign) { prefs.sign = it; sync() }.view.id = R.id.ocam_row_sign
        protect.toggle(getString(R.string.ocam_watermark), getString(R.string.ocam_watermark_sub), prefs.watermark) { prefs.watermark = it; sync() }.view.id = R.id.ocam_row_watermark
        restore = protect.toggle(getString(R.string.ocam_restore), getString(R.string.ocam_restore_sub), prefs.restore) { prefs.restore = it; sync() }
        restore.view.id = R.id.ocam_row_restore

        // 时间。第一行是写死的说明，用提醒色
        val time = page.group(getString(R.string.ocam_group_time))
        time.note(getString(R.string.ocam_time_title), getString(R.string.ocam_time_warning), warning = true).view.id = R.id.ocam_row_time
        stamp = time.toggle(getString(R.string.ocam_stamp), null, prefs.stamp) { prefs.stamp = it; sync() }
        stamp.view.id = R.id.ocam_row_stamp
        sync()

        // 写进锁盒的信息
        val box = page.group(getString(R.string.ocam_group_box))
        fun item(name: String, title: Int, sub: () -> String, edit: ((ListPage.Toggle) -> Unit)? = null) {
            lateinit var row: ListPage.Toggle
            row = box.toggle(getString(title), sub(), prefs.item(name), onEdit = edit?.let { e -> { e(row) } }) { prefs.setItem(name, it) }
            row.view.id = R.id.ocam_row_item
            row.view.tag = name
        }
        fun filled(name: String) = prefs.text(name).ifBlank { getString(R.string.ocam_fill_in) }
        item("name", R.string.ocam_item_name, { filled("name") }) { row -> edit(getString(R.string.ocam_item_name), listOf("name" to getString(R.string.ocam_item_name))) { row.subtitle = filled("name") } }
        item("user", R.string.ocam_item_user, { filled("user") }) { row -> edit(getString(R.string.ocam_item_user), listOf("user" to getString(R.string.ocam_item_user))) { row.subtitle = filled("user") } }
        item("place", R.string.ocam_item_place, { getString(R.string.ocam_item_place_sub) })
        item("phone", R.string.ocam_item_phone, { getString(R.string.ocam_item_phone_sub) })
        fun hwid(): String {
            val n = listOf("imei1", "imei2", "serial").count { prefs.text(it).isNotBlank() }
            return if (n == 0) getString(R.string.ocam_item_hwid_sub) else getString(R.string.ocam_item_hwid_filled, n)
        }
        item("hwid", R.string.ocam_item_hwid, ::hwid) { row ->
            edit(getString(R.string.ocam_item_hwid), listOf("imei1" to getString(R.string.ocam_imei1), "imei2" to getString(R.string.ocam_imei2), "serial" to getString(R.string.ocam_serial))) { row.subtitle = hwid() }
        }
        item("note", R.string.ocam_item_note, { filled("note") }) { row -> edit(getString(R.string.ocam_item_note), listOf("note" to getString(R.string.ocam_item_note))) { row.subtitle = filled("note") } }
        item("camera", R.string.ocam_item_camera, { getString(R.string.ocam_item_camera_sub) })

        // 可见水印：关、分享时加、写进原图
        val visible = page.group(getString(R.string.ocam_group_visible))
        val subs = listOf(R.string.ocam_visible_off_sub, R.string.ocam_visible_share_sub, R.string.ocam_visible_embed_sub)
        lateinit var seg: ListPage.Segments
        seg = visible.segments(getString(R.string.ocam_visible_title), getString(subs[Prefs.VISIBLE.indexOf(prefs.visible)]),
            listOf(getString(R.string.ocam_visible_off), getString(R.string.ocam_visible_share), getString(R.string.ocam_visible_embed)), Prefs.VISIBLE.indexOf(prefs.visible)) { i ->
            prefs.visible = Prefs.VISIBLE[i]
            seg.row.subtitle = getString(subs[i])
        }
        seg.bar.id = R.id.ocam_row_visible

        // 其他
        val other = page.group(getString(R.string.ocam_group_other))
        other.toggle(getString(R.string.ocam_weekly), getString(R.string.ocam_weekly_sub), prefs.weekly) { prefs.weekly = it }.view.id = R.id.ocam_row_weekly
        other.nav(getString(R.string.ocam_keys), getString(R.string.ocam_keys_sub)) { startActivity(Intent(this, KeysActivity::class.java)) }.view.id = R.id.ocam_row_keys
        other.nav(getString(R.string.ocam_selftest_row), getString(R.string.ocam_selftest_row_sub)) { startActivity(Intent(this, SelfTestActivity::class.java)) }.view.id = R.id.ocam_row_selftest
    }

    /** 手填的那几项：弹出来填，点“保存”才存。 */
    private fun edit(title: String, fields: List<Pair<String, String>>, done: () -> Unit) {
        val d = resources.displayMetrics.density
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((24 * d).toInt(), (8 * d).toInt(), (24 * d).toInt(), 0) }
        val inputs = fields.map { (name, label) ->
            val layout = TextInputLayout(this).apply { hint = label; isCounterEnabled = name == "note"; counterMaxLength = Prefs.LIMITS.getValue(name) }
            val input = TextInputEditText(layout.context).apply {
                setText(prefs.text(name))
                inputType = when (name) {
                    "imei1", "imei2" -> InputType.TYPE_CLASS_NUMBER
                    "note" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    "serial" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME
                }
                filters = arrayOf(android.text.InputFilter.LengthFilter(Prefs.LIMITS.getValue(name)))
                tag = name
            }
            layout.addView(input)
            box.addView(layout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = (8 * d).toInt() })
            name to input as EditText
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(box)
            .setNegativeButton(R.string.ocam_cancel, null)
            .setPositiveButton(R.string.ocam_save, null)
            .show()
        // “保存”自己接过来：IMEI 填了但不对（不是 15 位数字，或者最后一位校验位对不上）就在那一格下面说明，不关窗口，什么都不存
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            var ok = true
            for ((name, input) in inputs) {
                val bad = name.startsWith("imei") && input.text.toString().trim().let { it.isNotEmpty() && !Luhn.imeiOk(it) }
                (input.parent.parent as? TextInputLayout)?.error = if (bad) getString(R.string.ocam_imei_wrong) else null
                if (bad) ok = false
            }
            if (!ok) return@setOnClickListener
            for ((name, input) in inputs) prefs.setText(name, input.text.toString().trim())
            dialog.dismiss()
            done()
        }
    }
}
