@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package com.hentaipark.hentai_park

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import kotlin.math.abs

/**
 * 视频手势层，作为 PlayerView 的子 View 覆盖画面：
 * 单击显隐控件；双击左右各 20% 区域按设置快退、快进，中部播放或暂停；横滑拖进度；长按按设置倍速，松手恢复；
 * 左半屏竖滑调亮度、右半屏竖滑调音量。全屏额外允许双指缩放、旋转与平移。
 * 控件可见且手指落在按钮或进度条上时，整串事件交给控制层。
 */
@SuppressLint("ClickableViewAccessibility")
internal class VideoGestures(
    private val activity: Activity,
    private val player: ExoPlayer,
    private val audio: AudioManager,
    private val tr: (String) -> String,
    private val trParams: (String, Map<String, String>) -> String,
    private val onTogglePlay: () -> Unit,
    private val onSeekScrub: (Boolean) -> Unit,
    private val getUserSpeed: () -> Float,
    private val getBoostSpeed: () -> Float,
    private val getJumpMs: () -> Long,
    private val isFullscreen: () -> Boolean,
    private val isLive: () -> Boolean = { false },
    private val isPageHorizontally: () -> Boolean = { false },
) {
    private val ui = Handler(Looper.getMainLooper())
    private val density = activity.resources.displayMetrics.density
    private val boostIconStep = VideoMotion.STANDARD * 8 / 5

    private var playerView: PlayerView? = null
    private var gestureView: View? = null
    private var boostPill: View? = null
    private var boostText: TextView? = null
    private var boostIcons: Array<ImageView>? = null
    private var boostPhase = 0
    var boosting = false
        private set
    private var allowZoom = false
    private val xf = VideoTransform()
    private var layerSizeWatcher: View.OnLayoutChangeListener? = null
    private var watchedLayer: View? = null
    private var resetPill: View? = null
    private var jumpTip: TextView? = null
    private var vertTipView: TextView? = null
    private var controllerShown = false
    private var controlsRoot: View? = null
    private var controlsWantVisible = true
    private var held = 0
    private var targetsExpanded = false
    private var safeTopPx = 0
    // 亮度首次覆盖前的窗口值；退出全屏或释放时据此还原。null 表示本次未覆盖过。
    private var originalBrightness: Float? = null

    private val hideControls = Runnable { fadeControlsOut() }
    private val hideJumpTip = Runnable { jumpTip?.visibility = View.GONE }
    private val hideVertTip = Runnable { vertTipView?.visibility = View.GONE }
    private val boostIconTick = object : Runnable {
        override fun run() {
            if (boostPill?.visibility != View.VISIBLE) return
            boostPhase = boostPhase xor 1
            applyBoostPhase(animate = true)
            ui.postDelayed(this, boostIconStep)
        }
    }

    fun videoLayer(pv: PlayerView): View = pv.findViewById(androidx.media3.ui.R.id.exo_content_frame) ?: pv

    fun resetTransform() {
        val pv = playerView ?: return
        xf.reset()
        val v = videoLayer(pv)
        v.animate().cancel()
        v.scaleX = 1f; v.scaleY = 1f; v.translationX = 0f; v.translationY = 0f
        v.rotation = 0f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) v.resetPivot()
        updateResetPill()
    }

    fun setAllowZoom(allow: Boolean) { allowZoom = allow }

    fun setSafeTop(px: Int) {
        if (safeTopPx == px) return
        safeTopPx = px
        (boostPill?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.topMargin = (BOOST_PILL_TOP_DP * density).toInt() + safeTopPx
            boostPill?.layoutParams = lp
        }
        (resetPill?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.topMargin = (72 * density).toInt() + safeTopPx
            resetPill?.layoutParams = lp
        }
    }

    fun startKeyboardBoost() {
        val pill = boostPill ?: return
        if (boosting || isLive() || player.currentMediaItem == null || player.isCurrentMediaItemLive) return
        boosting = true
        val speed = getBoostSpeed()
        player.setPlaybackSpeed(speed)
        showBoostPill(pill, speed)
    }

    fun stopKeyboardBoost() = resetBoost()

    fun showJumpHud(deltaMs: Long) {
        val tip = jumpTip ?: return
        val seconds = (abs(deltaMs) / 1000L).toString()
        tip.text = trParams(if (deltaMs < 0) "快退 {seconds} 秒" else "快进 {seconds} 秒", mapOf("seconds" to seconds))
        (tip.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = Gravity.CENTER_VERTICAL or if (deltaMs < 0) Gravity.START else Gravity.END
            lp.marginStart = (32 * density).toInt()
            lp.marginEnd = (32 * density).toInt()
            tip.layoutParams = lp
        }
        tip.visibility = View.VISIBLE
        ui.removeCallbacks(hideJumpTip)
        ui.postDelayed(hideJumpTip, JUMP_TIP_MS)
    }

    fun showVolumeHud(percent: Int) {
        val tip = vertTipView ?: return
        showVertTip(tip, R.drawable.video_volume, percent)
        ui.removeCallbacks(hideVertTip)
        ui.postDelayed(hideVertTip, JUMP_TIP_MS)
    }

    /** 播放状态变化时同步自动隐藏计时：暂停或结束时不自动隐藏控制层（对齐 v0.15.6）。 */
    fun onPlaybackStateUpdated() {
        if (!controllerShown) return
        if (player.isPlaying) scheduleAutoHide() else ui.removeCallbacks(hideControls)
    }

    /** 菜单与选择面板打开期间保持控制层可见，关闭后重新计时。 */
    fun holdControls(hold: Boolean) {
        held = (held + if (hold) 1 else -1).coerceAtLeast(0)
        if (held > 0) {
            ui.removeCallbacks(hideControls)
            if (!controllerShown || !controlsWantVisible) fadeControlsIn()
        } else if (controllerShown) scheduleAutoHide()
    }

    fun showControls() {
        if (controllerShown) scheduleAutoHide() else fadeControlsIn()
    }

    fun restoreBrightness() {
        val before = originalBrightness ?: return
        val lp = activity.window.attributes
        lp.screenBrightness = before
        activity.window.attributes = lp
        originalBrightness = null
    }

    fun reset() {
        resetBoost()
        onSeekScrub(false)
        ui.removeCallbacks(hideControls)
        ui.removeCallbacks(hideJumpTip)
        ui.removeCallbacks(hideVertTip)
        controlsRoot?.animate()?.cancel()
        playerView?.setControllerVisibilityListener(null as PlayerView.ControllerVisibilityListener?)
        gestureView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        gestureView = null
        boostPill = null
        boostText = null
        boostIcons = null
        resetPill?.let { (it.parent as? ViewGroup)?.removeView(it) }
        resetPill = null
        jumpTip = null
        vertTipView = null
        allowZoom = false
        xf.reset()
        layerSizeWatcher?.let { watchedLayer?.removeOnLayoutChangeListener(it) }
        layerSizeWatcher = null
        watchedLayer = null
        playerView = null
    }

    private fun scheduleAutoHide() {
        ui.removeCallbacks(hideControls)
        // 仅在实际播放期间自动隐藏控制层；暂停、结束或打开弹层时保持显示（对齐 v0.15.6）
        if (held == 0 && player.isPlaying) ui.postDelayed(hideControls, AUTO_HIDE_DELAY_MS)
    }

    private fun fadeControlsOut() {
        val pv = playerView ?: return
        if (held > 0) return
        controlsWantVisible = false
        ui.removeCallbacks(hideControls)
        val root = controlsRoot
        if (root == null || !VideoMotion.enabled) { pv.hideController(); return }
        root.animate().cancel()
        root.animate().alpha(0f).setDuration(VideoMotion.QUICK)
            .withEndAction { if (!controlsWantVisible) pv.hideController() }
            .start()
    }

    private fun fadeControlsIn() {
        val pv = playerView ?: return
        controlsWantVisible = true
        val root = controlsRoot
        val from = root?.alpha ?: 1f
        pv.showController()
        if (root != null) {
            root.animate().cancel()
            if (VideoMotion.enabled) {
                root.alpha = from.coerceIn(0f, 1f)
                root.animate().alpha(1f).setDuration(VideoMotion.STANDARD).start()
            } else root.alpha = 1f
        }
        scheduleAutoHide()
    }

    fun attach(pv: PlayerView) {
        gestureView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        playerView = pv
        resetBoost()
        onSeekScrub(false)
        player.setSeekParameters(SeekParameters.EXACT)
        pv.useController = true
        pv.controllerAutoShow = true
        pv.controllerHideOnTouch = false
        controlsRoot = pv.findViewById(R.id.video_controls_root)
        expandControlTargets(pv)
        controllerShown = pv.isControllerFullyVisible
        controlsWantVisible = controllerShown
        controlsRoot?.alpha = if (controllerShown) 1f else 0f
        // Media3 会在准备完成、暂停、播放结束等时机绕开淡入直接显示控件；可见性一变就同步透明度并重排计时。
        pv.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            controllerShown = visibility == View.VISIBLE
            controlsRoot?.alpha = if (controllerShown) 1f else 0f
            if (controllerShown) scheduleAutoHide() else ui.removeCallbacks(hideControls)
            updateResetPill()
        })
        if (controllerShown) scheduleAutoHide()

        val vid = videoLayer(pv)
        watchLayerSize(vid)

        val pill = makeBoostPill(pv)
        boostPill = pill
        val seekTip = makePill(pv, Gravity.CENTER, 0)
        val vertTip = makePill(pv, Gravity.CENTER, 0).apply {
            gravity = Gravity.CENTER_VERTICAL
            compoundDrawablePadding = (6 * density).toInt()
            compoundDrawableTintList = ColorStateList.valueOf(Color.WHITE)
        }
        vertTipView = vertTip
        jumpTip = makePill(pv, Gravity.CENTER, 0)
        val timeBar = pv.findViewById<androidx.media3.ui.DefaultTimeBar>(R.id.exo_progress)
        val positionView = pv.findViewById<TextView>(R.id.exo_position)
        // 拖动底部时间轴期间保持控制层可见，避免 3.5 秒后半途消失
        timeBar?.addListener(
            object : androidx.media3.ui.TimeBar.OnScrubListener {
                override fun onScrubStart(timeBar: androidx.media3.ui.TimeBar, position: Long) {
                    holdControls(true)
                    onSeekScrub(true)
                }
                override fun onScrubMove(timeBar: androidx.media3.ui.TimeBar, position: Long) {}
                override fun onScrubStop(timeBar: androidx.media3.ui.TimeBar, position: Long, canceled: Boolean) {
                    onSeekScrub(false)
                    holdControls(false)
                }
            }
        )

        var dragMode = DRAG_NONE
        var seekStart = 0L
        var seekTarget = 0L
        var lastSeekAt = 0L
        var seekWasPlaying = false
        var seekControlsWereVisible = false
        var brightnessStart = 0f
        var volumeStart = 0

        val gestureDet = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                seekStart = player.currentPosition
                seekTarget = seekStart
                lastSeekAt = 0L
                brightnessStart = currentWindowBrightness()
                volumeStart = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                dragMode = DRAG_NONE
                if (pv.isControllerFullyVisible) scheduleAutoHide()
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (pv.isControllerFullyVisible) fadeControlsOut() else fadeControlsIn()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val w = pv.width.coerceAtLeast(1)
                val seekable = !isLive() && player.isCurrentMediaItemSeekable && player.duration > 0
                val jumpMs = getJumpMs()
                when {
                    seekable && e.x <= w * EDGE_ZONE -> jump(-jumpMs)
                    seekable && e.x >= w * (1 - EDGE_ZONE) -> jump(jumpMs)
                    else -> onTogglePlay()
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (isLive() || player.currentMediaItem == null || player.isCurrentMediaItemLive) return
                boosting = true
                val speed = getBoostSpeed()
                player.setPlaybackSpeed(speed)
                showBoostPill(pill, speed)
                VideoMotion.longPress(pv)
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (e1 == null) return false
                val totalX = e2.x - e1.x
                val totalY = e2.y - e1.y
                // 长按倍速期间容忍手指轻微晃动（24dp 内），不误取消倍速
                if (boosting && kotlin.math.hypot(totalX.toDouble(), totalY.toDouble()) < 24 * density) {
                    return true
                }
                val canSeek = !isLive() && !(isPageHorizontally() && !isFullscreen()) &&
                    player.isCurrentMediaItemSeekable && player.duration > 0
                if (dragMode == DRAG_NONE) {
                    val horizontal = abs(totalX) >= abs(totalY)
                    if (horizontal && isPageHorizontally() && !isFullscreen()) {
                        pv.parent?.requestDisallowInterceptTouchEvent(false)
                        return false
                    }
                    // 平移只在该方向确实溢出时接管：旋转 90° 的横视频只纵向溢出，横滑仍是拖进度。
                    val lim = xf.panLimits(vid.width.toFloat(), vid.height.toFloat())
                    dragMode = when {
                        allowZoom && horizontal && lim[0] > 1f -> DRAG_PAN
                        allowZoom && !horizontal && lim[1] > 1f -> DRAG_PAN
                        horizontal && canSeek -> DRAG_SEEK
                        horizontal -> DRAG_NONE
                        e1.x < pv.width / 2f -> DRAG_BRIGHT
                        else -> DRAG_VOLUME
                    }
                    if (dragMode != DRAG_NONE && boosting) resetBoost()
                    if (dragMode == DRAG_SEEK) {
                        // 横滑拖进度时同步唤出并保持底部进度条可见，实时跟随手指更新进度，松手再精确跳转。
                        seekWasPlaying = player.playWhenReady
                        seekControlsWereVisible = controllerShown && controlsWantVisible
                        player.playWhenReady = false
                        player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                        holdControls(true)
                        onSeekScrub(true)
                    }
                }
                when (dragMode) {
                    DRAG_PAN -> {
                        xf.panBy(-dx, -dy)
                        applyTransform(vid)
                        return true
                    }
                    DRAG_SEEK -> {
                        val dur = player.duration.takeIf { it > 0 } ?: return false
                        val frac = totalX / pv.width.coerceAtLeast(1)
                        val span = dur.toFloat().coerceIn(SEEK_SPAN_MIN, SEEK_SPAN_MAX)
                        val deltaMs = (frac * abs(frac) * span).toLong()
                        seekTarget = (seekStart + deltaMs).coerceIn(0L, dur)
                        timeBar?.setDuration(dur)
                        timeBar?.setPosition(seekTarget)
                        positionView?.text = videoTime(seekTarget)
                        val now = SystemClock.uptimeMillis()
                        if (now - lastSeekAt >= SEEK_PREVIEW_MS) {
                            lastSeekAt = now
                            player.seekTo(seekTarget)
                        }
                        seekTip.text = "${videoTime(seekTarget)} / ${videoTime(dur)}"
                        seekTip.visibility = View.VISIBLE
                        return true
                    }
                    DRAG_BRIGHT -> {
                        val v = (brightnessStart - totalY / pv.height.coerceAtLeast(1)).coerceIn(0.01f, 1f)
                        setWindowBrightness(v)
                        showVertTip(vertTip, R.drawable.video_brightness, (v * 100).toInt())
                        return true
                    }
                    DRAG_VOLUME -> {
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        val v = (volumeStart + Math.round(-totalY / pv.height.coerceAtLeast(1) * max)).coerceIn(0, max)
                        // 勿扰模式下系统不允许应用改音量，会抛 SecurityException；改不动就显示真实音量。
                        val applied = runCatching {
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0); v
                        }.getOrElse { audio.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max) }
                        showVertTip(vertTip, R.drawable.video_volume, applied * 100 / max)
                        return true
                    }
                    else -> return false
                }
            }
        })

        val gv = View(activity)
        val xform = TwoFingerDetector { k, phi, ax, ay, nx, ny ->
            if (!allowZoom) return@TwoFingerDetector
            val ox = gv.left.toFloat()
            val oy = gv.top.toFloat()
            xf.step(k, phi, ax + ox, ay + oy, nx + ox, ny + oy, vid.left + vid.width / 2f, vid.top + vid.height / 2f)
            applyTransform(vid)
        }
        var twoFinger = false

        fun endSeek(commit: Boolean) {
            if (dragMode != DRAG_SEEK) return
            val finalPos = if (commit) seekTarget else seekStart
            player.setSeekParameters(SeekParameters.EXACT)
            player.seekTo(finalPos)
            timeBar?.setPosition(finalPos)
            positionView?.text = videoTime(finalPos)
            player.playWhenReady = seekWasPlaying
            onSeekScrub(false)
            holdControls(false)
            if (!seekControlsWereVisible) fadeControlsOut()
            seekTip.visibility = View.GONE
        }

        fun abortSingleFinger(ev: MotionEvent) {
            val cancel = MotionEvent.obtain(ev).also { it.action = MotionEvent.ACTION_CANCEL }
            gestureDet.onTouchEvent(cancel)
            cancel.recycle()
            if (boosting) resetBoost()
            endSeek(commit = false)
            if (dragMode == DRAG_BRIGHT || dragMode == DRAG_VOLUME) vertTip.visibility = View.GONE
            dragMode = DRAG_NONE
        }

        gv.setOnTouchListener { _, ev ->
            val action = ev.actionMasked
            // 留出系统边缘返回手势与通知栏/导航条安全死区
            if (action == MotionEvent.ACTION_DOWN) {
                val topZone = (if (isFullscreen()) TOP_DEAD_ZONE_DP else 16f) * density
                val edgeZone = 20f * density
                val bottomZone = (if (isFullscreen()) 32f else 12f) * density
                if (ev.y < topZone || (pv.height > 0 && ev.y > pv.height - bottomZone && !pv.isControllerFullyVisible) ||
                    (isFullscreen() && pv.width > 0 && (ev.x < edgeZone || ev.x > pv.width - edgeZone))) {
                    return@setOnTouchListener false
                }
            }
            if (action == MotionEvent.ACTION_DOWN && pv.isControllerFullyVisible && hitInteractive(pv, ev.rawX, ev.rawY)) {
                scheduleAutoHide()
                return@setOnTouchListener false
            }
            if (action == MotionEvent.ACTION_DOWN) {
                twoFinger = false
                // 嵌在横向翻页器中且非全屏时，不预先拦截横向滑动，交由 onScroll 判定方向
                if (!isPageHorizontally() || isFullscreen()) {
                    pv.parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            if (allowZoom) {
                // 第二指落下即整串交给双指变换，并撤销单指已开始的拖进度、亮度或音量。
                if (!twoFinger && ev.pointerCount >= 2) {
                    twoFinger = true
                    abortSingleFinger(ev)
                }
                if (twoFinger) xform.onTouchEvent(ev)
            }
            if (!twoFinger) gestureDet.onTouchEvent(ev)
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (boosting) resetBoost()
                endSeek(commit = action == MotionEvent.ACTION_UP)
                if (dragMode == DRAG_BRIGHT || dragMode == DRAG_VOLUME) vertTip.visibility = View.GONE
                dragMode = DRAG_NONE
                twoFinger = false
                xform.cancel()
                if (allowZoom) snapRotationOnRelease(vid)
                pv.parent?.requestDisallowInterceptTouchEvent(false)
            }
            true
        }
        pv.addView(gv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        gestureView = gv
        val reset = makeResetPill(pv)
        reset.setOnClickListener {
            resetTransform()
            VideoMotion.confirm(it)
        }
        resetPill = reset
    }

    private fun jump(deltaMs: Long) {
        val dur = player.duration.takeIf { it > 0 } ?: return
        player.seekTo((player.currentPosition + deltaMs).coerceIn(0L, dur))
        showJumpHud(deltaMs)
    }

    /** 长按加速复位。手势层被移除时抬手事件可能永远不到，释放与重建处都会兜底调用。 */
    private fun resetBoost() {
        if (boosting) {
            boosting = false
            player.setPlaybackSpeed(getUserSpeed())
        }
        ui.removeCallbacks(boostIconTick)
        boostPhase = 0
        boostIcons?.forEach { it.animate().cancel(); it.alpha = 1f }
        boostPill?.visibility = View.GONE
    }

    private fun expandControlTargets(pv: PlayerView) {
        val root = controlsRoot as? ViewGroup ?: return
        if (targetsExpanded) return
        targetsExpanded = true
        val ids = intArrayOf(
            R.id.video_back, R.id.video_rotate, R.id.video_more, R.id.video_previous, R.id.video_play,
            R.id.video_next, R.id.video_episodes, R.id.video_quality, R.id.video_captions, R.id.video_speed,
            R.id.video_fullscreen,
        )
        VideoTouchTargets.expand(root, 48, *ids.toList().mapNotNull { pv.findViewById<View?>(it) }.toTypedArray())
    }

    private fun hitInteractive(pv: PlayerView, x: Float, y: Float): Boolean =
        inView(pv.findViewById(R.id.video_bottom_bar), x, y) ||
            inView(pv.findViewById(R.id.video_top_bar), x, y) ||
            inView(pv.findViewById(R.id.video_back), x, y)

    private fun inView(v: View?, x: Float, y: Float): Boolean {
        if (v == null || v.visibility != View.VISIBLE || v.width == 0) return false
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val slop = 8 * density
        return x >= loc[0] - slop && x <= loc[0] + v.width + slop && y >= loc[1] - slop && y <= loc[1] + v.height + slop
    }

    private fun makePill(container: FrameLayout, gravity: Int, topMargin: Int): TextView {
        val t = TextView(activity).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            val ph = (14 * density).toInt()
            val pvd = (7 * density).toInt()
            setPadding(ph, pvd, ph, pvd)
            setBackgroundResource(R.drawable.video_pill_bg)
            visibility = View.GONE
        }
        container.addView(t, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, gravity
        ).apply { this.topMargin = topMargin })
        return t
    }

    /** 长按加速提示：两枚三角恒显、轮流明暗，加文字。 */
    private fun makeBoostPill(container: FrameLayout): LinearLayout {
        val pill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val ph = (14 * density).toInt()
            val pvd = (7 * density).toInt()
            setPadding(ph, pvd, ph, pvd)
            setBackgroundResource(R.drawable.video_pill_bg)
            visibility = View.GONE
        }
        val icons = Array(2) {
            ImageView(activity).apply {
                setImageResource(R.drawable.video_boost)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
        }
        icons.forEach { pill.addView(it, LinearLayout.LayoutParams((10 * density).toInt(), (18 * density).toInt())) }
        val label = TextView(activity).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            includeFontPadding = false
        }
        boostText = label
        pill.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { marginStart = (6 * density).toInt() })
        container.addView(pill, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = (BOOST_PILL_TOP_DP * density).toInt() })
        boostIcons = icons
        return pill
    }

    private fun makeResetPill(container: FrameLayout): LinearLayout {
        val pill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val ph = (14 * density).toInt()
            val pvd = (7 * density).toInt()
            setPadding(ph, pvd, ph, pvd)
            setBackgroundResource(R.drawable.video_pill_bg)
            isClickable = true
            contentDescription = tr("还原画面缩放与旋转")
            visibility = View.GONE
        }
        val icon = (18 * density).toInt()
        pill.addView(ImageView(activity).apply {
            setImageResource(R.drawable.video_restore)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
        }, LinearLayout.LayoutParams(icon, icon))
        pill.addView(TextView(activity).apply {
            text = tr("还原")
            setTextColor(Color.WHITE)
            textSize = 13f
            includeFontPadding = false
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { marginStart = (6 * density).toInt() })
        container.addView(pill, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = (72 * density).toInt() })
        return pill
    }

    /** 还原药丸：有缩放或旋转且控件可见时淡入，与控件同进同退。 */
    private fun updateResetPill() {
        val pill = resetPill ?: return
        val show = !xf.isIdentity() && controllerShown
        if (show && pill.visibility != View.VISIBLE) {
            pill.animate().cancel()
            pill.visibility = View.VISIBLE
            if (VideoMotion.enabled) {
                pill.alpha = 0f
                pill.animate().alpha(1f).setDuration(VideoMotion.ICON_FAST).setInterpolator(VideoMotion.EASE_OUT).start()
            } else pill.alpha = 1f
        } else if (!show && pill.visibility == View.VISIBLE) {
            pill.animate().cancel()
            if (VideoMotion.enabled) {
                pill.animate().alpha(0f).setDuration(VideoMotion.ICON_HALF).setInterpolator(VideoMotion.EASE_IN)
                    .withEndAction { pill.visibility = View.GONE }.start()
            } else pill.visibility = View.GONE
        }
    }

    private fun showBoostPill(pill: View, speed: Float) {
        val label = if (speed % 1f == 0f) speed.toInt().toString() else speed.toString()
        boostText?.text = trParams("{speed} 倍速播放中", mapOf("speed" to label))
        pill.visibility = View.VISIBLE
        pill.alpha = 1f
        boostPhase = 0
        ui.removeCallbacks(boostIconTick)
        if (VideoMotion.enabled) {
            applyBoostPhase(animate = false)
            ui.postDelayed(boostIconTick, boostIconStep)
        } else boostIcons?.forEach { it.animate().cancel(); it.alpha = 1f }
    }

    private fun applyBoostPhase(animate: Boolean) {
        boostIcons?.forEachIndexed { i, icon ->
            val bright = i == boostPhase
            val target = if (bright) 1f else BOOST_ICON_DIM
            icon.animate().cancel()
            if (animate && VideoMotion.enabled) {
                icon.animate().alpha(target).setDuration(VideoMotion.ICON_FAST)
                    .setInterpolator(if (bright) VideoMotion.EASE_OUT else VideoMotion.EASE_IN).start()
            } else icon.alpha = target
        }
    }

    private fun showVertTip(tip: TextView, iconRes: Int, percent: Int) {
        val icon = ContextCompat.getDrawable(activity, iconRes)?.apply {
            val s = (18 * density).toInt()
            setBounds(0, 0, s, s)
        }
        tip.setCompoundDrawablesRelative(icon, null, null, null)
        tip.text = "$percent%"
        tip.visibility = View.VISIBLE
    }

    private fun currentWindowBrightness(): Float {
        val b = activity.window.attributes.screenBrightness
        if (b >= 0f) return b
        return try {
            android.provider.Settings.System.getInt(activity.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f
        } catch (_: Exception) { 0.5f }
    }

    /** 只改本应用窗口亮度，不写系统设置。 */
    private fun setWindowBrightness(value: Float) {
        val lp = activity.window.attributes
        if (originalBrightness == null) originalBrightness = lp.screenBrightness
        lp.screenBrightness = value.coerceIn(0.01f, 1f)
        activity.window.attributes = lp
    }

    private fun applyTransform(v: View) {
        v.animate().cancel()
        xf.clampPan(v.width.toFloat(), v.height.toFloat())
        v.scaleX = xf.scale
        v.scaleY = xf.scale
        v.rotation = xf.rotation
        v.translationX = xf.tx
        v.translationY = xf.ty
        updateResetPill()
    }

    /** 松手时把旋转吸到 90° 的整数倍，平移随角度重新夹取。 */
    private fun snapRotationOnRelease(v: View) {
        val fromRot = v.rotation
        val toRot = xf.snapRotation()
        if (toRot == fromRot) return
        xf.clampPan(v.width.toFloat(), v.height.toFloat())
        v.animate().cancel()
        if (VideoMotion.enabled) {
            v.animate().rotation(toRot).translationX(xf.tx).translationY(xf.ty)
                .setDuration(VideoMotion.STANDARD).setInterpolator(VideoMotion.EASE_OUT).start()
        } else {
            v.rotation = toRot; v.translationX = xf.tx; v.translationY = xf.ty
        }
        updateResetPill()
    }

    /** 画框尺寸变化（转屏、视频尺寸迟到、进出全屏）时复位变换，避免按旧几何偏心。 */
    private fun watchLayerSize(v: View) {
        layerSizeWatcher?.let { watchedLayer?.removeOnLayoutChangeListener(it) }
        val l = View.OnLayoutChangeListener { view, left, top, right, bottom, oldL, oldT, oldR, oldB ->
            val resized = (right - left != oldR - oldL) || (bottom - top != oldB - oldT)
            if (resized && !xf.isIdentity()) {
                xf.reset()
                view.animate().cancel()
                view.scaleX = 1f; view.scaleY = 1f; view.rotation = 0f
                view.translationX = 0f; view.translationY = 0f
                updateResetPill()
            }
        }
        v.addOnLayoutChangeListener(l)
        layerSizeWatcher = l
        watchedLayer = v
    }

    /**
     * 双指变换检测：同时给出倍率、旋转增量和焦点位移。按 pointer id 锚定，
     * 锚定的手指抬起时只换锚、不发增量；旋转带死区，越过后扣掉死区再发，避免跳变。
     */
    private class TwoFingerDetector(
        private val onStep: (k: Float, phi: Float, ax: Float, ay: Float, nx: Float, ny: Float) -> Unit,
    ) {
        private var inProgress = false
        private var idA = -1
        private var idB = -1
        private var prevSpan = 0f
        private var prevAngle = 0f
        private var prevFx = 0f
        private var prevFy = 0f
        private var rotEngaged = false
        private var rotPending = 0f

        fun cancel() {
            inProgress = false
            idA = -1; idB = -1
            rotEngaged = false; rotPending = 0f
        }

        fun onTouchEvent(ev: MotionEvent) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> cancel()
                MotionEvent.ACTION_POINTER_DOWN -> if (!inProgress && ev.pointerCount >= 2) anchor(ev, -1, true)
                MotionEvent.ACTION_MOVE -> if (inProgress) step(ev) else if (ev.pointerCount >= 2) anchor(ev, -1, true)
                MotionEvent.ACTION_POINTER_UP -> if (inProgress) {
                    val gone = ev.getPointerId(ev.actionIndex)
                    if (gone == idA || gone == idB) anchor(ev, gone, false)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> cancel()
            }
        }

        private fun anchor(ev: MotionEvent, exclude: Int, fresh: Boolean) {
            var a = -1
            var b = -1
            for (i in 0 until ev.pointerCount) {
                val id = ev.getPointerId(i)
                if (id == exclude) continue
                if (a < 0) a = id else if (b < 0) { b = id; break }
            }
            if (a < 0 || b < 0) { cancel(); return }
            idA = a; idB = b
            inProgress = true
            if (fresh) { rotEngaged = false; rotPending = 0f }
            val ia = ev.findPointerIndex(idA)
            val ib = ev.findPointerIndex(idB)
            if (ia < 0 || ib < 0) { cancel(); return }
            prevSpan = spanOf(ev, ia, ib)
            prevAngle = angleOf(ev, ia, ib)
            prevFx = (ev.getX(ia) + ev.getX(ib)) / 2f
            prevFy = (ev.getY(ia) + ev.getY(ib)) / 2f
        }

        private fun step(ev: MotionEvent) {
            val ia = ev.findPointerIndex(idA)
            val ib = ev.findPointerIndex(idB)
            if (ia < 0 || ib < 0) { cancel(); return }
            val span = spanOf(ev, ia, ib)
            val angle = angleOf(ev, ia, ib)
            val fx = (ev.getX(ia) + ev.getX(ib)) / 2f
            val fy = (ev.getY(ia) + ev.getY(ib)) / 2f
            val k = if (prevSpan > MIN_SPAN_PX && span > MIN_SPAN_PX) span / prevSpan else 1f
            var d = angle - prevAngle
            if (d > 180f) d -= 360f else if (d < -180f) d += 360f
            val phi = if (rotEngaged) d else {
                rotPending += d
                if (abs(rotPending) > ROT_SLOP_DEG) {
                    rotEngaged = true
                    rotPending - (if (rotPending > 0f) ROT_SLOP_DEG else -ROT_SLOP_DEG)
                } else 0f
            }
            onStep(k, phi, prevFx, prevFy, fx, fy)
            prevSpan = span; prevAngle = angle; prevFx = fx; prevFy = fy
        }

        private fun spanOf(ev: MotionEvent, ia: Int, ib: Int): Float =
            kotlin.math.hypot(ev.getX(ia) - ev.getX(ib), ev.getY(ia) - ev.getY(ib))

        private fun angleOf(ev: MotionEvent, ia: Int, ib: Int): Float =
            Math.toDegrees(kotlin.math.atan2((ev.getY(ia) - ev.getY(ib)).toDouble(), (ev.getX(ia) - ev.getX(ib)).toDouble())).toFloat()
    }

    private companion object {
        const val DRAG_NONE = 0
        const val DRAG_SEEK = 1
        const val DRAG_PAN = 2
        const val DRAG_BRIGHT = 3
        const val DRAG_VOLUME = 4
        const val AUTO_HIDE_DELAY_MS = 3500L
        const val SEEK_SPAN_MIN = 60_000f
        const val SEEK_SPAN_MAX = 1_800_000f
        const val SEEK_PREVIEW_MS = 120L
        const val TOP_DEAD_ZONE_DP = 56f
        const val ROT_SLOP_DEG = 6f
        const val MIN_SPAN_PX = 12f
        const val BOOST_PILL_TOP_DP = 48f
        const val BOOST_ICON_DIM = 0.38f
        const val EDGE_ZONE = 0.2f
        const val JUMP_TIP_MS = 700L
    }
}

