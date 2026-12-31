@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package com.hentaipark.hentai_park

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioManager
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView

/** 点播画面：播放时保持亮屏，按下即声明整串手势，按键交给 [VideoControls]。 */
internal class VideoPlayerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : PlayerView(context, attrs, defStyleAttr) {
    var controls: VideoControls? = null
    /** 按下时通知宿主取焦点：嵌在 Compose 里的原生视图自己 requestFocus 拿不到焦点，按键要由宿主转交 [VideoControls.handleKey]。 */
    var onTouchDown: (() -> Unit)? = null
    private var screenPlayer: Player? = null
    private val screenListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) { keepScreenOn = isPlaying }
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun setPlayer(player: Player?) {
        screenPlayer?.removeListener(screenListener)
        super.setPlayer(player)
        screenPlayer = player
        keepScreenOn = player?.isPlaying == true
        player?.addListener(screenListener)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            parent?.requestDisallowInterceptTouchEvent(true)
            onTouchDown?.invoke() ?: run { if (!hasFocus()) requestFocus() }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        controls?.handleKey(event) == true || super.dispatchKeyEvent(event)
}

/**
 * 点播视频控制层：顶部标题与更多菜单，中央播放键，底部时间轴、上一集/下一集、
 * 选集、清晰度、字幕、倍速与全屏。手势见 [VideoGestures]，菜单见 [VideoMenu]。
 *
 * 播放器实例、媒体来源、进度保存与全屏布局仍由宿主负责：组件通过回调请求进出全屏、横竖屏切换、换集和换线路，
 * 宿主改变布局后调用 [setFullscreen] 同步控件形态。
 */
