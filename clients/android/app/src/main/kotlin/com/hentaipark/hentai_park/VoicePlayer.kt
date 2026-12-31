package com.hentaipark.hentai_park

import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.semantics.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONObject
import uniffi.park_ffi.*
import kotlin.math.abs
import kotlin.math.roundToLong

internal data class VoiceTrack(val id: String, val name: String, val kind: String, val captions: List<String>)
internal data class VoiceSibling(val id: String, val name: String, val kind: String, val links: List<String>)

internal fun voiceTracks(siblings: List<VoiceSibling>): List<VoiceTrack> {
    fun stem(name: String, ext: Set<String>): String? {
        val dot = name.lastIndexOf('.')
        if ('/' in name || '\\' in name || dot < 1 || name.substring(dot + 1).lowercase() !in ext) return null
        return name.substring(0, dot).lowercase()
    }
    val captions = siblings.filter { it.kind == "subtitle" }
    val ids = captions.mapTo(HashSet()) { it.id }
    val stems = captions.groupBy { stem(it.name, setOf("lrc", "vtt", "srt")) }
    val extensions = setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "mp4", "m4v", "mkv", "webm", "m3u8")
    return siblings.filter { it.kind == "audio" || it.kind == "video" }.map { node ->
        val matched = stem(node.name, extensions)?.let { stems[it] }.orEmpty()
        VoiceTrack(node.id, node.name, node.kind, (node.links.filter { it in ids } + matched.map { it.id }).distinct())
    }
}

private fun formatVoiceSpeed(speed: Float): String =
    if (speed % 1f == 0f) "${speed.toInt()}x" else "${speed}x"

