package com.hentaipark.hentai_park

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

/**
 * Direct Compose port of v0.15.6 `LiveRecordingButton` (`lib/ui/video/live_recording_button.dart`).
 * Renders compact icon button (`record_action` -> red `stop_circle`), disables while stopping,
 * and shows toast on start/failure.
 */
@Composable
internal fun CaptureButton(
    source: String,
    work: String,
    title: String,
    prefs: ReaderPreferences,
    tint: Color? = null,
) {
    val context = LocalContext.current
    val running by LiveCaptureService.busy.collectAsState()
    val failures by LiveCaptureService.failures.collectAsState()
    val active = source to work in running
    var stopping by remember(source, work) { mutableStateOf(false) }
    LaunchedEffect(active) { if (!active) stopping = false }
    LaunchedEffect(source to work in failures) {
        if (source to work in failures) {
            showParkToast(context, prefs.tr("录制失败，已保存已有内容"))
        }
    }
    IconButton(
        enabled = !stopping,
        onClick = {
            if (active) {
                stopping = true
                LiveCaptureService.stop(context, source, work)
            } else {
                LiveCaptureService.start(context, source, work, title, prefs.tr("正在录制"))
                showParkToast(context, prefs.tr("已开始录制，可在下载页管理"))
            }
        },
    ) {
        Icon(
            painterResource(if (active) R.drawable.stop_circle else R.drawable.record_action),
            contentDescription = prefs.tr(if (active) "停止录制" else "开始录制"),
            tint = if (active) MaterialTheme.colorScheme.error else tint ?: LocalContentColor.current,
        )
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun LivePlayer(
    source: String,
    work: String,
    title: String,
    manifest: JSONObject,
    prefs: ReaderPreferences,
    back: (() -> Unit)? = null,
) {
    val context = LocalContext.current.applicationContext
    val activity = LocalContext.current.activity()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appLocked = LocalAppLocked.current
    val windowFocusCount = LocalWindowFocusCount.current
    val configuration = LocalConfiguration.current
    val scope = rememberCoroutineScope()

    val player = remember(source, work) { createParkPlayer(context) }
    var failed by remember { mutableStateOf(false) }
    var original by remember(source, work) { mutableStateOf<PlaybackConfirmation?>(null) }
    DisposableEffect(original) {
        val ticket = original
        onDispose { ticket?.session?.close() }
    }
    var problem by remember(source, work) { mutableStateOf<SourceFailure?>(null) }
    var activeRoute by remember(source, work) { mutableStateOf<PlaybackSession?>(null) }
    var ready by remember { mutableStateOf(false) }
    var wanted by rememberSaveable { mutableStateOf(true) }
    var retry by remember { mutableIntStateOf(0) }
    var lines by remember { mutableStateOf(emptyList<VideoLine>()) }
    var line by rememberSaveable { mutableIntStateOf(-1) }
    // 弹幕默认开启（对齐 v0.15.6 `_chatEnabled = true`）
    var chat by rememberSaveable { mutableStateOf(true) }
    var choosingArea by remember { mutableStateOf(false) }
    var translation by rememberSaveable { mutableStateOf(PageTranslation.Default) }
    var displayMode by rememberSaveable(source, work) { mutableStateOf(VideoDisplay.Inline) }
    val barMemory = remember(source, work) { SystemBarMemory() }

    val hasChat = manifest.optJSONObject("capabilities")?.optBoolean("liveChat") == true
    val vpnHint = manifest.optJSONObject("network")?.optBoolean("vpnHint") == true
    val fullscreen = displayMode != VideoDisplay.Inline
    val multiWindow = remember(activity, configuration) { activity?.isInMultiWindowMode == true }

    val runningRecordings by LiveCaptureService.busy.collectAsState()
    val recordingActive = source to work in runningRecordings
    var recordingStopping by remember(source, work) { mutableStateOf(false) }
    LaunchedEffect(recordingActive) { if (!recordingActive) recordingStopping = false }

    val audio = remember(context) { context.getSystemService(AudioManager::class.java) }
    val stream = AudioManager.STREAM_MUSIC
    fun streamVolume() = audio.getStreamVolume(stream).toFloat() / audio.getStreamMaxVolume(stream).coerceAtLeast(1)
    var unmutedVolume by rememberSaveable { mutableFloatStateOf(1f) }
    fun changeVolume(level: Float) {
        val max = audio.getStreamMaxVolume(stream)
        runCatching { audio.setStreamVolume(stream, Math.round(level.coerceIn(0f, 1f) * max), 0) }
    }
    fun mute() {
        val actual = streamVolume()
        if (actual > 0) { unmutedVolume = actual; changeVolume(0f) } else changeVolume(unmutedVolume)
    }

    val leave: () -> Unit = {
        if (fullscreen) displayMode = VideoDisplay.Inline
        else back?.invoke()
    }
    BackHandler(enabled = fullscreen || back != null, onBack = leave)

    // System bars & orientation for live fullscreen (exact parity with VOD fullscreen)
    DisposableEffect(activity, displayMode, multiWindow, windowFocusCount) {
        if (!fullscreen || activity == null) {
            barMemory.recorded = false
            return@DisposableEffect onDispose {}
        }
        val window = activity.window
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val portrait = displayMode == VideoDisplay.Portrait
        val barTypes = if (portrait) WindowInsetsCompat.Type.statusBars() else WindowInsetsCompat.Type.systemBars()
        val insets = ViewCompat.getRootWindowInsets(window.decorView)
        val status = WindowInsetsCompat.Type.statusBars()
        val nav = WindowInsetsCompat.Type.navigationBars()
        if (!barMemory.recorded) {
            barMemory.status = insets?.isVisible(status) != false
            barMemory.navigation = insets?.isVisible(nav) != false
            barMemory.recorded = true
        }
        val behavior = bars.systemBarsBehavior
        val prevLightNav = bars.isAppearanceLightNavigationBars
        val orientation = activity.requestedOrientation
        if (!multiWindow) {
            activity.requestedOrientation = if (portrait) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.isAppearanceLightNavigationBars = false
        bars.hide(barTypes)
        onDispose {
            if (!multiWindow) activity.requestedOrientation = orientation
            bars.systemBarsBehavior = behavior
            bars.isAppearanceLightNavigationBars = prevLightNav
            if (barMemory.status) bars.show(status)
            if (barMemory.navigation) bars.show(nav)
        }
    }

    DisposableEffect(player, lifecycle, source, work) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    if (player.currentMediaItem != null) wanted = player.playWhenReady
                    player.pause()
                }
                Lifecycle.Event.ON_START -> {
                    if (player.currentMediaItem != null && !appLocked) player.playWhenReady = wanted
                }
                else -> Unit
            }
        }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_READY) ready = true }
            override fun onPlayerError(error: PlaybackException) { problem = streamFailure(activeRoute); failed = true }
        }
        player.addListener(listener)
        lifecycle.addObserver(observer)
        onDispose {
            player.removeListener(listener)
            lifecycle.removeObserver(observer)
            player.release()
        }
    }

    LaunchedEffect(appLocked) {
        if (appLocked) player.pause()
        else if (player.currentMediaItem != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            player.playWhenReady = wanted
        }
    }

    LaunchedEffect(source, work, retry, line) {
        var route: PlaybackSession? = null
        val request = Request()
        val cancel = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { request.cancel() } }
        try {
            original = null; problem = null; failed = false; ready = false
            val (choices, address) = withContext(Dispatchers.IO) {
                AndroidSources.get(context).videoLines(source, work, "_", request).use { media ->
                    val choices = media.options()
                    require(choices.isNotEmpty())
                    val startIdx = line.takeIf { it in choices.indices }
                        ?: choices.indexOfFirst { it.preferred }.coerceAtLeast(0)
                    // 优先尝试目标线路，失败自动回退其他候选线路
                    val order = listOf(startIdx) + choices.indices.filter { it != startIdx }
                    var lastErr: Exception? = null
                    for (candidate in order) {
                        try {
                            route = media.play(candidate, request)
                            line = candidate
                            return@use choices to requireNotNull(route).localUrl()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            lastErr = e
                        }
                    }
                    throw lastErr ?: IllegalStateException()
                }
            }
            player.awaitVideoSurface()
            activeRoute = route
            lines = choices
            player.setMediaItem(MediaItem.fromUri(address))
            player.prepare()
            player.playWhenReady = wanted && !appLocked
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is SourceFailure.ConfirmationRequired) original = request.takePlaybackConfirmation()
            problem = e as? SourceFailure
            failed = true
        } finally {
            if (activeRoute === route) activeRoute = null
            request.cancel()
            withContext(NonCancellable + Dispatchers.IO) {
                cancel.cancelAndJoin()
                route?.revoke()
                route?.close()
                request.close()
            }
        }
    }

    val playerBounds = when (displayMode) {
        VideoDisplay.Inline -> Modifier.fillMaxSize().systemBarsPadding()
        VideoDisplay.Portrait -> Modifier.fillMaxSize().background(Color.Black).navigationBarsPadding()
        VideoDisplay.Landscape -> Modifier.fillMaxSize().background(Color.Black)
    }

    val scheme = MaterialTheme.colorScheme
    val menuColors = remember(scheme) {
        VideoMenuColors(
            surface = scheme.surfaceContainerHigh.toArgb(),
            textPrimary = scheme.onSurface.toArgb(),
            textSecondary = scheme.onSurfaceVariant.toArgb(),
            textHint = scheme.onSurfaceVariant.copy(alpha = 0.6f).toArgb(),
            divider = scheme.outlineVariant.toArgb(),
            accent = scheme.primary.toArgb(),
            selection = scheme.secondaryContainer.toArgb(),
            onSelection = scheme.onSecondaryContainer.toArgb(),
        )
    }
    val qualityLabels = remember(lines) { lines.map { it.label } }
    val hostActivity = requireNotNull(activity)
    val keyTarget = remember { java.util.concurrent.atomic.AtomicReference<VideoControls?>() }

    Column(playerBounds) {
        if (!fullscreen) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (back != null) ParkBackButton(prefs, onClick = back)
                else Spacer(Modifier.width(ParkGap.page))
                ParkBarTitle(prefs.tr("播放"))
                PageTranslationAction(prefs, translation, true) { translation = it }
                CaptureButton(source, work, title, prefs)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val stageHeight = minOf(maxWidth * 9 / 16, maxHeight * 0.60f)
            Column(Modifier.fillMaxSize()) {
                Box(
                    (if (fullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(stageHeight))
                        .background(Color.Black)
                        .onKeyEvent { keyTarget.get()?.handleKey(it.nativeKeyEvent) == true }
                ) {
                    if (failed) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            SourceRetry(source, prefs, problem, "媒体播放失败", original) { retry++ }
                        }
                    } else {
                        AndroidView(
                            factory = { _ ->
                                VideoControls(
                                    hostActivity, player,
                                    { prefs.tr(it) },
                                    { k, p -> prefs.tr(k, p) },
                                    { prefs.videoLongPressSpeed.toFloat() },
                                    { prefs.videoDoubleTapSeekSeconds * 1000L },
                                    menuColors,
                                    live = true,
                                ).apply {
                                    onFullscreen = { expanded ->
                                        val size = player.videoSize
                                        displayMode = when {
                                            !expanded -> VideoDisplay.Inline
                                            size.width > 0 && size.width * size.pixelWidthHeightRatio < size.height -> VideoDisplay.Portrait
                                            else -> VideoDisplay.Landscape
                                        }
                                    }
                                    onRotate = {
                                        displayMode = if (hostActivity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                                            VideoDisplay.Portrait else VideoDisplay.Landscape
                                    }
                                    onQuality = { index -> line = index }
                                    this.volume = ::streamVolume
                                    this.changeVolume = ::changeVolume
                                    this.mute = ::mute
                                    keyTarget.set(this)
                                }.view
                            },
                            update = { view ->
                                view.controls?.apply {
                                    setColors(menuColors)
                                    setTitle(title)
                                    setQualities(qualityLabels, line)
                                    setLoading(!ready && !failed)
                                    setFullscreen(fullscreen)
                                    setDanmaku(
                                        available = hasChat,
                                        enabled = chat,
                                        onToggle = { chat = !chat },
                                        areaLabel = prefs.tr(danmakuAreaNames[prefs.danmakuArea] ?: "上半屏"),
                                        onArea = { choosingArea = true },
                                    )
                                    setRecording(
                                        label = prefs.tr(if (recordingActive) "停止录制" else "开始录制"),
                                        enabled = !recordingStopping,
                                        onClick = {
                                            if (recordingActive) {
                                                recordingStopping = true
                                                LiveCaptureService.stop(context, source, work)
                                            } else {
                                                LiveCaptureService.start(context, source, work, title, prefs.tr("正在录制"))
                                                showParkToast(context, prefs.tr("已开始录制，可在下载页管理"))
                                            }
                                        },
                                    )
                                }
                            },
                            onRelease = {
                                keyTarget.set(null)
                                it.controls?.release()
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                        if (chat && hasChat) {
                            LiveChat(
                                source = source,
                                work = work,
                                prefs = prefs,
                                translateMessages = translation.enabled(prefs),
                                vpnHint = vpnHint,
                            )
                        }
                    }
                }
                if (!fullscreen) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState())
                            .padding(ParkGap.page),
                        verticalArrangement = Arrangement.spacedBy(ParkGap.m),
                    ) {
                        RemoteText(
                            original = title,
                            active = translation.enabled(prefs),
                            prefs = prefs,
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontFamily = FontFamily.Serif,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            selectable = true,
                        )
                        if (hasChat) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                            ) {
                                ReaderSelectionChip(
                                    label = prefs.tr(if (chat) "关闭弹幕" else "开启弹幕"),
                                    selected = chat,
                                    onClick = { chat = !chat },
                                )
                                if (chat) ChatArea(prefs)
                            }
                        }
                    }
                }
            }
        }
    }

    if (choosingArea) {
        AdaptiveSheet(onDismiss = { choosingArea = false }, prefs = prefs, maxHeightFraction = 0.5f) {
            Text(
                prefs.tr("弹幕显示区域"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.m),
            )
            danmakuAreaNames.forEach { (key, label) ->
                val selected = prefs.danmakuArea == key
                ListItem(
                    colors = ListItemDefaults.colors(
                        containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                        headlineColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                    ),
                    headlineContent = { Text(prefs.tr(label)) },
                    modifier = Modifier.clickable {
                        choosingArea = false
                        scope.launch { runCatching { prefs.saveDanmakuArea(key) } }
                    },
                )
            }
            Spacer(Modifier.height(ParkGap.s))
        }
    }
}

