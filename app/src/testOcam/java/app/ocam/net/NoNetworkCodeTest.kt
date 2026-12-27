package app.ocam.net

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F7-3 的后一半：除了 net/Net.kt，我们的代码里别处没有能建立连接的写法。
 * 按字面查：这些类和函数一出现就红，不管它后面连不连得上。
 */
class NoNetworkCodeTest {
    private val needles = listOf(
        "java.net.URL", "java.net.Socket", "java.net.http", "URLConnection", "HttpsURLConnection", "openConnection(", "openStream(",
        "Socket(", "SocketChannel", "DatagramSocket", "DatagramChannel", "InetAddress", "okhttp", "HttpClient", "ConnectivityManager", "DownloadManager",
        "WebView", "android.net.http", "Network.openConnection", "bindSocket",
    )

    @Test fun onlyNetKt_canOpenConnections() {
        val root = listOf(File("src/ocam/java"), File("app/src/ocam/java")).firstOrNull { it.isDirectory } ?: throw AssertionError("找不到我们的源码目录：${File(".").absolutePath}")
        val files = root.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.toList()
        assertTrue("源码一个都没读到", files.size > 30)
        val hits = ArrayList<String>()
        for (f in files) {
            if (f.invariantSeparatorsPath.endsWith("app/ocam/net/Net.kt")) continue
            f.readLines().forEachIndexed { i, line ->
                val code = line.substringBefore("//").trim()
                if (code.startsWith("*") || code.startsWith("/*")) return@forEachIndexed            // 注释里提到不算
                for (n in needles) if (code.contains(n)) hits.add("${f.relativeTo(root)}:${i + 1} 出现了 $n")
            }
        }
        assertEquals("能建立连接的代码只许出现在 app/ocam/net/Net.kt", emptyList<String>(), hits)
    }

    /** 这条测试自己管不管用：把一行会联网的代码放进去，它得认得出来。 */
    @Test fun theScan_recognisesAConnection() {
        val line = "val c = java.net.URL(\"https://example.invalid\").openConnection()"
        assertTrue(needles.any { line.contains(it) })
    }
}