/**
 * 画面变换的纯状态机（缩放、旋转、平移），以画面层布局中心为心：
 * parent = C + T + R(θ)·s·(p − C)。双指的一步让上一帧焦点下的内容落到本帧焦点。
 */
internal class VideoTransform {
    var scale = 1f; private set
    var rotation = 0f; private set
    var tx = 0f; private set
    var ty = 0f; private set

    fun isIdentity() = scale == 1f && rotation == 0f && tx == 0f && ty == 0f

    fun reset() { scale = 1f; rotation = 0f; tx = 0f; ty = 0f }

    fun step(k: Float, phi: Float, ax: Float, ay: Float, nx: Float, ny: Float, cx: Float, cy: Float) {
        val newScale = (scale * k).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val kEff = if (scale > 0f) newScale / scale else 1f
        val rad = Math.toRadians(phi.toDouble())
        val ca = kotlin.math.cos(rad).toFloat() * kEff
        val sa = kotlin.math.sin(rad).toFloat() * kEff
        val ux = ax - cx - tx
        val uy = ay - cy - ty
        tx = nx - cx - (ca * ux - sa * uy)
        ty = ny - cy - (sa * ux + ca * uy)
        scale = newScale
        rotation += phi
    }

    fun panBy(dx: Float, dy: Float) { tx += dx; ty += dy }

