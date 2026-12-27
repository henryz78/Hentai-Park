package com.hentaipark.hentai_park

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import uniffi.park_ffi.*
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal data class MovieClip(
    val work: String,
    val episode: String,
    val title: String,
    val item: JSONObject,
    val attachment: JSONObject? = null,
    val videoIndex: Int? = null,
) {
    val identity get() = work to (videoIndex?.let { "postVideo:$it" } ?: episode)
    val coverUrl: String
        get() = attachment?.optString("preview")?.takeIf { it.isNotBlank() }
            ?: item.optString("cover")
}

internal fun postClips(rows: List<JSONObject>): List<MovieClip> = rows.flatMap { post ->
    val id = post.optString("id")
    val media = post.optJSONArray("media") ?: return@flatMap emptyList()
    var videoCount = 0
    if (id.isBlank()) emptyList() else (0 until media.length()).mapNotNull { index ->
        val attachment = media.optJSONObject(index) ?: return@mapNotNull null
        if (attachment.optString("type") != "video") return@mapNotNull null
        val videoIndex = post.optInt("postVideoIndex", videoCount++)
        val mediaIndex = post.optInt("postVideoMediaIndex", index)
        val episode = (attachment.opt("episodeId") as? String)?.takeIf { it.isNotBlank() }
        val url = attachment.opt("url") as? String
        if (episode == null && url.isNullOrBlank() && attachment.optJSONObject("resource") == null) {
            return@mapNotNull null
        }
        MovieClip(
            work = id,
            episode = episode ?: "media:$mediaIndex",
            title = post.optString("title").ifBlank { post.optString("text") },
            item = post,
            attachment = attachment,
            videoIndex = videoIndex,
        )
    }
}

@Composable
private fun ApplyDarkSystemBars(window: android.view.Window?, view: android.view.View, lifecycle: Lifecycle) {
    val windowFocusCount = LocalWindowFocusCount.current
    DisposableEffect(window, view, lifecycle, windowFocusCount) {
        fun showDarkBars() {
            val w = window ?: return
            val controller = WindowCompat.getInsetsController(w, view)
            controller.show(WindowInsetsCompat.Type.systemBars())
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                w.isNavigationBarContrastEnforced = false
            }
            if (Build.VERSION.SDK_INT < 35) {
                @Suppress("DEPRECATION")
                w.statusBarColor = Color.Black.toArgb()
                @Suppress("DEPRECATION")
                w.navigationBarColor = Color.Black.toArgb()
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) showDarkBars()
        }
        lifecycle.addObserver(observer)
        showDarkBars()
        onDispose { lifecycle.removeObserver(observer) }
    }
}

@Composable
internal fun PostVideoSequence(
    store: ProgressStore,
    prefs: ReaderPreferences,
    source: String,
    initialRows: List<JSONObject>,
    initialPage: Int,
    initialCursor: String?,
    initialMore: Boolean,
    post: Boolean,
    initialItem: JSONObject?,
    requiresCursor: Boolean = false,
    blocked: (JSONObject) -> String?,
    load: suspend (Int, String?) -> JSONObject,
    scopeTitle: String? = null,
    site: JSONObject? = null,
    images: SourceImages? = null,
    catalog: List<JSONObject> = emptyList(),
    onSearch: (() -> Unit)? = null,
    onOpenDetail: ((JSONObject) -> Unit)? = null,
    onSettingsChanged: (() -> Unit)? = null,
    back: () -> Unit,
) {
    val context = LocalContext.current
    var rows by remember { mutableStateOf((initialRows + listOfNotNull(initialItem)).distinctBy { it.optString("id") }) }
    var page by remember { mutableIntStateOf(initialPage) }
    var cursor by remember { mutableStateOf(initialCursor) }
    var more by remember { mutableStateOf(initialMore) }
    var generation by remember { mutableIntStateOf(0) }
    var request by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var gaps by remember { mutableIntStateOf(0) }
    var reveal by rememberSaveable { mutableStateOf(false) }
    var accepted by rememberSaveable { mutableStateOf(false) }
    var checkInitial by rememberSaveable { mutableStateOf(initialItem != null && blocked(initialItem) != null) }
    val visited = remember(generation) { mutableSetOf<String>().apply { if (page > 0) cursor?.let(::add) } }
    val clips = remember(rows, reveal, accepted, prefs.filterJson) {
        val allowed = rows.filter { row ->
            reveal || blocked(row) == null || accepted && row.optString("id") == initialItem?.optString("id")
        }
        if (post) {
            postClips(allowed).distinctBy { it.identity }
        } else {
            allowed.map { row ->
                val item = JSONObject(row.toString()).put("mediaKind", "video").put("contentDomain", "shortvideo")
                MovieClip(item.getString("id"), "_", item.optString("title"), item)
            }
        }
    }
    var focusWork by rememberSaveable { mutableStateOf(initialItem?.optString("id")) }
    var focusPart by rememberSaveable { mutableStateOf<String?>(null) }
    fun next() {
        if (!busy && more && error == null && gaps < 3) {
            busy = true
            request++
        }
    }
    fun refresh() {
        generation++
        page = 0
        cursor = null
        more = true
        error = null
        gaps = 0
        rows = emptyList()
        focusWork = null
        focusPart = null
        accepted = false
        busy = true
        request++
    }
    fun toggle() {
        reveal = !reveal
        gaps = 0
        showParkToast(context, prefs.tr(if (reveal) "已显示屏蔽内容" else "已隐藏屏蔽内容"))
    }
    LaunchedEffect(request) {
        if (request == 0) return@LaunchedEffect
        val epoch = generation
        try {
            val result = load(page + 1, cursor)
            if (epoch != generation) return@LaunchedEffect
            val fresh = result.optJSONArray("items").objects() +
                result.optJSONArray("sections").objects().flatMap { it.optJSONArray("items").objects() }
            val seen = rows.mapTo(mutableSetOf()) { it.optString("id") }
            val unique = fresh.filter { it.optString("id").isNotBlank() && seen.add(it.getString("id")) }
            val matched = unique.filter { reveal || blocked(it) == null }
            gaps = if (if (post) postClips(matched).isEmpty() else matched.isEmpty()) gaps + 1 else 0
            rows = rows + unique
            val token = result.optString("cursor").takeUnless { result.isNull("cursor") || it.isBlank() }
            val hasNext = result.optBoolean("hasNext")
            more = hasNext && (if (token == null) !requiresCursor else visited.add(token))
            if (hasNext && !more) error = "分页链接无效"
            cursor = token
            page++
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (epoch == generation) error = sourceMessage(e)
        } finally {
            if (epoch == generation) busy = false
        }
    }
    val activeIndex = clips.indexOfFirst { it.work == focusWork && (focusPart == null || it.identity.second == focusPart) }
    var restoringFocus by remember { mutableStateOf(focusWork != null && activeIndex < 0) }
    val findingFocus = restoringFocus && activeIndex < 0 && (more || error != null)
    LaunchedEffect(activeIndex, more, error, gaps) {
        if (activeIndex >= 0 || !more && error == null || gaps >= 3) restoringFocus = false
    }
    val nearEnd = clips.isEmpty() || findingFocus || activeIndex >= clips.size - maxOf(3, prefs.shortPreload + 1)
    LaunchedEffect(page, busy, checkInitial, nearEnd) {
        if (!checkInitial && nearEnd) next()
    }
    if (checkInitial && initialItem != null) {
        val cancelBlocked = {
            checkInitial = false
            focusWork = null
            restoringFocus = false
        }
        ReaderTheme(prefs, dark = true) {
            AlertDialog(
                onDismissRequest = cancelBlocked,
                title = { Text(prefs.tr("内容已屏蔽")) },
                text = {
                    Text(prefs.tr("包含已屏蔽的内容：{tags}", mapOf("tags" to blocked(initialItem).orEmpty())))
                },
                confirmButton = {
                    Button(onClick = { accepted = true; checkInitial = false }) { Text(prefs.tr("继续")) }
                },
                dismissButton = {
                    TextButton(onClick = cancelBlocked) { Text(prefs.tr("取消")) }
                },
            )
        }
        return
    }
    val action = if (error != null) "重试" else if (more && !busy && gaps >= 3) "继续加载" else null
    val advance = {
        if (error != null && !more) refresh()
        else {
            error = null
            gaps = 0
            next()
        }
    }
    val toggleLabel = if (reveal) "隐藏已屏蔽内容" else "显示已屏蔽内容"
    val allFiltered = rows.isNotEmpty() && clips.isEmpty()
    val resolvedTitle = scopeTitle?.takeIf { it.isNotBlank() }
        ?: site?.optString("name")?.takeIf { it.isNotBlank() }
        ?: prefs.tr("短视频")

    if (clips.isEmpty() || findingFocus) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        var showShortSettings by remember { mutableStateOf(false) }
        var showSiteSettings by remember { mutableStateOf(false) }
        Dialog(
            onDismissRequest = back,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            val dialogView = LocalView.current
            val dialogWindow = (dialogView.parent as? DialogWindowProvider)?.window
            ApplyDarkSystemBars(dialogWindow, dialogView, lifecycle)
            ReaderTheme(prefs, dark = true) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    ShortVideoTailContent(
                        prefs = prefs,
                        loading = busy || findingFocus,
                        error = error,
                        hasMore = more,
                        allFiltered = allFiltered,
                        searchOnly = !post && prefs.dataSavingMode == "super",
                        onLoadMore = advance,
                        onRefresh = ::refresh,
                        modifier = Modifier.fillMaxSize().systemBarsPadding(),
                    )
                    ShortVideoTopBar(
                        title = resolvedTitle,
                        prefs = prefs,
                        showInfo = true,
                        drama = false,
                        showBlocked = reveal,
                        translation = null,
                        onTranslationChange = null,
                        onBack = back,
                        onToggleBlocked = ::toggle,
                        onSearch = onSearch,
                        onRefresh = ::refresh,
                        onShortSettings = { showShortSettings = true },
                        onSiteSettings = { showSiteSettings = true },
                    )
                    if (showShortSettings) {
                        ShortVideoSettingsSheet(prefs) { showShortSettings = false }
                    }
                    if (showSiteSettings) {
                        ShortVideoSiteSettingsDialog(source, prefs, { showSiteSettings = false }) {
                            onSettingsChanged?.invoke()
                            refresh()
                        }
                    }
                }
            }
        }
    } else key(generation) {
        VerticalMovies(
            store = store,
            source = source,
            clips = clips,
            initial = activeIndex.coerceAtLeast(0),
            drama = false,
            prefs = prefs,
            more = ::next,
            back = back,
            pageAction = action,
            pageClicked = advance,
            focused = { focusWork = it.work; focusPart = it.identity.second },
            refresh = ::refresh,
            toggle = ::toggle,
            toggleLabel = toggleLabel,
            showBlocked = reveal,
            restoreByIdentity = true,
            scopeTitle = resolvedTitle,
            site = site,
            images = images,
            catalog = catalog,
            hasMore = more,
            loadingMore = busy,
            feedError = error,
            allFiltered = allFiltered,
            searchOnly = !post && prefs.dataSavingMode == "super",
            onSearch = onSearch,
            onOpenDetail = onOpenDetail,
            onSettingsChanged = onSettingsChanged,
        )
    }
}

