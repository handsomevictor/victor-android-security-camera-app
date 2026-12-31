package app.ocam.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F21 第 1 条：上游只有英文，它的每一句话我们都得给中文。
 * 上游加了新的字符串而我们没翻、我们留着上游已经删掉的、或者翻译里的占位符（%s、%1$d）和原文对不上，这里就红。
 */
class UpstreamStringsTest {
    private fun file(path: String): File = listOf(File(path), File("..", path), File("app", path)).firstOrNull { it.isFile } ?: throw AssertionError("找不到 $path（当前目录 ${File(".").absolutePath}）")

    private fun strings(path: String): Map<String, String> =
        Regex("<string name=\"(\\w+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL).findAll(file(path).readText()).associate { it.groupValues[1] to it.groupValues[2].trim() }

    /** 不是给人读的话，不用翻：数字的格式、画幅的名字、条码格式的名字。 */
    private val notWords = setOf("start_value_timer", "degree_format", "percent_symbol", "aspect_ratio_16_9", "aspect_ratio_4_3", "qr_scan", "data_matrix", "aztec_code", "pdf_417")

    private fun holes(text: String): List<String> = Regex("%(\\d+\\$)?[sd]").findAll(text).map { it.value }.sorted().toList()

    private val upstream by lazy { strings("app/src/main/res/values/strings.xml") }
    private val chinese by lazy { strings("app/src/ocam/res/values-zh-rCN/ocam_upstream_strings.xml") }

    @Test fun everyUpstreamSentence_hasAChineseOne() {
        assertTrue("上游的字符串没读全：${upstream.size}", upstream.size >= 190 && "bind_failure" in upstream && "wait_for_focus_lock" in upstream)
        assertEquals("上游有、还没翻成中文的", emptySet<String>(), upstream.keys - chinese.keys - notWords)
        assertEquals("中文里有、上游已经没有的", emptySet<String>(), chinese.keys - upstream.keys)
        assertEquals("写着不用翻、其实翻了的", emptySet<String>(), chinese.keys.intersect(notWords))
        assertEquals("写着不用翻、上游已经没有的", emptySet<String>(), notWords - upstream.keys)
        // 不用翻的那几条在 ocam_not_words.xml 里标了 translatable="false"（不标的话发布版的 lint 编不过）：正好是这几条，内容和上游一个字不差
        val marked = strings("app/src/ocam/res/values/ocam_not_words.xml")
        assertEquals("标了不用翻的，正好是 notWords 这几条", notWords, marked.keys)
        for ((name, text) in marked) assertEquals("$name 盖过去以后内容变了", upstream.getValue(name), text)
    }

    @Test fun theChinese_keepsThePlaceholders_andIsActuallyChinese() {
        for ((name, text) in chinese) {
            assertEquals("$name 的占位符和原文对不上", holes(upstream.getValue(name)), holes(text))
            assertTrue("$name 是空的", text.isNotEmpty())
            // HDR 这样的缩写可以原样留着；别的至少要有一个汉字
            if (text != upstream.getValue(name)) assertTrue("$name 里没有汉字：$text", text.any { it in '\u4e00'..'\u9fff' })
        }
        val same = chinese.filter { (name, text) -> text == upstream.getValue(name) }.keys
        assertEquals("和英文一模一样的只该有 HDR", setOf("hdr_mode"), same)
    }

    /** 英文那一份里我们盖过去的（模式名改成了不全大写的），中文里都得有，不然中文手机上会掉回上游的大写英文。 */
    @Test fun whatWeRenamedInEnglish_isAlsoInChinese() {
        val english = strings("app/src/ocam/res/values/ocam_upstream_strings.xml")
        assertTrue(english.isNotEmpty())
        assertEquals(emptySet<String>(), english.keys - chinese.keys)
        assertEquals("英文那一份里有、上游已经没有的", emptySet<String>(), english.keys - upstream.keys)
    }
}
