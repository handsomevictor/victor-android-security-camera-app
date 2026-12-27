package app.ocam.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Bundle
import android.os.PersistableBundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import app.grapheneos.camera.R
import app.ocam.crypto.RecoveryText
import app.ocam.sign.Keychain
import app.ocam.sign.Record
import app.ocam.sign.Where
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * 钥匙页（F8 第 9 条）：指纹、两把签名钥匙放在哪里、生成日期、恢复密钥有没有保存过。
 * 钥匙在钥匙库和磁盘上，都在后台线程读，读完再画（F25 第 1 条）。恢复密钥只在点了“显示”以后出现，那个窗口不让截屏。
 */
class KeysActivity : AppCompatActivity() {
    private class Info(val fingerprint: String, val ec: Where, val pq: Where, val created: Long, val saved: Boolean, val count: Int, val lost: Boolean)

    private val work = Executors.newSingleThreadExecutor { r -> Thread(r, "ocam-keys").apply { isDaemon = true } }
    private val exporter = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@registerForActivityResult
        val app = applicationContext
        work.execute {
            val ok = runCatching {
                val text = getString(R.string.ocam_recovery_file_text, RecoveryText.of(Keychain.ring(app).current()))
                contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray()) }
                Keychain.ring(app).markSaved()
            }.isSuccess
            runOnUiThread { toast(if (ok) R.string.ocam_exported else R.string.ocam_export_failed); load() }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        ListPage(this, getString(R.string.ocam_keys), getString(R.string.ocam_keys_wait))
        load()
        if (state == null && intent.getBooleanExtra(EXTRA_IMPORT, false)) import()
    }

    override fun onDestroy() { super.onDestroy(); work.shutdown() }

    private fun toast(text: Int) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }

    private fun load() {
        val app = applicationContext
        work.execute {
            val info = runCatching {
                val vault = Keychain.vault(app)
                val me = vault.identity()
                val ring = Keychain.ring(app)
                ring.current()                                           // 一把都没有就现在生成
                Info(me.fingerprint, me.ecWhere, me.pqWhere, me.created, ring.saved, ring.size, vault.lost)
            }.getOrNull()
            runOnUiThread { if (!isDestroyed) show(info) }
        }
    }

    private fun where(w: Where) = getString(when (w) {
        Where.STRONGBOX -> R.string.ocam_key_strongbox
        Where.TEE -> R.string.ocam_key_tee
        Where.KEYSTORE -> R.string.ocam_key_keystore
        Where.WRAPPED -> R.string.ocam_key_wrapped
        Where.NONE -> R.string.ocam_key_none
    })

    private fun show(info: Info?) {
        if (info == null) { ListPage(this, getString(R.string.ocam_keys), getString(R.string.ocam_keys_failed)); return }
        val page = ListPage(this, getString(R.string.ocam_keys), if (info.lost) getString(R.string.ocam_keys_lost) else null)
        val d = resources.displayMetrics.density

        // 指纹：4 个字符一组，能复制，有二维码
        val groups = Record.groups(info.fingerprint)
        val print = page.group(getString(R.string.ocam_group_fingerprint))
        print.custom(TextView(this).apply {
            id = R.id.ocam_fingerprint
            text = groups
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(getColor(R.color.ocam_text))
            setLineSpacing(0f, 1.35f)
            setTextIsSelectable(true)
            setPadding((18 * d).toInt(), (16 * d).toInt(), (18 * d).toInt(), (4 * d).toInt())
        })
        print.custom(page.body(getString(R.string.ocam_fingerprint_sub)).apply { setPadding((18 * d).toInt(), 0, (18 * d).toInt(), (14 * d).toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) })
        print.nav(getString(R.string.ocam_copy), null) { copy(groups, sensitive = false) }
        print.nav(getString(R.string.ocam_fingerprint_show_qr), null) { qr(info.fingerprint) }

        // 两把签名钥匙放在哪里、生成日期
        val keys = page.group(getString(R.string.ocam_group_signing))
        keys.note(getString(R.string.ocam_selftest_result_key1), where(info.ec))
        keys.note(getString(R.string.ocam_selftest_result_key2), where(info.pq))
        keys.note(getString(R.string.ocam_key_created, DateFormat.getDateInstance(DateFormat.LONG).format(Date(info.created))), null)

        // 恢复密钥
        val recovery = page.group(getString(R.string.ocam_group_recovery))
        recovery.note(getString(if (info.saved) R.string.ocam_recovery_state_saved else R.string.ocam_recovery_state_unsaved),
            if (info.count > 1) getString(R.string.ocam_recovery_count, info.count) else null, warning = false)
            .also { if (!info.saved) it.first.setTextColor(getColor(R.color.ocam_warning)) }
        recovery.nav(getString(R.string.ocam_recovery_show), getString(R.string.ocam_recovery_show_sub)) { reveal() }
        recovery.nav(getString(R.string.ocam_recovery_export), null) { exporter.launch(getString(R.string.ocam_recovery_file)) }
        if (!info.saved) recovery.nav(getString(R.string.ocam_recovery_mark), null) {
            val app = applicationContext
            work.execute { runCatching { Keychain.ring(app).markSaved() }; runOnUiThread { load() } }
        }
        recovery.nav(getString(R.string.ocam_recovery_import), getString(R.string.ocam_recovery_import_sub)) { import() }
    }

    private fun copy(text: String, sensitive: Boolean) {
        val clip = ClipData.newPlainText(getString(R.string.ocam_keys), text)
        if (sensitive) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }      // 系统的剪贴板预览里不显示内容
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    /** 指纹的二维码。指纹是公开的东西，可以截屏。 */
    private fun qr(fingerprint: String) {
        work.execute {
            val bitmap = runCatching {
                val m = QRCodeWriter().encode(fingerprint, BarcodeFormat.QR_CODE, 0, 0)
                val scale = 8
                val quiet = 2
                val size = (m.width + 2 * quiet) * scale
                val px = IntArray(size * size) { -1 }
                for (y in 0 until m.height) for (x in 0 until m.width) if (m.get(x, y)) {
                    for (dy in 0 until scale) { val row = ((y + quiet) * scale + dy) * size + (x + quiet) * scale; for (dx in 0 until scale) px[row + dx] = -16777216 }
                }
                Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
            }.getOrNull() ?: return@execute
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val side = (260 * resources.displayMetrics.density).toInt()
                val image = ImageView(this).apply { setImageDrawable(android.graphics.drawable.BitmapDrawable(resources, bitmap).apply { isFilterBitmap = false }); contentDescription = getString(R.string.ocam_fingerprint_show_qr); setPadding(0, (16 * resources.displayMetrics.density).toInt(), 0, 0) }
                MaterialAlertDialogBuilder(this).setTitle(R.string.ocam_group_fingerprint).setView(image.also { it.layoutParams = ViewGroup.LayoutParams(side, side); it.adjustViewBounds = true })
                    .setPositiveButton(R.string.ocam_done, null).show()
            }
        }
    }

    /** 显示恢复密钥。这个窗口不让截屏，也不进“最近任务”的缩略图。 */
    private fun reveal() {
        val app = applicationContext
        work.execute {
            val text = runCatching { RecoveryText.of(Keychain.ring(app).current()) }.getOrNull()
            runOnUiThread {
                if (isDestroyed || text == null) return@runOnUiThread
                val d = resources.displayMetrics.density
                val view = TextView(this).apply {
                    id = R.id.ocam_recovery_text
                    this.text = text
                    typeface = Typeface.MONOSPACE
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    setTextColor(getColor(R.color.ocam_text))
                    setLineSpacing(0f, 1.4f)
                    gravity = Gravity.CENTER_HORIZONTAL
                    setTextIsSelectable(true)
                    setPadding((24 * d).toInt(), (20 * d).toInt(), (24 * d).toInt(), 0)
                }
                val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.ocam_group_recovery).setView(view)
                    .setNeutralButton(R.string.ocam_copy) { _, _ -> copy(text, sensitive = true); toast(R.string.ocam_copied) }
                    .setPositiveButton(R.string.ocam_done, null).create()
                dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                dialog.show()
            }
        }
    }

    /** “我以前用过”：输入旧的恢复密钥。认大小写、空格，把 O 当 0；抄错一个字能发现。 */
    private fun import() {
        val d = resources.displayMetrics.density
        val layout = TextInputLayout(this).apply { hint = getString(R.string.ocam_recovery_hint) }
        val input: EditText = TextInputEditText(layout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            typeface = Typeface.MONOSPACE
        }
        layout.addView(input)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((24 * d).toInt(), (12 * d).toInt(), (24 * d).toInt(), 0); addView(layout) }
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.ocam_recovery_import).setView(box)
            .setNegativeButton(R.string.ocam_cancel, null).setPositiveButton(R.string.ocam_save, null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val rk = RecoveryText.parse(input.text.toString())
            if (rk == null) { layout.error = getString(R.string.ocam_recovery_bad); return@setOnClickListener }      // 抄错了：不关窗口，让他改
            val app = applicationContext
            work.execute {
                val added = runCatching { Keychain.ring(app).import(rk) }.getOrNull()
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    if (added == null) { layout.error = getString(R.string.ocam_keys_failed); return@runOnUiThread }
                    dialog.dismiss()
                    toast(if (added) R.string.ocam_recovery_added else R.string.ocam_recovery_known)
                    load()
                }
            }
        }
    }

    companion object { const val EXTRA_IMPORT = "import" }
}