@Composable
private fun ShortVideoTailContent(
    prefs: ReaderPreferences,
    loading: Boolean,
    error: String?,
    hasMore: Boolean,
    allFiltered: Boolean,
    searchOnly: Boolean,
    onLoadMore: () -> Unit,
    onRefresh: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Box(modifier.padding(ParkGap.page), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            when {
                error != null -> {
                    Text(
                        text = prefs.tr(error),
                        color = Color.White,
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(ParkGap.l))
                    Button(onClick = onLoadMore) { Text(prefs.tr("重试")) }
                }
                loading -> {
                    CircularProgressIndicator(color = Color.White)
                }
                else -> {
                    val message = when {
                        allFiltered -> "内容已屏蔽"
                        searchOnly -> "超级省流"
                        hasMore -> "当前页没有可显示的短视频，可继续加载"
                        else -> "暂时没有更多短视频"
                    }
                    Text(
                        text = prefs.tr(message),
                        color = Color.White,
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center,
                    )
                    if (hasMore) {
                        Spacer(Modifier.height(ParkGap.s))
                        TextButton(onClick = onLoadMore) { Text(prefs.tr("继续加载")) }
                    }
                    if (onRefresh != null) {
                        Spacer(Modifier.height(ParkGap.l))
                        Button(onClick = onRefresh) {
                            Icon(painterResource(R.drawable.refresh_action), null, Modifier.size(18.dp))
                            Spacer(Modifier.width(ParkGap.s))
                            Text(prefs.tr("刷新"))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShortVideoInfoButton(
    showInfo: Boolean,
    prefs: ReaderPreferences,
    onClick: () -> Unit,
) {
    val label = prefs.tr(if (showInfo) "仅视频" else "带信息")
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(ParkRadii.small),
        color = ParkScrims.control,
        contentColor = ParkScrims.onScrim,
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 36.dp)
            .semantics {
                role = Role.Button
                stateDescription = label
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = ParkGap.s, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                painterResource(if (showInfo) R.drawable.subtitles_off else R.drawable.video_captions),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = ParkScrims.onScrim,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = ParkScrims.onScrim,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ShortVideoTopBar(
    title: String,
    prefs: ReaderPreferences,
    showInfo: Boolean,
    drama: Boolean,
    showBlocked: Boolean,
    translation: PageTranslation?,
    onTranslationChange: ((PageTranslation) -> Unit)?,
    onBack: () -> Unit,
    onToggleBlocked: (() -> Unit)?,
    onSearch: (() -> Unit)?,
    onRefresh: (() -> Unit)?,
    onShortSettings: (() -> Unit)?,
    onSiteSettings: (() -> Unit)?,
    dramaSpeed: Float = 1f,
    onDramaSpeedClick: (() -> Unit)? = null,
    onDramaEpisodesClick: (() -> Unit)? = null,
) {
    var menu by remember { mutableStateOf(false) }
    Box(
        Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    0f to ParkScrims.strong,
                    0.6f to ParkScrims.faint,
                    1f to Color.Transparent,
                )
            )
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .padding(end = ParkGap.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.back_action), prefs.tr("返回"), tint = Color.White)
            }
            Text(
                text = title,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (showInfo) {
                if (drama) {
                    if (onDramaSpeedClick != null) {
                        val speedLabel = if (dramaSpeed % 1f == 0f) "${dramaSpeed.toInt()}x" else "${dramaSpeed}x"
                        TextButton(onClick = onDramaSpeedClick) {
                            Text(speedLabel, color = Color.White, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    if (onDramaEpisodesClick != null) {
                        IconButton(onClick = onDramaEpisodesClick) {
                            Icon(painterResource(R.drawable.video_episodes), prefs.tr("选集"), tint = Color.White)
                        }
                    }
                } else {
                    if (onToggleBlocked != null) {
                        IconButton(onClick = onToggleBlocked) {
                            Icon(
                                painterResource(if (showBlocked) R.drawable.visibility else R.drawable.visibility_off),
                                prefs.tr(if (showBlocked) "隐藏已屏蔽内容" else "显示已屏蔽内容"),
                                tint = Color.White,
                            )
                        }
                    }
                    if (translation != null && onTranslationChange != null) {
                        PageTranslationAction(prefs, translation, icon = true, tint = Color.White, change = onTranslationChange)
                    }
                    if (onSearch != null) {
                        IconButton(onClick = onSearch) {
                            Icon(painterResource(R.drawable.search_action), prefs.tr("搜索"), tint = Color.White)
                        }
                    }
                    Box {
                        IconButton(onClick = { menu = true }) {
                            Icon(painterResource(R.drawable.more_action), prefs.tr("更多"), tint = Color.White)
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (onRefresh != null) {
                                DropdownMenuItem(
                                    text = { Text(prefs.tr("刷新")) },
                                    onClick = { menu = false; onRefresh() },
                                )
                            }
                            if (onShortSettings != null) {
                                DropdownMenuItem(
                                    text = { Text(prefs.tr("短视频设置")) },
                                    onClick = { menu = false; onShortSettings() },
                                )
                            }
                            if (onSiteSettings != null) {
                                DropdownMenuItem(
                                    text = { Text(prefs.tr("站点设置")) },
                                    onClick = { menu = false; onSiteSettings() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShortVideoSettingsSheet(prefs: ReaderPreferences, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    fun save(block: suspend () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                block()
            } finally {
                saving = false
            }
        }
    }
    AdaptiveSheet(onDismiss = dismiss, prefs = prefs, darkTheme = true, maxHeightFraction = 0.6f) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ParkGap.page, vertical = ParkGap.m)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(ParkGap.m),
        ) {
            Text(prefs.tr("短视频设置"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            HorizontalDivider()
            SettingChoice(
                prefs.tr("预加载视频数"),
                prefs.shortPreload,
                (0..20).associateWith(Int::toString),
                !saving,
            ) { save { prefs.shortVideoCount(true, it) } }
            SettingChoice(
                prefs.tr("保留已看视频数"),
                prefs.shortRetain,
                (0..5).associateWith(Int::toString),
                !saving,
            ) { save { prefs.shortVideoCount(false, it) } }
        }
    }
}

// 标题和按钮盖在翻页区上方。把触摸同时交给下面的翻页区，手指落在文字或按钮上也能上下滑。
private class OverlayTouch {
    var pointer: PointerId? = null
}

private data class ShareTouchWithPager(val touch: OverlayTouch) : ModifierNodeElement<ShareTouchNode>() {
    override fun create() = ShareTouchNode(touch)
    override fun update(node: ShareTouchNode) { node.touch = touch }
}

private class ShareTouchNode(var touch: OverlayTouch) : Modifier.Node(), PointerInputModifierNode {
    override fun sharePointerInputWithSiblings() = true
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass == PointerEventPass.Initial) {
            pointerEvent.changes.firstOrNull { it.changedToDownIgnoreConsumed() }?.let { touch.pointer = it.id }
        }
    }
    override fun onCancelPointerInput() { touch.pointer = null }
}

// 读屏按手指位置找控件。底部触摸同时交给翻页区时会找不到按钮，所以开着读屏就不共享。
@Composable
private fun rememberTouchExploration(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
    var enabled by remember(manager) { mutableStateOf(manager.isTouchExplorationEnabled) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        manager.addTouchExplorationStateChangeListener(listener)
        enabled = manager.isTouchExplorationEnabled
        onDispose { manager.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

@Composable
private fun ShortVideoSiteSettingsDialog(
    source: String,
    prefs: ReaderPreferences,
    dismiss: () -> Unit,
    onChanged: () -> Unit,
) {
    var dirty by rememberSaveable(source) { mutableStateOf(false) }
    val close = {
        dismiss()
        if (dirty) onChanged()
    }
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize()) {
            SourceOptions(source, prefs, onSourceChanged = { dirty = true }, leave = close)
        }
    }
}

private class ClipSlot {
    var player by mutableStateOf<ExoPlayer?>(null)
    var ready by mutableStateOf(false)
    var playing by mutableStateOf(false)
    var buffering by mutableStateOf(false)
    var ended by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var durationMs by mutableLongStateOf(0L)
    var original by mutableStateOf<PlaybackConfirmation?>(null)
    var problem by mutableStateOf<SourceFailure?>(null)
    var retry: () -> Unit = {}
    var writer: PositionWriter? = null
    var visited = false
    var autoRetried = false
    fun save() {
        val p = player ?: return
        if (visited && ready) {
            writer?.save(
                p.currentPosition.coerceAtLeast(0L) / 1000L,
                p.duration.takeIf { it > 0L }?.div(1000L),
            )
        }
    }
}

private suspend fun prepareClip(
    context: Context,
    source: String,
    clip: MovieClip,
    prefs: ReaderPreferences,
    slot: ClipSlot,
    preparing: Semaphore?,
    loop: Boolean,
    pool: Int,
    initialSpeed: Float = 1f,
) = coroutineScope {
    val request = Request()
    val cancel = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            request.cancel()
        }
    }
    var route: PlaybackSession? = null
    var post: PostVideo? = null
    val writer = PositionWriter(context, ChapterKey(source, clip.work, clip.episode), clip.title, prefs.incognito)
    var player: ExoPlayer? = null

    suspend fun attachAndPrepare(address: String, resume: Long): Boolean {
        val p = createParkPlayer(context, pool)
        player = p
        if (loop) p.repeatMode = Player.REPEAT_MODE_ONE
        if (initialSpeed != 1f) p.setPlaybackSpeed(initialSpeed)
        slot.writer = writer
        // 下面的 snapshotFlow 只能感知快照状态，普通变量改了它不会醒。
        var lineFailed by mutableStateOf(false)
        var lineReady by mutableStateOf(false)
        var adjustedResume = false
        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                slot.playing = isPlaying
            }
            override fun onPlaybackStateChanged(state: Int) {
                slot.buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) {
                    val dur = p.duration.coerceAtLeast(0L)
                    slot.durationMs = dur
                    if (!adjustedResume && resume > 0L && dur > 0L && resume >= dur - 1000L) {
                        adjustedResume = true
                        p.seekTo(0L)
                    }
                    lineReady = true
                    slot.ready = true
                }
                slot.ended = state == Player.STATE_ENDED
                if (state == Player.STATE_ENDED) slot.save()
            }
            override fun onPlayerError(error: PlaybackException) {
                lineFailed = true
                if (lineReady) {
                    slot.problem = streamFailure(route)
                    slot.failed = true
                }
            }
        })
        slot.player = p
        // 先绑定真实画面再启动解码。预加载的页面由 VerticalPager 提前组合，同样有 PlayerView。
        p.awaitVideoSurface()
        p.setMediaItem(MediaItem.fromUri(address), resume)
        p.prepare()
        snapshotFlow { lineReady || lineFailed }.first { it }
        if (!lineReady) {
            slot.player = null
            slot.buffering = false
            p.release()
            player = null
            return false
        }
        return true
    }

    try {
        suspend fun open() {
            val resume = writer.resume()
            val service = withContext(Dispatchers.IO) { AndroidSources.get(context) }
            if (clip.attachment != null) {
                val address = withContext(Dispatchers.IO) {
                    service.openPostVideo(source, clip.work, clip.episode, clip.attachment.toString(), request)
                        .also { post = it }.location()
                }
                if (!attachAndPrepare(address, resume)) {
                    slot.problem = streamFailure(null)
                    slot.failed = true
                }
            } else {
                val lines = withContext(Dispatchers.IO) {
                    service.videoLines(source, clip.work, clip.episode, request)
                }
                lines.use { available ->
                    val choices = available.options()
                    require(choices.isNotEmpty())
                    val ordered = choices.indices.sortedByDescending { choices[it].preferred }
                    var firstError: SourceFailure? = null
                    var opened = false
                    for (idx in ordered) {
                        var candidateRoute: PlaybackSession? = null
                        try {
                            candidateRoute = withContext(Dispatchers.IO) { available.play(idx, request) }
                            route = candidateRoute
                            if (attachAndPrepare(candidateRoute.localUrl(), resume)) {
                                opened = true
                                break
                            }
                            if (firstError == null) firstError = streamFailure(candidateRoute)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (e is SourceFailure.ConfirmationRequired && slot.original == null) {
                                slot.original = request.takePlaybackConfirmation()
                            }
                            if (firstError == null) firstError = e as? SourceFailure
                        }
                        if (!opened) {
                            route = null
                            withContext(NonCancellable + Dispatchers.IO) {
                                candidateRoute?.revoke()
                                candidateRoute?.close()
                            }
                        }
                    }
                    if (!opened) {
                        slot.problem = firstError
                        slot.failed = true
                    }
                }
            }
        }
        if (preparing == null) open() else preparing.withPermit { open() }
        awaitCancellation()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e is SourceFailure.ConfirmationRequired) slot.original = request.takePlaybackConfirmation()
        slot.problem = e as? SourceFailure
        slot.failed = true
    } finally {
        request.cancel()
        slot.save()
        slot.writer = null
        slot.player = null
        player?.release()
        writer.close()
        withContext(NonCancellable + Dispatchers.IO) {
            cancel.cancelAndJoin()
            route?.revoke()
            route?.close()
            post?.close()
            request.close()
        }
    }
}

// 播放时钟和拖动位置只更新进度条。播放窗口只需要知道是否正在拖动。
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClipTimeline(
    slot: ClipSlot,
    player: ExoPlayer,
    duration: Long,
    foreground: Boolean,
    scrubbing: MutableState<Float?>,
    seekRevision: Int,
    prefs: ReaderPreferences,
    modifier: Modifier = Modifier,
) {
    var fraction by remember(player) { mutableFloatStateOf(0f) }
    var bufferedFraction by remember(player) { mutableFloatStateOf(0f) }
    var expanded by remember(player) { mutableStateOf(false) }

    LaunchedEffect(player, duration, foreground, slot.playing, seekRevision) {
        if (!foreground || duration <= 0L) return@LaunchedEffect
        do {
            fraction = (player.currentPosition.toFloat() / duration).coerceIn(0f, 1f)
            bufferedFraction = (player.bufferedPosition.toFloat() / duration).coerceIn(0f, 1f)
            if (!slot.playing) break
            delay(250)
        } while (true)
    }

    LaunchedEffect(scrubbing.value) {
        if (scrubbing.value != null) {
            expanded = true
        } else if (expanded) {
            delay(1200)
            if (scrubbing.value == null) expanded = false
        }
    }

    val displayFraction = scrubbing.value ?: fraction
    val displayMs = (displayFraction * duration).roundToLong().coerceIn(0L, duration)
    val seconds = (displayMs / 1000L).toString()
    val timeStyle = MaterialTheme.typography.labelMedium.copy(
        fontFeatureSettings = "tnum",
        textDirection = TextDirection.Ltr,
    )

    Row(
        modifier = modifier.height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(videoTime(displayMs), color = Color.White, style = timeStyle)
        Slider(
            value = displayFraction,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 6.dp)
                .semantics {
                    contentDescription = prefs.tr("播放进度 {seconds} 秒", mapOf("seconds" to seconds))
                },
            onValueChange = {
                expanded = true
                scrubbing.value = it
            },
            onValueChangeFinished = {
                scrubbing.value?.let { value ->
                    fraction = value
                    player.seekTo((value * duration).roundToLong().coerceIn(0L, duration))
                    slot.save()
                }
                scrubbing.value = null
            },
            thumb = {
                val radius = if (expanded) 8.dp else 5.dp
                Box(
                    Modifier
                        .size(radius * 2)
                        .background(Color.White, CircleShape),
                )
            },
            track = {
                val trackHeight = if (expanded) 5.dp else 3.dp
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(trackHeight)
                ) {
                    val corner = CornerRadius(size.height / 2f, size.height / 2f)
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.24f),
                        size = size,
                        cornerRadius = corner,
                    )
                    val bufW = size.width * bufferedFraction.coerceIn(displayFraction, 1f)
                    if (bufW > 0f) {
                        drawRoundRect(
                            color = Color.White.copy(alpha = 0.54f),
                            size = Size(bufW, size.height),
                            cornerRadius = corner,
                        )
                    }
                    val activeW = size.width * displayFraction.coerceIn(0f, 1f)
                    if (activeW > 0f) {
                        drawRoundRect(
                            color = Color.White,
                            size = Size(activeW, size.height),
                            cornerRadius = corner,
                        )
                    }
                }
            },
        )
        Text(videoTime(duration), color = Color.White.copy(alpha = 0.7f), style = timeStyle)
    }
    DisposableEffect(player, scrubbing) { onDispose { scrubbing.value = null } }
}

@Composable
internal fun VerticalMovies(
    store: ProgressStore,
    source: String,
    clips: List<MovieClip>,
    initial: Int,
    drama: Boolean,
    prefs: ReaderPreferences,
    more: () -> Unit,
    back: () -> Unit,
    pageAction: String? = null,
    pageClicked: () -> Unit = more,
    focused: (MovieClip) -> Unit = {},
    refresh: (() -> Unit)? = null,
    toggle: (() -> Unit)? = null,
    toggleLabel: String = "",
    showBlocked: Boolean = false,
    restoreByIdentity: Boolean = false,
    scopeTitle: String? = null,
    site: JSONObject? = null,
    images: SourceImages? = null,
    catalog: List<JSONObject> = emptyList(),
    hasMore: Boolean = false,
    loadingMore: Boolean = false,
    feedError: String? = null,
    allFiltered: Boolean = false,
    searchOnly: Boolean = false,
    onSearch: (() -> Unit)? = null,
    onOpenDetail: ((JSONObject) -> Unit)? = null,
    onSettingsChanged: (() -> Unit)? = null,
    dramaWork: LibraryWork? = null,
) {
    if (clips.isEmpty()) return
    val context = LocalContext.current.applicationContext
    val activity = LocalContext.current as? MainActivity
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appLocked = LocalAppLocked.current
    var foreground by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val feed by rememberUpdatedState(clips)
    val hasTail = !drama && refresh != null
    val pageCount by remember(hasTail) { derivedStateOf { feed.size + if (hasTail) 1 else 0 } }
    val pager = rememberPagerState(initialPage = initial.coerceIn(clips.indices)) { pageCount }
    val target = initial.coerceIn(clips.indices)
    var focusReady by remember { mutableStateOf(!restoreByIdentity || pager.settledPage == target) }
    LaunchedEffect(pager) {
        if (!focusReady) {
            pager.scrollToPage(target)
            focusReady = true
        }
    }
    if (!focusReady) return
    // 只有短视频的播放目标跟随松手预测。列表焦点、收藏、历史和播放器池都以停稳页为准。
    val dragged by pager.interactionSource.collectIsDraggedAsState()
    var releasedPage by remember(pager) { mutableIntStateOf(pager.settledPage) }
    LaunchedEffect(pager, drama) {
        if (!drama) {
            snapshotFlow { if (dragged) null else pager.targetPage }.collect { page ->
                if (page != null) releasedPage = page
            }
        }
    }
    // 拖动交给吸附动画时 settledPage 也可能变化，等滚动真正结束再更新播放池和历史。
    var stoppedPage by remember(pager) { mutableIntStateOf(pager.settledPage) }
    LaunchedEffect(pager.isScrollInProgress, pager.settledPage, dragged) {
        if (!drama && !dragged && !pager.isScrollInProgress) stoppedPage = pager.settledPage
    }
    val settledPage = if (drama) pager.settledPage else stoppedPage
    val activePage = if (drama || !pager.isScrollInProgress) pager.settledPage else releasedPage
    val onTail = hasTail && settledPage >= feed.size
    val current = if (onTail) null else feed[settledPage.coerceIn(feed.indices)]
    val playback = feed.getOrNull(activePage)
    val slots = remember { mutableStateMapOf<Pair<String, String>, ClipSlot>() }
    val recent = remember { mutableStateListOf<Pair<String, String>>() }
    val active = current?.let { slots[it.identity] }
    val keep = if (drama) 2 else prefs.shortRetain
    val ahead = if (drama) 1 else prefs.shortPreload
    val pool = if (drama) 3 else 1 + ahead + keep
    val permits = remember(ahead, keep) { Semaphore(pool) }
    val preparing = remember { Semaphore(2) }
    val prior = remember(current?.identity, recent.toList(), keep) {
        recent.filter { it != current?.identity }.take(keep)
    }
    var wantsPlay by rememberSaveable(current?.identity) { mutableStateOf(true) }
    var dramaSpeed by rememberSaveable(source, dramaWork?.workId) { mutableFloatStateOf(1f) }
    val scrubbing = remember(current?.identity) { mutableStateOf<Float?>(null) }
    val dragging by remember(scrubbing) { derivedStateOf { scrubbing.value != null } }
    var showComments by rememberSaveable(current?.identity) { mutableStateOf(false) }
    var showWorkActions by remember(current?.identity) { mutableStateOf(false) }
    var showInteraction by remember(current?.identity) { mutableStateOf(false) }
    var showShortSettings by remember { mutableStateOf(false) }
    var showSiteSettings by remember { mutableStateOf(false) }
    var showDramaEpisodes by remember { mutableStateOf(false) }
    var showDramaSpeed by remember { mutableStateOf(false) }
    var seekRevision by remember(current?.identity) { mutableIntStateOf(0) }
    val modalOpen = showComments || showSiteSettings
    val playbackVisible = foreground && !appLocked && !modalOpen && !dragging && playback != null &&
        (!drama || !pager.isScrollInProgress)
    // 预测页回弹时保留原页的暂停状态。
    val playRequested = wantsPlay || playback?.identity != current?.identity
    val overlayTouch = remember { OverlayTouch() }
    val touchExploration = rememberTouchExploration()
    var expanded by rememberSaveable(current?.identity) { mutableStateOf(false) }
    var clean by rememberSaveable { mutableStateOf(false) }
    var translation by rememberSaveable(source) { mutableStateOf(PageTranslation.Default) }
    val translating = translation.enabled(prefs)
    val gestureHint = rememberGestureHint()
    fun togglePlayback() {
        if (active?.ended == true) {
            active.player?.seekTo(0L)
            seekRevision++
            wantsPlay = true
        } else {
            wantsPlay = !wantsPlay
        }
    }
    var favorite by remember(current?.identity) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val fetchMore by rememberUpdatedState(more)

    LaunchedEffect(current?.identity, feed.size, onTail) {
        if (onTail || settledPage >= feed.size - maxOf(3, ahead + 1)) fetchMore()
    }
    LaunchedEffect(current?.identity) {
        val clip = current ?: return@LaunchedEffect
        focused(clip)
        try {
            favorite = withContext(Dispatchers.IO) {
                if (prefs.incognito) store.isFavorite(source, clip.work)
                else store.saveWorkSummary(source, clip.item.toString(), null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 保留上次收藏状态
        }
    }
    // 只有成功就绪的切片计入 recent，避免失败项挤占缓存额度
    LaunchedEffect(current?.identity, active?.ready) {
        val clip = current ?: return@LaunchedEffect
        if (active?.ready == true) {
            recent.remove(clip.identity)
            recent.add(0, clip.identity)
            while (recent.size > 1 + keep) recent.removeAt(recent.lastIndex)
        }
    }
    // 后台预加载失败的切片在滑入当前页时自动重试一次
    val failedPreload = active != null && active.failed && !active.visited
    LaunchedEffect(current?.identity, failedPreload) {
        val slot = active ?: return@LaunchedEffect
        if (failedPreload && !slot.autoRetried) {
            slot.autoRetried = true
            slot.retry()
        }
    }
    LaunchedEffect(drama, dramaSpeed, active?.player) {
        if (drama) active?.player?.setPlaybackSpeed(dramaSpeed)
    }
    // 只有连续稳定播放两秒才释放旧集。暂停、缓冲、退后台或重新选集都会取消倒计时。
    LaunchedEffect(current?.identity, active?.playing, foreground, wantsPlay) {
        if (drama && current != null && foreground && wantsPlay && active?.playing == true) {
            delay(2000)
            recent.removeAll { it != current.identity }
        }
    }
    LaunchedEffect(current?.identity, active?.ended, foreground, wantsPlay) {
        if (drama && foreground && wantsPlay && active?.ended == true) {
            if (pager.settledPage < feed.lastIndex) pager.animateScrollToPage(pager.settledPage + 1)
            else wantsPlay = false
        }
    }
    val desired = buildList {
        if (current != null) add(current)
        for (id in prior) feed.find { it.identity == id }?.let { add(it) }
        if (current != null && foreground && ahead > 0) {
            if (drama) {
                if (prior.isEmpty() && active?.ready == true) feed.getOrNull(settledPage + 1)?.let { add(it) }
            } else {
                // 当前条加载或自动重试时只保留已就绪的后续视频，确认失败后继续预加载。
                val open = active?.ready == true || (active?.failed == true && !failedPreload)
                for (offset in 1..ahead) {
                    val next = feed.getOrNull(settledPage + offset) ?: break
                    if (open || slots[next.identity]?.ready == true) add(next)
                }
            }
        }
    }.distinctBy { it.identity }
    for (clip in desired) key(clip.identity) {
        var attempt by remember { mutableIntStateOf(0) }
        val slot = remember(attempt) { ClipSlot() }
        DisposableEffect(slot) {
            slot.retry = { attempt++ }
            slots[clip.identity] = slot
            onDispose {
                slot.original?.session?.close()
                if (slots[clip.identity] === slot) slots.remove(clip.identity)
            }
        }
        // 许可从发起解析一直持有到播放器与媒体路由全部释放；取消中的实例也计入额度。
        LaunchedEffect(slot) {
            permits.withPermit {
                prepareClip(
                    context = context,
                    source = source,
                    clip = clip,
                    prefs = prefs,
                    slot = slot,
                    preparing = preparing.takeUnless { clip.identity == current?.identity },
                    loop = !drama,
                    pool = pool,
                    initialSpeed = if (drama) dramaSpeed else 1f,
                )
            }
        }
        // 已看过的缓存页被再次快滑经过时也不能写进度。
        val settled = clip.identity == current?.identity
        DisposableEffect(slot, settled) {
            slot.visited = settled
            onDispose { slot.visited = false }
        }
        val selected = clip.identity == playback?.identity
        DisposableEffect(selected, slot.player, playbackVisible, playRequested) {
            val p = slot.player
            if (selected) {
                p?.playWhenReady = playbackVisible && playRequested
            } else {
                p?.pause()
            }
            onDispose {
                if (selected && slot.player === p) {
                    p?.pause()
                    slot.save()
                }
            }
        }
        LaunchedEffect(selected, foreground, slot.playing) {
            if (selected && foreground && slot.playing) {
                while (true) {
                    delay(5000)
                    slot.save()
                }
            }
        }
    }

    // 硬件键盘导航：上下/翻页键切条，空格切换播放暂停
    DisposableEffect(activity, pageCount) {
        val prevEvent = activity?.readerKeyEvent
        activity?.readerKeyEvent = { event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                        val nextIdx = (pager.currentPage + 1).coerceAtMost(pageCount - 1)
                        if (nextIdx != pager.currentPage) scope.launch { pager.animateScrollToPage(nextIdx) }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                        val prevIdx = (pager.currentPage - 1).coerceAtLeast(0)
                        if (prevIdx != pager.currentPage) scope.launch { pager.animateScrollToPage(prevIdx) }
                        true
                    }
                    KeyEvent.KEYCODE_SPACE -> {
                        if (event.repeatCount == 0) togglePlayback()
                        true
                    }
                    else -> false
                }
            } else false
        }
        onDispose {
            activity?.readerKeyEvent = prevEvent
        }
    }

    val resolvedTitle = scopeTitle?.takeIf { it.isNotBlank() }
        ?: site?.optString("name")?.takeIf { it.isNotBlank() }
        ?: prefs.tr("短视频")
    val capabilities = site?.optJSONObject("capabilities")
    val canComment = !drama && capabilities?.optBoolean("comments") == true &&
        current?.item?.opt("commentsAvailable") != false
    val canInteract = !drama && capabilities?.optBoolean("interaction") == true
    val screenHeightDp = LocalConfiguration.current.screenHeightDp

    Dialog(
        onDismissRequest = back,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val dialogView = LocalView.current
        val dialogWindow = (dialogView.parent as? DialogWindowProvider)?.window
        ApplyDarkSystemBars(dialogWindow, dialogView, lifecycle)
        val shouldKeepAwake = playbackVisible && playRequested && active?.failed != true
        DisposableEffect(dialogView, shouldKeepAwake) {
            val previous = dialogView.keepScreenOn
            dialogView.keepScreenOn = shouldKeepAwake
            onDispose { dialogView.keepScreenOn = previous }
        }
        ReaderTheme(prefs, dark = true) {
            TranslationPage(source to "short-video") {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    // 预加载和最近看过的页面提前组合，先有真实画面再解码。部分解码器从占位画面切过来只有黑屏。
                    VerticalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = maxOf(ahead, keep)) { index ->
                        if (hasTail && index >= feed.size) {
                            ShortVideoTailContent(
                                prefs = prefs,
                                loading = loadingMore,
                                error = feedError,
                                hasMore = hasMore,
                                allFiltered = allFiltered,
                                searchOnly = searchOnly,
                                onLoadMore = pageClicked,
                                onRefresh = refresh,
                                modifier = Modifier.fillMaxSize().systemBarsPadding(),
                            )
                            return@VerticalPager
                        }
                        val clip = feed[index]
                        val slot = slots[clip.identity]
                        val player = slot?.player
                        // 远处只为已分配的播放器提供画面，不随预加载数量并发请求整屏封面。
                        val nearby = abs(index - pager.currentPage) <= 1
                        if (!nearby && player == null) return@VerticalPager
                        val isCurrent = index == activePage
                        // 播放器就绪早于画面出现，封面要留到首帧真正渲染出来，滑入时才不会闪黑。
                        var frameShown by remember(player) { mutableStateOf(false) }
                        DisposableEffect(player) {
                            val listener = object : Player.Listener {
                                override fun onRenderedFirstFrame() { frameShown = true }
                            }
                            player?.addListener(listener)
                            onDispose { player?.removeListener(listener) }
                        }
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            if (player != null) {
                                AndroidView(
                                    factory = { PlayerView(it).apply { useController = false } },
                                    update = { it.player = player },
                                    onRelease = { it.player = null },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            if (nearby && !frameShown && clip.coverUrl.isNotBlank() && images != null) {
                                OnlinePicture(
                                    images = images,
                                    url = clip.coverUrl,
                                    title = clip.title,
                                    prefs = prefs,
                                    cover = false,
                                    modifier = Modifier.fillMaxSize(),
                                    failureContent = {},
                                )
                            }
                            if (isCurrent && slot?.ready != true && slot?.failed != true) {
                                CircularProgressIndicator(color = Color.White)
                            }
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .then(
                                        if (!isCurrent) Modifier else {
                                            val action = prefs.tr(if (playRequested) "暂停" else "播放")
                                            Modifier.semantics {
                                                onClick(action) { togglePlayback(); true }
                                            }.onKeyEvent { event ->
                                                val key = event.nativeKeyEvent
                                                when (key.keyCode) {
                                                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> {
                                                        if (key.action == KeyEvent.ACTION_UP && !key.isCanceled) togglePlayback()
                                                        true
                                                    }
                                                    else -> false
                                                }
                                            }.focusable()
                                        },
                                    )
                                    .then(
                                        if (!isCurrent) Modifier else if (player != null) {
                                            Modifier.videoGestures(
                                                player = player,
                                                prefs = prefs,
                                                overlayTouch = overlayTouch,
                                                onToggleControls = { togglePlayback() },
                                                onTogglePlay = { togglePlayback() },
                                                onHint = { gestureHint.value = it },
                                                onSeekPreview = { posMs, durMs ->
                                                    scrubbing.value = if (posMs != null && durMs > 0L) {
                                                        (posMs.toFloat() / durMs).coerceIn(0f, 1f)
                                                    } else {
                                                        null
                                                    }
                                                },
                                                onSeekCommitted = {
                                                    slot.save()
                                                    seekRevision++
                                                },
                                                onHaptic = { dialogView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) },
                                            )
                                        } else {
                                            val toggle by rememberUpdatedState { togglePlayback() }
                                            Modifier.pointerInput(Unit) {
                                                awaitEachGesture {
                                                    awaitUnclaimedDown(overlayTouch) ?: return@awaitEachGesture
                                                    if (waitForUpOrCancellation() != null) toggle()
                                                }
                                            }
                                        }
                                    ),
                            )
                            if (isCurrent) {
                                AnimatedVisibility(
                                    visible = !playRequested && slot?.failed != true && slot?.ready == true,
                                    enter = fadeIn() + scaleIn(initialScale = 0.88f),
                                    exit = fadeOut() + scaleOut(targetScale = 0.88f),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(76.dp)
                                            .background(ParkScrims.medium, CircleShape),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.video_play),
                                            contentDescription = prefs.tr("播放"),
                                            modifier = Modifier.size(48.dp),
                                            tint = ParkScrims.onScrim,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    GestureHintOverlay(
                        hint = gestureHint.value,
                        prefs = prefs,
                        modifier = Modifier.fillMaxSize().systemBarsPadding(),
                        topOffsetDp = 56,
                    )

                    if (current != null && active?.failed == true) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.87f))
                                .systemBarsPadding(),
                            contentAlignment = Alignment.Center,
                        ) {
                            key(current.identity) {
                                SourceRetry(source, prefs, active.problem, "媒体播放失败", active.original) {
                                    if (current.attachment != null && refresh != null) refresh() else active.retry()
                                }
                            }
                        }
                    }

                    // Top bar (always keeps Back + title visible; hides extra buttons in clean mode)
                    ShortVideoTopBar(
                        title = resolvedTitle,
                        prefs = prefs,
                        showInfo = !clean,
                        drama = drama,
                        showBlocked = showBlocked,
                        translation = if (!drama) translation else null,
                        onTranslationChange = if (!drama) { { translation = it } } else null,
                        onBack = back,
                        onToggleBlocked = toggle,
                        onSearch = onSearch,
                        onRefresh = refresh,
                        onShortSettings = if (!drama) { { showShortSettings = true } } else null,
                        onSiteSettings = if (!drama) { { showSiteSettings = true } } else null,
                        dramaSpeed = dramaSpeed,
                        onDramaSpeedClick = if (drama) { { showDramaSpeed = true } } else null,
                        onDramaEpisodesClick = if (drama && dramaWork != null) { { showDramaEpisodes = true } } else null,
                    )

                    // Bottom gradient scrim when info is visible
                    if (!clean && current != null) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(280.dp)
                                .background(
                                    Brush.verticalGradient(
                                        0f to Color.Transparent,
                                        0.45f to ParkScrims.faint,
                                        1f to ParkScrims.strong,
                                    )
                                ),
                        )
                    }

                    // Bottom overlay (metadata + actions when !clean; timeline + info toggle always visible)
                    if (current != null) {
                        // 文字放不下时在文字上滑动用来滚动，其余时候留给翻页。
                        val textScroll = rememberScrollState()
                        val textScrolls = !clean && textScroll.maxValue in 1 until Int.MAX_VALUE
                        Column(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .then(if (textScrolls || touchExploration) Modifier else ShareTouchWithPager(overlayTouch))
                                .navigationBarsPadding()
                                .padding(horizontal = ParkGap.page, vertical = ParkGap.s),
                        ) {
                            if (!clean) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Bottom,
                                ) {
                                    val subtitle = current.item.optString("subtitle")
                                    val titleStyle = MaterialTheme.typography.titleMedium.copy(
                                        color = Color.White,
                                        shadow = Shadow(ParkScrims.medium, blurRadius = 8f),
                                    )
                                    val subtitleStyle = MaterialTheme.typography.bodyMedium.copy(
                                        color = Color.White.copy(alpha = 0.7f),
                                    )
                                    Column(
                                        Modifier
                                            .weight(1f)
                                            .heightIn(max = (screenHeightDp * 0.32f).dp),
                                    ) {
                                        Column(
                                            Modifier
                                                .weight(1f, fill = false)
                                                .verticalScroll(textScroll, enabled = textScrolls)
                                                .combinedClickable(
                                                    onClick = { if (!drama) expanded = !expanded },
                                                    onLongClick = { if (!drama) showWorkActions = true },
                                                ),
                                        ) {
                                            RemoteText(
                                                original = current.title,
                                                active = translating,
                                                prefs = prefs,
                                                style = titleStyle,
                                                maxLines = if (expanded || drama) Int.MAX_VALUE else 3,
                                                cardTitle = true,
                                                silentFailure = true,
                                            )
                                            if (!drama && subtitle.isNotBlank()) {
                                                Spacer(Modifier.height(2.dp))
                                                RemoteText(
                                                    original = subtitle,
                                                    active = translating,
                                                    prefs = prefs,
                                                    style = subtitleStyle,
                                                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                                                    cardTitle = true,
                                                    silentFailure = true,
                                                )
                                            }
                                        }
                                        if (!drama) {
                                            TextButton(
                                                onClick = { expanded = !expanded },
                                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                                colors = ButtonDefaults.textButtonColors(contentColor = ParkScrims.onScrim),
                                            ) {
                                                Icon(
                                                    painterResource(if (expanded) R.drawable.expand_less else R.drawable.expand_more),
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                                Spacer(Modifier.width(4.dp))
                                                Text(prefs.tr(if (expanded) "收起简介" else "展开简介"))
                                            }
                                        }
                                    }

                                    if (!drama) {
                                        Spacer(Modifier.width(ParkGap.s))
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            val book = remember(source, current) {
                                                val isPost = current.attachment != null || current.item.optString("presentation") == "post"
                                                val media = if (isPost) "article" else "video"
                                                val domain = current.item.optString("contentDomain").ifBlank { site?.optString("category").orEmpty().ifBlank { "shortvideo" } }
                                                DownloadBook(
                                                    source = source,
                                                    work = current.work,
                                                    title = current.title.ifBlank { current.work },
                                                    media = media,
                                                    domain = domain,
                                                    cover = current.coverUrl.ifBlank { null },
                                                    singleChapterId = if (isPost) null else current.episode,
                                                )
                                            }
                                            CompositionLocalProvider(LocalContentColor provides Color.White) {
                                                if (current.attachment != null || current.item.optString("presentation") == "post") {
                                                    BundleDownload(
                                                        store = store,
                                                        prefs = prefs,
                                                        book = book,
                                                        scope = current.item.optJSONObject("downloadScope"),
                                                        tint = Color.White,
                                                    )
                                                } else if (capabilities == null || capabilities.optBoolean("videos", true)) {
                                                    DetailDownload(
                                                        store = store,
                                                        book = book,
                                                        episodes = listOf(OfflineChapter(current.episode, current.title)),
                                                        prefs = prefs,
                                                    )
                                                }
                                            }
                                            if (canComment) {
                                                IconButton(onClick = { showComments = true }) {
                                                    Icon(
                                                        painterResource(R.drawable.comment_action),
                                                        contentDescription = prefs.tr("评论"),
                                                        tint = Color.White,
                                                    )
                                                }
                                            }
                                            WorkFavoriteAction(
                                                store = store,
                                                prefs = prefs,
                                                source = source,
                                                id = current.work,
                                                summary = current.item,
                                                favorite = favorite,
                                                catalog = catalog,
                                                changed = { favorite = it },
                                                navigate = { targetWork -> onOpenDetail?.invoke(targetWork) },
                                            ) { enabled, trigger ->
                                                IconButton(enabled = enabled, onClick = trigger) {
                                                    Icon(
                                                        painterResource(if (favorite) R.drawable.favorites_selected else R.drawable.nav_favorites),
                                                        contentDescription = prefs.tr(if (favorite) "取消应用内收藏" else "应用内收藏"),
                                                        modifier = Modifier.size(28.dp),
                                                        tint = if (favorite) MaterialTheme.colorScheme.primary else Color.White,
                                                    )
                                                }
                                            }
                                            if (canInteract) {
                                                IconButton(onClick = { showInteraction = true }) {
                                                    Icon(
                                                        painterResource(R.drawable.thumb_up_action),
                                                        contentDescription = prefs.tr("原站互动"),
                                                        tint = Color.White,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Always-visible bottom progress bar + 仅视频/带信息 pill
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    if (active?.buffering == true) {
                                        LinearProgressIndicator(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(2.dp),
                                            color = Color.White,
                                            trackColor = Color.White.copy(alpha = 0.2f),
                                        )
                                    }
                                    val player = active?.player
                                    val duration = (active?.durationMs ?: 0L).takeIf { it > 0L }
                                        ?: player?.duration?.takeIf { it > 0L } ?: 0L
                                    if (player != null && active.ready && duration > 0L) {
                                        ClipTimeline(
                                            slot = active,
                                            player = player,
                                            duration = duration,
                                            foreground = foreground,
                                            scrubbing = scrubbing,
                                            seekRevision = seekRevision,
                                            prefs = prefs,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    } else {
                                        Spacer(Modifier.height(48.dp))
                                    }
                                }
                                Spacer(Modifier.width(ParkGap.s))
                                ShortVideoInfoButton(showInfo = !clean, prefs = prefs) {
                                    clean = !clean
                                    expanded = false
                                }
                            }
                        }
                    }

                    // Modals hosted INSIDE this Dialog so they render cleanly above the video window
                    if (showWorkActions && current != null) {
                        val sitesMap = remember(catalog, site, source) {
                            buildMap {
                                catalog.forEach { s -> put(s.optString("key"), s) }
                                site?.let { put(source, it) }
                            }
                        }
                        WorkActions(
                            store = store,
                            prefs = prefs,
                            source = source,
                            id = current.work,
                            title = current.title.ifBlank { current.work },
                            sites = sitesMap,
                            changed = {
                                showWorkActions = false
                                scope.launch {
                                    favorite = runCatching {
                                        withContext(Dispatchers.IO) { store.isFavorite(source, current.work) }
                                    }.getOrDefault(favorite)
                                }
                            },
                            dismiss = { showWorkActions = false },
                            details = {
                                showWorkActions = false
                                onOpenDetail?.invoke(current.item)
                            },
                            openExisting = { _, targetId ->
                                showWorkActions = false
                                onOpenDetail?.invoke(JSONObject().put("id", targetId))
                            },
                            preview = current.item,
                            initialFavorite = favorite,
                            canInteract = canInteract,
                        )
                    }

                    if (showInteraction && current != null) {
                        SiteInteractionDialog(source, current.work, prefs) { showInteraction = false }
                    }

                    if (showComments && current != null && site != null) {
                        val commentReader = rememberSiteReader(prefs)
                        val commentPages = remember(source, current.work) { mutableStateListOf(CommentPage(null, emptyList())) }
                        val commentState = rememberSaveableStateHolder()
                        Dialog(
                            onDismissRequest = { showComments = false },
                            properties = DialogProperties(usePlatformDefaultWidth = false),
                        ) {
                            Surface(Modifier.fillMaxSize()) {
                                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(horizontal = ParkGap.xs),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        IconButton(onClick = { showComments = false }) {
                                            Icon(painterResource(R.drawable.back_action), prefs.tr("返回"))
                                        }
                                        Text(prefs.tr("评论"), style = MaterialTheme.typography.titleMedium)
                                    }
                                    DetailComments(
                                        source = source,
                                        id = current.work,
                                        detail = current.item,
                                        site = site,
                                        reader = commentReader,
                                        stack = commentPages,
                                        state = commentState,
                                        prefs = prefs,
                                        images = images,
                                        onLink = {},
                                    )
                                }
                            }
                        }
                    }

                    if (showShortSettings) {
                        ShortVideoSettingsSheet(prefs) { showShortSettings = false }
                    }

                    if (showSiteSettings) {
                        ShortVideoSiteSettingsDialog(source, prefs, { showSiteSettings = false }) {
                            onSettingsChanged?.invoke()
                            refresh?.invoke()
                        }
                    }

                    if (showDramaEpisodes && dramaWork != null && current != null) {
                        VideoEpisodeSheet(
                            store = store,
                            work = dramaWork,
                            currentChapterId = current.episode,
                            prefs = prefs,
                            translate = translating,
                            dismiss = { showDramaEpisodes = false },
                            onSelect = { episodeId ->
                                showDramaEpisodes = false
                                val targetIdx = feed.indexOfFirst { it.episode == episodeId }
                                if (targetIdx >= 0) {
                                    scope.launch { pager.scrollToPage(targetIdx) }
                                }
                            },
                        )
                    }

                    if (showDramaSpeed) {
                        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
                        AdaptiveSheet(onDismiss = { showDramaSpeed = false }, prefs = prefs, darkTheme = true) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(ParkGap.page)
                                    .navigationBarsPadding(),
                                verticalArrangement = Arrangement.spacedBy(ParkGap.s),
                            ) {
                                Text(prefs.tr("倍速"), style = MaterialTheme.typography.titleMedium)
                                for (s in speeds) {
                                    val label = if (s % 1f == 0f) "${s.toInt()}x" else "${s}x"
                                    val selected = abs(dramaSpeed - s) < 0.01f
                                    ListItem(
                                        headlineContent = { Text(label) },
                                        trailingContent = if (selected) {
                                            { Icon(painterResource(R.drawable.check_action), null, tint = MaterialTheme.colorScheme.primary) }
                                        } else null,
                                        modifier = Modifier.clickable {
                                            dramaSpeed = s
                                            active?.player?.setPlaybackSpeed(s)
                                            showDramaSpeed = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private enum class GestureDrag { SEEK, BRIGHTNESS, VOLUME }

// 触摸先到翻页区，再到盖在上面的标题、按钮和进度条。等它们处理完，被接管的不算播放手势。
private suspend fun AwaitPointerEventScope.awaitUnclaimedDown(overlay: OverlayTouch): PointerInputChange? {
    val down = awaitFirstDown(requireUnconsumed = false)
    if (overlay.pointer != down.id) return down
    val claimed = awaitPointerEvent(PointerEventPass.Final).changes.any { it.id == down.id && it.isConsumed }
    return down.takeUnless { claimed }
}

private fun Modifier.videoGestures(
    player: Player,
    prefs: ReaderPreferences,
    overlayTouch: OverlayTouch,
    horizontalSeek: Boolean = true,
    getBrightness: (() -> Float)? = null,
    setBrightness: ((Float) -> Unit)? = null,
    getVolume: (() -> Float)? = null,
    setVolume: ((Float) -> Unit)? = null,
    onToggleControls: () -> Unit,
    onTogglePlay: () -> Unit,
    onHint: (GestureHint?) -> Unit,
    onSeekPreview: ((Long?, Long) -> Unit)? = null,
    onSeekCommitted: (() -> Unit)? = null,
    onHaptic: (() -> Unit)? = null,
): Modifier = pointerInput(player, prefs.videoLongPressSpeed, prefs.videoDoubleTapSeekSeconds, horizontalSeek) {
    val handler = Handler(Looper.getMainLooper())
    var lastTap = 0L
    var tapX = 0f
    var tapY = 0f
    var pendingTap: Runnable? = null
    fun clearPendingTap() {
        pendingTap?.let(handler::removeCallbacks)
        pendingTap = null
    }
    try {
        awaitEachGesture {
            val down = awaitUnclaimedDown(overlayTouch) ?: return@awaitEachGesture
            clearPendingTap()
            val width = size.width
            val height = size.height
            if (width <= 0 || height <= 0) return@awaitEachGesture
            val edgeGuard = 24.dp.toPx()
            val startTime = player.currentPosition
            val x0 = down.position.x
            val y0 = down.position.y
            val inEdgeZone = x0 < edgeGuard || x0 > width - edgeGuard || y0 < edgeGuard || y0 > height - edgeGuard
            val slop = viewConfiguration.touchSlop
            var moved = false
            var drag: GestureDrag? = null
            var longPressed = false
            var previousSpeed: Float? = null
            var target = startTime
            var released = false
            var upTime = 0L
            val startBrightness = getBrightness?.invoke() ?: 0.5f
            val startVolume = getVolume?.invoke() ?: 0.5f
            val longPress = Runnable {
                if (!moved && drag == null && !released && !inEdgeZone &&
                    player.isPlaying && player.currentMediaItem != null && !player.isCurrentMediaItemLive
                ) {
                    val speed = prefs.videoLongPressSpeed.toFloat()
                    previousSpeed = player.playbackParameters.speed
                    player.setPlaybackSpeed(speed)
                    onHaptic?.invoke()
                    onHint(GestureHint.Speed(speed))
                    longPressed = true
                }
            }
            handler.postDelayed(longPress, viewConfiguration.longPressTimeoutMillis)
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    // 第二根手指或父级翻页接管时，撤销待触发的点击、长按与进度跳转。
                    val change = event.changes.singleOrNull()
                    if (change == null || change.id != down.id || change.isConsumed) {
                        lastTap = 0L
                        break
                    }
                    if (!change.pressed) {
                        released = true
                        upTime = change.uptimeMillis
                        break
                    }
                    val dx = change.position.x - x0
                    val dy = change.position.y - y0
                    if (!moved && hypot(dx, dy) >= slop) {
                        moved = true
                        lastTap = 0L
                        handler.removeCallbacks(longPress)
                        if (longPressed) {
                            change.consume()
                            continue
                        }
                        if (inEdgeZone) break
                        drag = when {
                            abs(dx) > abs(dy) -> {
                                if (!horizontalSeek) break
                                if (player.isCurrentMediaItemSeekable && player.duration > 0) GestureDrag.SEEK else break
                            }
                            setBrightness != null && x0 < width / 3f -> GestureDrag.BRIGHTNESS
                            setVolume != null && x0 > width * 2 / 3f -> GestureDrag.VOLUME
                            else -> break
                        }
                    }
                    when (drag) {
                        GestureDrag.SEEK -> {
                            change.consume()
                            val duration = player.duration.coerceAtLeast(0L)
                            target = (startTime + dx.toDouble() / width * minOf(duration, 120000L))
                                .roundToLong().coerceIn(0L, duration)
                            onSeekPreview?.invoke(target, duration)
                            onHint(GestureHint.Seek(target >= startTime, abs(target - startTime), target, duration, true))
                        }
                        GestureDrag.BRIGHTNESS -> {
                            change.consume()
                            val next = (startBrightness - dy / height).coerceIn(0.01f, 1f)
                            setBrightness?.invoke(next)
                            onHint(GestureHint.Brightness((next * 100f).roundToInt().coerceIn(1, 100)))
                        }
                        GestureDrag.VOLUME -> {
                            change.consume()
                            val next = (startVolume - dy / height).coerceIn(0f, 1f)
                            setVolume?.invoke(next)
                            onHint(GestureHint.Volume((next * 100f).roundToInt().coerceIn(0, 100)))
                        }
                        null -> if (longPressed) change.consume()
                    }
                }
            } finally {
                handler.removeCallbacks(longPress)
                previousSpeed?.let { player.setPlaybackSpeed(it) }
                if (drag == GestureDrag.SEEK) onSeekPreview?.invoke(null, 0L)
                if (previousSpeed != null || drag != null) onHint(null)
            }
            if (!released) return@awaitEachGesture
            if (drag == GestureDrag.SEEK) {
                player.seekTo(target)
                onSeekCommitted?.invoke()
                return@awaitEachGesture
            }
            if (moved || longPressed) {
                lastTap = 0L
                return@awaitEachGesture
            }
            val elapsed = upTime - lastTap
            val doubleTap = elapsed in 1..viewConfiguration.doubleTapTimeoutMillis &&
                hypot(x0 - tapX, y0 - tapY) < viewConfiguration.touchSlop * 2
            if (doubleTap) {
                lastTap = 0L
                val step = prefs.videoDoubleTapSeekSeconds * 1000L
                val seekable = player.isCurrentMediaItemSeekable && player.duration > 0
                when {
                    x0 <= width * 0.2f && seekable -> {
                        val dest = (startTime - step).coerceAtLeast(0L)
                        player.seekTo(dest)
                        onSeekCommitted?.invoke()
                        onHint(GestureHint.Seek(false, step, dest, player.duration.coerceAtLeast(0L), false))
                    }
                    x0 >= width * 0.8f && seekable -> {
                        val duration = player.duration.coerceAtLeast(0L)
                        val dest = minOf(startTime + step, duration)
                        player.seekTo(dest)
                        onSeekCommitted?.invoke()
                        onHint(GestureHint.Seek(true, step, dest, duration, false))
                    }
                    else -> onTogglePlay()
                }
            } else {
                lastTap = upTime
                tapX = x0
                tapY = y0
                val toggle = Runnable { onToggleControls() }
                pendingTap = toggle
                handler.postDelayed(toggle, viewConfiguration.doubleTapTimeoutMillis)
            }
        }
    } finally {
        clearPendingTap()
    }
}