    /** 离 90° 的整数倍不超过容差就吸过去；返回动画目标角，状态内保存一圈内的等价角。 */
    fun snapRotation(): Float {
        val target = Math.round(rotation / 90f) * 90f
        if (abs(rotation - target) > SNAP_TOL_DEG) return rotation
        rotation = target % 360f
        return target
    }

    /** 可平移半径：缩放与旋转后的外接矩形超出原画框的部分。 */
    fun panLimits(w: Float, h: Float): FloatArray {
        val rad = Math.toRadians(rotation.toDouble())
        val c = abs(kotlin.math.cos(rad)).toFloat()
        val s = abs(kotlin.math.sin(rad)).toFloat()
        val sw = w * scale
        val sh = h * scale
        return floatArrayOf(
            ((sw * c + sh * s) / 2f - w / 2f).coerceAtLeast(0f),
            ((sw * s + sh * c) / 2f - h / 2f).coerceAtLeast(0f),
        )
    }

    fun clampPan(w: Float, h: Float) {
        val lim = panLimits(w, h)
        tx = tx.coerceIn(-lim[0], lim[0])
        ty = ty.coerceIn(-lim[1], lim[1])
    }

    companion object {
        const val MIN_ZOOM = 0.4f
        const val MAX_ZOOM = 4f
        const val SNAP_TOL_DEG = 2f
    }
}
