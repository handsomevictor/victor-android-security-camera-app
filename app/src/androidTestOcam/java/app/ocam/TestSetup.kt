package app.ocam

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.runner.Description
import org.junit.runner.notification.RunListener

/**
 * 每一轮测试开始前叫一次（登记在 androidTestOcam/AndroidManifest.xml 里，测试运行器自己会读）。
 * 把“第一次打开先出用户须知”关掉：上游自带的测试直接开相机，不能被须知挡住。查须知的测试自己再打开。
 * 顺手把“占满盘”那条测试可能留下的占位文件删掉。
 * 主线程上做了重活时只记不崩（[Strict]）：崩了会带倒整轮测试；[NoMainThreadWork] 在每条测试最后看记下了什么。
 */
class TestSetup : RunListener() {
    override fun testRunStarted(description: Description) {
        Hooks.welcome = false; Strict.crash = false
        // “把盘占满”的那条测试（CaptureOnDeviceTest）万一中途被杀，占位的文件会留下来，后面每条测试都会因为没地方而失败：开头先删一次
        runCatching { InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("rm -f /data/local/tmp/ocam-fill.bin").close() }
    }
}
