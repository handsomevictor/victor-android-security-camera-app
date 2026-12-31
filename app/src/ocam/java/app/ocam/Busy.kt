package app.ocam

/**
 * 界面现在忙不忙（F25 第 2 条：后台处理给界面让路）。
 * 处理一张照片要过 16 块水印，每块几百毫秒，很吃处理器。每做一块之前看一眼：
 * 手指还在屏幕上、刚按过快门、正在录像，就先等一等，把处理器让给界面。
 * 等多久有上限：照片在暂存里很安全，但不能因为手指一直按着就永远不处理。不碰安卓，电脑上能测。
 */
object Busy {
    /** 手指在拍照界面上。 */
    @Volatile @JvmField var touching = false

    /** 正在录像。 */
    @Volatile @JvmField var recording = false

    /** 刚按过快门的那一刻（[clock] 的读数）。 */
    @Volatile private var shotAt = Long.MIN_VALUE / 2

    /** 问过几次。给测试看的：处理一张带水印的照片，应该问 16 次。 */
    @Volatile @JvmField var asked = 0

    /** 现在是第几毫秒。测试里可以换掉。 */
    @Volatile @JvmField var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    /** 怎么睡。测试里可以换掉。 */
    @Volatile @JvmField var sleep: (Long) -> Unit = { Thread.sleep(it) }

    const val AFTER_SHUTTER = 400L          // 按下快门以后这么久之内：画面要闪一下、缩略图要飞过去
    const val WHILE_RECORDING = 150L        // 录像时每块之间歇这么久：不停下来，只是慢一点
    const val AT_MOST = 1_500L              // 一块之前最多等这么久；16 块加起来，最坏多等 24 秒

    /** 按了一下快门。 */
    fun shutter() { shotAt = clock() }

    /** 界面这一刻要不要处理器。 */
    fun now(): Boolean = touching || clock() - shotAt < AFTER_SHUTTER

    /** 做下一块之前叫：界面忙就等，不忙马上回来。返回等了多少毫秒。在后台线程上叫。 */
    fun giveWay(): Long {
        asked++
        val start = clock()
        if (recording && !now()) { sleep(WHILE_RECORDING); return clock() - start }
        while (now() && clock() - start < AT_MOST) sleep(20)
        return clock() - start
    }
}
