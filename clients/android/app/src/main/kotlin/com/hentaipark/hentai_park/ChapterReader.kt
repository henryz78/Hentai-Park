package com.hentaipark.hentai_park

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.view.KeyEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.park_ffi.*
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

internal fun readBitmap(path: String, maxPixels: Long = 16_000_000L): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (options.outWidth.toLong() * options.outHeight / options.inSampleSize / options.inSampleSize > maxPixels)
        options.inSampleSize *= 2
    return BitmapFactory.decodeFile(path, options)
}

internal fun decode(pages: ChapterImages, index: Int, crop: Boolean, request: Request): Bitmap {
    repeat(2) {
        pages.image(index, crop, false, request).use { asset ->
            readBitmap(asset.path())?.let { return it }
            asset.invalidate()
        }
    }
    throw IOException()
}

internal class ComicPages(val native: ChapterImages?, val folder: FolderChapter?) {
    fun read(index: Int, crop: Boolean, request: Request): Bitmap =
        folder?.decode(index, crop) ?: decode(checkNotNull(native), index, crop, request)
}

@Composable
internal fun ChapterReader(
    store: ProgressStore,
    work: LibraryWork,
    chapter: OfflineChapter,
    prefs: ReaderPreferences,
    back: () -> Unit,
    initialPage: Int? = null,
    initialPageConsumed: () -> Unit = {},
    folder: FolderChapter? = null,
    openChapter: (String) -> Unit,
) {
    val overlay = rememberSaveable(work.source, work.workId) { mutableStateOf(false) }
    var fromChapterButton by rememberSaveable(work.source, work.workId) { mutableStateOf<String?>(null) }
    ReaderTheme(prefs, dark = true) {
        key(work.source, work.workId, chapter.id) {
            ComicChapterContent(
                store = store,
                work = work,
                chapter = chapter,
                prefs = prefs,
                back = back,
                overlayState = overlay,
                folder = folder,
                initialPage = if (fromChapterButton == chapter.id) 0 else initialPage,
                initialPageConsumed = {
                    fromChapterButton = null
                    initialPageConsumed()
                },
            ) { target ->
                fromChapterButton = target
                openChapter(target)
            }
        }
    }
}