@Composable
private fun VoiceTimeline(
    position: LongState,
    prefix: Long,
    total: Long?,
    ready: Boolean,
    joined: Boolean,
    prefs: ReaderPreferences,
    seek: (Long) -> Unit,
) {
    val elapsed = prefix + position.longValue
    var drag by remember(total) { mutableStateOf<Float?>(null) }
    val safeTotal = (total ?: 0L).coerceAtLeast(0L)
    val displayMs = drag?.let { (it * safeTotal).roundToLong().coerceIn(0L, safeTotal) } ?: elapsed
    val numStyle = MaterialTheme.typography.bodySmall.copy(
        fontFeatureSettings = "tnum",
        textDirection = TextDirection.Ltr,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val positionLabel = prefs.tr(if (joined) "拼接播放" else "当前曲目")
    val timeLabel = "${videoTime(displayMs)} / ${if (safeTotal > 0L) videoTime(safeTotal) else "—"}"
    ParkSlider(
        value = drag ?: if (safeTotal > 0L) (elapsed.toFloat() / safeTotal).coerceIn(0f, 1f) else 0f,
        onValueChange = { if (safeTotal > 0L) drag = it },
        enabled = ready && safeTotal > 0L,
        onValueChangeFinished = {
            val fraction = drag
            drag = null
            if (fraction != null && ready && safeTotal > 0L) {
                seek((fraction * safeTotal).roundToLong().coerceIn(0L, safeTotal))
            }
        },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = positionLabel
            stateDescription = timeLabel
        },
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = timeLabel,
            style = numStyle,
        )
        Text(
            text = positionLabel,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun VoiceSubtitleOverlay(
    cues: List<String>,
    translating: Boolean,
    prefs: ReaderPreferences,
    modifier: Modifier = Modifier,
) {
    if (cues.isEmpty()) return
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .background(ParkScrims.strong, RoundedCornerShape(ParkRadii.small))
                .padding(horizontal = ParkGap.m, vertical = ParkGap.xs),
            contentAlignment = Alignment.Center,
        ) {
            val joined = cues.joinToString("\n")
            val style = MaterialTheme.typography.titleMedium.copy(
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            )
            if (translating) {
                RemoteText(joined, true, prefs, style, maxLines = 4, cardTitle = true, silentFailure = true)
            } else {
                Text(joined, style = style, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private sealed interface JoinedSubtitleRow {
    val key: String
    val trackIndex: Int
    data class Header(override val trackIndex: Int, val track: VoiceTrack) : JoinedSubtitleRow {
        override val key: String = "header:${track.id}"
    }
    data class Cue(override val trackIndex: Int, val trackId: String, val cueIndex: Int, val cue: VoiceCue) : JoinedSubtitleRow {
        override val key: String = "cue:$trackId:$cueIndex"
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun VoicePlayer(
    store: ProgressStore,
    prefs: ReaderPreferences,
    source: String,
    work: String,
    title: String,
    tracks: List<VoiceTrack>,
    start: String,
    offline: ChapterKey?,
    back: () -> Unit,
    detail: JSONObject? = null,
) {
    if (tracks.isEmpty()) return
    val activity = androidx.activity.compose.LocalActivity.current as? MainActivity
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appLocked = LocalAppLocked.current
    val windowFocusCount = LocalWindowFocusCount.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    var index by rememberSaveable(source, work, start) {
        mutableIntStateOf(tracks.indexOfFirst { it.id == start }.coerceAtLeast(0))
    }
    val track = tracks[index.coerceIn(tracks.indices)]
    var wanted by rememberSaveable(source, work) { mutableStateOf(true) }
    var autoplay by rememberSaveable(source, work) { mutableStateOf(true) }
    var joined by rememberSaveable(source, work) { mutableStateOf(false) }
    var speed by rememberSaveable(source, work) { mutableFloatStateOf(1f) }
    var translation by rememberSaveable(source, work) { mutableStateOf(PageTranslation.Default) }
    val translating = translation.enabled(prefs)

    val durations = remember(source, work) { mutableStateMapOf<String, Long>() }
    var requestPosition by remember { mutableStateOf<Long?>(null) }
    val clock = remember(track.id) { mutableLongStateOf(0L) }
    var position by clock
    var ready by remember(track.id) { mutableStateOf(false) }
    var buffering by remember(track.id) { mutableStateOf(false) }
    var failed by remember(track.id) { mutableStateOf(false) }
    var original by remember(track.id) { mutableStateOf<PlaybackConfirmation?>(null) }
    DisposableEffect(original) {
        val ticket = original
        onDispose { ticket?.session?.close() }
    }
    var problem by remember(track.id) { mutableStateOf<SourceFailure?>(null) }
    var playing by remember(track.id) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var showEpisodes by rememberSaveable { mutableStateOf(false) }
    var showDetails by rememberSaveable(source, work) { mutableStateOf(false) }
    var showSpeedSheet by remember { mutableStateOf(false) }
    var backgroundReady by remember { mutableStateOf(false) }
    var backgroundLocked by remember { mutableStateOf(false) }
    val lease = remember { UUID.randomUUID().toString() }

    // Video track fullscreen state (only active when track.kind == "video")
    var displayMode by rememberSaveable(source, work) { mutableStateOf(VideoDisplay.Inline) }
    val barMemory = remember(source, work) { SystemBarMemory() }
    val isVideoTrack = track.kind == "video"
    val fullscreen = isVideoTrack && displayMode != VideoDisplay.Inline
    LaunchedEffect(isVideoTrack) {
        if (!isVideoTrack && displayMode != VideoDisplay.Inline) displayMode = VideoDisplay.Inline
    }

    var foreground by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // Keep screen awake during active foreground playback
    val shouldKeepAwake = foreground && !appLocked && wanted && !failed
    DisposableEffect(view, shouldKeepAwake) {
        val prev = view.keepScreenOn
        view.keepScreenOn = shouldKeepAwake
        onDispose { view.keepScreenOn = prev }
    }

    fun select(i: Int, offset: Long) {
        if (i !in tracks.indices) return
        if (i == index) {
            player?.seekTo(offset)
            position = offset
        } else {
            requestPosition = offset
            index = i
        }
    }

    val currentSelect by rememberUpdatedState(::select)
    val currentPlayer by rememberUpdatedState(player)

    // Background playback foreground service lease
    DisposableEffect(context, lease, prefs.voiceBackground, backgroundLocked) {
        var active = true
        backgroundReady = false
        if (prefs.voiceBackground && !backgroundLocked) {
            VoicePlaybackService.start(
                context = context,
                id = lease,
                text = prefs.tr("后台播放"),
                play = prefs.tr("播放"),
                pause = prefs.tr("暂停"),
                result = { started ->
                    if (active) {
                        backgroundReady = started
                        if (!started) {
                            showParkToast(context, prefs.tr("后台播放不可用"))
                            scope.launch {
                                runCatching { prefs.setVoiceBackgroundPlayback(false) }
                            }
                        }
                    }
                },
            ) { action ->
                if (active) {
                    when (action) {
                        "pause", "stop" -> wanted = false
                        "play" -> {
                            val p = currentPlayer
                            if (p?.playbackState == Player.STATE_ENDED) p.seekTo(0L)
                            wanted = true
                        }
                    }
                }
            }
        }
        onDispose {
            active = false
            VoicePlaybackService.stop(context, lease)
        }
    }

    // Lifecycle & AppLock background handling
    DisposableEffect(lifecycle, prefs.locked, prefs.timeout) {
        var timer: Job? = null
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                if (!backgroundReady) wanted = false
                if (prefs.locked) {
                    timer = scope.launch {
                        delay(prefs.timeout)
                        wanted = false
                        backgroundLocked = true
                    }
                }
            } else if (event == Lifecycle.Event.ON_START) {
                timer?.cancel()
                backgroundLocked = false
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            timer?.cancel()
            lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(appLocked) {
        if (appLocked) wanted = false
    }

    // Keep WakeLock held while user wants playback (including during buffering/track transitions)
    LaunchedEffect(lease, backgroundReady, ready, wanted, appLocked, failed) {
        if (backgroundReady) {
            VoicePlaybackService.setPlaying(lease, wanted && !appLocked && !failed, !failed && (ready || wanted))
        }
    }

    val currentWanted by rememberUpdatedState(wanted)
    val currentAppLocked by rememberUpdatedState(appLocked)
    LaunchedEffect(player, wanted, ready, appLocked) {
        if (ready) player?.playWhenReady = wanted && !appLocked
    }
    LaunchedEffect(player, speed) {
        player?.setPlaybackSpeed(speed)
    }

    // Track loader with multi-line fallback & near-EOF reset
    LaunchedEffect(track.id, retry, prefs.incognito) {
        val writer = PositionWriter(context, ChapterKey(source, work, track.id), track.name, prefs.incognito, offline)
        val request = Request()
        val cancel = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                request.cancel()
            }
        }
        var route: PlaybackSession? = null
        var engine: ExoPlayer? = null
        var started = false
        var lastSample: Pair<Long, Long?>? = null
        var writing = false
        var warned = false
        fun reportSave(ok: Boolean) {
            if (!ok && !warned) showParkToast(context, prefs.tr("保存失败，请重试"))
            warned = !ok
        }
        fun sample(p: ExoPlayer) {
            if (!started || p !== engine) return
            position = p.currentPosition.coerceAtLeast(0L)
            if (p.duration > 0L) durations[track.id] = p.duration
            val next = position / 1000L to durations[track.id]?.div(1000L)
            if (!writing && next != lastSample && !prefs.incognito) {
                writing = true
                launch {
                    try {
                        var ok = writer.save(next.first, next.second).await()
                        if (!ok) {
                            delay(750)
                            if (!prefs.incognito) ok = writer.save(next.first, next.second).await()
                        }
                        if (ok) lastSample = next
                        reportSave(ok)
                    } finally {
                        writing = false
                    }
                }
            }
        }

        suspend fun openEngine(local: BundleFile?, address: String?, offset: Long, resumeFromSaved: Boolean): Boolean {
            val p = createParkPlayer(context)
            engine = p
            player = p
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            p.setPlaybackSpeed(speed)
            // 下面的 snapshotFlow 只能感知快照状态，普通变量改了它不会醒。
            var lineReady by mutableStateOf(false)
            var lineFailed by mutableStateOf(false)
            var adjustedEof = false
            p.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    playing = isPlaying
                }
                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int,
                ) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) sample(p)
                }
                override fun onPlayerError(error: PlaybackException) {
                    lineFailed = true
                    if (started) {
                        requestPosition = p.currentPosition.coerceAtLeast(0L)
                        problem = streamFailure(route)
                        failed = true
                        ready = false
                        buffering = false
                    }
                }
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
                    ) {
                        wanted = playWhenReady
                    }
                }
                override fun onPlaybackStateChanged(state: Int) {
                    buffering = state == Player.STATE_BUFFERING
                    if (state == Player.STATE_READY) {
                        val dur = p.duration
                        if (dur > 0L) {
                            durations[track.id] = dur
                            if (resumeFromSaved && !adjustedEof && offset > 0L && offset >= dur - 1000L) {
                                adjustedEof = true
                                p.seekTo(0L)
                            }
                        }
                        started = true
                        lineReady = true
                        ready = true
                    }
                    if (state == Player.STATE_ENDED && currentWanted && !currentAppLocked) {
                        if (autoplay && index + 1 < tracks.size) currentSelect(index + 1, 0L)
                        else wanted = false
                    }
                }
            })
            if (local != null) {
                p.setMediaSource(offlineMediaSource(context, local), offset)
            } else {
                p.setMediaItem(MediaItem.fromUri(requireNotNull(address)), offset)
            }
            p.prepare()
            p.playWhenReady = currentWanted && !currentAppLocked
            snapshotFlow { lineReady || lineFailed }.first { it }
            if (!lineReady) {
                p.release()
                if (player === p) player = null
                engine = null
                buffering = false
                return false
            }
            return true
        }

        try {
            original = null
            problem = null
            failed = false
            ready = false
            buffering = false
            playing = false
            val saved = writer.resume()
            val explicit = requestPosition
            val offset = explicit ?: saved
            requestPosition = null

            val local = if (offline == null) null else withContext(Dispatchers.IO) {
                store.bundleFile(offline, track.id)
            }
            val opened = if (local != null) {
                openEngine(local, null, offset, explicit == null)
            } else {
                val lines = withContext(Dispatchers.IO) {
                    AndroidSources.get(context).videoLines(source, work, track.id, request)
                }
                lines.use { available ->
                    val options = available.options()
                    require(options.isNotEmpty())
                    val ordered = options.indices.sortedByDescending { options[it].preferred }
                    var firstProblem: SourceFailure? = null
                    var ok = false
                    for (idx in ordered) {
                        var candidate: PlaybackSession? = null
                        try {
                            candidate = withContext(Dispatchers.IO) { available.play(idx, request) }
                            route = candidate
                            if (openEngine(null, candidate.localUrl(), offset, explicit == null)) {
                                ok = true
                                break
                            }
                            if (firstProblem == null) firstProblem = streamFailure(candidate)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (e is SourceFailure.ConfirmationRequired && original == null) {
                                original = request.takePlaybackConfirmation()
                            }
                            if (firstProblem == null) firstProblem = e as? SourceFailure
                        }
                        if (!ok) {
                            route = null
                            withContext(NonCancellable + Dispatchers.IO) {
                                candidate?.revoke()
                                candidate?.close()
                            }
                        }
                    }
                    if (!ok) {
                        problem = firstProblem
                        failed = true
                    }
                    ok
                }
            }
            if (opened) {
                val p = checkNotNull(engine)
                val ticker = launch {
                    snapshotFlow { playing && ready && !failed && !currentAppLocked && (foreground || backgroundReady) }
                        .collectLatest { running ->
                            sample(p)
                            if (running) while (isActive) {
                                delay(250)
                                sample(p)
                            }
                        }
                }
                try { snapshotFlow { failed }.first { it } }
                finally { ticker.cancel() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is SourceFailure.ConfirmationRequired) original = request.takePlaybackConfirmation()
            problem = e as? SourceFailure
            failed = true
        } finally {
            request.cancel()
            val finalWrite = engine?.let { p ->
                if (started && !prefs.incognito) writer.save(p.currentPosition.coerceAtLeast(0L) / 1000L, durations[track.id]?.div(1000L))
                else null
            }
            engine?.let { p ->
                p.release()
                if (player === p) player = null
            }
            writer.close()
            if (finalWrite != null) withContext(NonCancellable) { reportSave(finalWrite.await()) }
            withContext(NonCancellable + Dispatchers.IO) {
                cancel.cancelAndJoin()
                route?.revoke()
                route?.close()
                request.close()
            }
        }
    }

    // Subtitle loading & cache
    var cueIndex by remember(track.id) { mutableStateOf<VoiceCueIndex?>(null) }
    val cues = cueIndex?.cues
    val captions = remember(source, work) { mutableStateMapOf<String, VoiceCueIndex>() }
    var captionIndex by rememberSaveable(track.id) { mutableIntStateOf(0) }
    var captionError by remember(track.id) { mutableStateOf<String?>(null) }
    var captionRetry by remember { mutableIntStateOf(0) }
    val activeSubId = track.captions.getOrNull(captionIndex) ?: track.captions.firstOrNull()

    LaunchedEffect(track.id, activeSubId, captionRetry) {
        captionError = null
        if (activeSubId == null) {
            cueIndex = VoiceCueIndex(emptyList())
            return@LaunchedEffect
        }
        val cached = captions[activeSubId]
        if (cached != null) {
            cueIndex = cached
            return@LaunchedEffect
        }
        cueIndex = null
        try {
            val loaded = if (offline != null) {
                withContext(Dispatchers.IO) { store.offlineSubtitles(offline, activeSubId) }
            } else {
                sourceCall(context) { s, r -> s.voiceSubtitles(source, work, activeSubId, r) }
            }
            val indexed = withContext(Dispatchers.Default) { VoiceCueIndex(loaded) }
            captions[activeSubId] = indexed
            cueIndex = indexed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            captionError = sourceMessage(e)
        }
    }

    // Fullscreen orientation & system bars for video voice tracks
    DisposableEffect(activity, displayMode, windowFocusCount) {
        if (activity != null && isVideoTrack) {
            val window = activity.window
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            if (displayMode != VideoDisplay.Inline) {
                if (!barMemory.recorded) {
                    val insets = ViewCompatInsetsCompat(window.decorView)
                    barMemory.status = insets.first
                    barMemory.navigation = insets.second
                    barMemory.recorded = true
                }
                activity.requestedOrientation = if (displayMode == VideoDisplay.Landscape) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                }
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (displayMode == VideoDisplay.Landscape) {
                    controller.hide(WindowInsetsCompat.Type.systemBars())
                } else {
                    controller.hide(WindowInsetsCompat.Type.statusBars())
                    controller.show(WindowInsetsCompat.Type.navigationBars())
                    controller.isAppearanceLightNavigationBars = false
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
                    if (Build.VERSION.SDK_INT < 35) {
                        @Suppress("DEPRECATION")
                        window.navigationBarColor = Color.Black.toArgb()
                    }
                }
            } else if (barMemory.recorded) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                if (barMemory.status) controller.show(WindowInsetsCompat.Type.statusBars())
                if (barMemory.navigation) controller.show(WindowInsetsCompat.Type.navigationBars())
                barMemory.recorded = false
            }
        }
        onDispose {}
    }
    DisposableEffect(activity) {
        onDispose {
            if (activity != null && barMemory.recorded) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                if (barMemory.status) controller.show(WindowInsetsCompat.Type.statusBars())
                if (barMemory.navigation) controller.show(WindowInsetsCompat.Type.navigationBars())
                barMemory.recorded = false
            }
        }
    }

    BackHandler {
        when {
            showEpisodes -> showEpisodes = false
            showSpeedSheet -> showSpeedSheet = false
            showDetails -> showDetails = false
            fullscreen -> displayMode = VideoDisplay.Inline
            else -> back()
        }
    }

    val activeCues by remember(cueIndex) {
        derivedStateOf { cueIndex?.active(position).orEmpty() }
    }

    // Episode selector AdaptiveSheet (does NOT pause playback!)
    if (showEpisodes) {
        val progressMap by produceState(emptyMap<String, Long>(), source, work, tracks) {
            value = runCatching {
                withContext(Dispatchers.IO) {
                    tracks.mapNotNull { t ->
                        val sec = store.read(ChapterKey(source, work, t.id))?.positionSeconds ?: 0L
                        if (sec > 0L) t.id to sec else null
                    }.toMap()
                }
            }.getOrDefault(emptyMap())
        }
        val sheetList = rememberLazyListState(initialFirstVisibleItemIndex = (index - 2).coerceAtLeast(0))
        AdaptiveSheet(onDismiss = { showEpisodes = false }, prefs = prefs, maxHeightFraction = 0.75f) {
            Row(
                Modifier.fillMaxWidth().padding(start = ParkGap.page, end = ParkGap.xs, top = ParkGap.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    prefs.tr("选集"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { showEpisodes = false }) {
                    Icon(painterResource(R.drawable.close_action), prefs.tr("关闭"))
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            LazyColumn(
                state = sheetList,
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(bottom = ParkGap.page),
            ) {
                itemsIndexed(tracks, key = { _, t -> t.id }) { i, t ->
                    val current = i == index
                    val sec = progressMap[t.id]
                    val colors = MaterialTheme.colorScheme
                    ListItem(
                        colors = ListItemDefaults.colors(
                            containerColor = if (current) colors.secondaryContainer else Color.Transparent,
                            headlineColor = if (current) colors.onSecondaryContainer else colors.onSurface,
                            leadingIconColor = if (current) colors.onSecondaryContainer else colors.onSurfaceVariant,
                        ),
                        modifier = Modifier.clickable {
                            showEpisodes = false
                            if (!current) select(i, 0L)
                        },
                        leadingContent = {
                            Icon(
                                painterResource(
                                    if (current) R.drawable.headphones_action
                                    else if (t.kind == "video") R.drawable.video_file
                                    else R.drawable.play_circle
                                ),
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                        },
                        headlineContent = {
                            if (translating) {
                                RemoteText(t.name, true, prefs, MaterialTheme.typography.bodyLarge, maxLines = 2, cardTitle = true, silentFailure = true)
                            } else {
                                Text(t.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        },
                        supportingContent = if (sec != null || offline != null) {
                            {
                                val parts = buildList {
                                    if (sec != null) {
                                        val mins = (sec / 60L).toString()
                                        val secs = (sec % 60L).toString().padStart(2, '0')
                                        add(prefs.tr("看到 {value0}:{value1}", mapOf("value0" to mins, "value1" to secs)))
                                    }
                                    if (offline != null) add(prefs.tr("已下载"))
                                }
                                Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                            }
                        } else null,
                    )
                }
            }
        }
    }

    // Playback speed AdaptiveSheet
    if (showSpeedSheet) {
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        AdaptiveSheet(onDismiss = { showSpeedSheet = false }, prefs = prefs) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ParkGap.page, vertical = ParkGap.m)
                    .navigationBarsPadding(),
            ) {
                Text(prefs.tr("播放速度"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(ParkGap.s))
                for (s in speeds) {
                    val selected = abs(speed - s) < 0.01f
                    ListItem(
                        headlineContent = { Text(formatVoiceSpeed(s)) },
                        trailingContent = if (selected) {
                            { Icon(painterResource(R.drawable.check_action), null, tint = MaterialTheme.colorScheme.primary) }
                        } else null,
                        modifier = Modifier.clickable {
                            speed = s
                            showSpeedSheet = false
                        },
                    )
                }
            }
        }
    }

    // Work details AdaptiveSheet
    if (showDetails) {
        val stored by produceState<JSONObject?>(detail, source, work, detail) {
            if (value == null) {
                value = withContext(Dispatchers.IO) {
                    runCatching { store.storedWork(source, work)?.let(::JSONObject) }.getOrNull()
                }
            }
        }
        AdaptiveSheet(onDismiss = { showDetails = false }, prefs = prefs, maxHeightFraction = 0.75f) {
            Row(
                Modifier.fillMaxWidth().padding(start = ParkGap.page, end = ParkGap.xs, top = ParkGap.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(prefs.tr("作品详情"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                IconButton(onClick = { showDetails = false }) {
                    Icon(painterResource(R.drawable.close_action), prefs.tr("关闭"))
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(ParkGap.page)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(ParkGap.s),
            ) {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                        RemoteText(title, translating, prefs, MaterialTheme.typography.titleMedium)
                        Text(track.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (offline != null) {
                            Text(prefs.tr("离线播放"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                        stored?.let { data ->
                            for (field in listOf("authors", "tags")) {
                                val values = data.optJSONArray(field).strings()
                                if (values.isNotEmpty()) {
                                    Text(values.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            for (field in listOf("uploaded", "description")) {
                                val text = data.optString(field)
                                if (text.isNotBlank()) {
                                    RemoteText(text, translating, prefs, MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Video track fullscreen stage (uses VideoControls + VoiceSubtitleOverlay)
    val videoControls = remember { mutableStateOf<VideoControls?>(null) }
    LaunchedEffect(videoControls.value, track.name, speed, displayMode, tracks.size, index, ready, buffering, prefs) {
        val c = videoControls.value ?: return@LaunchedEffect
        c.setTitle(track.name)
        c.setFullscreen(fullscreen)
        c.setSpeed(speed)
        c.setLoading(!ready || buffering)
        c.setEpisodes(if (tracks.size > 1) tracks.map { it.name } else emptyList(), index)
        c.setQueueSteps(
            prev = if (index > 0) ({ select(index - 1, 0L) }) else null,
            next = if (index < tracks.lastIndex) ({ select(index + 1, 0L) }) else null,
        )
    }

    TranslationPage(source to "voice:$work") {
        if (fullscreen) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                VoiceVideoStage(
                    player = player,
                    prefs = prefs,
                    title = track.name,
                    fullscreen = true,
                    speed = speed,
                    loading = !ready || buffering,
                    onControlsReady = { videoControls.value = it },
                    onBack = { displayMode = VideoDisplay.Inline },
                    onToggleFullscreen = { displayMode = VideoDisplay.Inline },
                    onRotate = {
                        displayMode = if (displayMode == VideoDisplay.Landscape) VideoDisplay.Portrait else VideoDisplay.Landscape
                    },
                    onSpeed = { speed = it },
                    onEpisodes = { showEpisodes = true },
                    modifier = Modifier.fillMaxSize(),
                )
                val overlayLines = remember(cues, activeCues) {
                    val list = cues.orEmpty()
                    activeCues.mapNotNull { list.getOrNull(it)?.text }
                }
                if (overlayLines.isNotEmpty()) {
                    VoiceSubtitleOverlay(
                        cues = overlayLines,
                        translating = translating,
                        prefs = prefs,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(horizontal = ParkGap.page, vertical = 48.dp),
                    )
                }
            }
            return@TranslationPage
        }

        VoiceContent(isVideoTrack) {
            // Unified Top Bar
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = ParkGap.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ParkBackButton(prefs, onClick = back)
                Box(Modifier.weight(1f).padding(horizontal = ParkGap.xs)) {
                    if (translating) {
                        RemoteText(
                            original = title,
                            active = true,
                            prefs = prefs,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            cardTitle = true,
                            silentFailure = true,
                        )
                    } else {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                PageTranslationAction(prefs, translation, true) { translation = it }
            }

            if (isVideoTrack) {
                // Full VideoControls 16:9 stage for video voice tracks
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .background(Color.Black),
                ) {
                    VoiceVideoStage(
                        player = player,
                        prefs = prefs,
                        title = track.name,
                        fullscreen = false,
                        speed = speed,
                        loading = !ready || buffering,
                        onControlsReady = { videoControls.value = it },
                        onBack = back,
                        onToggleFullscreen = { displayMode = VideoDisplay.Landscape },
                        onRotate = { displayMode = VideoDisplay.Landscape },
                        onSpeed = { speed = it },
                        onEpisodes = { showEpisodes = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (failed) {
                    Box(Modifier.fillMaxWidth().padding(ParkGap.page)) {
                        SourceRetry(source, prefs, problem, "媒体播放失败", original) { retry++ }
                    }
                }
                // Compact VoiceSequencePanel bar below inline video
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ParkGap.page, vertical = ParkGap.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        RemoteText(track.name, translating, prefs, MaterialTheme.typography.titleSmall, maxLines = 1, cardTitle = true, silentFailure = true)
                    }
                    if (tracks.size > 1) {
                        IconButton(onClick = { showEpisodes = true }) {
                            Icon(painterResource(R.drawable.playlist_play), prefs.tr("选集"))
                        }
                    }
                    var videoMore by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { videoMore = true }) {
                            Icon(painterResource(R.drawable.tune), prefs.tr("播放设置"))
                        }
                        DropdownMenu(expanded = videoMore, onDismissRequest = { videoMore = false }) {
                            if (tracks.size > 1) {
                                DropdownMenuItem(
                                    text = { Text(prefs.tr("分集播放")) },
                                    trailingIcon = if (!joined) {
                                        { Icon(painterResource(R.drawable.check_action), null, Modifier.size(18.dp)) }
                                    } else null,
                                    onClick = { joined = false; videoMore = false },
                                )
                                DropdownMenuItem(
                                    text = { Text(prefs.tr("拼接播放")) },
                                    trailingIcon = if (joined) {
                                        { Icon(painterResource(R.drawable.check_action), null, Modifier.size(18.dp)) }
                                    } else null,
                                    onClick = { joined = true; videoMore = false },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(prefs.tr("后台播放")) },
                                trailingIcon = if (prefs.voiceBackground) {
                                    { Icon(painterResource(R.drawable.check_action), null, Modifier.size(18.dp)) }
                                } else null,
                                onClick = {
                                    videoMore = false
                                    scope.launch {
                                        try {
                                            prefs.setVoiceBackgroundPlayback(!prefs.voiceBackground)
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Exception) {
                                            showParkToast(context, prefs.tr("后台播放不可用"))
                                        }
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(prefs.tr("作品详情")) },
                                onClick = { videoMore = false; showDetails = true },
                            )
                        }
                    }
                }
            } else {
                val combined = joined && tracks.all { durations[it.id] != null }
                val prefix = if (combined) (0 until index).sumOf { durations.getValue(tracks[it].id) } else 0L
                val total = if (combined) tracks.sumOf { durations.getValue(it.id) } else durations[track.id]

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ParkGap.page),
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = 1.dp,
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = ParkGap.m, vertical = ParkGap.s),
                    ) {
                        RemoteText(
                            original = track.name,
                            active = translating,
                            prefs = prefs,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            cardTitle = true,
                            silentFailure = true,
                        )
                        Spacer(Modifier.height(ParkGap.xs))
                        key(track.id) {
                            VoiceTimeline(
                                position = clock,
                                prefix = prefix,
                                total = total,
                                ready = ready,
                                joined = combined,
                                prefs = prefs,
                            ) { target ->
                                var dest = target
                                if (combined) {
                                    var i = 0
                                    while (i < tracks.lastIndex && dest >= durations.getValue(tracks[i].id)) {
                                        dest -= durations.getValue(tracks[i].id)
                                        i++
                                    }
                                    select(i, dest)
                                } else {
                                    select(index, dest)
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth().align(Alignment.CenterHorizontally),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (tracks.size > 1) {
                                IconButton(onClick = { showEpisodes = true }) {
                                    Icon(painterResource(R.drawable.playlist_play), prefs.tr("选集"))
                                }
                            } else Spacer(Modifier.width(48.dp))
                            IconButton(enabled = index > 0, onClick = { select(index - 1, 0L) }) {
                                Icon(painterResource(R.drawable.previous_chapter), prefs.tr("上一集"))
                            }
                            FilledIconButton(
                                enabled = ready,
                                onClick = {
                                    if (!wanted && player?.playbackState == Player.STATE_ENDED) player?.seekTo(0L)
                                    wanted = !wanted
                                },
                            ) {
                                Icon(
                                    painterResource(if (wanted) R.drawable.pause_action else R.drawable.play_action),
                                    prefs.tr(if (wanted) "暂停" else "播放"),
                                )
                            }
                            IconButton(enabled = index < tracks.lastIndex, onClick = { select(index + 1, 0L) }) {
                                Icon(painterResource(R.drawable.next_chapter), prefs.tr("下一集"))
                            }
                            var audioMenu by remember { mutableStateOf(false) }
                            Box {
                                IconButton(onClick = { audioMenu = true }) {
                                    Icon(painterResource(R.drawable.more_action), prefs.tr("播放设置"))
                                }
                                DropdownMenu(expanded = audioMenu, onDismissRequest = { audioMenu = false }) {
                                    DropdownMenuItem(
                                        text = { Text("${prefs.tr("播放速度")} · ${formatVoiceSpeed(speed)}") },
                                        onClick = { audioMenu = false; showSpeedSheet = true },
                                    )
                                    if (tracks.size > 1) {
                                        DropdownMenuItem(
                                            text = { Text(prefs.tr("拼接播放")) },
                                            trailingIcon = if (joined) {
                                                { Icon(painterResource(R.drawable.check_action), null, Modifier.size(18.dp)) }
                                            } else null,
                                            onClick = { audioMenu = false; joined = !joined },
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text(prefs.tr("后台播放")) },
                                        trailingIcon = if (prefs.voiceBackground) {
                                            { Icon(painterResource(R.drawable.check_action), null, Modifier.size(18.dp)) }
                                        } else null,
                                        onClick = {
                                            audioMenu = false
                                            scope.launch {
                                                try {
                                                    prefs.setVoiceBackgroundPlayback(!prefs.voiceBackground)
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (_: Exception) {
                                                    showParkToast(context, prefs.tr("后台播放不可用"))
                                                }
                                            }
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(prefs.tr("作品详情")) },
                                        onClick = { audioMenu = false; showDetails = true },
                                    )
                                }
                            }
                        }

                        if (failed) {
                            Spacer(Modifier.height(ParkGap.s))
                            SourceRetry(source, prefs, problem, "媒体播放失败", original) { retry++ }
                        } else if (!ready || buffering) {
                            Spacer(Modifier.height(ParkGap.xs))
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    }
                }
            }

            Spacer(Modifier.height(ParkGap.s))

            if (tracks.size > 1) {
                FilterChip(selected = autoplay, onClick = { autoplay = !autoplay },
                    label = { Text(prefs.tr("自动连播")) })
            }
            // Subtitle Panel (occupies all remaining height)
            VoiceSubtitlesPanel(
                source = source,
                prefs = prefs,
                tracks = tracks,
                activeIndex = index,
                activeSubId = activeSubId,
                cues = cues,
                cachedCaptions = captions,
                activeCues = activeCues,
                joined = joined,
                translating = translating,
                captionError = captionError,
                onSelectSubtitle = { idx ->
                    if (idx != captionIndex) {
                        captionIndex = idx
                    }
                },
                onRetryCaption = { captionRetry++ },
                onSeekTrack = { targetIdx, ms -> select(targetIdx, ms) },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}

@Composable
private fun VoiceContent(video: Boolean, content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.TopCenter) {
        val pane = if (video) Modifier else Modifier.widthIn(max = 760.dp)
        Column(pane.fillMaxSize(), content = content)
    }
}

private fun ViewCompatInsetsCompat(decorView: View): Pair<Boolean, Boolean> {
    val insets = androidx.core.view.ViewCompat.getRootWindowInsets(decorView)
    return (insets?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: true) to
        (insets?.isVisible(WindowInsetsCompat.Type.navigationBars()) ?: true)
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun VoiceVideoStage(
    player: ExoPlayer?,
    prefs: ReaderPreferences,
    title: String,
    fullscreen: Boolean,
    speed: Float,
    loading: Boolean,
    onControlsReady: (VideoControls) -> Unit,
    onBack: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onRotate: () -> Unit,
    onSpeed: (Float) -> Unit,
    onEpisodes: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.activity() }
    if (player == null || activity == null) {
        Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
            if (loading) CircularProgressIndicator(color = Color.White)
        }
        return
    }
    val audio = remember(context) { context.getSystemService(android.media.AudioManager::class.java) }
    val stream = android.media.AudioManager.STREAM_MUSIC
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
    val menuColors = rememberVideoMenuColors()
    val fsCb by rememberUpdatedState(onToggleFullscreen)
    val rotCb by rememberUpdatedState(onRotate)
    val spdCb by rememberUpdatedState(onSpeed)
    val epCb by rememberUpdatedState(onEpisodes)

    key(player) {
        AndroidView(
            factory = { _ ->
                val controls = VideoControls(
                    activity, player,
                    { prefs.tr(it) },
                    { k, p -> prefs.tr(k, p) },
                    { prefs.videoLongPressSpeed.toFloat() },
                    { prefs.videoDoubleTapSeekSeconds * 1000L },
                    menuColors,
                ).apply {
                    this.onFullscreen = { fsCb() }
                    this.onRotate = { rotCb() }
                    this.onSpeed = { spdCb(it) }
                    this.onOpenEpisodesSheet = { epCb() }
                    volume = ::streamVolume
                    this.changeVolume = ::changeVolume
                    this.mute = ::mute
                    setTitle(title)
                    setFullscreen(fullscreen)
                    setSpeed(speed)
                    setLoading(loading)
                }
                onControlsReady(controls)
                controls.view
            },
            update = { pv ->
                pv.controls?.apply {
                    setColors(menuColors)
                    setTitle(title)
                    setFullscreen(fullscreen)
                    setSpeed(speed)
                    setLoading(loading)
                }
            },
            onRelease = { pv ->
                pv.controls?.release()
                pv.player = null
            },
            modifier = modifier,
        )
    }
}

@Composable
private fun VoiceSubtitlesPanel(
    source: String,
    prefs: ReaderPreferences,
    tracks: List<VoiceTrack>,
    activeIndex: Int,
    activeSubId: String?,
    cues: List<VoiceCue>?,
    cachedCaptions: Map<String, VoiceCueIndex>,
    activeCues: Set<Int>,
    joined: Boolean,
    translating: Boolean,
    captionError: String?,
    onSelectSubtitle: (Int) -> Unit,
    onRetryCaption: () -> Unit,
    onSeekTrack: (Int, Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeTrack = tracks[activeIndex]
    val queueOnly = !joined && (activeSubId == null || (captionError == null && cues?.isEmpty() == true))

    var subMenu by remember { mutableStateOf(false) }
    Column(modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = ParkGap.page, end = ParkGap.xs, top = ParkGap.xs, bottom = ParkGap.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                prefs.tr(if (queueOnly) "选集" else "字幕"),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            if (activeTrack.captions.size > 1) {
                Box {
                    IconButton(onClick = { subMenu = true }) {
                        Icon(painterResource(R.drawable.video_captions), prefs.tr("字幕"))
                    }
                    DropdownMenu(expanded = subMenu, onDismissRequest = { subMenu = false }) {
                        activeTrack.captions.forEachIndexed { idx, subId ->
                            val cleanName = subId.substringAfterLast('/')
                            DropdownMenuItem(
                                text = { Text(cleanName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                trailingIcon = if (subId == activeSubId) {
                                    { Icon(painterResource(R.drawable.check_action), null, Modifier.size(18.dp)) }
                                } else null,
                                onClick = { subMenu = false; onSelectSubtitle(idx) },
                            )
                        }
                    }
                }
            }
        }

        if (joined || queueOnly) {
            val rows = remember(tracks, activeIndex, activeSubId, cues, cachedCaptions.size, queueOnly) {
                buildList<JoinedSubtitleRow> {
                    tracks.forEachIndexed { i, t ->
                        add(JoinedSubtitleRow.Header(i, t))
                        if (queueOnly) return@forEachIndexed
                        val list = if (i == activeIndex) cues.orEmpty() else cachedCaptions[t.captions.firstOrNull()]?.cues.orEmpty()
                        list.forEachIndexed { ci, cue ->
                            add(JoinedSubtitleRow.Cue(i, t.id, ci, cue))
                        }
                    }
                }
            }
            val listState = rememberLazyListState()
            val selectedRow = remember(rows, activeIndex, activeCues) {
                val cueIdx = activeCues.firstOrNull()
                if (cueIdx != null) {
                    rows.indexOfFirst { it is JoinedSubtitleRow.Cue && it.trackIndex == activeIndex && it.cueIndex == cueIdx }
                } else {
                    rows.indexOfFirst { it is JoinedSubtitleRow.Header && it.trackIndex == activeIndex }
                }
            }
            LaunchedEffect(selectedRow) {
                if (selectedRow in rows.indices && !listState.isScrollInProgress) {
                    val viewport = listState.layoutInfo.viewportSize.height
                    val offset = -(viewport * 0.3f).toInt()
                    runCatching { listState.animateScrollToItem(selectedRow, offset) }
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(bottom = ParkGap.xl),
            ) {
                itemsIndexed(rows, key = { _, row -> row.key }) { _, row ->
                    val colors = MaterialTheme.colorScheme
                    when (row) {
                        is JoinedSubtitleRow.Header -> {
                            val current = row.trackIndex == activeIndex
                            val highlight = current && activeCues.isEmpty()
                            Column {
                                ListItem(
                                    colors = ListItemDefaults.colors(
                                        containerColor = if (highlight) colors.secondaryContainer else Color.Transparent,
                                        headlineColor = if (highlight) colors.onSecondaryContainer else colors.onSurface,
                                        leadingIconColor = if (current) colors.primary else colors.onSurfaceVariant,
                                    ),
                                    leadingContent = {
                                        Icon(
                                            painterResource(if (current) R.drawable.headphones_action else R.drawable.play_circle),
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    },
                                    headlineContent = {
                                        RemoteText(
                                            row.track.name,
                                            translating,
                                            prefs,
                                            MaterialTheme.typography.titleSmall,
                                            maxLines = 2,
                                            cardTitle = true,
                                            silentFailure = true,
                                        )
                                    },
                                    modifier = Modifier.clickable { onSeekTrack(row.trackIndex, 0L) },
                                )
                                if (current && captionError != null) {
                                    Box(Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.xs)) {
                                        SourceReadFailure(source, captionError, prefs, onRetryCaption)
                                    }
                                } else if (current && activeSubId != null && cues == null) {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                }
                            }
                        }
                        is JoinedSubtitleRow.Cue -> {
                            val highlight = row.trackIndex == activeIndex && row.cueIndex in activeCues
                            ListItem(
                                colors = ListItemDefaults.colors(
                                    containerColor = if (highlight) colors.secondaryContainer else Color.Transparent,
                                    headlineColor = if (highlight) colors.onSecondaryContainer else colors.onSurface,
                                ),
                                headlineContent = {
                                    RemoteText(
                                        row.cue.text,
                                        translating,
                                        prefs,
                                        MaterialTheme.typography.bodyMedium.copy(
                                            fontWeight = if (highlight) FontWeight.SemiBold else FontWeight.Normal,
                                        ),
                                        silentFailure = true,
                                    )
                                },
                                modifier = Modifier.clickable { onSeekTrack(row.trackIndex, row.cue.startMs) },
                            )
                        }
                    }
                }
            }
        } else {
            when {
                captionError != null -> Box(
                    Modifier.fillMaxWidth().weight(1f).padding(ParkGap.page),
                    contentAlignment = Alignment.Center,
                ) {
                    SourceReadFailure(source, captionError, prefs, onRetryCaption)
                }
                cues == null -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                else -> {
                    val listState = rememberLazyListState()
                    val firstActive = activeCues.firstOrNull()
                    LaunchedEffect(activeSubId, firstActive) {
                        if (firstActive != null && firstActive in cues.indices && !listState.isScrollInProgress) {
                            val viewport = listState.layoutInfo.viewportSize.height
                            val offset = -(viewport * 0.3f).toInt()
                            runCatching { listState.animateScrollToItem(firstActive, offset) }
                        }
                    }
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentPadding = PaddingValues(bottom = ParkGap.xl),
                    ) {
                        itemsIndexed(cues, key = { idx, _ -> "$activeSubId:$idx" }) { idx, cue ->
                            val highlight = idx in activeCues
                            val colors = MaterialTheme.colorScheme
                            ListItem(
                                colors = ListItemDefaults.colors(
                                    containerColor = if (highlight) colors.secondaryContainer else Color.Transparent,
                                    headlineColor = if (highlight) colors.onSecondaryContainer else colors.onSurface,
                                ),
                                headlineContent = {
                                    RemoteText(
                                        cue.text,
                                        translating,
                                        prefs,
                                        MaterialTheme.typography.bodyMedium.copy(
                                            fontWeight = if (highlight) FontWeight.SemiBold else FontWeight.Normal,
                                        ),
                                        silentFailure = true,
                                    )
                                },
                                modifier = Modifier.clickable { onSeekTrack(activeIndex, cue.startMs) },
                            )
                        }
                    }
                }
            }
        }
    }
}
