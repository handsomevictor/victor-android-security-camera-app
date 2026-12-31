package app.ocam.ui

import app.ocam.Busy
import android.os.Build
import android.graphics.Rect
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.ToggleButton
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.ImageCapture
import androidx.camera.core.ZoomState
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import app.grapheneos.camera.CamConfig
import app.grapheneos.camera.CameraMode
import app.grapheneos.camera.IMAGE_NAME_PREFIX
import app.grapheneos.camera.ITEM_TYPE_IMAGE
import app.grapheneos.camera.R
import app.grapheneos.camera.ui.activities.MainActivity
import app.grapheneos.camera.ui.activities.VideoOnlyActivity
import app.ocam.Prefs
import app.ocam.pipeline.Engine
import app.ocam.pipeline.Kept
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/** 给相机发变焦、曝光，和读变焦，排队用的那一个后台线程，见 Chrome.zoomWant。 */
private val zoomWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "ocam-zoom").apply { isDaemon = true } }
/** 给相机发变焦，两次之间至少隔这么多毫秒（相机一秒 30 帧）。 */
private const val ZOOM_EVERY = 33L
/** 设一次变焦超过这么多毫秒，就算“慢相机”。 */
private const val ZOOM_SLOW = 60L
/** 设一次变焦要几百毫秒的模式里，手指停住这么久才真的去设（见 Chrome.askZoom）。 */
private const val SWITCH_LOOK = 200L                                    // 隔这么久看一眼
private const val SWITCH_STUCK = 600L                                   // 标签滑到位最多 300 毫秒，过了这么久还没对上就是丢了
private const val PREVIEW_MIN = 0.5f                                    // 边滚边看时画面最多缩到、放到这么多
private const val PREVIEW_MAX = 12f
private const val ZOOM_SETTLE = 200L
/** 倍数的对数变了不到这么多，算没动（约 2%）。 */
private const val ZOOM_STILL = 0.02f
/** 手指离开刻度盘以后，它再留这么多毫秒才收起。 */
private const val DIAL_STAYS = 1500L

/**
 * 拍照界面的样子和手势（F22、F25），照 design/DESIGN.md。上游的逻辑一行不重写：
 * 这里只读它的状态来画，要改设置时去点它设置面板里的那个控件（面板本身从不显示）。
 * 每个相机界面（MainActivity 和它的子类）各有一个，由 [attach] 在 onActivityPostCreated 时接上。
 */

class Chrome private constructor(private val a: MainActivity) : CameraRoot.Drag {
    private val d = a.resources.displayMetrics.density
    private val root: CameraRoot = a.findViewById(R.id.root)
    private val mask: PreviewMask = a.findViewById(R.id.ocam_mask)
    private val top: View = a.findViewById(R.id.ocam_top)
    private val flash: ImageButton = a.findViewById(R.id.ocam_flash)
    private val toolsButton: ImageButton = a.findViewById(R.id.ocam_tools)
    private val tags: LinearLayout = a.findViewById(R.id.ocam_tags)
    private val float: View = a.findViewById(R.id.ocam_float)
    private val zoom: Chips = a.findViewById(R.id.ocam_zoom)
    private val dial: ZoomDial = a.findViewById(R.id.ocam_zoom_dial)
    private val options: OptionRow = a.findViewById(R.id.ocam_options)
    private val bottom: View = a.findViewById(R.id.ocam_bottom)
    private val strip: View = a.findViewById(R.id.ocam_strip)
    private val toolRow: ToolRow = a.findViewById(R.id.ocam_tool_row)
    private val badge: ThumbBadge = a.findViewById(R.id.ocam_badge)
    private val sideCircle: View = a.findViewById(R.id.white_option_circle)
    private val scanFrame: ScanFrame = a.findViewById(R.id.ocam_scan_frame)
    private val scanAll: View = a.findViewById(R.id.ocam_scan_all)
    private val mainFrame: View = a.findViewById(R.id.main_frame)
    private val cfg: CamConfig get() = a.camConfig
    private val engine = Engine.get(a)
    private val prefs = Prefs(a)

    /** 工具排开了多少：0 收起，1 全开。手指拖的时候直接改它，松手以后弹簧带着走。 */
    private val open = Spring(0f) { applyOpen(it) }
    /** 变焦走的是倍数的对数：从 1 到 3 和从 3 到 9 看起来一样快。 */
    /** unit 是“差多少就算到了”：0.004 约等于倍数差 0.4%，眼睛看不出来。以前是 0.0005，弹簧的尾巴要拖好几秒，这几秒里一直在给相机发几乎一样的倍数。 */
    private val zoomTo = Spring(0f, unit = 0.004f) { dial.at = it; askZoom(exp(inRange(it))) }
    /**
     * 夜景这类厂商扩展的模式里，给相机设一次变焦要 0.3 到 0.5 秒（作者的手机上量的）。拖的时候每个值都去设，画面就是一顿一顿地跳。
     * 所以这些模式里拖动只动刻度和数字，手指停住 [ZOOM_SETTLE] 毫秒才真的设一次（作者 2026-12-31 在手机上试完提的）。
     */
    private val zoomLazy: Boolean get() = zoomSlow || lazyZoomForTest || cfg.currentMode.extensionMode != androidx.camera.extensions.ExtensionMode.NONE
    /** 只给测试用：模拟器上没有厂商扩展的模式，打开它就照慢的那一路走。 */
    @androidx.annotation.VisibleForTesting internal var lazyZoomForTest = false
    /** 刚要的倍数：相机报回来的追上之前，刻度盘照它画，不跳回旧的（和 exposureAsked 一样）。 */
    private var zoomAsked: Float? = null
    private val zoomSettle = Runnable { zoomRest = null; zoomAsked?.let { setZoom(it) } }
    /** 从哪个倍数开始算“停住”的。手指按着总会抖一点：只要还在它上下 2% 以内，就不重新计时。 */
    private var zoomRest: Float? = null
    private fun askZoom(ratio: Float) {
        if (!zoomLazy) { setZoom(ratio); return }
        zoomAsked = ratio
        zoomWish = ratio
        if (zoomSeen == null) zoomSeen = zoomNow?.zoomRatio
        scalePreview()
        val rest = zoomRest
        if (rest != null && abs(ln(ratio) - ln(rest)) < ZOOM_STILL) return
        zoomRest = ratio
        root.removeCallbacks(zoomSettle)
        root.postDelayed(zoomSettle, ZOOM_SETTLE)
    }
    /**
     * 慢的模式里边滚边看：相机要停下来才真的变，这之前先把屏幕上的画面按“想要的倍数 ÷ 画面上现在的倍数”放大缩小
     *（作者 2026-12-31：“滚轮的话就是要边滚边看结果嘛”）。放大的那部分是把现有的画面拉大，会糊一点；
     * 相机设好了（[zoomLanded]），画面本身就是那个倍数了，比例回到 1。缩小时四周没有东西可看，留黑。
     */
    private var zoomWish: Float? = null
    /** 画面上现在是哪个倍数：后台那一趟设完了才算数。相机报回来的那个值（[zoomNow]）在画面真的变之前就到了，不能用。 */
    private var zoomSeen: Float? = null