@Composable
internal fun rememberRecordings(store: ProgressStore, enabled: Boolean, revision: Int): State<Result<List<JSONObject>>?> {
    val running by LiveCaptureService.busy.collectAsState()
    return produceState<Result<List<JSONObject>>?>(null, store, enabled, running to revision) {
        if (!enabled) return@produceState
        do {
            value = try { Result.success(withContext(Dispatchers.IO) { JSONArray(store.liveRecordings()).objects() }) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
            if (running.isNotEmpty()) delay(900)
        } while (running.isNotEmpty())
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun RecordingLibrary(
    store: ProgressStore,
    prefs: ReaderPreferences,
    initialId: String? = null,
    initialVolume: Int = 0,
    back: () -> Unit,
) {
    var retry by remember { mutableIntStateOf(0) }
    var selected by rememberSaveable { mutableStateOf(initialId) }
    var volume by rememberSaveable { mutableIntStateOf(initialVolume) }
    val data by rememberRecordings(store, selected == null, retry)
    fun up() { if (selected != null && initialId == null) selected = null else back() }
    BackHandler(onBack = ::up)

    if (selected != null) {
        var file by remember(selected, volume) { mutableStateOf<BundleFile?>(null) }
        var loadError by remember(selected, volume) { mutableStateOf(false) }
        LaunchedEffect(selected, volume, retry) {
            try {
                file = withContext(Dispatchers.IO) { store.recordingVolume(requireNotNull(selected), volume.toUInt()) }
                loadError = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                loadError = true
            }
        }
        val asset = file
        if (loadError) {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    ParkBackButton(prefs, onClick = ::up)
                    ParkBarTitle(prefs.tr("录制分卷"))
                }
                Failure("无法读取录制文件", prefs::tr) { retry++ }
            }
        } else if (asset != null) {
            OfflineVideoPlayer(
                asset = asset,
                title = "${prefs.tr("录制分卷")} ${volume + 1}",
                prefs = prefs,
                back = ::up,
            )
        } else {
            Box(Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
        return
    }

    Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ParkBackButton(prefs, onClick = ::up)
            ParkBarTitle(prefs.tr("录制分卷"))
        }
        if (data?.isFailure == true) Failure("无法读取录制文件", prefs::tr) { retry++ }
        LazyColumn {
            items(data?.getOrNull().orEmpty(), key = { it.getString("id") }) { row ->
                RecordingEntry(store, prefs, row, { retry++ }) { id, part -> volume = part; selected = id }
            }
        }
    }
}

/**
 * Full-featured offline video player reusing `VideoControls` + `VideoGestures` + fullscreen/rotation/speed
 * for recorded live volumes and offline bundle videos (replaces bare `offline_player.xml`).
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun OfflineVideoPlayer(
    asset: BundleFile,
    title: String,
    prefs: ReaderPreferences,
    back: () -> Unit,
    pageHorizontally: Boolean = false,
) {
    val context = LocalContext.current.applicationContext
    val activity = LocalContext.current.activity()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appLocked = LocalAppLocked.current
    val windowFocusCount = LocalWindowFocusCount.current
    val configuration = LocalConfiguration.current
    val multiWindow = remember(activity, configuration) { activity?.isInMultiWindowMode == true }

    var displayMode by rememberSaveable(asset.path) { mutableStateOf(if (pageHorizontally) VideoDisplay.Inline else VideoDisplay.Inline) }
    val barMemory = remember { SystemBarMemory() }
    val fullscreen = displayMode != VideoDisplay.Inline
    var speed by rememberSaveable(asset.path) { mutableFloatStateOf(1f) }
    var failed by remember(asset.path) { mutableStateOf(false) }
    var attempt by remember(asset.path) { mutableIntStateOf(0) }
    var wanted by remember { mutableStateOf(true) }

    val player = remember(asset.path, attempt) {
        createParkPlayer(context).apply {
            setMediaSource(offlineMediaSource(context, asset))
            prepare()
            playWhenReady = wanted && !appLocked
        }
    }
    val audio = remember(context) { context.getSystemService(AudioManager::class.java) }
    val stream = AudioManager.STREAM_MUSIC
    fun streamVolume() = audio.getStreamVolume(stream).toFloat() / audio.getStreamMaxVolume(stream).coerceAtLeast(1)
    var unmutedVolume by remember { mutableFloatStateOf(1f) }
    fun changeVolume(level: Float) {
        val max = audio.getStreamMaxVolume(stream)
        runCatching { audio.setStreamVolume(stream, Math.round(level.coerceIn(0f, 1f) * max), 0) }
    }
    fun mute() {
        val actual = streamVolume()
        if (actual > 0) { unmutedVolume = actual; changeVolume(0f) } else changeVolume(unmutedVolume)
    }

    BackHandler(enabled = fullscreen) { displayMode = VideoDisplay.Inline }

    DisposableEffect(activity, displayMode, multiWindow, windowFocusCount) {
        if (!fullscreen || activity == null) {
            barMemory.recorded = false
            return@DisposableEffect onDispose {}
        }
        val window = activity.window
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val portrait = displayMode == VideoDisplay.Portrait
        val barTypes = if (portrait) WindowInsetsCompat.Type.statusBars() else WindowInsetsCompat.Type.systemBars()
        val insets = ViewCompat.getRootWindowInsets(window.decorView)
        val status = WindowInsetsCompat.Type.statusBars()
        val nav = WindowInsetsCompat.Type.navigationBars()
        if (!barMemory.recorded) {
            barMemory.status = insets?.isVisible(status) != false
            barMemory.navigation = insets?.isVisible(nav) != false
            barMemory.recorded = true
        }
        val behavior = bars.systemBarsBehavior
        val prevLightNav = bars.isAppearanceLightNavigationBars
        val orientation = activity.requestedOrientation
        if (!multiWindow) {
            activity.requestedOrientation = if (portrait) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.isAppearanceLightNavigationBars = false
        bars.hide(barTypes)
        onDispose {
            if (!multiWindow) activity.requestedOrientation = orientation
            bars.systemBarsBehavior = behavior
            bars.isAppearanceLightNavigationBars = prevLightNav
            if (barMemory.status) bars.show(status)
            if (barMemory.navigation) bars.show(nav)
        }
    }

    DisposableEffect(player, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> { wanted = player.playWhenReady; player.pause() }
                Lifecycle.Event.ON_START -> if (!appLocked) player.playWhenReady = wanted
                else -> Unit
            }
        }
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { failed = true }
        }
        player.addListener(listener)
        lifecycle.addObserver(observer)
        onDispose {
            player.removeListener(listener)
            lifecycle.removeObserver(observer)
            player.release()
        }
    }

    LaunchedEffect(appLocked) {
        if (appLocked) player.pause()
        else if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) player.playWhenReady = wanted
    }

    val scheme = MaterialTheme.colorScheme
    val menuColors = remember(scheme) {
        VideoMenuColors(
            surface = scheme.surfaceContainerHigh.toArgb(),
            textPrimary = scheme.onSurface.toArgb(),
            textSecondary = scheme.onSurfaceVariant.toArgb(),
            textHint = scheme.onSurfaceVariant.copy(alpha = 0.6f).toArgb(),
            divider = scheme.outlineVariant.toArgb(),
            accent = scheme.primary.toArgb(),
            selection = scheme.secondaryContainer.toArgb(),
            onSelection = scheme.onSecondaryContainer.toArgb(),
        )
    }
    val hostActivity = requireNotNull(activity)

    val containerModifier = when {
        fullscreen -> Modifier.fillMaxSize().background(Color.Black)
            .then(if (displayMode == VideoDisplay.Portrait) Modifier.navigationBarsPadding() else Modifier)
        pageHorizontally -> Modifier.fillMaxSize().background(Color.Black)
        else -> Modifier.fillMaxSize().systemBarsPadding()
    }

    Column(containerModifier) {
        if (!fullscreen && !pageHorizontally) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                ParkBackButton(prefs, onClick = back)
                ParkBarTitle(title)
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (failed) {
                Failure("媒体播放失败", prefs::tr) { failed = false; attempt++ }
            } else {
                AndroidView(
                    factory = { _ ->
                        VideoControls(
                            hostActivity, player,
                            { prefs.tr(it) },
                            { k, p -> prefs.tr(k, p) },
                            { prefs.videoLongPressSpeed.toFloat() },
                            { prefs.videoDoubleTapSeekSeconds * 1000L },
                            menuColors,
                            pageHorizontally = pageHorizontally,
                        ).apply {
                            onFullscreen = { expanded ->
                                val size = player.videoSize
                                displayMode = when {
                                    !expanded -> VideoDisplay.Inline
                                    size.width > 0 && size.width * size.pixelWidthHeightRatio < size.height -> VideoDisplay.Portrait
                                    else -> VideoDisplay.Landscape
                                }
                            }
                            onRotate = {
                                displayMode = if (hostActivity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                                    VideoDisplay.Portrait else VideoDisplay.Landscape
                            }
                            onSpeed = { speed = it }
                            this.volume = ::streamVolume
                            this.changeVolume = ::changeVolume
                            this.mute = ::mute
                            setOffline(true)
                        }.view
                    },
                    update = { view ->
                        view.controls?.apply {
                            setColors(menuColors)
                            setTitle(title)
                            setSpeed(speed)
                            setFullscreen(fullscreen)
                        }
                    },
                    onRelease = { it.controls?.release() },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
internal fun RecordingEntry(
    store: ProgressStore,
    prefs: ReaderPreferences,
    row: JSONObject,
    refresh: () -> Unit,
    showSingleVolume: Boolean = false,
    play: (String, Int) -> Unit,
) {
    val id = row.getString("id")
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val running by LiveCaptureService.busy.collectAsState()
    val active = (row.optString("source") to row.optString("work")) in running
    val unavailable = row.optBoolean("unavailable")
    val parts = row.optJSONArray("volumes")
    var deleting by rememberSaveable(id) { mutableStateOf(false) }
    var choosing by rememberSaveable(id) { mutableStateOf(false) }
    var failed by remember(id) { mutableStateOf(false) }
    val status = when (row.optString("status")) {
        "recording" -> "正在录制"
        "stopping" -> "正在结束录制"
        "finished" -> "录制已完成"
        "interrupted" -> "录制已中断，已保存已有内容"
        else -> "录制失败，已保存已有内容"
    }
    val started = remember(row.optString("startedAt")) {
        val raw = row.optString("startedAt")
        val time = runCatching { java.time.OffsetDateTime.parse(raw).atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime() }
            .getOrNull() ?: runCatching { java.time.LocalDateTime.parse(raw) }.getOrNull()
        time?.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")).orEmpty()
    }
    val duration = row.optDouble("seconds", 0.0).toLong().coerceAtLeast(0)
    val clock = if (duration >= 3600) java.lang.String.format("%d:%02d:%02d", duration / 3600, duration / 60 % 60, duration % 60)
    else java.lang.String.format("%02d:%02d", duration / 60, duration % 60)
    val size = android.text.format.Formatter.formatShortFileSize(context, row.optLong("bytes"))
    ListItem(
        headlineContent = { Text(row.optString("title")) },
        leadingContent = { Icon(painterResource(R.drawable.settings_video), null, Modifier.size(22.dp)) },
        supportingContent = {
            Text(listOf(prefs.tr(if (unavailable) "无法读取录制文件" else status), started, "$clock · $size").filter(String::isNotEmpty).joinToString("\n"))
        },
        trailingContent = {
            if (active) {
                TextButton(
                    enabled = row.optString("status") != "stopping",
                    onClick = { LiveCaptureService.stop(context, row.getString("source"), row.getString("work")) },
                ) { Text(prefs.tr("停止录制")) }
            } else if (!unavailable) {
                IconButton(onClick = { deleting = true }) { Icon(painterResource(R.drawable.delete_action), prefs.tr("删除录制")) }
            }
        },
        modifier = Modifier.clickable(enabled = !active && !unavailable && parts != null && parts.length() > 0) {
            if (requireNotNull(parts).length() == 1) play(id, parts.getInt(0)) else choosing = true
        },
    )
    HorizontalDivider()
    if (parts != null && choosing) {
        AdaptiveSheet(onDismiss = { choosing = false }, prefs = prefs, maxHeightFraction = 0.6f) {
            Text(
                prefs.tr("录制分卷"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.m),
            )
            LazyColumn(contentPadding = PaddingValues(bottom = ParkGap.page)) {
                items(parts.length()) { i ->
                    val number = parts.getInt(i)
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        leadingContent = { Icon(painterResource(R.drawable.play_action), null) },
                        headlineContent = { Text("${prefs.tr("录制分卷")} ${number + 1}") },
                        modifier = Modifier.clickable { choosing = false; play(id, number) },
                    )
                }
            }
        }
    }
    if (!active && !unavailable && parts != null && showSingleVolume && parts.length() > 1) {
        FlowRow(
            Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.xs),
            horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
        ) {
            for (i in 0 until parts.length()) {
                val number = parts.getInt(i)
                OutlinedButton(onClick = { play(id, number) }) {
                    Text("${prefs.tr("录制分卷")} ${number + 1}")
                }
            }
        }
    }
    if (failed) Failure("无法读取录制文件", prefs::tr) { deleting = true }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text(prefs.tr("删除录制")) },
        text = { Text(row.optString("title") + "\n" + prefs.tr("删除这次录制及其全部文件？")) },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text(prefs.tr("取消")) } },
        confirmButton = {
            TextButton(onClick = {
                deleting = false
                scope.launch {
                    try { withContext(Dispatchers.IO) { store.deleteRecording(id) }; failed = false; refresh() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed = true }
                }
            }) { Text(prefs.tr("删除")) }
        },
    )
}
