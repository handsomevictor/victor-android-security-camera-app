package app.ocam.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F22-2：上游两个设置布局里每个能操作的控件，docs/SETTINGS.md 的表里都有一行，写明新界面里在哪里。
 * 上游加了控件而表里没有，或者表里留着上游已经删掉的，这里就红。
 */
class SettingsMapTest {
    private fun file(path: String): File = listOf(File(path), File("..", path), File("app", path)).firstOrNull { it.isFile } ?: throw AssertionError("找不到 $path（当前目录 ${File(".").absolutePath}）")

    /** 能操作的控件：开关、下拉、输入框、按钮；再加上游用图片和文字做成的那三个按钮。 */
    private fun controls(layout: String): Set<String> {
        val kinds = setOf("ToggleButton", "MaterialSwitch", "Spinner", "EditText", "Button", "ImageButton", "CheckBox", "RadioButton", "SeekBar", "Slider")
        val out = LinkedHashSet<String>()
        for (m in Regex("<([A-Za-z.]+)\\s[^>]*?android:id=\"@\\+id/(\\w+)\"", RegexOption.DOT_MATCHES_ALL).findAll(file("app/src/main/res/layout/$layout").readText())) {
            val kind = m.groupValues[1].substringAfterLast('.')
            val id = m.groupValues[2]
            if (kind in kinds || id.endsWith("_option") || id == "more_settings") out.add(id)
        }
        return out
    }

    /** 表里的行：第一格是 `id`，最后一格是新界面里的位置。 */
    private fun table(): Map<String, String> = file("docs/SETTINGS.md").readLines().filter { it.startsWith("| `") }.associate { line ->
        val cells = line.trim().trim('|').split("|").map(String::trim)
        cells.first().trim('`') to cells.last()
    }

    @Test fun everyUpstreamControl_hasAPlaceInTheNewUi() {
        val upstream = controls("settings.xml") + controls("more_settings.xml")
        assertTrue("上游的控件没读全：$upstream", upstream.size >= 23 && "timer_spinner" in upstream && "photo_quality" in upstream && "flash_toggle_option" in upstream)
        val table = table()
        assertEquals("上游有、表里没有的控件", emptySet<String>(), upstream - table.keys)
        assertEquals("表里有、上游已经没有的控件", emptySet<String>(), table.keys - upstream)
        assertEquals("没写在哪里的", emptyList<String>(), table.filterValues { it.length < 4 }.keys.toList())
    }

    /** “设置”页是盖过去的布局：上游那一页的每个控件在我们这一份里都还在，新加的那一组的空位也在。 */
    @Test fun ourSettingsPage_keepsEveryUpstreamControl() {
        val ours = file("app/src/ocam/res/layout/more_settings.xml").readText()
        for (id in controls("more_settings.xml")) assertTrue("我们的 more_settings.xml 里没有 $id", ours.contains("@+id/$id\""))
        assertTrue(ours.contains("@+id/ocam_more_focus\""))
    }
}