    private fun scalePreview() {
        val v = a.previewView
        val wish = zoomWish
        val seen = zoomSeen
        val k = if (wish == null || seen == null || seen <= 0f) 1f else (wish / seen).coerceIn(PREVIEW_MIN, PREVIEW_MAX)
        if (abs(k - 1f) < 0.004f) {
            if (v.scaleX != 1f || v.clipBounds != null) { v.scaleX = 1f; v.scaleY = 1f; v.clipBounds = null }
            return
        }
        v.scaleX = k; v.scaleY = k
        // 放大了不能盖到上下的黑边上去：裁回原来那个框。裁的框跟着视图一起放大，所以要先除回去
        v.clipBounds = if (k <= 1f) null else android.graphics.Rect(
            (v.width / 2f - v.width / (2f * k)).toInt(), (v.height / 2f - v.height / (2f * k)).toInt(),
            Math.ceil((v.width / 2f + v.width / (2f * k)).toDouble()).toInt(), Math.ceil((v.height / 2f + v.height / (2f * k)).toDouble()).toInt())
    }

    /** 后台那一趟把倍数设进相机了。 */
    private fun zoomLanded(control: androidx.camera.core.CameraControl, ratio: Float) {
        if (cfg.camera?.cameraControl !== control) return
        if (zoomWish == null) return
        zoomSeen = ratio
        zoomWish?.let { if (abs(ln(it) - ln(ratio)) < 0.01f) { zoomWish = null; zoomSeen = null } }
        scalePreview()
    }

    internal val previewScale: Float get() = a.previewView.scaleX

