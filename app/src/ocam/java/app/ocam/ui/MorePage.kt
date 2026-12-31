package app.ocam.ui

import android.content.Intent
import android.widget.LinearLayout
import androidx.camera.core.CameraSelector
import app.grapheneos.camera.R
import app.grapheneos.camera.ui.activities.MainActivity
import app.grapheneos.camera.ui.activities.MoreSettings
import java.lang.ref.WeakReference

/**
 * “设置”页里我们加的一组“对焦和补光”：等对好焦再拍、点按对焦保持多久、自拍补光。
 * 上游把这三样放在拍照界面的下拉面板里，新界面没有那个面板了（design/DESIGN.md“工具排”），就放到这一页。
 * 页面本身是上游的 MoreSettings，样子在 res/layout/more_settings.xml；这里只往留好的空位里放东西，拨的还是上游面板里的那几个控件。
 */
object MorePage {
    /** 是哪个拍照界面打开的“设置”。点“设置”时记下。 */
    @JvmField var camera: WeakReference<MainActivity>? = null

    /** 打开“设置”那一刻，这几项要重新接相机才生效的设置是什么样。回到拍照界面时比一下。 */
    private var before: List<Any>? = null

    private fun binding(a: MainActivity) = listOf<Any>(a.camConfig.waitForFocusLock, a.camConfig.enableZsl, a.camConfig.selectHighestResolution)

    private var seal: WeakReference<BoxRows>? = null

    /** 最上面的一组：写进锁盒的信息（一项一个开关，默认都关），底下一行通到“安全”页。不靠相机，哪里打开“设置”都有。 */
    private fun seal(a: MoreSettings) {
        val box = a.findViewById<LinearLayout?>(R.id.ocam_more_seal) ?: return
        if (box.childCount > 0) return
        val group = ListPage(a, "", install = false).group(a.getString(R.string.ocam_group_box), into = box)
        seal = WeakReference(BoxRows.add(a, group))
        group.nav(a.getString(R.string.ocam_more_security), a.getString(R.string.ocam_more_security_sub)) { a.startActivity(Intent(a, SecurityActivity::class.java)) }
            .view.id = R.id.ocam_row_more_security
    }

    /** 回到“设置”页时叫：在“安全”页改过的开关，这里照着画。 */
    fun resumed(a: MoreSettings) { if (a.findViewById<LinearLayout?>(R.id.ocam_more_seal)?.childCount ?: 0 > 0) seal?.get()?.sync() }

    /** “设置”页建好以后叫一次。 */
    fun attach(a: MoreSettings) {
        seal(a)
        val box = a.findViewById<LinearLayout?>(R.id.ocam_more_focus) ?: return
        val cam = camera?.get()?.takeUnless { it.isDestroyed || it.isFinishing } ?: return
        if (box.childCount > 0) return
        val config = cam.camConfig
        val dialog = cam.settingsDialog
        before = binding(cam)
        val group = ListPage(a, "", install = false).group(a.getString(R.string.ocam_more_focus), into = box)

        if (!cam.requiresVideoModeOnly) {
            group.toggle(a.getString(R.string.ocam_more_wait_focus), a.getString(R.string.ocam_more_wait_focus_sub), config.waitForFocusLock) { on ->
                config.waitForFocusLock = on
                dialog.waitForFocusLockSwitch.isChecked = on
            }.view.id = R.id.ocam_row_wait_focus
        }

        // 上游的选项是 Off、3s、5s、8s、10s。Off 的意思是点过的对焦点一直留着
        val options = a.resources.getStringArray(R.array.time_options)
        val labels = options.mapIndexed { i, o -> if (i == 0) a.getString(R.string.ocam_more_focus_always) else a.getString(R.string.ocam_more_seconds, o.filter(Char::isDigit).toIntOrNull() ?: 0) }
        val now = options.indexOf(if (config.focusTimeout == 0L) options[0] else "${config.focusTimeout}s").coerceAtLeast(0)
        group.segments(a.getString(R.string.ocam_more_focus_hold), a.getString(R.string.ocam_more_focus_hold_sub), labels, now) { i -> dialog.updateFocusTimeout(options[i]) }
            .bar.id = R.id.ocam_row_focus_hold

        // 自拍补光只对前置镜头有用，上游也只在前置时给这个开关
        val front = config.lensFacing == CameraSelector.LENS_FACING_FRONT
        val light = group.toggle(a.getString(R.string.ocam_more_selfie_light), a.getString(if (front) R.string.ocam_more_selfie_light_sub else R.string.ocam_more_selfie_light_rear), config.selfIlluminate) { on ->
            dialog.selfIlluminationToggle.isChecked = on                 // 上游的开关一变，就存下来并且把画面四周变白
        }
        light.enabled = front
        light.view.id = R.id.ocam_row_selfie_light
    }

    /** 回到拍照界面时叫。那几项设置变了，就重新接一次相机，新设置马上生效（上游要等到下次换模式）。 */
    fun back(a: MainActivity) {
        val was = before ?: return
        if (camera?.get() !== a) return
        before = null
        if (was != binding(a) && a.camConfig.cameraProvider != null) a.camConfig.startCamera(true)
    }
}