@Composable
private fun ComicChapterContent(
    store: ProgressStore,
    work: LibraryWork,
    chapter: OfflineChapter,
    prefs: ReaderPreferences,
    back: () -> Unit,
    overlayState: MutableState<Boolean>,
    folder: FolderChapter?,
    initialPage: Int?,
    initialPageConsumed: () -> Unit,
    openChapter: (String) -> Unit,
) {
    val activity = androidx.activity.compose.LocalActivity.current as? MainActivity
    val appLocked = LocalAppLocked.current
    val windowFocusCount = LocalWindowFocusCount.current
    DisposableEffect(activity) {
        activity?.readerSystemBars = true
        onDispose { activity?.readerSystemBars = false }
    }

    val key = remember { ChapterKey(work.source, work.workId, chapter.id) }
    val request = remember { Request() }
    DisposableEffect(request) { onDispose { request.cancel(); request.close() } }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val settings = prefs.comicOptions

    var pages by remember { mutableStateOf<ComicPages?>(null) }
    val pageCache = remember(pages) { ComicPageCache(24) }
    var count by remember { mutableIntStateOf(0) }
    var fromDownload by remember { mutableStateOf(false) }
    DisposableEffect(pages) {
        val current = pages
        onDispose { current?.native?.close() }
    }

    var page by remember { mutableIntStateOf(0) }
    var lastDirection by remember { mutableIntStateOf(1) }
    var previousTime by remember { mutableLongStateOf(0L) }
    var savedPage by remember { mutableIntStateOf(-1) }
    val progressLock = remember { Mutex() }
    var saveDebounceJob by remember { mutableStateOf<Job?>(null) }

    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var accessProblem by remember(key) { mutableStateOf<SourceFailure?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var opened by remember { mutableStateOf(false) }

    var mode by remember { mutableIntStateOf(work.readerMode ?: prefs.readerMode) }
    var overridden by remember { mutableStateOf(work.readerMode != null) }
    var options by remember { mutableStateOf(false) }
    var overlay by overlayState
    var choosingMode by remember { mutableStateOf(false) }
    var selectedPage by remember { mutableStateOf<Int?>(null) }
    var strip by remember { mutableStateOf<LazyListState?>(null) }
    var zoomed by remember { mutableStateOf(false) }
    var known by remember { mutableStateOf(emptyList<Double>()) }

    val chapterIndex = remember(work.chapters, chapter.id) { work.chapters.indexOfFirst { it.id == chapter.id } }
    val hasNextChapter = chapterIndex in 0 until work.chapters.lastIndex
    val hasPrevChapter = chapterIndex > 0

    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val dual = mode != 0 && (prefs.readerDual == "always" || (prefs.readerDual == "landscape" && landscape))
    val spreads = remember(known, dual, prefs.readerCoverSingle, prefs.readerSplitWide, mode) {
        if (mode == 0) emptyList() else comicSpreads(known, dual, prefs.readerCoverSingle, prefs.readerSplitWide, mode == 2)
    }

    val currentPageCount = if (mode == 0) 0 else spreads.size + if (hasNextChapter) 1 else 0
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { currentPageCount.coerceAtLeast(1) })

    suspend fun savePositionNow(target: Int) {
        if (count <= 0) return
        val clamped = target.coerceIn(0, count - 1)
        progressLock.withLock {
            if (savedPage == clamped) return
            val time = maxOf(System.currentTimeMillis(), previousTime + 1)
            if (!prefs.incognito) {
                withContext(Dispatchers.IO + NonCancellable) {
                    if (folder != null) {
                        folder.savePosition(clamped)
                    } else {
                        Request().use { saveReq ->
                            store.turnReaderPage(
                                PageTurn(key, chapter.id, chapter.title, clamped.toLong(), count.toLong(), time),
                                prefs.deleteAfterRead,
                                saveReq,
                            )
                        }
                    }
                }
            }
            previousTime = time
            savedPage = clamped
        }
    }

    fun scheduleSave(target: Int) {
        if (count <= 0) return
        saveDebounceJob?.cancel()
        saveDebounceJob = scope.launch {
            delay(800)
            try {
                savePositionNow(target)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    // Flush progress on pause and dispose (exact v0.15.6 behavior)
    val latestSaveTarget by rememberUpdatedState(
        if (mode != 0 && spreads.isNotEmpty()) {
            val s = spreads.getOrNull(pagerState.currentPage)
            s?.last ?: page
        } else page
    )
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                saveDebounceJob?.cancel()
                val target = latestSaveTarget
                scope.launch { runCatching { savePositionNow(target) } }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            saveDebounceJob?.cancel()
            val target = latestSaveTarget
            kotlinx.coroutines.GlobalScope.launch(Dispatchers.IO) { runCatching { savePositionNow(target) } }
        }
    }

    // Chapter initialization (does NOT block on decoding page 0 — renders immediately & per-page loads smoothly!)
    LaunchedEffect(attempt) {
        loading = true
        error = null
        accessProblem = null
        try {
            if (folder != null) {
                val total = folder.size
                pages = ComicPages(null, folder)
                count = total
                fromDownload = true
                known = List(total) { 0.0 }
                val index = if (total > 0) (if (opened) page else folder.position).coerceIn(0, total - 1) else 0
                page = index
                savedPage = index
                opened = true
                return@LaunchedEffect
            }
            var pendingHandle: ChapterImages? = null
            var local = false
            val loaded = try {
                withContext(Dispatchers.IO) {
                    pendingHandle = try {
                        store.chapterImages(key, context.cacheDir.path).also { local = true }
                    } catch (missing: StorageException.UnavailableDownload) {
                        if (work.downloaded) throw missing
                        AndroidSources.get(context).comicChapter(store, key, request)
                    }
                }
                checkNotNull(pendingHandle).also {
                    pages = ComicPages(it, null)
                    pendingHandle = null
                }
            } finally {
                pendingHandle?.close()
            }
            val total = loaded.count()
            count = total
            fromDownload = local
            known = loaded.aspects()
            val (progress, storedMode) = withContext(Dispatchers.IO) { store.read(key) to store.readerMode(key) }
            mode = storedMode ?: prefs.readerMode
            overridden = storedMode != null
            if (total == 0) {
                page = 0
                savedPage = 0
                opened = true
                return@LaunchedEffect
            }
            val index = (initialPage?.takeUnless { opened }?.toLong()
                ?: progress?.pageIndex
                ?: work.historyPage.takeIf { work.historyChapter == chapter.id }
                ?: 0L).coerceIn(0L, (total - 1).toLong()).toInt()
            var committed = progress?.pageUpdatedMs ?: 0L
            val resumeChapter = if (prefs.incognito || opened) chapter.id else withContext(Dispatchers.IO) {
                store.lastReadChapter(work.source, work.workId)
            }
            if (!prefs.incognito && !opened && (initialPage != null || resumeChapter != chapter.id || (!work.downloaded && committed == 0L))) {
                val first = PageTurn(key, chapter.id, chapter.title, index.toLong(), total.toLong(), maxOf(committed + 1, System.currentTimeMillis()))
                committed = withContext(Dispatchers.IO) { store.turnReaderPage(first, prefs.deleteAfterRead, request).pageUpdatedMs ?: 0L }
            }
            page = index
            savedPage = index
            opened = true
            previousTime = committed
            if (initialPage != null) initialPageConsumed()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: StorageException) {
            error = if (work.downloaded) storageMessage(e) else "图片加载失败"
        } catch (e: SourceFailure) {
            accessProblem = e
            error = sourceMessage(e)
        } catch (_: Exception) {
            error = "加载失败"
        } finally {
            loading = false
        }
    }

    // Sync pager initial position when chapter opens or mode/spreads initialize
    var syncedSpreadKey by remember { mutableStateOf<Triple<Int, Int, Boolean>?>(null) }
    LaunchedEffect(mode, opened, spreads.size, dual) {
        if (!opened || mode == 0 || spreads.isEmpty()) return@LaunchedEffect
        val token = Triple(mode, spreads.size, dual)
        if (syncedSpreadKey == null || syncedSpreadKey!!.first != mode || syncedSpreadKey!!.third != dual) {
            val targetSpread = spreads.indexOfFirst { page in it.first..it.last }.coerceAtLeast(0)
            pagerState.scrollToPage(targetSpread)
            syncedSpreadKey = token
        }
    }

    // Track HorizontalPager page changes -> update page, direction, and debounced save
    LaunchedEffect(pagerState, mode, spreads) {
        if (mode == 0 || spreads.isEmpty()) return@LaunchedEffect
        snapshotFlow { pagerState.currentPage }.collect { idx ->
            val sp = spreads.getOrNull(idx) ?: return@collect
            val nextPage = sp.first
            if (nextPage != page) {
                lastDirection = if (nextPage >= page) 1 else -1
                page = nextPage
            }
            scheduleSave(sp.last)
        }
    }

    // Direction-aware concurrent preloader (keeps in-flight jobs still inside window!)
    val activePreloads = remember(pages, prefs.crop) { mutableMapOf<Int, Pair<Request, Job>>() }
    // 预加载窗口持有请求。移出窗口时先取消，等任务不再使用原生句柄后再释放。
    fun removePreload(index: Int) {
        val (req, job) = activePreloads.remove(index) ?: return
        req.cancel()
        job.cancel()
        job.invokeOnCompletion { req.close() }
    }
    DisposableEffect(pages, prefs.crop) {
        onDispose {
            activePreloads.keys.toList().forEach(::removePreload)
        }
    }
    LaunchedEffect(pages, page, lastDirection, prefs.preloadPages, prefs.crop, count) {
        val current = pages ?: return@LaunchedEffect
        val window = prefs.preloadPages
        val dir = if (lastDirection >= 0) 1 else -1
        val wanted = buildSet {
            for (step in 1..window) {
                val idx = page + dir * step
                if (idx in 0 until count) add(idx)
            }
        }
        (activePreloads.keys - wanted).forEach(::removePreload)
        val cropped = prefs.crop
        for (idx in wanted) {
            if (idx in activePreloads || pageCache.get(idx, cropped) != null) continue
            val req = Request()
            val job = scope.launch(Dispatchers.IO) {
                try {
                    ensureActive()
                    if (current.native != null) {
                        current.native.image(idx, cropped, true, req).close()
                    } else if (current.folder != null) {
                        val decoded = decodePage(current, idx, cropped, req)
                        pageCache.put(idx, cropped, decoded)
                    }
                } catch (_: Exception) {
                    // 单个预加载失败不影响其他页面
                }
            }
            activePreloads[idx] = req to job
        }
    }

    fun changeChapter(delta: Int) {
        val next = work.chapters.getOrNull(chapterIndex + delta)
        if (next != null) {
            saveDebounceJob?.cancel()
            val target = latestSaveTarget
            scope.launch {
                runCatching { savePositionNow(target) }
                openChapter(next.id)
            }
        } else if (delta > 0) {
            showParkToast(context, prefs.tr("已经是最后一页了"))
        }
    }

    fun move(delta: Int) {
        if (loading || count <= 0) return
        lastDirection = if (delta >= 0) 1 else -1
        if (mode == 0) {
            val scroll = strip ?: return
            if (delta > 0 && !scroll.canScrollForward) {
                changeChapter(1)
            } else {
                scope.launch {
                    val step = delta * (scroll.layoutInfo.viewportEndOffset - scroll.layoutInfo.viewportStartOffset) * 0.85f
                    if (settings.flag("readerAnimate") && ReaderMotion.duration(260) > 0) {
                        scroll.animateScrollBy(step)
                    } else {
                        scroll.scrollBy(step)
                    }
                }
            }
        } else {
            val cur = pagerState.currentPage
            val last = currentPageCount - 1
            val target = cur + delta
            if (target > last) {
                changeChapter(1)
            } else if (target < 0) {
                if (hasPrevChapter) changeChapter(-1)
            } else {
                scope.launch {
                    if (settings.flag("readerAnimate") && ReaderMotion.duration(220) > 0) {
                        pagerState.animateScrollToPage(target)
                    } else {
                        pagerState.scrollToPage(target)
                    }
                }
            }
        }
    }

    // Keys (Volume + Keyboard)
    val handleKey by rememberUpdatedState<(Int) -> Boolean> handler@{ code ->
        if (options || choosingMode || selectedPage != null) return@handler false
        if (code == KeyEvent.KEYCODE_ESCAPE) {
            back()
            return@handler true
        }
        val delta = when (code) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> if (settings.flag("volumeKeyPaging")) 1 else 0
            KeyEvent.KEYCODE_VOLUME_UP -> if (settings.flag("volumeKeyPaging")) -1 else 0
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (mode == 2) -1 else 1
            KeyEvent.KEYCODE_DPAD_LEFT -> if (mode == 2) 1 else -1
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> 1
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP -> -1
            else -> 0
        }
        if (delta != 0) {
            move(delta)
            true
        } else false
    }

    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()
    val readerActive = lifecycleState == Lifecycle.State.RESUMED && !appLocked

    // Keep hardware keys only when no overlay sheet is blocking input
    if (readerActive && !options && !choosingMode && selectedPage == null) {
        DisposableEffect(activity) {
            activity?.readerKey = { handleKey(it) }
            onDispose { activity?.readerKey = null }
        }
    }

    // Keep orientation & wakelock active even while mode dropdown/settings/page menu are open!
    if (readerActive) {
        val view = LocalView.current
        val keepScreenOn = settings.flag("keepScreenOn")
        DisposableEffect(view, keepScreenOn) {
            val previous = view.keepScreenOn
            view.keepScreenOn = keepScreenOn
            onDispose { view.keepScreenOn = previous }
        }
        val orientation = settings.choice("readerOrientation")
        DisposableEffect(activity, orientation) {
            val previous = activity?.requestedOrientation
            activity?.requestedOrientation = when (orientation) {
                "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            onDispose { if (previous != null) activity.requestedOrientation = previous }
        }
    }

    // System bars immersive hide + re-hide on windowFocusCount changes
    DisposableEffect(activity, overlay, options, windowFocusCount) {
        val bars = activity?.let { WindowCompat.getInsetsController(it.window, it.window.decorView) }
        val types = WindowInsetsCompat.Type.systemBars()
        val previous = bars?.systemBarsBehavior
        if (overlay || options) {
            bars?.show(types)
        } else {
            bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars?.hide(types)
        }
        onDispose {
            bars?.show(types)
            if (previous != null) bars.systemBarsBehavior = previous
        }
    }

    val gray = settings.flag("readerGrayscale")
    val inverse = settings.flag("readerInvert")
    val filter = remember(gray, inverse) {
        if (!gray && !inverse) null else {
            val matrix = android.graphics.ColorMatrix().apply { if (gray) setSaturation(0f) }
            if (inverse) {
                matrix.postConcat(
                    android.graphics.ColorMatrix(
                        floatArrayOf(
                            -1f, 0f, 0f, 0f, 255f,
                            0f, -1f, 0f, 0f, 255f,
                            0f, 0f, -1f, 0f, 255f,
                            0f, 0f, 0f, 1f, 0f,
                        )
                    )
                )
            }
            ColorFilter.colorMatrix(ColorMatrix(matrix.array))
        }
    }

    suspend fun selectMode(value: Int?) {
        withContext(Dispatchers.IO) {
            if (folder != null) folder.saveMode(value) else store.setReaderMode(key, value)
        }
        overridden = value != null
        mode = value ?: prefs.readerMode
        syncedSpreadKey = null
    }

    val backgroundChoice = settings.choice("readerBackground")
    val background = when (backgroundChoice) {
        "gray" -> ReaderPalette.Gray
        "white" -> Color.White
        else -> Color.Black
    }
    val readingForeground = if (backgroundChoice == "white") Color(0xFF1F1E1C) else Color(0xFFECE9E3)

    val tap by rememberUpdatedState<(Float, Float) -> Unit> { x, y ->
        val delta = if (overlay) 0 else settings.tapDirection(x, y, mode)
        if (delta == 0) overlay = !overlay else move(delta)
    }

    fun export(index: Int, share: Boolean) {
        val current = pages ?: return
        scope.launch {
            try {
                val send = withContext(Dispatchers.IO) {
                    if (current.native != null) {
                        current.native.image(index, prefs.crop, false, request).use { asset ->
                            exportReaderPage(context, File(asset.path()), work.workId, index, share)
                        }
                    } else if (current.folder != null) {
                        val tmp = File(context.cacheDir, "folder-export-${System.nanoTime()}.img")
                        try {
                            current.folder.copyPageTo(index, tmp)
                            exportReaderPage(context, tmp, work.workId, index, share)
                        } finally {
                            tmp.delete()
                        }
                    } else null
                }
                if (send != null) {
                    context.startActivity(Intent.createChooser(send, prefs.tr("分享图片")))
                } else {
                    showParkToast(context, prefs.tr("已保存到相册"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                showParkToast(context, prefs.tr("保存失败，请重试"))
            }
        }
    }

    var permissionPage by rememberSaveable { mutableStateOf<Int?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val index = permissionPage
        permissionPage = null
        if (granted && index != null) export(index, false)
        else showParkToast(context, prefs.tr("需要相册权限才能保存图片"))
    }

    val badgeLabel = remember(mode, spreads, pagerState.currentPage, page, count) {
        if (mode != 0 && spreads.isNotEmpty()) {
            val sp = spreads.getOrNull(pagerState.currentPage)
            if (sp != null && sp.first != sp.last) "${sp.first + 1}-${sp.last + 1} / $count"
            else "${page + 1} / $count"
        } else {
            "${page + 1} / $count"
        }
    }

    val subtitle = chapter.title.takeIf { it.isNotBlank() && (work.chapters.size > 1 || it != work.title) }
    val subtitleNote = prefs.tr("离线阅读").takeIf { fromDownload }

    Box(Modifier.fillMaxSize().background(background)) {
        ReaderChrome(
            visible = overlay,
            title = work.title,
            subtitle = subtitle,
            subtitleNote = subtitleNote,
            prefs = prefs,
            onBack = back,
            actions = {
                Box {
                    IconButton(onClick = { choosingMode = true }, enabled = overlay) {
                        Icon(
                            painterResource(comicModeIcon(mode)),
                            prefs.tr("阅读模式（仅本作）"),
                            tint = ParkScrims.onScrim,
                        )
                    }
                    DropdownMenu(
                        expanded = choosingMode,
                        onDismissRequest = { choosingMode = false },
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        comicModes.forEachIndexed { value, label ->
                            val selected = value == mode
                            val colors = MaterialTheme.colorScheme
                            DropdownMenuItem(
                                modifier = Modifier
                                    .padding(horizontal = ParkGap.xs)
                                    .clip(RoundedCornerShape(ParkRadii.small))
                                    .background(if (selected) colors.secondaryContainer else Color.Transparent),
                                leadingIcon = {
                                    Icon(
                                        painterResource(comicModeIcon(value)),
                                        null,
                                        Modifier.size(20.dp),
                                        tint = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                                    )
                                },
                                text = {
                                    Text(
                                        prefs.tr(label),
                                        color = if (selected) colors.onSecondaryContainer else colors.onSurface,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                onClick = {
                                    choosingMode = false
                                    scope.launch {
                                        try {
                                            selectMode(value)
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Exception) {
                                            showParkToast(context, prefs.tr("保存失败，请重试"))
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
                IconButton(onClick = { options = true }, enabled = overlay) {
                    Icon(painterResource(R.drawable.tune), prefs.tr("阅读设置"), tint = ParkScrims.onScrim)
                }
            },
            bottom = if (count > 0) {
                {
                    ReaderProgress(
                        value = page.toFloat(),
                        max = (count - 1).coerceAtLeast(0).toFloat(),
                        onSeek = { targetFloat ->
                            val at = targetFloat.roundToInt().coerceIn(0, count - 1)
                            lastDirection = if (at >= page) 1 else -1
                            page = at
                            scheduleSave(at)
                            if (mode == 0) {
                                scope.launch { strip?.scrollToItem(at) }
                            } else {
                                val targetSpread = spreads.indexOfFirst { at in it.first..it.last }.coerceAtLeast(0)
                                scope.launch { pagerState.scrollToPage(targetSpread) }
                            }
                        },
                        label = { "${it.roundToInt() + 1}" },
                        trailingLabel = count.toString(),
                        onPrevious = if (hasPrevChapter) ({ changeChapter(-1) }) else null,
                        onNext = if (hasNextChapter) ({ changeChapter(1) }) else null,
                        prefs = prefs,
                        enabled = count > 1,
                    )
                }
            } else null,
        ) {
            // Content layer — ALWAYS underneath ReaderChrome so error view never obscures Back/TopBar!
            Box(Modifier.fillMaxSize()) {
                when {
                    error != null -> {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .windowInsetsPadding(WindowInsets.safeDrawing),
                            contentAlignment = Alignment.Center,
                        ) {
                            SourceRetry(work.source, prefs, accessProblem, error!!) { attempt++ }
                        }
                    }

                    loading || pages == null -> {
                        CircularProgressIndicator(
                            modifier = Modifier.align(Alignment.Center),
                            color = readingForeground.copy(alpha = 0.7f),
                        )
                    }

                    count == 0 -> {
                        ParkEmptyState(
                            icon = R.drawable.broken_image,
                            title = prefs.tr("这一章没有图片"),
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }

                    mode == 0 -> {
                        val scroll = rememberLazyListState(initialFirstVisibleItemIndex = page)
                        DisposableEffect(scroll) {
                            strip = scroll
                            onDispose { strip = null }
                        }
                        ComicZoomContainer(
                            maxScale = 4f,
                            enableDoubleTap = false,
                            resetKey = mode,
                            onZoomedChanged = { zoomed = it },
                            onTap = { x, y -> tap(x, y) },
                            onLongPress = { pos, _, scale, pan ->
                                if (!overlay) {
                                    val localY = (pos.y - pan.y) / scale
                                    val hit = scroll.layoutInfo.visibleItemsInfo.firstOrNull {
                                        it.index < count && localY >= it.offset && localY < it.offset + it.size
                                    }?.index
                                    if (hit != null) selectedPage = hit
                                }
                            },
                        ) {
                            ComicStrip(
                                pages = pages!!,
                                cache = pageCache,
                                aspects = known,
                                prefs = prefs,
                                filter = filter,
                                foreground = readingForeground,
                                scroll = scroll,
                                canScroll = !zoomed,
                                retry = attempt,
                                onAspect = { idx, aspect ->
                                    if (idx in known.indices && known[idx] != aspect) {
                                        known = known.toMutableList().also { it[idx] = aspect }
                                    }
                                },
                                onVisiblePage = { visible ->
                                    if (visible != page) {
                                        lastDirection = if (visible >= page) 1 else -1
                                        page = visible
                                        scheduleSave(visible)
                                    }
                                },
                            ) {
                                ReaderChapterEnd(
                                    prefs = prefs,
                                    hasNext = hasNextChapter,
                                    onNext = { changeChapter(1) },
                                    onBack = back,
                                    foreground = readingForeground,
                                )
                            }
                        }
                    }

                    else -> {
                        // Force LTR layout direction so Arabic UI never inverts manga LTR/RTL direction!
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            HorizontalPager(
                                state = pagerState,
                                reverseLayout = (mode == 2),
                                beyondViewportPageCount = 1,
                                userScrollEnabled = !zoomed,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .semantics(mergeDescendants = true) {
                                        customActions = buildList {
                                            if (pagerState.currentPage > 0) {
                                                add(CustomAccessibilityAction(prefs.tr("上一页")) { move(-1); true })
                                            }
                                            if (pagerState.currentPage < currentPageCount - 1) {
                                                add(CustomAccessibilityAction(prefs.tr("下一页")) { move(1); true })
                                            }
                                        }
                                    },
                            ) { pagerIndex ->
                                if (pagerIndex >= spreads.size) {
                                    // Chapter End page — NOT wrapped in zoom or long-press!
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                        ReaderChapterEnd(
                                            prefs = prefs,
                                            hasNext = true,
                                            // 条漫由外层 LazyColumn 滚动，只有独立的翻页画面需要自己的滚动容器。
                                            modifier = Modifier.verticalScroll(rememberScrollState()),
                                            onNext = { changeChapter(1) },
                                            onBack = back,
                                            foreground = readingForeground,
                                        )
                                    }
                                } else {
                                    val sp = spreads[pagerIndex]
                                    ComicZoomContainer(
                                        maxScale = 5f,
                                        enableDoubleTap = true,
                                        resetKey = Triple(mode, pagerIndex, pagerState.currentPage == pagerIndex),
                                        onZoomedChanged = { if (pagerState.currentPage == pagerIndex) zoomed = it },
                                        onTap = { x, y -> tap(x, y) },
                                        onLongPress = { pos, vp, scale, pan ->
                                            if (!overlay) {
                                                val localX = (pos.x - pan.x) / scale
                                                val hit = if (sp.first != sp.last && ((localX < vp.width / 2f) != (mode == 2))) {
                                                    sp.first
                                                } else sp.last
                                                selectedPage = hit
                                            }
                                        },
                                    ) {
                                        ComicSpreadView(
                                            pages = pages!!,
                                            cache = pageCache,
                                            spread = sp,
                                            aspects = known,
                                            rtl = mode == 2,
                                            prefs = prefs,
                                            filter = filter,
                                            foreground = readingForeground,
                                            retry = attempt,
                                            onAspect = { idx, aspect ->
                                                if (idx in known.indices && known[idx] != aspect) {
                                                    known = known.toMutableList().also { it[idx] = aspect }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Filters wrap entire reading surface (underneath ReaderChrome)
                val dim = settings.amount("readerDim")
                if (dim > 0f) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim)))
                }
                val warm = settings.amount("readerWarm")
                if (warm > 0f) {
                    Box(Modifier.fillMaxSize().background(ReaderPalette.Warm.copy(alpha = warm)))
                }

                // Floating page pill badge (exact v0.15.6 placement & StadiumBorder)
                if (!overlay && settings.flag("readerShowPageNumber") && count > 0) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        ReaderBadge(
                            label = badgeLabel,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .windowInsetsPadding(
                                    WindowInsets.safeDrawing.only(
                                        WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                                    )
                                )
                                .padding(end = 10.dp, bottom = 8.dp),
                        )
                    }
                }
            }
        }

        if (options) {
            ComicSettings(prefs, mode, overridden, ::selectMode) { options = false }
        }

        selectedPage?.let { index ->
            AdaptiveSheet(onDismiss = { selectedPage = null }, prefs = prefs, darkTheme = true, maxHeightFraction = 0.45f) {
                Text(
                    prefs.tr("第 {value0} 页", mapOf("value0" to (index + 1).toString())),
                    modifier = Modifier.padding(start = ParkGap.page, end = ParkGap.page, top = ParkGap.m, bottom = ParkGap.xs),
                    style = MaterialTheme.typography.titleMedium,
                )
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = { Icon(painterResource(R.drawable.share_action), null) },
                    headlineContent = { Text(prefs.tr("分享图片")) },
                    modifier = Modifier.clickable {
                        selectedPage = null
                        export(index, true)
                    },
                )
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = { Icon(painterResource(R.drawable.save_action), null) },
                    headlineContent = { Text(prefs.tr("保存到相册")) },
                    modifier = Modifier.clickable {
                        selectedPage = null
                        val writePerm = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                        if (Build.VERSION.SDK_INT < 29 &&
                            ContextCompat.checkSelfPermission(context, writePerm) != PackageManager.PERMISSION_GRANTED
                        ) {
                            permissionPage = index
                            permission.launch(writePerm)
                        } else {
                            export(index, false)
                        }
                    },
                )
                Spacer(Modifier.height(ParkGap.s))
            }
        }
    }
}
