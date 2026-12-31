package com.hentaipark.hentai_park

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.SeekParameters
import org.json.JSONObject
import kotlinx.coroutines.*
import uniffi.park_ffi.*

internal fun restoredVideoLine(available: List<VideoLine>, previous: VideoLine?, index: Int): Int {
    if (available.isEmpty()) return -1
    if (previous != null) {
        if (available.getOrNull(index)?.label == previous.label) return index
        val moved = available.indexOfFirst { it.label == previous.label }
        if (moved >= 0) return moved
    }
    return available.indexOfFirst { it.preferred }.coerceAtLeast(0)
}

internal enum class VideoDisplay { Inline, Portrait, Landscape }

/** 进入全屏前的系统栏可见性：横竖屏全屏互切或全屏中换集时沿用，回到内联时按它恢复。 */
internal class SystemBarMemory {
    var recorded = false
    var status = true
    var navigation = true
}

internal data class VideoQueueActions(
    val label: String,
    val open: () -> Unit,
    val previous: (() -> Unit)?,
    val next: (() -> Unit)?,
    val canSave: () -> Boolean,
    val saveFailed: Boolean,
)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun VideoReader(store: ProgressStore, work: LibraryWork, chapter: OfflineChapter, prefs: ReaderPreferences,
                         select: (String) -> Unit, back: () -> Unit, description: String = "", clipSeed:JSONObject?=null,
                         queue: VideoQueueActions? = null) {
    var display by rememberSaveable(work.source,work.workId) { mutableStateOf(VideoDisplay.Inline) }
    if (display!=VideoDisplay.Inline && work.contentDomain=="aiDrama" && work.chapters.size>1) {
        val seed = clipSeed ?: JSONObject().put("id", work.workId).put("title", work.title)
        val clips=remember(work,seed) { work.chapters.map { MovieClip(work.workId,it.id,it.title,seed) } }
        var current by rememberSaveable(work.source,work.workId) { mutableStateOf(chapter.id) }
        VerticalMovies(store,work.source,clips,clips.indexOfFirst { it.episode==chapter.id }.coerceAtLeast(0),true,prefs,{},{
            display=VideoDisplay.Inline
            if(current!=chapter.id) select(current)
        },focused={ current=it.episode }, scopeTitle = work.title, dramaWork = work)
        return
    }
    // 倍速跟随作品保留：换集会重建播放器，选好的倍速不应回到 1 倍。
    var speed by rememberSaveable(work.source,work.workId) { mutableFloatStateOf(1f) }
    var autoplay by rememberSaveable(work.source,work.workId) { mutableStateOf(true) }
    val barMemory = remember(work.source,work.workId) { SystemBarMemory() }
    key(work.source,work.workId,chapter.id) {
        ChapterVideo(store,work,chapter,prefs,select,back,description,clipSeed,display,{display=it},queue,speed,{ speed=it },barMemory,autoplay,{ autoplay=it })
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun ChapterVideo(store:ProgressStore,work:LibraryWork,chapter:OfflineChapter,prefs:ReaderPreferences,
                         select:(String)->Unit,back:()->Unit,description:String,detail:JSONObject?,displayMode:VideoDisplay,
                         changeDisplay:(VideoDisplay)->Unit, queue: VideoQueueActions?,
                         speed: Float, changeSpeed: (Float) -> Unit, barMemory: SystemBarMemory,
                         autoplay: Boolean, changeAutoplay: (Boolean) -> Unit) {
    val allowAdvance by rememberUpdatedState(autoplay && !LocalAppLocked.current)
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appLocked = LocalAppLocked.current
    val windowFocusCount = LocalWindowFocusCount.current
    val scope = rememberCoroutineScope()
    val key = remember { ChapterKey(work.source, work.workId, chapter.id) }
    var timedAvailable by remember { mutableStateOf(false) }
    var timedEnabled by remember { mutableStateOf(false) }
    LaunchedEffect(work.source) {
        if (work.downloaded || work.contentDomain == "live") return@LaunchedEffect
        try {
            val manifest = sourceCall(context) { s,r -> s.sourceManifest(work.source,r) }
            timedAvailable = JSONObject(manifest).optJSONObject("capabilities")?.optBoolean("danmaku") == true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { timedAvailable = false }
    }
    val writer = remember { PositionWriter(context, key, chapter.title, prefs.incognito || queue?.canSave?.invoke() == false) }
    val queueActions by rememberUpdatedState(queue)
    val selectChapter by rememberUpdatedState(select)
    val player = remember { createParkPlayer(context).apply { setSeekParameters(SeekParameters.EXACT) } }
    var resume by remember { mutableLongStateOf(0L) }
    var positionLoaded by remember { mutableStateOf(false) }
    var wantedPlay by remember { mutableStateOf(true) }
    var ready by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(false) }
    var stallRecoveries by remember { mutableIntStateOf(0) }
    var triedLines by remember { mutableStateOf(emptySet<Int>()) }
    var episodeSheetOpen by remember { mutableStateOf(false) }
    var lines by remember { mutableStateOf<VideoLines?>(null) }
    var web by remember { mutableStateOf<WebPlayback?>(null) }
    var fallbackWeb by remember { mutableStateOf<WebPlayback?>(null) }
    var options by remember { mutableStateOf(emptyList<VideoLine>()) }
    var local by remember { mutableStateOf<BundleFile?>(null) }
    var line by remember { mutableIntStateOf(-1) }
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var needsConfirmation by remember { mutableStateOf(false) }
    var requestedPage by remember { mutableStateOf<PlaybackConfirmation?>(null) }
    var playingRoute by remember { mutableStateOf<PlaybackSession?>(null) }
    DisposableEffect(requestedPage) {
        val page = requestedPage
        onDispose { page?.session?.close() }
    }
    var visiting by remember(work.source, chapter.id) { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<PlaybackConfirmation?>(null) }
    LaunchedEffect(visiting, work.source, chapter.id) {
        if (!visiting) return@LaunchedEffect
        if (requestedPage != null) return@LaunchedEffect
        var acquired: PlaybackConfirmation? = null
        try {
            sourceCall(context) { service, request ->
                acquired = service.playbackConfirmation(work.source, request)
            }
            confirmation = acquired
            awaitCancellation()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            visiting = false
            error = sourceMessage(failure)
        } finally {
            confirmation = null
            acquired?.session?.close()
        }
    }
    var saveError by remember { mutableStateOf(false) }
    var menu by rememberSaveable { mutableStateOf<String?>(null) }
    // 横滑拖进度时每 120 毫秒预览跳转一次，期间不逐次写进度，松手后保存最终位置。
    val seeking = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    var webPosition by rememberSaveable { mutableStateOf<Double?>(null) }
    var webPaused by rememberSaveable { mutableStateOf(true) }
    val audio=remember(context) { context.getSystemService(android.media.AudioManager::class.java) }
    val stream=android.media.AudioManager.STREAM_MUSIC
    fun streamVolume()=audio.getStreamVolume(stream).toFloat()/audio.getStreamMaxVolume(stream).coerceAtLeast(1)
    var unmutedVolume by rememberSaveable { mutableFloatStateOf(1f) }
    fun changeVolume(level:Float) {
        val max=audio.getStreamMaxVolume(stream)
        runCatching { audio.setStreamVolume(stream,Math.round(level.coerceIn(0f,1f)*max),0) }
    }
    fun mute() {
        val actual=streamVolume()
        if (actual>0) { unmutedVolume=actual;changeVolume(0f) } else changeVolume(unmutedVolume)
    }
    val fullscreen = displayMode != VideoDisplay.Inline
    val activity = LocalContext.current.activity()
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val multiWindow = remember(activity, configuration) { activity?.isInMultiWindowMode == true }
    // 网页视频全屏期间跟随设备横竖屏更新系统栏形态
    LaunchedEffect(web, fullscreen, configuration.orientation) {
        if (web != null && fullscreen) {
            val desired = if (configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                VideoDisplay.Landscape else VideoDisplay.Portrait
            if (displayMode != desired) changeDisplay(desired)
        }
    }
    DisposableEffect(activity, displayMode, multiWindow, windowFocusCount) {
        if (!fullscreen || activity == null) {
            barMemory.recorded = false
            return@DisposableEffect onDispose {}
        }
        val window = activity.window
        val bars = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        val portrait = displayMode == VideoDisplay.Portrait
        val barTypes = if (portrait) androidx.core.view.WindowInsetsCompat.Type.statusBars()
            else androidx.core.view.WindowInsetsCompat.Type.systemBars()
        val insets = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView)
        val status = androidx.core.view.WindowInsetsCompat.Type.statusBars()
        val nav = androidx.core.view.WindowInsetsCompat.Type.navigationBars()
        // 横竖屏全屏互切时，上一形态刚请求显示的系统栏尚未反映到窗口状态，只能沿用进入全屏前的记录。
        if (!barMemory.recorded) {
            barMemory.status = insets?.isVisible(status) != false
            barMemory.navigation = insets?.isVisible(nav) != false
            barMemory.recorded = true
        }
        val behavior = bars.systemBarsBehavior
        val prevLightNav = bars.isAppearanceLightNavigationBars
        val orientation = activity.requestedOrientation
        val rotate = web == null && !multiWindow
        if (rotate) activity.requestedOrientation = if (portrait) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        bars.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.isAppearanceLightNavigationBars = false
        bars.hide(barTypes)
        onDispose {
            if (rotate) activity.requestedOrientation = orientation
            bars.systemBarsBehavior = behavior
            bars.isAppearanceLightNavigationBars = prevLightNav
            if (barMemory.status) bars.show(status)
            if (barMemory.navigation) bars.show(nav)
        }
    }
    fun save(): Deferred<Boolean>? {
        if (!ready || seeking.get() || prefs.incognito || queueActions?.canSave?.invoke() == false) return null
        val end = player.duration.takeIf { it > 0 }?.div(1000)
        val result = writer.save(player.currentPosition.coerceAtLeast(0) / 1000, end)
        scope.launch { saveError = !result.await() }
        return result
    }
    fun leave(action: () -> Unit) {
        player.pause()
        val pending = save()
        scope.launch { if (pending?.await() != false) action() }
    }
    fun switchLine(index: Int) {
        if (index == line || index !in options.indices) return
        error = null
        needsConfirmation = false
        requestedPage = null
        if (ready) resume = player.currentPosition
        if (player.currentMediaItem != null) wantedPlay = player.playWhenReady
        save()
        ready = false
        player.stop()
        line = index
    }
    androidx.activity.compose.BackHandler { if (fullscreen) changeDisplay(VideoDisplay.Inline) else leave(back) }
    DisposableEffect(player, lifecycle) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) {
                    ready = true
                    stallRecoveries = 0
                }
                if (state == Player.STATE_ENDED) {
                    val pending = save()
                    if (allowAdvance && player.playWhenReady && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        val nextChapter = work.chapters.getOrNull(work.chapters.indexOfFirst { it.id == chapter.id } + 1)
                        if (nextChapter != null || queueActions?.next != null) {
                            scope.launch {
                                if (pending?.await() != false && allowAdvance && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                                    if (nextChapter != null) selectChapter(nextChapter.id) else queueActions?.next?.invoke()
                                }
                            }
                        }
                    }
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { if (!isPlaying && !seeking.get()) save() }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK && !seeking.get()) save()
            }
            override fun onPlayerError(failure: PlaybackException) {
                // 优先尝试剩余候选线路，其次尝试回退网页播放（对齐 v0.15.6）
                val nextLine = options.indices.firstOrNull { it != line && it !in triedLines }
                if (!ready && nextLine != null && lines != null) {
                    triedLines = triedLines + line
                    line = nextLine
                    return
                }
                val webFallback = fallbackWeb
                if (!ready && web == null && webFallback != null) {
                    web = webFallback
                    error = null
                    return
                }
                try {
                    playingRoute?.checkStream()
                    error = "媒体播放失败"
                } catch (problem: SourceFailure) {
                    needsConfirmation = problem is SourceFailure.ConfirmationRequired
                    error = sourceMessage(problem)
                }
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    if (player.currentMediaItem != null) wantedPlay = player.playWhenReady
                    player.pause()
                    save()
                }
                Lifecycle.Event.ON_START -> if (player.currentMediaItem != null && !appLocked) player.playWhenReady = wantedPlay
                else -> Unit
            }
        }
        player.addListener(listener)
        lifecycle.addObserver(observer)
        onDispose {
            save()
            player.removeListener(listener)
            lifecycle.removeObserver(observer)
            player.release()
            writer.close()
        }
    }
    LaunchedEffect(appLocked) {
        if (appLocked) {
            if (player.currentMediaItem != null) wantedPlay = player.playWhenReady
            player.pause()
            save()
        } else if (player.currentMediaItem != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            player.playWhenReady = wantedPlay
        }
    }
    // 8 秒持续缓冲自动恢复（最多 2 次，对齐 v0.15.6 video_session.dart）
    LaunchedEffect(buffering, ready, stallRecoveries, appLocked) {
        if (buffering && ready && !appLocked && stallRecoveries < 2 && player.playWhenReady) {
            delay(8000)
            if (buffering && player.playWhenReady && !appLocked) {
                stallRecoveries++
                val pos = player.currentPosition
                player.pause()
                player.seekTo(pos)
                player.play()
            }
        }
    }
    LaunchedEffect(player) {
        while (true) { delay(5000); if (player.isPlaying) save() }
    }
    LaunchedEffect(attempt) {
        val request = Request()
        val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { request.cancel() }
        }
        var acquired: VideoLines? = null
        try {
            error = null
            needsConfirmation = false
            requestedPage = null
            if (!positionLoaded) { resume=writer.resume();positionLoaded=true }
            if (work.downloaded) {
                local = withContext(Dispatchers.IO) { store.videoFile(key) }
            } else {
                withContext(Dispatchers.IO) {
                    acquired = AndroidSources.get(context).videoLines(work.source, work.workId, chapter.id, request)
                }
                val available = acquired!!.options()
                val restored = restoredVideoLine(available, options.getOrNull(line), line)
                val wb = acquired.webPlayback()
                fallbackWeb = wb
                web = if (available.isEmpty()) wb else null
                triedLines = emptySet()
                options = available
                lines = acquired
                line = restored
            }
            awaitCancellation()
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: StorageException) { error = storageMessage(failure) }
        catch (failure: SourceFailure) {
            needsConfirmation = failure is SourceFailure.ConfirmationRequired
            if (needsConfirmation) requestedPage = request.takePlaybackConfirmation()
            error = sourceMessage(failure)
        }
        catch (_: Exception) { error = "媒体播放失败" }
        finally {
            request.cancel()
            withContext(NonCancellable) { cancellation.cancelAndJoin() }
            lines = null
            web = null
            fallbackWeb = null
            local = null
            acquired?.close()
            request.close()
        }
    }
    LaunchedEffect(lines, line, local) {
        val file = local
        val available = lines
        if (file == null && (available == null || line < 0)) return@LaunchedEffect
        val request = Request()
        val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { request.cancel() }
        }
        var route: PlaybackSession? = null
        try {
            if(file!=null) {
                player.awaitVideoSurface()
                player.setMediaSource(offlineMediaSource(context,file),resume)
            } else {
                val uri=withContext(Dispatchers.IO) {
                    route = available!!.play(line, request)
                    Uri.parse(route.localUrl())
                }
                player.awaitVideoSurface()
                playingRoute = route
                player.setMediaItem(MediaItem.fromUri(uri), resume)
            }
            player.prepare()
            player.playWhenReady = wantedPlay && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            awaitCancellation()
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: SourceFailure) {
            val nextLine = options.indices.firstOrNull { it != line && it !in triedLines }
            if (nextLine != null && lines != null && failure !is SourceFailure.ConfirmationRequired) {
                triedLines = triedLines + line
                line = nextLine
            } else if (fallbackWeb != null && failure !is SourceFailure.ConfirmationRequired) {
                web = fallbackWeb
                error = null
            } else {
                needsConfirmation = failure is SourceFailure.ConfirmationRequired
                error = sourceMessage(failure)
            }
        }
        catch (_: Exception) {
            val nextLine = options.indices.firstOrNull { it != line && it !in triedLines }
            if (nextLine != null && lines != null) {
                triedLines = triedLines + line
                line = nextLine
            } else if (fallbackWeb != null) {
                web = fallbackWeb
                error = null
            } else error = "媒体播放失败"
        }
        finally {
            request.cancel()
            withContext(NonCancellable) { cancellation.cancelAndJoin() }
            if (playingRoute === route) playingRoute = null
            route?.revoke()
            route?.close()
            request.close()
        }
    }
    var translation by rememberSaveable { mutableStateOf(PageTranslation.Default) }
    val playerBounds = when (displayMode) {
        VideoDisplay.Inline -> Modifier.fillMaxSize().systemBarsPadding()
        VideoDisplay.Portrait -> Modifier.fillMaxSize().navigationBarsPadding()
        VideoDisplay.Landscape -> Modifier.fillMaxSize()
    }
    Column(playerBounds) {
        val webTarget = web
        if (!fullscreen && webTarget != null) Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            ParkBackButton(prefs) { leave(back) }
            Box(Modifier.weight(1f)) {
                RemoteText(work.title, translation.enabled(prefs), prefs, MaterialTheme.typography.titleLarge.copy(
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Serif,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), maxLines = 1)
            }
            PageTranslationAction(prefs, translation, true) { translation = it }
            queue?.let { ParkTool(it.label, onClick = it.open) }
            IconButton(onClick = {
                webPosition = null
                webPaused = true
                attempt++
            }) { Icon(painterResource(R.drawable.refresh_action), prefs.tr("刷新")) }
        } else if (!fullscreen) Row(Modifier.fillMaxWidth().heightIn(min = 56.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            ParkBackButton(prefs) { leave(back) }
            ParkBarTitle(prefs.tr("播放"))
            PageTranslationAction(prefs, translation, true) { translation = it }
            queue?.let { ParkTool(it.label, onClick = it.open) }
        }
        val activeTranslation = translation.enabled(prefs)
        val detailsBody: @Composable ColumnScope.() -> Unit = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(ParkGap.page),
                verticalArrangement = Arrangement.spacedBy(ParkGap.m),
            ) {
                RemoteText(
                    work.title,
                    activeTranslation,
                    prefs,
                    MaterialTheme.typography.titleLarge.copy(
                        fontFamily = FontFamily.Serif,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    ),
                    selectable = true,
                )
                val authors = remember(detail) {
                    val list = detail?.optJSONArray("authors")?.strings().orEmpty()
                    if (list.isNotEmpty()) list else listOfNotNull(detail?.optString("author")?.takeIf(String::isNotBlank))
                }
                if (authors.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                        verticalArrangement = Arrangement.spacedBy(ParkGap.xs),
                    ) {
                        for (author in authors) {
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ) {
                                Text(
                                    author,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
                if (work.chapters.size > 1) {
                    ParkSecondaryButton(onClick = { episodeSheetOpen = true }) {
                        Icon(painterResource(R.drawable.video_episodes), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(ParkGap.xs))
                        Text("${prefs.tr("选集")} · ${chapter.title}", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
                val metaParts = buildList {
                    detail?.optLong("views")?.takeIf { it > 0 }?.let { add(prefs.tr("{count} 次观看", mapOf("count" to it.toString()))) }
                    detail?.optString("uploaded")?.takeIf(String::isNotBlank)?.let { add(it) }
                    if (work.downloaded) add(prefs.tr("离线播放"))
                    options.getOrNull(line)?.label?.takeIf(String::isNotBlank)?.let { add(it) }
                }
                if (metaParts.isNotEmpty()) {
                    Text(
                        metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val descText = description.ifBlank { detail?.optString("description").orEmpty() }
                if (descText.isNotBlank()) {
                    var descExpanded by rememberSaveable(work.workId) { mutableStateOf(false) }
                    var descOverflow by remember { mutableStateOf(false) }
                    Column(verticalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
                        RemoteText(
                            descText,
                            activeTranslation,
                            prefs,
                            MaterialTheme.typography.bodyMedium,
                            maxLines = if (descExpanded) Int.MAX_VALUE else 3,
                            selectable = descExpanded,
                            onOverflow = { if (it) descOverflow = true },
                        )
                        if (descOverflow || descExpanded) {
                            TextButton(
                                onClick = { descExpanded = !descExpanded },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(prefs.tr(if (descExpanded) "收起简介" else "展开简介"))
                            }
                        }
                    }
                }
            }
        }
        if (error == null && webTarget != null) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val stageHeight = minOf(maxWidth * 9 / 16, maxHeight * .68f)
                Column(Modifier.fillMaxSize()) {
                    Box(if (fullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(stageHeight)) {
                        key(webTarget) {
                            WebVideo(webTarget, work.source, prefs, webPosition, webPaused, { seconds, paused ->
                                webPosition = seconds
                                webPaused = paused
                            }, onFullscreen = { expanded ->
                                changeDisplay(when {
                                    !expanded -> VideoDisplay.Inline
                                    configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE -> VideoDisplay.Landscape
                                    else -> VideoDisplay.Portrait
                                })
                            }, onFailure = { error = it })
                        }
                    }
                    if (!fullscreen) detailsBody()
                }
            }
        } else if (error == null) {
            val menuColors = rememberVideoMenuColors()
            val chapterIndex = work.chapters.indexOfFirst { it.id == chapter.id }
            val chapterTitles = remember(work.chapters) { work.chapters.map { it.title } }
            val qualityLabels = remember(options) { options.map { it.label } }
            val hostActivity = requireNotNull(activity)
            val keyFocus = remember { androidx.compose.ui.focus.FocusRequester() }
            val keyTarget = remember { java.util.concurrent.atomic.AtomicReference<VideoControls?>() }
            LaunchedEffect(Unit) { runCatching { keyFocus.requestFocus() } }
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val stageHeight = minOf(maxWidth * 9 / 16, maxHeight * 0.60f)
                Column(Modifier.fillMaxSize()) {
                    Box(
                        (if (fullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(stageHeight))
                            .onKeyEvent { keyTarget.get()?.handleKey(it.nativeKeyEvent) == true }
                            .focusRequester(keyFocus)
                            .focusable()
                    ) {
                        AndroidView(factory = { _ ->
                            VideoControls(
                                hostActivity, player,
                                { prefs.tr(it) },
                                { key, params -> prefs.tr(key, params) },
                                { prefs.videoLongPressSpeed.toFloat() },
                                { prefs.videoDoubleTapSeekSeconds * 1000L },
                                menuColors,
                            ).apply {
                                onFullscreen = { expanded ->
                                    val size = player.videoSize
                                    changeDisplay(when {
                                        !expanded -> VideoDisplay.Inline
                                        size.width > 0 && size.width * size.pixelWidthHeightRatio < size.height -> VideoDisplay.Portrait
                                        else -> VideoDisplay.Landscape
                                    })
                                }
                                onRotate = { changeDisplay(if (hostActivity.resources.configuration.orientation ==
                                    android.content.res.Configuration.ORIENTATION_LANDSCAPE) VideoDisplay.Portrait else VideoDisplay.Landscape) }
                                onEpisode = { index -> work.chapters.getOrNull(index)?.let { target -> leave { select(target.id) } } }
                                onOpenEpisodesSheet = { episodeSheetOpen = true }
                                onQuality = { index -> switchLine(index) }
                                onSpeed = { changeSpeed(it) }
                                onScrub = { active ->
                                    seeking.set(active)
                                    if (!active) save()
                                }
                                this.volume = ::streamVolume
                                this.changeVolume = ::changeVolume
                                this.mute = ::mute
                                setOffline(work.downloaded)
                                keyTarget.set(this)
                            }.view.apply { onTouchDown = { runCatching { keyFocus.requestFocus() } } }
                        }, update = { view ->
                            view.controls?.apply {
                                setColors(menuColors)
                                setDanmaku(timedAvailable,timedEnabled,{ timedEnabled = !timedEnabled })
                                setTitle(work.title)
                                setEpisodes(chapterTitles, chapterIndex)
                                setQualities(if (lines != null) qualityLabels else emptyList(), line)
                                setQueue(queue?.label, queue?.open)
                                setQueueSteps(
                                    queue?.previous?.let { prev -> { leave(prev) } },
                                    queue?.next?.let { next -> { leave(next) } },
                                )
                                setLoading(!ready && error == null)
                                setSpeed(speed)
                                setFullscreen(fullscreen)
                            }
                        }, onRelease = {
                            keyTarget.set(null)
                            it.onTouchDown = null
                            it.controls?.release()
                        }, modifier = Modifier.fillMaxSize())
                        if (timedAvailable && timedEnabled && !appLocked)
                            TimedMessages(player, work.source, work.workId, chapter.id, prefs)
                    }
                    if (!fullscreen) detailsBody()
                }
            }
        } else {
            fun retryPlayback() {
                if (ready) {
                    resume = player.currentPosition
                    wantedPlay = player.playWhenReady
                }
                ready = false
                player.stop()
                attempt++
            }
            Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                Box(Modifier.weight(1f)) { Failure(error!!, prefs::tr, ::retryPlayback) }
                if (needsConfirmation) {
                    ParkButton(onClick = { visiting = true }, enabled = !visiting) { Text(prefs.tr("去确认")) }
                }
                queue?.next?.let { TextButton(onClick = it) { Text(prefs.tr("跳过")) } }
            }
            if (visiting) (requestedPage ?: confirmation)?.let { page ->
                ManualSitePage(page.url, prefs, "重新读取原内容",
                    cancel = { visiting = false },
                    finish = {
                        visiting = false
                        retryPlayback()
                    },
                    playback = page)
            }
        }
        if (queue?.saveFailed == true) Text(prefs.tr("保存失败"))
        if (saveError) TextButton(onClick = { save() }) { Text(prefs.tr("保存失败，请重试")) }
        val fallbackControls = webTarget != null || error != null
        if (!fullscreen || error != null) Row(Modifier.displayCutoutPadding().horizontalScroll(rememberScrollState())) {
            if (!fallbackControls && work.chapters.size > 1) {
                FilterChip(selected = autoplay, onClick = { changeAutoplay(!autoplay) },
                    label = { Text(prefs.tr("自动连播")) })
            }
            queue?.previous?.let { TextButton(onClick = { leave(it) }) { Text(prefs.tr("上一集")) } }
            queue?.next?.let { TextButton(onClick = { leave(it) }) { Text(prefs.tr("下一集")) } }
            // 网页播放和原生播放失败时没有画面控制层，仍允许切集和换线路。
            if (fallbackControls && work.chapters.size > 1) Box {
                TextButton(onClick = { menu = "episodes" }) { Text(prefs.tr("选集")) }
                DropdownMenu(menu == "episodes", { menu = null }) {
                    val index=work.chapters.indexOfFirst { it.id==chapter.id }
                    for ((offset,label) in listOf(-1 to "上一集",1 to "下一集")) {
                        val target=work.chapters.getOrNull(index+offset)
                        DropdownMenuItem(text={Text(prefs.tr(label))},enabled=target!=null,onClick={
                            menu=null
                            target?.let { leave { select(it.id) } }
                        })
                    }
                    work.chapters.forEach { row -> DropdownMenuItem(text = { Text(row.title) }, onClick = {
                        menu = null
                        if (row.id != chapter.id) leave { select(row.id) }
                    }) }
                }
            }
            if (fallbackControls && lines != null && options.size > 1) Box {
                TextButton(onClick = { menu = "quality" }) { Text(options.getOrNull(line)?.label ?: prefs.tr("清晰度")) }
                DropdownMenu(menu == "quality", { menu = null }) {
                    options.forEachIndexed { index, option -> DropdownMenuItem(text = { Text(option.label) }, onClick = {
                        menu = null
                        switchLine(index)
                    }) }
                }
            }
        }
        if (episodeSheetOpen && work.chapters.size > 1) {
            VideoEpisodeSheet(
                store = store,
                work = work,
                currentChapterId = chapter.id,
                prefs = prefs,
                translate = translation.enabled(prefs),
                dismiss = { episodeSheetOpen = false },
                onSelect = { targetId ->
                    episodeSheetOpen = false
                    if (targetId != chapter.id) leave { select(targetId) }
                },
            )
        }
    }
}

/**
 * Direct Compose port of v0.15.6 `VideoEpisodeSheet` (`lib/ui/video/video_episode_sheet.dart`):
 * Adaptive bottom sheet (75% height), active play icon, translated title, `看到 m:ss` resume subtitle,
 * and `已下载` status badge.
 */
@Composable
internal fun VideoEpisodeSheet(
    store: ProgressStore,
    work: LibraryWork,
    currentChapterId: String,
    prefs: ReaderPreferences,
    translate: Boolean,
    dismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val progressMap by produceState(emptyMap<String, Long>(), work.source, work.workId) {
        value = runCatching {
            withContext(Dispatchers.IO) {
                work.chapters.mapNotNull { ch ->
                    val pos = store.read(ChapterKey(work.source, work.workId, ch.id))?.positionSeconds ?: 0L
                    if (pos > 0L) ch.id to pos else null
                }.toMap()
            }
        }.getOrDefault(emptyMap())
    }
    val downloadedIds by produceState(emptySet<String>(), work.source, work.workId) {
        value = runCatching {
            withContext(Dispatchers.IO) {
                if (work.downloaded) work.chapters.map { it.id }.toSet()
                else work.chapters.filter { ch ->
                    runCatching { store.videoFile(ChapterKey(work.source, work.workId, ch.id)) }.isSuccess
                }.map { it.id }.toSet()
            }
        }.getOrDefault(emptySet())
    }
    val initialIdx = remember(work.chapters, currentChapterId) {
        work.chapters.indexOfFirst { it.id == currentChapterId }.coerceAtLeast(0)
    }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = (initialIdx - 2).coerceAtLeast(0))

    AdaptiveSheet(onDismiss = dismiss, prefs = prefs, maxHeightFraction = 0.75f) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = ParkGap.page, end = ParkGap.xs, top = ParkGap.xs),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text(
                prefs.tr("选集"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = dismiss) {
                Icon(painterResource(R.drawable.close_action), prefs.tr("关闭"))
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        androidx.compose.foundation.lazy.LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(bottom = ParkGap.page),
        ) {
            items(work.chapters.size, key = { work.chapters[it].id }) { idx ->
                val ep = work.chapters[idx]
                val active = ep.id == currentChapterId
                val sec = progressMap[ep.id]
                val offline = ep.id in downloadedIds
                val colors = MaterialTheme.colorScheme
                ListItem(
                    colors = ListItemDefaults.colors(
                        containerColor = if (active) colors.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                        headlineColor = if (active) colors.onSecondaryContainer else colors.onSurface,
                        leadingIconColor = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    ),
                    modifier = Modifier.clickable { onSelect(ep.id) },
                    leadingContent = {
                        Icon(
                            painterResource(if (active) R.drawable.play_action else R.drawable.play_circle),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    headlineContent = {
                        if (translate) {
                            RemoteText(
                                ep.title, true, prefs,
                                maxLines = 2, cardTitle = true, silentFailure = true,
                            )
                        } else {
                            Text(ep.title, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                    },
                    supportingContent = sec?.let { s ->
                        {
                            val mins = (s / 60L).toString()
                            val secs = (s % 60L).toString().padStart(2, '0')
                            Text(
                                prefs.tr("看到 {value0}:{value1}", mapOf("value0" to mins, "value1" to secs)),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    },
                    trailingContent = if (offline) {
                        {
                            Text(
                                prefs.tr("已下载"),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    } else null,
                )
            }
        }
    }
}