    /** 变焦的刻度盘展开了多少：0 是几个档位，1 是整条尺子。 */
    private val dialOpen = Spring(0f) { applyZoomRow() }
    private var toolsOpen = 0f
    private var dialBase = 0f
    /** 手指正按在刻度盘上，或者两根手指正在缩放。 */
    private var dialHeld = false
    private val dialClose = Runnable { closeDial() }
    /**
     * 变焦的读和写都不在主线程上做。夜景这类模式用的是手机厂商的相机扩展，CameraX 每读一次变焦、每设一次倍数，
     * 都要先去问厂商的服务“变焦范围是多少”，一问就是几百毫秒。放在主线程上，拖一下变焦界面就卡好几秒（2026-12-31 真机上量到的）。
     * 写：只留最新的那个倍数，后台一个线程挨个送。读：[zoomLive] 每台相机只取一次，之后的值由它自己送来（[zoomNow]）。
     */
    private val zoomWant = java.util.concurrent.atomic.AtomicReference<Pair<androidx.camera.core.CameraControl, Float>?>(null)
    private var zoomLive: androidx.lifecycle.LiveData<ZoomState>? = null
    private var zoomNow: ZoomState? = null
    /** 这台相机设一次变焦要很久（厂商扩展，一次三四百毫秒）：点预设就一步到位，不做动画，免得被切成三四跳。换相机时重新量。 */
    @Volatile private var zoomSlow = false
    private var dragBase = 0f
    private var dragging = false
    private var tool: String? = null
    private var last: State? = null
    private var stops: List<Float> = emptyList()
    private var camera: Camera? = null
    private var zoomSegment = -1
    private var flashIcon = 0
    private val zoomWatch = Observer<ZoomState> { zoomNow = it; app.ocam.Stall.note("zoom now %.2f".format(it.zoomRatio)); refresh() }
    private var badgeFor: Uri? = null
    private val done = Engine.Listener { _, _ -> badgeFor = null; refresh() }
    /** 定时的几档，照上游的下拉框：关、3、5、8、10 秒。 */
    private val timerChoices: List<Int> = a.resources.getStringArray(R.array.time_options).map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }

    /** 这一刻上游的状态里，界面要用到的那些。两次不一样才重画。 */
    private data class State(
        val mode: CameraMode, val video: Boolean, val qr: Boolean, val recording: Boolean, val counting: Boolean, val shutter: Boolean, val videoOnly: Boolean,
        val flash: Int, val flashOk: Boolean, val torch: Boolean, val wide: Boolean, val grid: CamConfig.GridType, val timer: Int, val location: Boolean,
        val audio: Boolean, val eis: Boolean, val eisOk: Boolean, val quality: Int, val qualities: List<String>,
        val exposure: Int, val exposureLo: Int, val exposureHi: Int, val exposureStep: Float,
        val zoom: Float, val zoomLo: Float, val zoomHi: Float, val thumb: Uri?, val guarded: Boolean, val scanAll: Boolean,
    )

    init {
        root.drag = this
        dial.onStep = { step -> onZoom((zoomSegment + step).coerceIn(0, (stops.size - 1).coerceAtLeast(0))) }
        root.onTouchEnd = { refresh(); pace(); watchSwitch() }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
        a.previewView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
        root.viewTreeObserver.addOnPreDrawListener { if (!dragging && !open.running) refresh(); pace(); true }
        a.previewView.previewStreamState.observe(a) { refresh() }
        (a.mainOverlay as? Veil)?.onCover = { again = false; watchSwitch() }
        a.tabLayout.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab?) = watchSwitch()
            override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab?) = watchSwitch()
            override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab?) {}
        })

        // 两处上游在代码里上的颜色，换不了资源，只能在这里盖掉：
        // 录像时右上角的静音按钮，上游给它一个大红的底（静音了是灰的）；设计图里它只是一个白色的话筒，静没静音看图标上有没有那一道斜线
        a.muteToggle.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
        // 扫码时上游把框外压暗、框里透亮；我们画自己的框（ScanFrame）。它那一层留着不显示：识别时要问它框有多大
        a.qrOverlay.alpha = 0f

        // 上游“在画面上往下滑”时点的是 settings_option（原来是打开它的设置面板）。我们的规矩是上滑打开、下滑收起：
        // 平时这个手势是 CameraRoot 自己接的，轮不到上游；轮到上游的时候（比如相机还没准备好那一下），下滑也只管收起，不会反过来把工具排打开
        a.settingsIcon.setOnClickListener { if (open.target > 0.5f) close() }
        toolsButton.setOnClickListener { toggle() }
        flash.setOnClickListener { last?.let(::onFlash) }
        pressable(flash); pressable(toolsButton)
        toolRow.onPick = ::onTool
        zoom.onPick = ::onZoom
        options.chips.onPick = ::onOption
        options.slider.onChange = { i -> setExposure(i); later() }
        options.onReset = { options.reset.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); setExposure(0); later() }

        // 快门：手指碰到的那一帧就缩一点、震一下，松手才拍（点击还是上游的）
        val press = Press(a.captureButton)
        a.captureButton.setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN && v.isEnabled) v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            press.touch(e)
            false
        }

        engine.listeners.add(done)
        a.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) { badgeFor = null; refresh() }
            override fun onDestroy(owner: LifecycleOwner) { engine.listeners.remove(done); open.stop(); zoomTo.stop() }
        })
        applyOpen(0f)
        refresh()
    }

    private fun dp(v: Float) = v * d
    private fun later() { root.post { refresh() } }

    private fun pressable(v: View) {
        val p = Press(v)
        v.setOnTouchListener { _, e -> p.touch(e); false }
    }

    // ---------- 摆位置：只用位移，不引起重新排版 ----------

    private fun place() {
        val insets = root.rootWindowInsets?.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()) ?: return
        if (root.width == 0 || root.height == 0) return
        top.translationY = insets.top.toFloat()
        // 画面紧接在顶栏下面。上游给 main_frame 留的上边距是“状态栏 + 8”，差的那一段补在里面
        val pad = (insets.top + dp(48f) - ((mainFrame.layoutParams as ViewGroup.MarginLayoutParams).topMargin)).roundToInt().coerceAtLeast(0)
        if (a.previewContainer.paddingTop != pad) { a.previewContainer.setPadding(0, pad, 0, 0); return }       // 这一下会再排一次版，排完再来
        val p = a.previewView
        if (p.width == 0 || p.height == 0) return
        val r = Rect(0, 0, p.width, p.height)
        root.offsetDescendantRectToMyCoords(p, r)
        // 模式条的上边：4:3 画面的下边。屏幕矮、放不下时往上挪，盖在画面上
        val controls = dp(72f + 88f)
        val stripTop = minOf(r.top + root.width * 4f / 3f, root.height - insets.bottom - controls)
        bottom.translationY = stripTop
        val spare = root.height - insets.bottom - (stripTop + controls)
        a.threeButtons.translationY = (spare * 0.3f).coerceIn(0f, dp(16f))
        float.translationY = minOf(r.bottom.toFloat(), stripTop) - dp(14f) - dp(46f)       // 那一行自己高 48，画出来的条高 44
        mask.set(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), stripTop)
    }

    // ---------- 工具排：开、收、跟手 ----------

    private fun canOpen(s: State? = last): Boolean = s != null && !s.qr && !s.recording && !s.counting && s.shutter

    private fun toggle() { if (open.target > 0.5f) close() else if (canOpen()) openTools() }

    private fun openTools(velocity: Float = 0f) {
        last?.let(::render)
        open.go(1f, velocity)
    }

    private fun close(velocity: Float = 0f) { open.go(0f, velocity) }

    override fun canStart(x: Float, y: Float): Boolean {
        if (!canOpen() && open.value <= 0f) return false
        val t = a.previewView.let { val r = Rect(0, 0, it.width, it.height); root.offsetDescendantRectToMyCoords(it, r); r.top }
        return y >= t && y <= bottom.translationY + strip.height
    }

    override fun begin() {
        dragging = true
        dragBase = open.value
        open.stop()                                                      // 动画没走完又碰到：从现在的位置接着走
        last?.let(::render)
    }

    private val travel get() = dp(150f)                                   // 手指走这么远，工具排全开

    override fun move(dy: Float) {
        val raw = dragBase - dy / travel
        val shown = when {
            raw > 1f -> 1f + Motion.rubber((raw - 1f) * travel, travel) / travel       // 到头了慢慢变重
            raw < 0f -> Motion.rubber(raw * travel, travel) / travel
            else -> raw
        }
        open.set(shown)
    }

    override fun end(velocityY: Float) {
        dragging = false
        val v = -velocityY / travel                                      // 换成“每秒开多少”
        val lands = Motion.project(open.value * travel, -velocityY) / travel
        if (lands > 0.5f && canOpen()) open.go(1f, v) else open.go(0f, v)
    }

    /** [p] 可能略小于 0 或略大于 1（拉过头）。只动位移和透明度。 */
    private fun applyOpen(p: Float) {
        val c = p.coerceIn(0f, 1f)
        val over = p - c
        val slide = !Motion.reduced()
        val tabsShown = if (a is VideoOnlyActivity) 0f else 1f           // 只录像的界面里上游自己把模式条藏了
        a.tabLayout.alpha = tabsShown * (1f - c).coerceIn(0f, 1f)
        a.tabLayout.translationY = if (slide) -dp(14f) * c else 0f
        toolRow.visibility = if (c > 0f) View.VISIBLE else View.INVISIBLE
        toolRow.alpha = c
        toolRow.translationY = if (slide) dp(26f) * (1f - c) - over * travel * 0.5f else 0f      // 从下面来，回下面去
        toolsOpen = c
        if (c > 0f && dialOpen.target > 0f) dialOpen.go(0f)              // 工具排出来了：刻度盘收起
        zoom.translationY = if (slide) -dp(8f) * c else 0f
        dial.translationY = zoom.translationY
        zoom.visibility = if (c < 1f) View.VISIBLE else View.INVISIBLE
        applyZoomRow()
        options.visibility = if (c > 0f) View.VISIBLE else View.INVISIBLE
        options.alpha = c
        options.translationY = if (slide) dp(8f) * (1f - c) else 0f
        toolsButton.imageTintList = android.content.res.ColorStateList.valueOf(a.getColor(if (c > 0.5f) R.color.ocam_camera_jade else R.color.ocam_camera_text))
        toolsButton.contentDescription = a.getString(if (c > 0.5f) R.string.ocam_tools_close else R.string.ocam_tools)
    }

    /**
     * 曝光也一样：只留最新的那一档，后台送。送到之前相机报的还是旧的那一档，界面先照刚要的这一档画（[exposureAsked]），
     * 不然滑杆会在手指底下跳回去。相机报的追上了，或者换了相机，就不用它了。
     */
    private var exposureAsked: Int? = null
    private val exposureWant = java.util.concurrent.atomic.AtomicReference<Pair<androidx.camera.core.CameraControl, Int>?>(null)

    private fun setExposure(index: Int) {
        val control = cfg.camera?.cameraControl ?: return
        exposureAsked = index
        if (exposureWant.getAndSet(control to index) != null) return
        zoomWorker.execute {
            val (c, i) = exposureWant.getAndSet(null) ?: return@execute
            try { c.setExposureCompensationIndex(i) } catch (e: RuntimeException) { /* 相机正好关了：这一下不算 */ }
        }
    }

    private fun setZoom(ratio: Float) {
        val control = cfg.camera?.cameraControl ?: return
        if (zoomWant.getAndSet(control to ratio) != null) return          // 后台那一趟还没取走：换成最新的就行
        zoomWorker.execute {
            val (c, r) = zoomWant.getAndSet(null) ?: return@execute
            val t = android.os.SystemClock.uptimeMillis()
            try { c.setZoomRatio(r) } catch (e: RuntimeException) { /* 相机正好关了：这一下不算 */ }
            val took = android.os.SystemClock.uptimeMillis() - t
            app.ocam.Stall.note("zoom set %.2f took %d".format(r, took))
            root.post { zoomLanded(c, r) }
            if (took > ZOOM_SLOW) zoomSlow = true
            // 相机一秒出 30 帧，发得比这更密没有用，只会让画面一顿一顿。中间来的新倍数只留最后一个
            if (took < ZOOM_EVERY) try { Thread.sleep(ZOOM_EVERY - took) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }

    // ---------- 读上游的状态 ----------

    private fun snapshot(): State? {
        if (a.isDestroyed) return null
        val cam = cfg.camera
        if (cam !== camera) {                                            // 换了镜头或模式：相机是新的，变焦要重新盯
            zoomLive?.removeObserver(zoomWatch)
            zoomLive = null; zoomSlow = false; exposureAsked = null; zoomAsked = null; zoomRest = null; zoomWish = null; zoomSeen = null; scalePreview(); root.removeCallbacks(zoomSettle)                             // zoomNow 先留着旧的：新相机的值几百毫秒后才到，这中间变焦的几档不该缩成一档
            camera = cam
            app.ocam.Stall.note("camera ${if (cam == null) "gone" else "new"} mode ${cfg.currentMode}")
            if (cam != null) zoomWorker.execute {
                val live = try { cam.cameraInfo.zoomState } catch (e: RuntimeException) { return@execute }
                a.runOnUiThread { if (camera === cam && !a.isDestroyed) { zoomLive = live; live.observe(a, zoomWatch) } }
            }
        }
        val ex = cam?.cameraInfo?.exposureState
        if (exposureAsked == ex?.exposureCompensationIndex) exposureAsked = null
        val z = zoomNow
        val spinner = a.settingsDialog.videoQualitySpinner
        val qualities = (0 until (spinner.adapter?.count ?: 0)).map { spinner.adapter.getItem(it).toString() }
        val item = cfg.lastCapturedItem
        return State(
            mode = cfg.currentMode, video = cfg.isVideoMode, qr = cfg.isQRMode, recording = a.videoCapturer.isRecording, counting = a.cdTimer.isRunning,
            shutter = a.captureButton.visibility == View.VISIBLE && a.threeButtons.visibility == View.VISIBLE, videoOnly = a.requiresVideoModeOnly,
            flash = cfg.flashMode, flashOk = cfg.isFlashAvailable, torch = cfg.isTorchOn, wide = cfg.aspectRatio == AspectRatio.RATIO_16_9, grid = cfg.gridType,
            timer = a.timerDuration, location = cfg.requireLocation && prefs.item("place"), audio = cfg.includeAudio, eis = cfg.enableEIS, eisOk = cfg.isVideoMode && cfg.canApplyVideoStabilization(),
            quality = spinner.selectedItemPosition, qualities = qualities,
            exposure = exposureAsked ?: ex?.exposureCompensationIndex ?: 0, exposureLo = ex?.exposureCompensationRange?.lower ?: 0, exposureHi = ex?.exposureCompensationRange?.upper ?: 0,
            exposureStep = ex?.exposureCompensationStep?.toFloat() ?: 0f,
            zoom = z?.zoomRatio ?: 1f, zoomLo = z?.minZoomRatio ?: 1f, zoomHi = z?.maxZoomRatio ?: 1f,
            thumb = item?.uri, guarded = prefs.sign || prefs.watermark, scanAll = cfg.isQRMode && cfg.scanAllCodes,
        )
    }

    /** 给测试看的：工具排开了多少（0 到 1，拉过头时略出界），是不是还在动。 */
    val shown: Float get() = open.value
    val opening: Boolean get() = open.target > 0.5f
    // ---------- 换模式换到一半没人管了：自己接上 ----------
    // 上游换模式分两步：标签先滑过去、模糊盖上，滑到位了再换相机；画面出来了再把模糊收掉。
    // 2026-12-31 真机上碰到过：标签到了 Night，相机还在 Photo，模糊一直盖着，再怎么滑都不动。哪一步丢的没查死，
    // 所以不赌原因，只认结果：手指离开以后，“标签和相机对不上”或者“画面早出来了模糊还盖着”持续 [SWITCH_STUCK] 毫秒，
    // 就替用户再确认一次标签上的那个模式（上游的 finalizeMode：没换的会换，换好了的会把模糊收掉）。
    private var amissSince = 0L
    private var again = false                                           // 这一回已经替用户确认过一次了
    private val switchCheck = Runnable { checkSwitch() }

    private fun tabMode(): CameraMode? = a.tabLayout.selectedTab?.tag as? CameraMode

    private fun watchSwitch() {
        root.removeCallbacks(switchCheck)
        root.postDelayed(switchCheck, SWITCH_LOOK)
    }

    private fun checkSwitch() {
        val veil = a.mainOverlay as? Veil
        val mode = tabMode()
        val behind = mode != null && mode != cfg.currentMode
        val covering = veil?.covering == true
        if (!behind && !covering) { amissSince = 0L; again = false; return }   // 都对上了：不用再盯
        root.postDelayed(switchCheck, SWITCH_LOOK)
        val live = cfg.camera != null && a.previewView.previewStreamState.value == androidx.camera.view.PreviewView.StreamState.STREAMING
        val busy = root.touching || a.videoCapturer.isRecording || a.cdTimer.isRunning || !a.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        if (busy || !(behind || (covering && live))) { amissSince = 0L; return }   // 手指还在、正在换、相机还没出画面：都是正常的
        val now = android.os.SystemClock.uptimeMillis()
        if (amissSince == 0L) { amissSince = now; return }
        if (now - amissSince < SWITCH_STUCK) return
        amissSince = 0L
        if (!behind && again) {                                         // 确认过一次了还盖着：上游已经当它收了，我们自己收
            app.ocam.Stall.note("switch: veil dropped")
            veil?.drop()
            return
        }
        again = true
        app.ocam.Stall.note("switch: again, tab $mode camera ${cfg.currentMode}")
        a.finalizeMode(a.tabLayout.selectedTab)
    }

    val moving: Boolean get() = dragging || open.running || zoomTo.running || dialOpen.running
    /** 变焦的刻度盘展开了多少（测试看这个）。 */
    val dialShown: Float get() = dialOpen.value

    private var fast = false

    /** 手指在屏幕上、动画没停的时候，请屏幕用高刷新率；停了就放开，省电（F25 第 5 条）。只是改一个数，不会重新排版。 */
    private fun pace() {
        val want = root.touching || moving
        if (want == fast) return
        fast = want
        if (Build.VERSION.SDK_INT >= 35) root.requestedFrameRate = if (want) View.REQUESTED_FRAME_RATE_CATEGORY_HIGH else View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
    }

    /** 现在是不是在请求高刷新率。给测试看的。 */
    val paced: Boolean get() = fast
    val picked: String? get() = last?.let(::current)

    fun refresh() {
        val s = snapshot() ?: return
        val was = last
        if (s == was) return
        last = s
        Busy.recording = s.recording
        if (was != null) {
            if (s.mode != was.mode && dialOpen.target > 0f) dialOpen.go(0f)
            if (s.mode != was.mode) app.ocam.Stall.note("mode ${was.mode} -> ${s.mode}")
            if (s.mode != was.mode) { a.tabLayout.performHapticFeedback(HapticFeedbackConstants.SEGMENT_TICK); if (open.target > 0f) close() }     // 换模式：震一下，工具排收起
            if ((s.recording && !was.recording) || !canOpen(s)) if (open.target > 0f) close()
        }
        render(s)
    }

    // ---------- 画 ----------

    private fun render(s: State) {
        // 左上角：拍照时是闪光灯（关、开、自动轮流），录像时是补光灯
        flash.visibility = if (s.qr) View.INVISIBLE else View.VISIBLE
        val (icon, text) = when {
            s.video -> if (s.torch) R.drawable.ocam_ic_flash_on to R.string.ocam_torch_on else R.drawable.ocam_ic_flash_off to R.string.ocam_torch_off
            s.flash == ImageCapture.FLASH_MODE_ON -> R.drawable.ocam_ic_flash_on to R.string.ocam_flash_on
            s.flash == ImageCapture.FLASH_MODE_AUTO -> R.drawable.ocam_ic_flash_auto to R.string.ocam_flash_auto
            else -> R.drawable.ocam_ic_flash_off to R.string.ocam_flash_off
        }
        if (flashIcon != icon) { flashIcon = icon; flash.setImageResource(icon) }
        flash.contentDescription = a.getString(text)
        flash.alpha = if (s.flashOk) 1f else 0.38f
        flash.imageTintList = android.content.res.ColorStateList.valueOf(a.getColor(if (s.video && s.torch) R.color.ocam_camera_jade else R.color.ocam_camera_text))

        // 右上角：平时开工具排；录像时让给上游的静音按钮；扫码和确认页不显示
        toolsButton.visibility = if (canOpen(s)) View.VISIBLE else View.INVISIBLE

        // 录像时左边是“拍一张”：深色的圆里一个白点，缩略图先让开
        sideCircle.alpha = if (s.recording) 1f else 0f
        a.imagePreview.alpha = if (s.recording) 0f else 1f
        float.visibility = if (s.qr || !s.shutter) View.INVISIBLE else View.VISIBLE

        // 扫码：中间是我们的取景框和一句提示；右边的按钮写“全部条码”，打开了是青色的
        scanFrame.visibility = if (s.qr) View.VISIBLE else View.INVISIBLE
        scanFrame.shade = s.qr && !s.scanAll                              // 上游的格式开关显示着：给它们垫一条暗的
        scanAll.visibility = if (s.qr) View.VISIBLE else View.INVISIBLE
        scanAll.isSelected = s.scanAll

        renderTags(s)
        renderZoom(s)
        toolRow.set(tools(s), current(s))
        renderOptions(s)
        renderBadge(s)
    }

    /** 改过的设置在顶部显示小标签，恢复默认就消失（design/DESIGN.md 第 3 条原则）。 */
    private fun renderTags(s: State) {
        val want = ArrayList<String>()
        if (!s.qr && !s.recording) {
            if (!s.video && s.timer > 0) want.add(a.getString(R.string.ocam_seconds, s.timer))
            if (s.exposure != 0) want.add(exposureText(s))
            if (!s.video && s.wide) want.add("16:9")
        }
        if (tags.childCount != want.size) {
            tags.removeAllViews()
            repeat(want.size) {
                tags.addView(TextView(a).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(a.getColor(R.color.ocam_camera_jade))
                    fontFeatureSettings = "tnum"
                    gravity = Gravity.CENTER
                    setPadding(dp(9f).toInt(), 0, dp(9f).toInt(), 0)
                    background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(12f); setColor(a.getColor(R.color.ocam_camera_card)) }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24f).toInt()).also { it.marginStart = dp(3f).toInt(); it.marginEnd = dp(3f).toInt() })
            }
        }
        for ((i, t) in want.withIndex()) (tags.getChildAt(i) as TextView).let { if (it.text != t) it.text = t }
    }

    private fun exposureText(s: State): String {
        val ev = s.exposure * s.exposureStep
        return if (s.exposure == 0) "0" else String.format(Locale.US, "%+.1f", ev)
    }

    /** 变焦的几档：最小值不到 1 才有超广角那一档，3 和 10 不超过最大值才显示。选中的那一档显示实际倍数。 */
    private fun renderZoom(s: State) {
        val next = buildList {
            if (s.zoomLo < 0.99f) add(s.zoomLo)
            add(1f)
            if (s.zoomHi >= 3f) add(3f)
            if (s.zoomHi >= 10f) add(10f)
        }
        stops = next
        dial.range(s.zoomLo, s.zoomHi)
        zoomAsked?.let { if (abs(ln(it) - ln(s.zoom)) < 0.01f) zoomAsked = null }       // 相机追上了
        if (!dialHeld && !zoomTo.running && zoomAsked == null) dial.at = ln(s.zoom)          // 别处改了倍数（换模式、换镜头）：刻度盘跟上
        val at = next.indexOfLast { s.zoom >= it - 0.005f }.coerceAtLeast(0)
        fun number(v: Float): String {
            val r = (v * 10).roundToInt() / 10f
            return if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString().removePrefix("0")
        }
        zoom.set(next.mapIndexed { i, stop ->
            val shown = if (i == at) number(s.zoom) + "×" else number(stop)
            Chips.Item(shown, a.getString(R.string.ocam_zoom_chip, number(if (i == at) s.zoom else stop)))
        }, at, chipDp = 52f)
        // 变焦过 1×、3×、10× 时轻轻震一下，和画面在同一帧
        if (zoomSegment != -1 && at != zoomSegment && (root.touching || zoomTo.running)) zoom.performHapticFeedback(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK)
        zoomSegment = at
    }

    // ---------- 变焦的刻度盘 ----------

    /** 几个档位和刻度盘是同一个位置上的两个样子：一个淡出，另一个淡入。只改透明度，不排版。 */
    private fun applyZoomRow() {
        val k = dialOpen.value.coerceIn(0f, 1f)
        zoom.alpha = (1f - toolsOpen) * (1f - k)
        dial.pill = zoom.width.toFloat()
        dial.open = k * (1f - toolsOpen)
        val wide = k > 0.5f
        zoom.importantForAccessibility = if (wide) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        dial.importantForAccessibility = if (wide) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** 倍数的对数，夹在这台相机做得到的范围里。范围还不知道时原样返回。 */
    private fun inRange(v: Float): Float = if (dial.hi > dial.lo) v.coerceIn(dial.lo, dial.hi) else v

    /** 手指按上去：正在滑就从它现在的地方接住，展开刻度盘。 */
    private fun holdDial() {
        root.removeCallbacks(dialClose)
        dialHeld = true
        val from = if (zoomTo.running) zoomTo.value else ln(last?.zoom ?: 1f)
        zoomTo.set(from)
        dial.at = from
        dialBase = from
        if (dialOpen.target != 1f) dialOpen.go(1f)
    }

    /** 手指离开以后过一会儿收起。还在滑、手指又按上来了，就再等。 */
    private fun closeDial() {
        root.removeCallbacks(dialClose)
        if (dialHeld || zoomTo.running) { root.postDelayed(dialClose, 300); return }
        if (dialOpen.target != 0f) dialOpen.go(0f)
    }

    private val zoomDrag = object : ZoomDial.Drag {
        override fun begin() = holdDial()

        override fun move(dx: Float) {
            // 尺子跟着手指走：往左拖，大的倍数过来。拉过头有橡皮筋，倍数本身不超出范围（见 zoomTo）
            val want = dialBase - dx / dial.pxPerLn
            val over = if (dial.hi > dial.lo) want - want.coerceIn(dial.lo, dial.hi) else 0f
            zoomTo.set(if (over == 0f) want else want - over + Motion.rubber(over * dial.pxPerLn, dial.width.toFloat()) / dial.pxPerLn)
        }

        override fun end(velocityX: Float) {
            dialHeld = false
            val v = -velocityX / dial.pxPerLn                              // 每秒走多少（倍数的对数）
            var to = inRange(Motion.project(zoomTo.value, v))
            // 离 1×、3×、10× 不到 10 dp：吸过去
            stops.map { ln(it) }.minByOrNull { abs(it - to) }?.let { if (abs(it - to) * dial.pxPerLn < dp(10f)) to = it }
            zoomTo.go(to, v)                                                // 不用回弹的那一组：画面放过头再缩回来不好看
            root.postDelayed(dialClose, DIAL_STAYS)
        }
    }

    private val zoomPinch = object : CameraRoot.Pinch {
        override fun canStart(x: Float, y: Float): Boolean {
            val r = Rect(0, 0, a.previewView.width, a.previewView.height)
            root.offsetDescendantRectToMyCoords(a.previewView, r)
            return cfg.camera != null && r.contains(x.toInt(), y.toInt())
        }
        override fun begin() = holdDial()
        override fun scale(factor: Float) { if (factor > 0f) zoomTo.set(inRange(zoomTo.value + ln(factor))) }
        override fun end() { dialHeld = false; root.postDelayed(dialClose, DIAL_STAYS) }
    }

    init {                                                              // 放在这两个对象后面：上面那个 init 跑的时候它们还没建好
        root.pinch = zoomPinch
        zoom.drag = zoomDrag
        dial.drag = zoomDrag
    }

    private fun onZoom(i: Int) {
        val stop = stops.getOrNull(i) ?: return
        val now = last?.zoom ?: 1f
        if (zoomSlow) { zoomTo.set(ln(stop)); return }
        zoomTo.set(ln(now))
        zoomTo.go(ln(stop))
    }

    /** 工具排：拍照时是曝光、定时、画幅、网格、位置、安全、设置；录像时是画质、曝光、声音、防抖、网格、安全、设置。 */
    private fun tools(s: State): List<ToolRow.Tool> {
        fun t(id: String, icon: Int, name: Int, usable: Boolean = true, lit: Boolean = false): ToolRow.Tool {
            val n = a.getString(name)
            return ToolRow.Tool(id, icon, n, usable, lit, if (usable) n else a.getString(R.string.ocam_unsupported, n))
        }
        val exposure = t(EXPOSURE, R.drawable.ocam_ic_exposure, R.string.ocam_tool_exposure, s.exposureHi > s.exposureLo)
        val grid = t(GRID, R.drawable.ocam_ic_grid, R.string.ocam_tool_grid)
        val security = t(SECURITY, R.drawable.ocam_ic_security, R.string.ocam_tool_security, lit = s.guarded)
        val settings = t(SETTINGS, R.drawable.ocam_ic_more, R.string.ocam_tool_settings)
        return if (s.video) listOf(
            t(QUALITY, R.drawable.ocam_ic_quality, R.string.ocam_tool_quality, s.qualities.isNotEmpty()), exposure,
            t(SOUND, R.drawable.ocam_ic_sound, R.string.ocam_tool_sound), t(STEADY, R.drawable.ocam_ic_steady, R.string.ocam_tool_steady, s.eisOk), grid, security, settings)
        else listOf(
            exposure, t(TIMER, R.drawable.ocam_ic_timer, R.string.ocam_tool_timer), t(ASPECT, R.drawable.ocam_ic_aspect, R.string.ocam_tool_aspect, !s.videoOnly),
            grid, t(LOCATION, R.drawable.ocam_ic_location, R.string.ocam_tool_location), security, settings)
    }

    /** 现在选中的工具：上次选的那个；没选过、或者这个模式下没有它、它用不了，就是第一个有选项的。 */
    private fun current(s: State): String? {
        val pickable = tools(s).filter { it.usable && it.id != SECURITY && it.id != SETTINGS }.map { it.id }
        return tool?.takeIf { it in pickable } ?: pickable.firstOrNull()
    }

    private fun onTool(id: String) {
        when (id) {
            SECURITY -> Screens.security(a)
            SETTINGS -> { MorePage.camera = java.lang.ref.WeakReference(a); a.settingsDialog.findViewById<View>(R.id.more_settings)?.performClick() }      // 上游自己的“更多设置”，录像时它会说现在不能开
            else -> { tool = id; last?.let(::render) }
        }
    }

    private fun renderOptions(s: State) {
        val off = a.getString(R.string.ocam_off)
        val on = a.getString(R.string.ocam_on)
        fun pick(labels: List<String>, selected: Int) { options.showChips(); options.chips.set(labels.map { Chips.Item(it) }, selected) }
        when (current(s)) {
            EXPOSURE -> { options.slider.set(s.exposureLo, s.exposureHi, s.exposure); options.showSlider(a.getString(R.string.ocam_tool_exposure), exposureText(s), s.exposure != 0) }
            TIMER -> pick(timerChoices.map { if (it == 0) off else a.getString(R.string.ocam_seconds, it) }, timerChoices.indexOf(s.timer))
            ASPECT -> pick(listOf("4:3", "16:9"), if (s.wide) 1 else 0)
            GRID -> pick(listOf(off, "3×3", "4×4", a.getString(R.string.ocam_grid_golden)), s.grid.ordinal)
            LOCATION -> pick(listOf(a.getString(R.string.ocam_location_off), a.getString(R.string.ocam_location_on)), if (s.location) 1 else 0)
            // 上游的名字是“1080p (FHD)”这样的：格子里只写前一半，读屏念全名
            QUALITY -> { options.showChips(); options.chips.set(s.qualities.map { Chips.Item(it.substringBefore(" ("), it) }, s.quality) }
            SOUND -> pick(listOf(off, on), if (s.audio) 1 else 0)
            STEADY -> pick(listOf(off, on), if (s.eis) 1 else 0)
            else -> pick(emptyList(), -1)
        }
    }

    /** 选了一个选法：去点上游设置面板里对应的控件，它处理过的特殊情况（录像时不能改位置、没有闪光灯等）全都还在。 */
    private fun onOption(i: Int) {
        val s = last ?: return
        val dialog = a.settingsDialog
        when (current(s)) {
            TIMER -> select(dialog.findViewById(R.id.timer_spinner), i)
            QUALITY -> select(dialog.videoQualitySpinner, i)
            ASPECT -> if ((i == 1) != s.wide) dialog.findViewById<ToggleButton>(R.id.aspect_ratio_toggle)?.let { it.isChecked = s.wide; it.performClick() }
            GRID -> {
                val want = CamConfig.GridType.entries.getOrNull(i) ?: return
                val button = dialog.findViewById<View>(R.id.grid_toggle_option) ?: return
                var tries = 0
                while (cfg.gridType != want && tries++ < CamConfig.GridType.entries.size) button.performClick()      // 上游是点一下换一种
            }
            // 位置只进加密的锁盒，EXIF 里不留。所以“开着”要两样都开：上游问系统要位置，“安全”页里锁盒的“位置”那一项也开。
            // 只开一样时哪里都不会记，这里就得显示“关”；在这里点“开”，把两样都打开
            LOCATION -> {
                val want = i == 1
                if (want && !prefs.item("place")) prefs.setItem("place", true)
                if (want != cfg.requireLocation) dialog.locToggle.let { it.isChecked = cfg.requireLocation; it.performClick() }
                else refresh()                                        // 上游那一半没变（只补开了锁盒那一项）：自己刷新一次
            }
            SOUND -> if ((i == 1) != s.audio) dialog.includeAudioToggle.let { if (it.isChecked != s.audio) it.isChecked = s.audio; it.performClick() }
            // 防抖：上游听的是开关“变了”。开关的样子万一和设置对不上，先拨回去再拨过来，让它听得到
            STEADY -> if ((i == 1) != s.eis) dialog.enableEISToggle.let { sw: MaterialSwitch -> if (sw.isChecked == (i == 1)) sw.isChecked = !sw.isChecked; sw.isChecked = (i == 1) }
        }
        later()
    }

    /** 上游的下拉框没有显示过，选了以后它不会自己通知，替它叫一声。 */
    private fun select(spinner: Spinner?, i: Int) {
        spinner ?: return
        if (i !in 0 until (spinner.adapter?.count ?: 0)) return
        spinner.setSelection(i)
        spinner.onItemSelectedListener?.onItemSelected(spinner, null, i, i.toLong())
    }

    private fun onFlash(s: State) {
        val dialog = a.settingsDialog
        if (s.video) dialog.torchToggle.let { it.isChecked = s.torch; it.performClick() }
        else dialog.findViewById<View>(R.id.flash_toggle_option)?.performClick()
        later()
    }

    // ---------- 缩略图上的保护状态 ----------

    private fun renderBadge(s: State) {
        if (s.recording || s.qr) { badge.visibility = View.INVISIBLE; return }
        badge.visibility = View.VISIBLE
        val uri = s.thumb
        if (uri == null) { badge.show(ThumbBadge.State.NONE, 0); badgeFor = null; return }
        val staged = Engine.id(a, uri) != null                           // 还指着暂存：正在处理
        if (staged) badge.show(ThumbBadge.State.WORKING, badge.count)
        if (uri == badgeFor) return
        badgeFor = uri
        val item = cfg.lastCapturedItem ?: return
        val name = if (item.type == ITEM_TYPE_IMAGE) IMAGE_NAME_PREFIX + item.dateString + ".jpg" else null
        // 索引和暂存都在磁盘上：不在主线程读（F25 第 1 条）
        status.execute {
            val waiting = try { engine.waiting() } catch (e: RuntimeException) { 0 }
            val kept = if (staged || name == null) null else try { engine.index.get(name)?.kept } catch (e: RuntimeException) { null }
            a.runOnUiThread {
                if (a.isDestroyed || badgeFor != uri) return@runOnUiThread
                badge.show(when {
                    staged -> ThumbBadge.State.WORKING
                    kept == Kept.PROTECTED -> ThumbBadge.State.DONE
                    kept == Kept.UNPROTECTED -> ThumbBadge.State.FAILED
                    else -> ThumbBadge.State.NONE
                }, waiting)
            }
        }
    }

    companion object {
        const val EXPOSURE = "exposure"; const val TIMER = "timer"; const val ASPECT = "aspect"; const val GRID = "grid"; const val LOCATION = "location"
        const val SECURITY = "security"; const val SETTINGS = "settings"; const val QUALITY = "quality"; const val SOUND = "sound"; const val STEADY = "steady"

        private val status = Executors.newSingleThreadExecutor { r -> Thread(r, "ocam-status").apply { isDaemon = true } }

        /** 相机界面建好以后叫一次。布局不是我们那一份（没有 ocam_top）就不接。 */
        fun attach(a: MainActivity) {
            if (a.findViewById<View?>(R.id.ocam_top) == null) return
            val root = a.findViewById<View>(R.id.root)
            if (root.getTag(R.id.ocam_top) == null) root.setTag(R.id.ocam_top, Chrome(a))
        }

        fun of(a: MainActivity): Chrome? = a.findViewById<View?>(R.id.root)?.getTag(R.id.ocam_top) as? Chrome
    }
}
