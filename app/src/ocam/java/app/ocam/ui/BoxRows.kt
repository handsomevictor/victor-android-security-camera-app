package app.ocam.ui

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
 * “写进锁盒的信息”那 7 个开关（F9）。“设置”页最上面的一组和“安全”页里的一组是同一份代码、同一份设置。
 *
 * 每一项默认都关着，一项一项单独开（作者 2026-12-30 定的）。关着的、开了但没填的，都不往锁盒里写。
 * 手填的几项：原来空着，填上了，就顺手把这一项打开——填了却没开、结果一张都没记上，是最容易踩的坑；不想记可以再关。
 */
class BoxRows private constructor(private val a: AppCompatActivity, private val prefs: Prefs) {
    private val rows = LinkedHashMap<String, ListPage.Toggle>()
    private val subs = HashMap<String, () -> String>()

    /** 设置在别的页面改过了（从“设置”进了“安全”再回来）：照现在的设置重画。 */
    fun sync() {
        for ((name, row) in rows) { row.checked = prefs.item(name); row.subtitle = subs.getValue(name)() }
    }

    private fun filled(name: String) = prefs.text(name).ifBlank { a.getString(R.string.ocam_fill_in) }

    private fun hwid(): String {
        val n = FIELDS.getValue("hwid").count { prefs.text(it).isNotBlank() }
        return if (n == 0) a.getString(R.string.ocam_item_hwid_sub) else a.getString(R.string.ocam_item_hwid_filled, n)
    }

    private fun build(group: ListPage.Group) {
        fun item(name: String, title: Int, sub: () -> String, labels: List<Int>? = null) {
            lateinit var row: ListPage.Toggle
            val onEdit = labels?.let { ids -> { edit(name, a.getString(title), FIELDS.getValue(name).zip(ids.map(a::getString))) } }
            row = group.toggle(a.getString(title), sub(), prefs.item(name), onEdit = onEdit) { prefs.setItem(name, it) }
            row.view.id = R.id.ocam_row_item
            row.view.tag = name
            rows[name] = row
            subs[name] = sub
        }
        item("name", R.string.ocam_item_name, { filled("name") }, listOf(R.string.ocam_item_name))
        item("user", R.string.ocam_item_user, { filled("user") }, listOf(R.string.ocam_item_user))
        item("place", R.string.ocam_item_place, { a.getString(R.string.ocam_item_place_sub) })
        item("phone", R.string.ocam_item_phone, { a.getString(R.string.ocam_item_phone_sub) })
        item("hwid", R.string.ocam_item_hwid, ::hwid, listOf(R.string.ocam_imei1, R.string.ocam_imei2, R.string.ocam_serial))
        item("note", R.string.ocam_item_note, { filled("note") }, listOf(R.string.ocam_item_note))
        item("camera", R.string.ocam_item_camera, { a.getString(R.string.ocam_item_camera_sub) })
    }

    /** 手填的那几项：弹出来填，点“保存”才存。 */
    private fun edit(item: String, title: String, fields: List<Pair<String, String>>) {
        val d = a.resources.displayMetrics.density
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding((24 * d).toInt(), (8 * d).toInt(), (24 * d).toInt(), 0) }
        val inputs = fields.map { (name, label) ->
            val layout = TextInputLayout(a).apply { hint = label; isCounterEnabled = name == "note"; counterMaxLength = Prefs.LIMITS.getValue(name) }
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
        val dialog = MaterialAlertDialogBuilder(a)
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
                (input.parent.parent as? TextInputLayout)?.error = if (bad) a.getString(R.string.ocam_imei_wrong) else null
                if (bad) ok = false
            }
            if (!ok) return@setOnClickListener
            val wasEmpty = fields.all { (name, _) -> prefs.text(name).isBlank() }
            for ((name, input) in inputs) prefs.setText(name, input.text.toString().trim())
            if (wasEmpty && fields.any { (name, _) -> prefs.text(name).isNotBlank() }) prefs.setItem(item, true)
            dialog.dismiss()
            sync()
        }
    }

    companion object {
        /** 手填的项各自要填的格子。 */
        val FIELDS = mapOf("name" to listOf("name"), "user" to listOf("user"), "hwid" to listOf("imei1", "imei2", "serial"), "note" to listOf("note"))

        fun add(a: AppCompatActivity, group: ListPage.Group, prefs: Prefs = Prefs(a)): BoxRows = BoxRows(a, prefs).also { it.build(group) }
    }
}