@SuppressLint("InflateParams")
internal class VideoControls(
    private val activity: Activity,
    private val player: ExoPlayer,
    private val tr: (String) -> String,
    private val trParams: (String, Map<String, String>) -> String,
    private val longPressSpeed: () -> Float,
    private val doubleTapSeekMs: () -> Long,
    initialColors: VideoMenuColors,
    private val live: Boolean = false,
    private val pageHorizontally: Boolean = false,
) {
    private var colors: VideoMenuColors = initialColors
    var onFullscreen: ((Boolean) -> Unit)? = null
    var onRotate: (() -> Unit)? = null
    var onEpisode: ((Int) -> Unit)? = null
    var onOpenEpisodesSheet: (() -> Unit)? = null
    var onQuality: ((Int) -> Unit)? = null
    var onSpeed: ((Float) -> Unit)? = null
    var onScrub: ((Boolean) -> Unit)? = null
    var volume: (() -> Float)? = null
    var changeVolume: ((Float) -> Unit)? = null
    var mute: (() -> Unit)? = null

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()
    private val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)

    private var userSpeed = 1f
    /** 横滑拖进度期间为 true；宿主据此跳过逐次预览跳转的进度保存。 */
    var scrubbing = false
        private set
    private var fullscreen = false
    private var title = ""
    private var episodes: List<String> = emptyList()
    private var episodeIndex = -1
    private var qualities: List<String> = emptyList()
    private var qualityIndex = -1
    private var queue: Pair<String, () -> Unit>? = null
    private var queuePrev: (() -> Unit)? = null
    private var queueNext: (() -> Unit)? = null
    private var danmakuAvailable = false
    private var danmakuOn = false
    private var danmakuToggle: (() -> Unit)? = null
    private var danmakuAreaLabel: String? = null
    private var danmakuAreaClick: (() -> Unit)? = null
    private var recordLabel: String? = null
    private var recordEnabled = true
    private var recordClick: (() -> Unit)? = null
    private var offline = false
    private var resolving = false
    private var sawInbandCue = false
    private var released = false
    private var rightKeyDownAt = 0L
    private var rightKeyBoosted = false

    private var centerPlay: ImageButton? = null
    private var loadingSpinner: android.widget.ProgressBar? = null
    private var centerShowing = false
    private var playIcon: Int? = null
    private var popup: PopupWindow? = null
    private var menu: VideoMenu? = null
    // 底栏按钮按优先级从低到高排列，空间不足时先将低优先级的收进更多菜单。
    private val collapsed = HashSet<Int>()

    private val gestures = VideoGestures(
        activity, player, audio, tr,
        trParams = trParams,
        onTogglePlay = { togglePlay() },
        onSeekScrub = { active ->
            if (scrubbing != active) {
                scrubbing = active
                updateCenterPlay()
                onScrub?.invoke(active)
            }
        },
        getUserSpeed = { userSpeed },
        getBoostSpeed = longPressSpeed,
        getJumpMs = doubleTapSeekMs,
        isFullscreen = { fullscreen },
        isLive = { live },
        isPageHorizontally = { pageHorizontally },
    )

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = updatePlayUi()
        override fun onPlaybackStateChanged(playbackState: Int) = updatePlayUi()
        override fun onTracksChanged(tracks: Tracks) = updateChips()
        override fun onCues(cueGroup: CueGroup) {
            if (!sawInbandCue && cueGroup.cues.any { it.text?.isNotEmpty() == true }) {
                sawInbandCue = true
                updateChips()
            }
            val merged = CueMerger.merge(cueGroup.cues)
            view.post { view.subtitleView?.setCues(merged) }
        }
    }

    val view: VideoPlayerView = LayoutInflater.from(activity).inflate(R.layout.video_player, null, false) as VideoPlayerView

    init {
        view.controls = this
        view.player = player
        view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        view.subtitleView?.setStyle(CaptionStyleCompat(
            Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null
        ))
        view.findViewById<DefaultTimeBar>(R.id.exo_progress)?.apply {
            setPlayedColor(Color.WHITE)
            setScrubberColor(Color.WHITE)
        }
        wireControls()
        player.addListener(listener)
        gestures.attach(view)
        addCenterPlay()
        addLoadingSpinner()
        view.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or2, ob ->
            if (r - l != or2 - ol || b - t != ob - ot) view.post { if (!released) applyChrome() }
        }
        view.findViewById<View>(R.id.video_button_row)?.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or2, _ ->
            if (r - l != or2 - ol) view.post { if (!released) updateChips() }
        }
        view.findViewById<View>(R.id.exo_duration)?.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or2, _ ->
            if (r - l != or2 - ol) view.post { if (!released) updateChips() }
        }
        applyChrome()
    }

    // ---- 宿主状态 ----

    fun setFullscreen(active: Boolean) {
        if (fullscreen == active) return
        dismissPopups()
        fullscreen = active
        gestures.setAllowZoom(active)
        gestures.resetTransform()
        if (!active) gestures.restoreBrightness()
        applyChrome()
    }

    fun setTitle(value: String) {
        if (title == value) return
        title = value
        view.findViewById<TextView>(R.id.video_title)?.text = value
    }

    fun setEpisodes(titles: List<String>, index: Int) {
        if (episodes == titles && episodeIndex == index) return
        episodes = titles
        episodeIndex = index
        updateChips()
    }

    fun setQualities(labels: List<String>, index: Int) {
        if (qualities == labels && qualityIndex == index) return
        qualities = labels
        qualityIndex = index
        updateChips()
    }

    fun setQueue(label: String?, open: (() -> Unit)?) {
        queue = if (label != null && open != null) label to open else null
    }

    fun setQueueSteps(prev: (() -> Unit)?, next: (() -> Unit)?) {
        if (queuePrev === prev && queueNext === next) return
        queuePrev = prev
        queueNext = next
        updateChips()
    }

    fun setColors(next: VideoMenuColors) {
        colors = next
        view.findViewById<DefaultTimeBar>(R.id.exo_progress)?.apply {
            setPlayedColor(Color.WHITE)
            setScrubberColor(Color.WHITE)
        }
    }

    fun setLoading(loading: Boolean) {
        if (resolving == loading) return
        resolving = loading
        loadingSpinner?.visibility = if (loading) View.VISIBLE else View.GONE
        updateCenterPlay()
    }

    fun setDanmaku(
        available: Boolean,
        enabled: Boolean,
        onToggle: (() -> Unit)?,
        areaLabel: String? = null,
        onArea: (() -> Unit)? = null,
    ) {
        danmakuAvailable = available
        danmakuOn = enabled
        danmakuToggle = onToggle
        danmakuAreaLabel = areaLabel
        danmakuAreaClick = onArea
        updateChips()
    }

    fun setRecording(label: String?, enabled: Boolean, onClick: (() -> Unit)?) {
        recordLabel = label
        recordEnabled = enabled
        recordClick = onClick
    }

    fun setOffline(value: Boolean) { offline = value }

    fun setSpeed(speed: Float) {
        val v = if (speed.isNaN() || speed <= 0f) 1f else speed.coerceIn(0.25f, 4f)
        if (v == userSpeed && (gestures.boosting || player.playbackParameters.speed == v)) return
        applyUserSpeed(v, notify = false)
    }

    fun release() {
        if (released) return
        released = true
        dismissPopups()
        gestures.restoreBrightness()
        gestures.reset()
        player.removeListener(listener)
        view.controls = null
        view.player = null
    }

    // ---- 控件 ----

    private fun wireControls() {
        view.findViewById<ImageButton>(R.id.video_play)?.setOnClickListener { togglePlay() }
        view.findViewById<ImageButton>(R.id.video_previous)?.apply {
            contentDescription = tr("上一集")
            setOnClickListener { stepEpisode(-1) }
        }
        view.findViewById<ImageButton>(R.id.video_next)?.apply {
            contentDescription = tr("下一集")
            setOnClickListener { stepEpisode(1) }
        }
        view.findViewById<TextView>(R.id.video_episodes)?.apply {
            text = tr("选集")
            isActivated = true
            setOnClickListener {
                val sheet = onOpenEpisodesSheet
                if (sheet != null) sheet() else showEpisodePicker(it)
            }
        }
        view.findViewById<TextView>(R.id.video_quality)?.apply {
            isActivated = true
            setOnClickListener { showQualityPicker(it) }
        }
        view.findViewById<TextView>(R.id.video_captions)?.apply {
            text = tr(if (live) "弹幕" else "字幕")
            setOnClickListener {
                if (live) danmakuToggle?.invoke() else toggleCaptions()
            }
        }
        view.findViewById<TextView>(R.id.video_speed)?.apply {
            text = "1.0x"
            isActivated = true
            setOnClickListener { showSpeedPicker(it) }
        }
        view.findViewById<TextView>(R.id.video_live_badge)?.apply {
            text = "●  ${tr("直播")}"
            visibility = if (live) View.VISIBLE else View.GONE
        }
        if (live) {
            view.findViewById<View>(R.id.exo_progress)?.visibility = View.GONE
            view.findViewById<View>(R.id.video_time)?.visibility = View.GONE
        }
        view.findViewById<ImageButton>(R.id.video_back)?.apply {
            contentDescription = tr("退出全屏")
            setOnClickListener { onFullscreen?.invoke(false) }
        }
        view.findViewById<ImageButton>(R.id.video_rotate)?.apply {
            contentDescription = tr("切换横竖屏")
            setOnClickListener { onRotate?.invoke() }
        }
        view.findViewById<ImageButton>(R.id.video_more)?.apply {
            contentDescription = tr("更多")
            setOnClickListener { showMenu(it) }
        }
        view.findViewById<ImageButton>(R.id.video_fullscreen)?.setOnClickListener { onFullscreen?.invoke(!fullscreen) }
        updatePlayUi()
    }

    private fun stepEpisode(offset: Int) {
        if (episodes.size > 1) {
            val target = episodeIndex + offset
            if (target in episodes.indices) onEpisode?.invoke(target)
        } else {
            if (offset < 0) queuePrev?.invoke() else queueNext?.invoke()
        }
    }

    private fun updateEpisodeButtons(multi: Boolean) {
        val hasMultiEpisodes = episodes.size > 1
        val canPrev = if (hasMultiEpisodes) episodeIndex > 0 else queuePrev != null
        val canNext = if (hasMultiEpisodes) episodeIndex in 0 until episodes.size - 1 else queueNext != null
        view.findViewById<ImageButton>(R.id.video_previous)?.apply {
            visibility = if (multi) View.VISIBLE else View.GONE
            isEnabled = canPrev
            alpha = if (isEnabled) 1f else 0.35f
        }
        view.findViewById<ImageButton>(R.id.video_next)?.apply {
            visibility = if (multi) View.VISIBLE else View.GONE
            isEnabled = canNext
            alpha = if (isEnabled) 1f else 0.35f
        }
    }

    private fun isWindowPortrait() = activity.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE

    /**
     * 竖屏全屏只保留时间轴与传输键，其余进菜单；倍速只在横屏全屏直显。
     * 之后按可用宽度从低优先级起收进菜单（倍速、字幕、选集、清晰度），窄屏和大字体下不挤掉全屏键。
     */
    private fun updateChips() {
        if (released) return
        val narrowFullscreen = fullscreen && isWindowPortrait()
        val wanted = linkedMapOf(
            R.id.video_speed to (!live && fullscreen && !narrowFullscreen),
            R.id.video_captions to ((if (live) danmakuAvailable else captionsAvailable()) && !narrowFullscreen),
            R.id.video_episodes to (!live && episodes.size > 1 && !narrowFullscreen),
            R.id.video_quality to (qualities.size > 1 && !narrowFullscreen),
        )
        view.findViewById<TextView>(R.id.video_quality)?.text = qualities.getOrNull(qualityIndex) ?: tr("清晰度")
        view.findViewById<TextView>(R.id.video_captions)?.apply {
            text = tr(if (live) "弹幕" else "字幕")
            isActivated = if (live) danmakuOn else captionsOn()
        }
        val row = view.findViewById<LinearLayout>(R.id.video_button_row) ?: return
        val available = row.width - row.paddingLeft - row.paddingRight
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        fun widthOf(v: View): Int {
            v.measure(unspecified, unspecified)
            val lp = v.layoutParams as? ViewGroup.MarginLayoutParams
            val width = lp?.width?.takeIf { it > 0 } ?: v.measuredWidth
            return width + (lp?.marginStart ?: 0) + (lp?.marginEnd ?: 0)
        }
        var fixed = 0
        var steps = 0
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i)
            if (child.id in wanted.keys) continue
            if (child.id == R.id.video_previous || child.id == R.id.video_next) {
                steps += widthOf(child)
            } else if (child.visibility != View.GONE) fixed += widthOf(child)
        }
        val hasStepNav = !live && (episodes.size > 1 || queuePrev != null || queueNext != null)
        val showSteps = hasStepNav && (available <= 0 || fixed + steps <= available)
        updateEpisodeButtons(showSteps)
        if (showSteps) fixed += steps
        val shown = wanted.filterValues { it }.keys.toMutableList()
        collapsed.clear()
        wanted.filterValues { !it }.keys.forEach { collapsed.add(it) }
        if (available > 0) {
            var total = fixed + shown.sumOf { id -> view.findViewById<View>(id)?.let(::widthOf) ?: 0 }
            while (total > available && shown.isNotEmpty()) {
                val drop = shown.removeAt(0)
                collapsed.add(drop)
                total -= view.findViewById<View>(drop)?.let(::widthOf) ?: 0
            }
        }
        for (id in wanted.keys) {
            val visibility = if (id in shown) View.VISIBLE else View.GONE
            view.findViewById<View>(id)?.let { if (it.visibility != visibility) it.visibility = visibility }
        }
    }

    // ---- 播放与暂停 ----

    private fun togglePlay() {
        if (player.isPlaying) player.pause()
        else {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
        updatePlayUi()
    }

    private fun updatePlayUi() {
        val ended = player.playbackState == Player.STATE_ENDED
        val (icon, label) = when {
            ended -> R.drawable.replay_action to "重播"
            player.isPlaying -> R.drawable.video_pause to "暂停"
            else -> R.drawable.video_play to "播放"
        }
        view.findViewById<ImageButton>(R.id.video_play)?.let { btn ->
            if (playIcon != icon) swapIcon(btn, icon, playIcon != null)
            playIcon = icon
            btn.contentDescription = tr(label)
        }
        if (ended) gestures.showControls()
        gestures.onPlaybackStateUpdated()
        updateCenterPlay()
    }

    private fun addLoadingSpinner() {
        val bar = android.widget.ProgressBar(activity).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            visibility = if (resolving) View.VISIBLE else View.GONE
        }
        val size = dp(40)
        view.addView(bar, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        loadingSpinner = bar
    }

    private fun addCenterPlay() {
        val size = dp(64)
        val btn = ImageButton(activity).apply {
            setImageResource(R.drawable.video_play)
            contentDescription = tr("播放")
            setColorFilter(Color.WHITE)
            setBackgroundResource(R.drawable.video_center_bg)
            scaleType = ImageView.ScaleType.FIT_CENTER
            val p = dp(16)
            setPadding(p, p, p, p)
            visibility = View.INVISIBLE
            alpha = 0f
            scaleX = 0.86f
            scaleY = 0.86f
            setOnClickListener { togglePlay() }
        }
        view.addView(btn, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        centerPlay = btn
        // On short inline players the center button must not intercept timeline taps.
        val bottomBar = view.findViewById<View>(R.id.video_bottom_bar)
        bottomBar?.addOnLayoutChangeListener { bar, _, _, _, _, _, _, _, _ ->
            val available = (view.height - bar.height).coerceAtLeast(0)
            val side = minOf(size, available)
            if (btn.layoutParams.width != side) {
                btn.layoutParams = btn.layoutParams.apply { width = side; height = side }
                val padding = side / 4
                btn.setPadding(padding, padding, padding, padding)
            }
            btn.translationY = minOf(0f, available - (view.height + side) / 2f)
            updateCenterPlay()
        }
        updateCenterPlay()
    }

    /** 中央播放键在暂停或播放结束时出现，结束后显示重播图标；拖进度或解析中不显示。 */
    private fun updateCenterPlay() {
        val btn = centerPlay ?: return
        val state = player.playbackState
        val ended = state == Player.STATE_ENDED
        btn.setImageResource(if (ended) R.drawable.replay_action else R.drawable.video_play)
        btn.contentDescription = tr(if (ended) "重播" else "播放")
        val show = btn.layoutParams.width >= dp(48) && !resolving && !scrubbing && !player.isPlaying && (state == Player.STATE_READY || ended)
        if (centerShowing == show && btn.visibility == (if (show) View.VISIBLE else View.INVISIBLE)) return
        centerShowing = show
        btn.animate().cancel()
        if (!VideoMotion.enabled) {
            btn.visibility = if (show) View.VISIBLE else View.INVISIBLE
            btn.alpha = if (show) 1f else 0f
            btn.scaleX = if (show) 1f else 0.86f
            btn.scaleY = btn.scaleX
            return
        }
        if (show) {
            btn.visibility = View.VISIBLE
            btn.alpha = 0f; btn.scaleX = 0.86f; btn.scaleY = 0.86f
            btn.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(VideoMotion.ICON_FAST)
                .setInterpolator(VideoMotion.EASE_OUT).start()
        } else {
            btn.animate().alpha(0f).scaleX(0.86f).scaleY(0.86f).setDuration(VideoMotion.ICON_FAST)
                .setInterpolator(VideoMotion.EASE_IN)
                .withEndAction { if (!centerShowing) btn.visibility = View.INVISIBLE }
                .start()
        }
    }

    private fun swapIcon(btn: ImageButton, iconRes: Int, animate: Boolean) {
        btn.animate().cancel()
        if (!animate || !VideoMotion.enabled) {
            btn.setImageResource(iconRes)
            btn.alpha = 1f; btn.scaleX = 1f; btn.scaleY = 1f
            return
        }
        btn.animate().alpha(0.45f).scaleX(0.82f).scaleY(0.82f).setDuration(VideoMotion.ICON_HALF)
            .setInterpolator(VideoMotion.EASE_IN)
            .withEndAction {
                btn.setImageResource(iconRes)
                btn.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(VideoMotion.ICON_FAST)
                    .setInterpolator(VideoMotion.EASE_OUT).start()
            }
            .start()
    }

    // ---- 倍速、清晰度、选集 ----

    private fun applyUserSpeed(speed: Float, notify: Boolean) {
        userSpeed = speed
        player.setPlaybackSpeed(speed)
        view.findViewById<TextView>(R.id.video_speed)?.text = "${speed}x"
        if (notify) onSpeed?.invoke(speed)
        updateChips()
    }

    private fun showSpeedPicker(anchor: View) {
        showChoices(anchor, speeds.map { "${it}x" }, speeds.indexOfFirst { it == userSpeed }) { applyUserSpeed(speeds[it], true) }
    }

    private fun showQualityPicker(anchor: View) {
        if (qualities.size < 2) return
        showChoices(anchor, qualities, qualityIndex) { if (it != qualityIndex) onQuality?.invoke(it) }
    }

    private fun showEpisodePicker(anchor: View) {
        if (episodes.size < 2) return
        showChoices(anchor, episodes, episodeIndex) { if (it != episodeIndex) onEpisode?.invoke(it) }
    }

    /** 锚定在按钮上的选择面板，当前项使用主题选中色；选项多时限高滚动。打开期间保持控制层。 */
    private fun showChoices(anchor: View, labels: List<String>, current: Int, pick: (Int) -> Unit) {
        dismissPopups()
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.video_menu_bg)
            background.setTint(colors.surface)
            val p = dp(5)
            setPadding(p, p, p, p)
        }
        labels.forEachIndexed { i, label ->
            panel.addView(TextView(activity).apply {
                text = label
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                maxWidth = dp(240)
                minWidth = dp(72)
                gravity = Gravity.CENTER
                minHeight = dp(48)
                isSelected = i == current
                if (isSelected) setBackgroundColor(colors.selection)
                setTextColor(if (isSelected) colors.onSelection else colors.textPrimary)
                setPadding(dp(20), dp(9), dp(20), dp(9))
                setOnClickListener {
                    dismissPopups()
                    pick(i)
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val maxH = (activity.resources.displayMetrics.heightPixels * 0.5f).toInt()
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) =
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST))
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(panel)
        }
        val pop = PopupWindow(scroll, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = 8 * density
        }
        scroll.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST),
        )
        gestures.holdControls(true)
        pop.setOnDismissListener {
            if (popup === pop) popup = null
            gestures.holdControls(false)
        }
        val loc = IntArray(2)
        anchor.getLocationInWindow(loc)
        if (loc[1] < activity.resources.displayMetrics.heightPixels / 2) {
            pop.showAsDropDown(anchor, 0, dp(4), Gravity.END)
        } else {
            pop.showAsDropDown(anchor, 0, -(scroll.measuredHeight + anchor.height), Gravity.CENTER_HORIZONTAL)
        }
        if (current > 0) scroll.post { panel.getChildAt(current)?.let { scroll.scrollTo(0, it.top - dp(40)) } }
        popup = pop
    }

    private fun dismissPopups() {
        popup?.dismiss(); popup = null
        menu?.dismiss(); menu = null
    }

    // ---- 更多菜单 ----

    private fun showMenu(anchor: View) {
        dismissPopups()
        val qualityCollapsed = qualities.size > 1 && R.id.video_quality in collapsed
        val episodesCollapsed = episodes.size > 1 && R.id.video_episodes in collapsed
        val drawer = VideoMenu(activity, tr, colors, VideoMenu.Actions(
            showSpeed = !live && R.id.video_speed in collapsed,
            showCaptions = !live && R.id.video_captions in collapsed,
            speeds = speeds,
            speed = { userSpeed },
            onSpeed = { applyUserSpeed(it, true) },
            quality = qualities.getOrNull(qualityIndex),
            onQuality = if (qualityCollapsed) ({ view.post { showQualityPicker(anchor) } }) else null,
            captionsAvailable = captionsAvailable(),
            captionsOn = captionsOn(),
            onCaptions = { toggleCaptions() },
            onEpisodes = if (episodesCollapsed) ({
                val sheet = onOpenEpisodesSheet
                if (sheet != null) sheet() else view.post { showEpisodePicker(anchor) }
            }) else null,
            queue = queue?.let { (label, open) -> label to { open() } },
            danmakuOn = if (danmakuAvailable) danmakuOn else null,
            onDanmakuToggle = if (danmakuAvailable) danmakuToggle else null,
            danmakuArea = if (live && danmakuAvailable && danmakuOn) danmakuAreaLabel else null,
            onDanmakuArea = if (live && danmakuAvailable && danmakuOn) danmakuAreaClick else null,
            recordLabel = if (live) recordLabel else null,
            recordEnabled = recordEnabled,
            onRecord = if (live) recordClick else null,
            infoRows = videoInfoRows(),
            onDismiss = { gestures.holdControls(false) },
        ))
        menu = drawer
        gestures.holdControls(true)
        if (fullscreen && !isWindowPortrait()) drawer.showSideDrawer(view) else drawer.showBottomSheet()
    }

    // ---- 字幕 ----

    /** 有侧载或清单声明的文字轨即可用；仅流内 CEA-608/708 时等收到非空字幕再显示开关。 */
    private fun captionsAvailable(): Boolean {
        val groups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val real = groups.any { g -> (0 until g.length).any { isRealSubtitle(g.getTrackFormat(it).sampleMimeType) } }
        return real || (groups.isNotEmpty() && sawInbandCue)
    }

    private fun captionsOn(): Boolean = !player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)

    private fun isRealSubtitle(mime: String?) = when (mime) {
        MimeTypes.TEXT_VTT, MimeTypes.APPLICATION_SUBRIP, MimeTypes.TEXT_SSA, MimeTypes.APPLICATION_TTML -> true
        else -> false
    }

    private fun toggleCaptions() {
        val off = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !off).build()
        updateChips()
    }

    // ---- 详细信息 ----

    private fun videoInfoRows(): List<Pair<String, String>> {
        val rows = ArrayList<Pair<String, String>>()
        val vf = player.videoFormat
        val vs = player.videoSize
        val w = if (vs.width > 0) vs.width else vf?.width ?: 0
        val h = if (vs.height > 0) vs.height else vf?.height ?: 0
        if (w > 0 && h > 0) {
            val fps = vf?.frameRate?.takeIf { it > 0f }?.let { " · %.0ffps".format(it) } ?: ""
            rows.add(tr("分辨率") to "$w×$h$fps")
        }
        vf?.let {
            val hdr = it.colorInfo?.colorTransfer.let { t -> t == C.COLOR_TRANSFER_ST2084 || t == C.COLOR_TRANSFER_HLG }
            rows.add(tr("动态范围") to if (hdr) "HDR" else "SDR")
        }
        vf?.let { f ->
            codecName(f.sampleMimeType, f.codecs)?.let { name ->
                val raw = f.codecs?.takeIf { c -> c.isNotBlank() && !c.equals(name, ignoreCase = true) }?.let { c -> " · $c" } ?: ""
                rows.add(tr("视频编码") to name + raw)
            }
            bitrate(f.bitrate)?.let { rows.add(tr("视频码率") to it) }
        }
        player.audioFormat?.let { f ->
            val ch = f.channelCount.takeIf { it > 0 }?.let { " · ${it}ch" } ?: ""
            val sr = f.sampleRate.takeIf { it > 0 }?.let { if (it % 1000 == 0) " · ${it / 1000}kHz" else " · %.1fkHz".format(it / 1000f) } ?: ""
            codecName(f.sampleMimeType, f.codecs)?.let { rows.add(tr("音频编码") to it + ch + sr) }
            bitrate(f.bitrate)?.let { rows.add(tr("音频码率") to it) }
        }
        player.duration.takeIf { it > 0 && it != C.TIME_UNSET }?.let { rows.add(tr("时长") to videoTime(it)) }
        val type = if (player.currentManifest is HlsManifest) "HLS" else tr("渐进式")
        rows.add(tr("类型") to if (offline) "${tr("本地视频")} · $type" else type)
        player.videoDecoderCounters?.let { dc ->
            val dropped = dc.droppedBufferCount
            rows.add(tr("丢帧") to "$dropped / ${dropped + dc.renderedOutputBufferCount}")
        }
        player.bufferedPercentage.takeIf { it in 1..100 }?.let { rows.add(tr("缓冲") to "$it%") }
        return rows
    }

    private fun bitrate(bps: Int): String? = when {
        bps <= 0 -> null
        bps >= 1_000_000 -> "%.1f Mbps".format(bps / 1_000_000f)
        else -> "${bps / 1000} Kbps"
    }

    private fun codecName(mime: String?, codecs: String?): String? {
        val m = mime ?: return codecs
        return when {
            m.contains("av01") -> "AV1"
            m.contains("hevc") || m.contains("h265") -> "H.265"
            m.contains("avc") || m.contains("h264") -> "H.264"
            m.contains("vp9") -> "VP9"
            m.contains("vp8") -> "VP8"
            m.contains("mp4a") || m.contains("aac") -> "AAC"
            m.contains("opus") -> "Opus"
            m.contains("vorbis") -> "Vorbis"
            m.contains("ac3") || m.contains("ac-3") || m.contains("eac3") || m.contains("ec-3") -> "Dolby"
            m.contains("mpeg") -> "MP3"
            else -> m.substringAfter('/').uppercase(java.util.Locale.ROOT)
        }
    }

    // ---- 全屏形态 ----

    /**
     * 内联：右上只有更多；全屏：左上返回与标题、右上横竖屏切换与更多，四周留更大边距并避开刘海。
     * 竖屏全屏宿主已避开导航栏，这里只补顶部状态栏占位与刘海；横屏全屏补两侧刘海。
     */
    private fun applyChrome() {
        val portrait = isWindowPortrait()
        val insets = ViewCompat.getRootWindowInsets(view)
        val cutout = insets?.getInsets(WindowInsetsCompat.Type.displayCutout())
        val bars = insets?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars())
        val safeTop = if (fullscreen && portrait) maxOf(bars?.top ?: 0, cutout?.top ?: 0) else 0
        gestures.setSafeTop(safeTop)
        val safeStart = if (fullscreen && !portrait) maxOf(cutout?.left ?: 0, cutout?.right ?: 0) else 0
        val side = if (!fullscreen) dp(8) else if (portrait) dp(12) else maxOf(dp(28), safeStart + dp(8))
        val top = if (!fullscreen) 0 else if (portrait) dp(2) else dp(10)

        view.findViewById<View>(R.id.video_scrim_top)?.let { sc ->
            sc.setBackgroundResource(if (fullscreen) R.drawable.video_scrim_top_full else R.drawable.video_scrim_top)
            sc.layoutParams = (sc.layoutParams as FrameLayout.LayoutParams).apply {
                height = if (fullscreen) dp(110) + safeTop else dp(56)
            }
        }
        view.findViewById<ImageButton>(R.id.video_back)?.let { btn ->
            btn.visibility = if (fullscreen) View.VISIBLE else View.GONE
            btn.layoutParams = (btn.layoutParams as FrameLayout.LayoutParams).apply {
                width = dp(50); height = dp(50)
                marginStart = side; topMargin = top + safeTop
            }
        }
        view.findViewById<TextView>(R.id.video_title)?.let { tv ->
            tv.visibility = if (fullscreen && title.isNotBlank()) View.VISIBLE else View.GONE
            tv.text = title
            tv.layoutParams = (tv.layoutParams as FrameLayout.LayoutParams).apply {
                height = dp(50)
                marginStart = side + dp(56)
                topMargin = top + safeTop
                marginEnd = dp(120) + if (portrait) 0 else side
            }
        }
        view.findViewById<ImageButton>(R.id.video_rotate)?.apply {
            visibility = if (onRotate != null) View.VISIBLE else View.GONE
            contentDescription = tr(if (fullscreen && !portrait) "竖屏展开" else "横屏播放")
        }
        view.findViewById<LinearLayout>(R.id.video_top_bar)?.let { bar ->
            if (fullscreen) bar.setPadding(dp(10), top + dp(4) + safeTop, if (portrait) dp(16) else side + dp(8), dp(8))
            else bar.setPadding(0, dp(4), dp(10), 0)
            gaps(bar, if (fullscreen) dp(12) else dp(6), 1)
        }
        view.findViewById<LinearLayout>(R.id.video_bottom_bar)?.let {
            if (fullscreen) it.setPadding(side, 0, side, dp(16)) else it.setPadding(dp(8), 0, dp(8), dp(4))
        }
        view.findViewById<LinearLayout>(R.id.video_button_row)?.let { gaps(it, if (fullscreen) dp(14) else dp(6), 2) }
        view.findViewById<ImageButton>(R.id.video_fullscreen)?.apply {
            setImageResource(if (fullscreen) R.drawable.video_fullscreen_exit else R.drawable.video_fullscreen)
            contentDescription = tr(if (fullscreen) "退出全屏" else "全屏")
        }
        updateChips()
    }

    private fun gaps(group: ViewGroup, gap: Int, from: Int) {
        for (i in from until group.childCount) {
            val c = group.getChildAt(i)
            (c.layoutParams as? LinearLayout.LayoutParams)?.let { if (it.marginStart != gap) { it.marginStart = gap; c.layoutParams = it } }
        }
    }

    // ---- 键盘 ----

    /**
     * 外接键盘：空格或 K 播放/暂停，左右键跳转 10 秒，上下键调整 5% 音量，M 静音，F 全屏，Esc 退出全屏。
     * 带修饰键的组合键不处理；播放、静音与全屏切换忽略长按重复。
     */
    fun handleKey(event: KeyEvent): Boolean {
        if (released || !event.hasNoModifiers()) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        val up = event.action == KeyEvent.ACTION_UP
        val first = down && event.repeatCount == 0
        when (event.keyCode) {
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_K -> { if (first) { togglePlay(); gestures.showControls() } }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (live || !player.isCurrentMediaItemSeekable || player.duration <= 0) return false
                if (down) {
                    player.seekTo((player.currentPosition - 10_000L).coerceIn(0L, player.duration))
                    gestures.showJumpHud(-10_000L)
                    gestures.showControls()
                }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (live || !player.isCurrentMediaItemSeekable || player.duration <= 0) return false
                if (first) {
                    rightKeyDownAt = android.os.SystemClock.uptimeMillis()
                    rightKeyBoosted = false
                } else if (down && !rightKeyBoosted && android.os.SystemClock.uptimeMillis() - rightKeyDownAt >= 300L) {
                    rightKeyBoosted = true
                    gestures.startKeyboardBoost()
                } else if (up) {
                    if (rightKeyBoosted) {
                        rightKeyBoosted = false
                        gestures.stopKeyboardBoost()
                    } else {
                        player.seekTo((player.currentPosition + 10_000L).coerceIn(0L, player.duration))
                        gestures.showJumpHud(10_000L)
                        gestures.showControls()
                    }
                }
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                val read = volume ?: return false
                val write = changeVolume ?: return false
                if (down) {
                    val target = (read() + if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) 0.05f else -0.05f).coerceIn(0f, 1f)
                    write(target)
                    gestures.showVolumeHud((read() * 100f).toInt())
                    gestures.showControls()
                }
            }
            KeyEvent.KEYCODE_M -> {
                if (first) {
                    mute?.invoke()
                    volume?.let { gestures.showVolumeHud((it() * 100f).toInt()) }
                    gestures.showControls()
                }
            }
            KeyEvent.KEYCODE_F -> { if (first) onFullscreen?.invoke(!fullscreen) }
            KeyEvent.KEYCODE_ESCAPE -> {
                if (!fullscreen) return false
                if (first) onFullscreen?.invoke(false)
            }
            else -> return false
        }
        return true
    }
}

/**
 * 同一位置的多条文本字幕合并为一条多行字幕，新字幕在上；显式定位不同的字幕和图形字幕保持原样。
 * SubtitleView 不做堆叠避让，不合并会叠成一团。
 */
internal object CueMerger {
    fun merge(cues: List<Cue>): List<Cue> {
        if (cues.size < 2) return cues
        val out = ArrayList<Cue>(cues.size)
        val groups = LinkedHashMap<String, MutableList<Cue>>()
        for (c in cues) {
            if (c.text == null) out.add(c)
            else groups.getOrPut("${c.line}|${c.lineType}|${c.lineAnchor}|${c.position}|${c.positionAnchor}|${c.textAlignment}|${c.verticalType}") { ArrayList() }.add(c)
        }
        for (g in groups.values) {
            if (g.size == 1) { out.add(g[0]); continue }
            val texts = g.asReversed().map { it.text!! }
            val joined: CharSequence = if (texts.all { it is String }) texts.joinToString("\n")
            else SpannableStringBuilder().apply { texts.forEachIndexed { i, t -> if (i > 0) append('\n'); append(t) } }
            out.add(g[0].buildUpon().setText(joined).build())
        }
        return out
    }
}
