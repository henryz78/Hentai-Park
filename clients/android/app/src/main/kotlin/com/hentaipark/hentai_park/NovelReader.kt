package com.hentaipark.hentai_park

import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ActivityInfo
import android.view.KeyEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.park_ffi.*
import java.text.NumberFormat
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

private val NovelTextMode.label: String
    get() = when (this) {
        NovelTextMode.ORIGINAL -> "显示原文"
        NovelTextMode.TRANSLATED -> "显示译文"
        NovelTextMode.BILINGUAL -> "双语对照"
    }

internal fun String.safeOffset(position: Int): Int {
    val at = position.coerceIn(0, length)
    return if (at in 1 until length && this[at].isLowSurrogate()) at - 1 else at
}

/**
 * Formats a slice of novel text with paragraph spacing, paragraph-start indentation (`\n\n` only,
 * matching v0.15.6 `novelParagraphStart`), and inline highlight spans for saved annotations.
 */
internal fun novelPage(
    text: String,
    start: Int,
    end: Int,
    indent: Boolean,
    gap: Float,
    highlights: List<IntRange> = emptyList(),
    highlightColor: Color = Color.Transparent,
): AnnotatedString {
    val content = text.substring(start, end)
    val result = AnnotatedString.Builder(content)
    var at = 0
    while (at < content.length) {
        val newline = content.indexOf('\n', at)
        val until = if (newline < 0) content.length else newline + 1
        if (newline == at) {
            val height = gap.coerceAtLeast(0.1f).sp
            result.addStyle(SpanStyle(fontSize = height), at, until)
            result.addStyle(ParagraphStyle(lineHeight = height), at, until)
        } else if (indent) {
            val globalAt = start + at
            val isParagraphStart = globalAt == 0 ||
                (globalAt >= 2 && text[globalAt - 1] == '\n' && text[globalAt - 2] == '\n')
            if (isParagraphStart) {
                result.addStyle(ParagraphStyle(textIndent = TextIndent(firstLine = 2.em)), at, until)
            }
        }
        at = until
    }
    if (highlightColor.alpha > 0f) {
        for (range in highlights) {
            val hs = (range.first - start).coerceIn(0, content.length)
            val he = (range.last + 1 - start).coerceIn(0, content.length)
            if (he > hs) {
                result.addStyle(SpanStyle(background = highlightColor), hs, he)
            }
        }
    }
    return result.toAnnotatedString()
}

private data class NovelPageSlice(val start: Int, val end: Int)

private class NovelChapterCache {
    private val map = LinkedHashMap<String, Pair<NovelDocument, Boolean>>(4, 0.75f, true)
    @Synchronized fun get(id: String): Pair<NovelDocument, Boolean>? = map[id]
    @Synchronized fun put(id: String, doc: NovelDocument, offline: Boolean) {
        map[id] = doc to offline
        while (map.size > 3) {
            val oldest = map.entries.firstOrNull()?.key ?: break
            map.remove(oldest)
        }
    }
}

@Composable
internal fun NovelReader(
    store: ProgressStore,
    work: LibraryWork,
    chapter: OfflineChapter,
    prefs: ReaderPreferences,
    back: () -> Unit,
) {
    var activeId by rememberSaveable(work.source, work.workId, chapter.id) { mutableStateOf(chapter.id) }
    var selectedChapter by rememberSaveable(work.source, work.workId, chapter.id) { mutableStateOf(false) }
    var targetOffset by rememberSaveable(work.source, work.workId, chapter.id) { mutableStateOf<Int?>(null) }
    var fromEnd by rememberSaveable(work.source, work.workId, chapter.id) { mutableStateOf(false) }
    var translationMode by rememberSaveable(work.source, work.workId) { mutableStateOf<ChapterTranslationMode?>(null) }
    val controlsState = rememberSaveable(work.source, work.workId) { mutableStateOf(false) }
    val chapterCache = remember(work.source, work.workId) { NovelChapterCache() }
    val active = work.chapters.firstOrNull { it.id == activeId } ?: chapter

    key(work.source, work.workId, active.id) {
        NovelChapter(
            store = store,
            work = work,
            chapter = active,
            prefs = prefs,
            back = back,
            selectedChapter = selectedChapter,
            translationMode = translationMode,
            setTranslationMode = { translationMode = it },
            initialOffset = targetOffset,
            openFromEnd = fromEnd,
            consumedOffset = {
                targetOffset = null
                fromEnd = false
            },
            controlsState = controlsState,
            chapterCache = chapterCache,
        ) { id, offset, end ->
            targetOffset = offset
            fromEnd = end
            activeId = id
            selectedChapter = true
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NovelChapter(
    store: ProgressStore,
    work: LibraryWork,
    chapter: OfflineChapter,
    prefs: ReaderPreferences,
    back: () -> Unit,
    selectedChapter: Boolean,
    translationMode: ChapterTranslationMode?,
    setTranslationMode: (ChapterTranslationMode?) -> Unit,
    initialOffset: Int?,
    openFromEnd: Boolean,
    consumedOffset: () -> Unit,
    controlsState: MutableState<Boolean>,
    chapterCache: NovelChapterCache,
    changeChapter: (String, Int?, Boolean) -> Unit,
) {
    val key = remember { ChapterKey(work.source, work.workId, chapter.id) }
    val request = remember { Request() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val activity = androidx.activity.compose.LocalActivity.current as? MainActivity
    val appLocked = LocalAppLocked.current
    val windowFocusCount = LocalWindowFocusCount.current

    var document by remember { mutableStateOf<NovelDocument?>(null) }
    var fromDownload by remember { mutableStateOf(work.downloaded) }
    var position by remember { mutableIntStateOf(0) }
    var savedPosition by remember { mutableIntStateOf(-1) }
    var updated by remember { mutableLongStateOf(0L) }
    val progressLock = remember { Mutex() }
    var saveDebounceJob by remember { mutableStateOf<Job?>(null) }

    var mode by remember { mutableStateOf(NovelTextMode.ORIGINAL) }
    var displayCursor by remember(mode) { mutableStateOf<Int?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var accessProblem by remember(key) { mutableStateOf<SourceFailure?>(null) }

    var showNotes by remember { mutableStateOf(false) }
    var searchChapter by remember { mutableStateOf(false) }
    var contents by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    var typography by remember { mutableStateOf(false) }
    var controls by controlsState
    var translatingSelection by remember { mutableStateOf<String?>(null) }

    var speech by remember { mutableStateOf<Job?>(null) }
    var autoScroll by remember { mutableStateOf(false) }

    val baseScheme = MaterialTheme.colorScheme
    val palette = remember(prefs.novelTheme, baseScheme) { ReaderPalette.novel(prefs.novelTheme, baseScheme) }
    val bgColor = palette.first
    val fgColor = palette.second
    val isLightPalette = remember(prefs.novelTheme, baseScheme) { ReaderPalette.isLightNovelTheme(prefs.novelTheme, baseScheme) }
    val chromeBarColor = remember(bgColor, fgColor) { fgColor.copy(alpha = 0.06f).compositeOver(bgColor) }

    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()
    val readerActive = lifecycleState == Lifecycle.State.RESUMED && !appLocked

    // Keep screen on, brightness override, orientation lock — paused automatically during AppLock
    val view = LocalView.current
    if (readerActive) {
        DisposableEffect(view, prefs.novelKeepScreenOn) {
            val previous = view.keepScreenOn
            view.keepScreenOn = prefs.novelKeepScreenOn
            onDispose { view.keepScreenOn = previous }
        }
        DisposableEffect(activity, prefs.novelBrightness) {
            val window = activity?.window
            val previous = window?.attributes?.screenBrightness
            if (window != null) {
                window.attributes = window.attributes.apply {
                    screenBrightness = if (prefs.novelBrightness < 0f) -1f else prefs.novelBrightness
                }
            }
            onDispose {
                if (window != null && previous != null) {
                    window.attributes = window.attributes.apply { screenBrightness = previous }
                }
            }
        }
        DisposableEffect(activity, prefs.novelOrientation) {
            val previous = activity?.requestedOrientation
            activity?.requestedOrientation = when (prefs.novelOrientation) {
                "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            onDispose { if (previous != null) activity.requestedOrientation = previous }
        }
    }

    // Immersive system bars matching novel theme luminance + re-hide on window focus regain
    val sheetOpen = typography || contents || showNotes || searchChapter || translatingSelection != null
    DisposableEffect(activity, controls, sheetOpen, isLightPalette, windowFocusCount) {
        val window = activity?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val types = WindowInsetsCompat.Type.systemBars()
        val prevBehavior = bars?.systemBarsBehavior
        val prevLightStatus = bars?.isAppearanceLightStatusBars
        val prevLightNav = bars?.isAppearanceLightNavigationBars
        bars?.isAppearanceLightStatusBars = isLightPalette
        bars?.isAppearanceLightNavigationBars = isLightPalette
        if (controls || sheetOpen) {
            bars?.show(types)
        } else {
            bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars?.hide(types)
        }
        onDispose {
            bars?.show(types)
            if (prevBehavior != null) bars.systemBarsBehavior = prevBehavior
            if (prevLightStatus != null) bars.isAppearanceLightStatusBars = prevLightStatus
            if (prevLightNav != null) bars.isAppearanceLightNavigationBars = prevLightNav
        }
    }

    DisposableEffect(request) {
        onDispose {
            request.cancel()
            request.close()
            speech?.cancel()
        }
    }

    val chapterIndex = remember(work.chapters, chapter.id) { work.chapters.indexOfFirst { it.id == chapter.id } }
    val hasPrevChapter = chapterIndex > 0
    val hasNextChapter = chapterIndex in 0 until work.chapters.lastIndex

    // Load chapter: in-memory cache -> offline-first -> online fallback, plus prefetch next chapter!
    LaunchedEffect(retry) {
        accessProblem = null
        error = null
        try {
            val locale = prefs.copy.locale()
            val engine = prefs.translateEngine
            val cached = if (retry == 0) chapterCache.get(chapter.id) else null
            val (body, offline, last) = withContext(Dispatchers.IO) {
                val (loadedDoc, isOffline) = if (cached != null) {
                    cached
                } else {
                    try {
                        store.offlineNovel(key, locale, engine) to true
                    } catch (missing: StorageException.UnavailableDownload) {
                        if (work.downloaded) throw missing
                        AndroidSources.get(context).novelChapter(store, key, locale, engine, request) to false
                    }
                }
                chapterCache.put(chapter.id, loadedDoc, isOffline)
                Triple(loadedDoc, isOffline, store.read(key))
            }
            document = body
            fromDownload = offline
            val history = work.historyPage.takeIf { work.historyChapter == chapter.id } ?: 0L
            val initialPos = when {
                openFromEnd -> body.text.length
                initialOffset != null -> initialOffset.coerceIn(0, body.text.length)
                selectedChapter && last?.read == true -> 0
                else -> (last?.pageIndex ?: history).coerceIn(0L, body.text.length.toLong()).toInt()
            }
            position = body.text.safeOffset(initialPos)
            savedPosition = if (!openFromEnd) position else (last?.pageIndex?.toInt() ?: -1)
            updated = last?.pageUpdatedMs ?: 0L
            // Do NOT mark an unread previous chapter 100% read just from peeking backwards!
            if (!openFromEnd && (selectedChapter || (!offline && updated == 0L)) && !prefs.incognito) {
                val first = PageTurn(key, chapter.id, chapter.title, position.toLong(), body.text.length + 1L, maxOf(updated + 1, System.currentTimeMillis()))
                updated = withContext(Dispatchers.IO) { store.turnReaderPage(first, prefs.deleteAfterRead, request).pageUpdatedMs ?: 0L }
                savedPosition = position
            }
            consumedOffset()

            // Prefetch next chapter into 3-chapter LRU cache
            val nextChapter = work.chapters.getOrNull(chapterIndex + 1)
            if (nextChapter != null && chapterCache.get(nextChapter.id) == null) {
                scope.launch(Dispatchers.IO) {
                    val prefetchReq = Request()
                    try {
                        val nextKey = ChapterKey(work.source, work.workId, nextChapter.id)
                        val (nextDoc, nextOffline) = try {
                            store.offlineNovel(nextKey, locale, engine) to true
                        } catch (_: StorageException.UnavailableDownload) {
                            if (work.downloaded) return@launch
                            AndroidSources.get(context).novelChapter(store, nextKey, locale, engine, prefetchReq) to false
                        }
                        chapterCache.put(nextChapter.id, nextDoc, nextOffline)
                    } catch (_: Exception) {
                    } finally {
                        prefetchReq.close()
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: SourceFailure) {
            accessProblem = e
            error = sourceMessage(e)
        } catch (e: StorageException) {
            error = storageMessage(e)
        } catch (_: Exception) {
            error = "加载失败"
        }
    }

    val body = document
    val translated = chapterTranslation(store, prefs, body, position, translationMode)
    val passages = if (translationMode != null) translated.passages else body?.translation.orEmpty()
    val presentationMode = if (translationMode != null && mode == NovelTextMode.ORIGINAL) NovelTextMode.TRANSLATED else mode
    val display = remember(body, passages, presentationMode) { body?.let { NovelPresentation(it.text, passages, presentationMode) } }
    LaunchedEffect(display) { displayCursor = null }
    DisposableEffect(display) { onDispose { display?.close() } }
    val shown = remember(display) { display?.text().orEmpty() }
    val requestedCursor = displayCursor ?: display?.displayed(position) ?: 0
    var scrollCommand by remember { mutableIntStateOf(0) }
    val scrollState = rememberLazyListState()
    val scrolling = prefs.novelMode == "scroll"

    // Non-blocking progress save with 500ms debounce + flush on pause/dispose/chapter switch
    suspend fun savePositionNow(target: Int) {
        val currentBody = document ?: return
        val offset = currentBody.text.safeOffset(target)
        progressLock.withLock {
            if (savedPosition == offset) return
            val time = maxOf(updated + 1, System.currentTimeMillis())
            if (!prefs.incognito) {
                withContext(Dispatchers.IO + NonCancellable) {
                    Request().use { saveReq ->
                        store.turnReaderPage(
                            PageTurn(key, chapter.id, chapter.title, offset.toLong(), currentBody.text.length + 1L, time),
                            prefs.deleteAfterRead,
                            saveReq,
                        )
                    }
                }
            }
            updated = time
            savedPosition = offset
        }
    }

    fun scheduleSave(target: Int) {
        saveDebounceJob?.cancel()
        saveDebounceJob = scope.launch {
            delay(500)
            runCatching { savePositionNow(target) }
        }
    }

    val latestPosition by rememberUpdatedState(position)
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                autoScroll = false
                speech?.cancel()
                saveDebounceJob?.cancel()
                val pos = latestPosition
                scope.launch { runCatching { savePositionNow(pos) } }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            saveDebounceJob?.cancel()
            val pos = latestPosition
            kotlinx.coroutines.GlobalScope.launch(Dispatchers.IO) { runCatching { savePositionNow(pos) } }
        }
    }

    // Immediate non-blocking jump!
    fun jump(
        target: Int,
        viewOffset: Int? = null,
        moveViewport: Boolean = true,
        followingSpeech: Boolean = false,
        flush: Boolean = false,
        after: () -> Unit = {},
    ) {
        val currentBody = body ?: return
        val offset = currentBody.text.safeOffset(target)
        if (moveViewport) autoScroll = false
        if (!followingSpeech) speech?.cancel()
        position = offset
        displayCursor = viewOffset
        if (moveViewport) scrollCommand++
        if (flush) {
            saveDebounceJob?.cancel()
            scope.launch {
                runCatching { savePositionNow(offset) }
                after()
            }
        } else {
            scheduleSave(offset)
            after()
        }
    }

    fun switchChapter(id: String, offset: Int? = null, end: Boolean = false) {
        saveDebounceJob?.cancel()
        autoScroll = false
        speech?.cancel()
        val pos = position
        scope.launch {
            runCatching { savePositionNow(pos) }
            changeChapter(id, offset, end)
        }
    }

    // Load chapter & work notes so inline highlights display immediately (exact v0.15.6 behavior!)
    var notes by remember { mutableStateOf<List<NovelNote>>(emptyList()) }
    var draft by remember { mutableStateOf<NovelNote?>(null) }
    var originalTime by remember { mutableStateOf<Long?>(null) }
    var deleting by remember { mutableStateOf<NovelNote?>(null) }
    var selectedRange by remember(mode, chapter.id) { mutableStateOf<IntRange?>(null) }
    var writingNote by remember { mutableStateOf(false) }

    LaunchedEffect(work.source, work.workId, chapter.id, showNotes) {
        runCatching {
            withContext(Dispatchers.IO) { store.novelWorkNotes(work.source, work.workId) }
        }.onSuccess { notes = it }
    }

    // Map current-chapter note ranges to displayed coordinates for inline highlights
    val highlightRanges = remember(notes, chapter.id, display, shown) {
        if (display == null) emptyList()
        else notes.filter { it.chapterId == chapter.id && it.quote.isNotBlank() }.mapNotNull { entry ->
            val srcStart = entry.offset.toInt().coerceIn(0, body?.text?.length ?: 0)
            val srcEnd = (srcStart + entry.quote.length).coerceIn(srcStart, body?.text?.length ?: srcStart)
            val dispStart = display.displayed(srcStart).coerceIn(0, shown.length)
            val dispEnd = display.displayed(srcEnd).coerceIn(dispStart, shown.length)
            if (dispEnd > dispStart) dispStart until dispEnd else null
        }
    }
    val highlightColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.30f)

    fun newNote(first: Int, last: Int): NovelNote? {
        if (body == null || display == null) return null
        val start = body.text.safeOffset(display.source(first))
        val end = body.text.safeOffset(display.source(last)).coerceAtLeast(start)
        return NovelNote(
            UUID.randomUUID().toString(),
            work.source + ":" + work.workId,
            chapter.id,
            start.toLong(),
            body.text.substring(start, end),
            "",
            System.currentTimeMillis(),
        )
    }

    fun writeNote(entry: NovelNote, expected: Long?, remove: Boolean) {
        if (writingNote) return
        writingNote = true
        scope.launch {
            try {
                val fresh = withContext(Dispatchers.IO) {
                    store.changeNovelNote(ChapterKey(work.source, work.workId, entry.chapterId), entry, expected, remove)
                    store.novelWorkNotes(work.source, work.workId)
                }
                notes = fresh
                draft = null
                deleting = null
                selectedRange = null
                if (!remove) showParkToast(context, prefs.tr("已保存"))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: StorageException) {
                showParkToast(context, prefs.tr("保存失败，请重试"))
            } finally {
                writingNote = false
            }
        }
    }

    fun downloadCurrentChapter() {
        scope.launch {
            try {
                val book = DownloadBook(work.source, work.workId, work.title, "novel", work.contentDomain ?: "novel", null, null)
                withContext(NonCancellable + Dispatchers.IO) {
                    store.enqueueDownload(book, listOf(chapter), downloadDirectory(context, prefs.downloadDirectory), null, null)
                }
                DownloadChanges.notifyQueued()
                showParkToast(context, prefs.tr("已加入下载队列"))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                showParkToast(context, prefs.tr("保存失败，请重试"))
            }
        }
    }

    fun speak() {
        if (display == null || speech != null) return
        autoScroll = false
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // Fix: check presentationMode (not mode) so translated next chapters use target locale!
                val language = if (presentationMode != NovelTextMode.ORIGINAL) prefs.copy.locale() else {
                    val item = withContext(Dispatchers.IO) { store.storedWork(work.source, work.workId) }
                    val stored = item?.let { JSONObject(it).optString("language") }.orEmpty()
                    if (stored.isNotBlank()) stored
                    else if (work.source == "local") "en"
                    else {
                        val manifest = sourceCall(context) { service, req -> service.sourceManifest(work.source, req) }
                        JSONObject(manifest).optString("language").ifBlank { "en" }
                    }
                }
                readNovelAloud(context, shown, requestedCursor, language, prefs.novelSpeechRate) { at ->
                    jump(display.source(at), at, followingSpeech = true)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                showParkToast(context, prefs.tr("朗读不可用，请检查系统语音引擎与语言包"))
            } finally {
                speech = null
            }
        }
        speech = task
        task.start()
    }

    LaunchedEffect(scrolling, options, showNotes, draft, selectedRange, contents, searchChapter, typography, appLocked) {
        if (!scrolling || showNotes || draft != null || selectedRange != null || contents || searchChapter || typography || appLocked) {
            autoScroll = false
        }
        if (appLocked) speech?.cancel()
    }

    val translationStatusBar: @Composable () -> Unit = {
        if (translationMode != null && (translated.busy || translated.failed)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ParkGap.m, vertical = ParkGap.xs),
                verticalArrangement = Arrangement.spacedBy(ParkGap.xs),
            ) {
                if (translated.busy && translated.total > 0) {
                    LinearProgressIndicator(
                        progress = { (translated.passages.size.toFloat() / translated.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = fgColor,
                        trackColor = fgColor.copy(alpha = 0.2f),
                    )
                } else if (translated.busy) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = fgColor,
                        trackColor = fgColor.copy(alpha = 0.2f),
                    )
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                    verticalArrangement = Arrangement.Center,
                ) {
                    val label = if (translated.failed) {
                        "翻译或保存失败，已保留原文和已译内容"
                    } else if (translationMode == ChapterTranslationMode.FULL) {
                        "正在翻译全文（{done}/{total}）"
                    } else {
                        "正在翻译阅读位置附近的内容（{done}/{total}）"
                    }
                    Text(
                        text = prefs.tr(
                            label,
                            mapOf("done" to translated.passages.size.toString(), "total" to translated.total.toString()),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = fgColor.copy(alpha = 0.85f),
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                    if (translated.failed) {
                        TextButton(onClick = translated.retry, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text(prefs.tr("重试"), color = fgColor)
                        }
                    }
                    TextButton(
                        onClick = {
                            mode = NovelTextMode.ORIGINAL
                            setTranslationMode(null)
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text(prefs.tr("显示原文"), color = fgColor)
                    }
                }
            }
        }
    }

    val chapterDisplayTitle = body?.title?.ifBlank { chapter.title } ?: chapter.title
    val percentFmt = remember { NumberFormat.getPercentInstance() }

    Box(Modifier.fillMaxSize().background(bgColor)) {
        ReaderChrome(
            visible = controls,
            title = chapterDisplayTitle,
            subtitle = work.title,
            subtitleNote = prefs.tr("离线阅读").takeIf { fromDownload },
            barColor = chromeBarColor,
            foreground = fgColor,
            prefs = prefs,
            onBack = back,
            actions = {
                IconButton(
                    onClick = { contents = true },
                    enabled = controls && work.chapters.isNotEmpty(),
                ) {
                    Icon(painterResource(R.drawable.list_action), prefs.tr("目录"), tint = fgColor)
                }
                IconButton(
                    onClick = {
                        newNote(requestedCursor, shown.safeOffset(minOf(shown.length, requestedCursor + 100)))
                            ?.let { writeNote(it, null, false) }
                    },
                    enabled = controls && body != null && !writingNote,
                ) {
                    Icon(painterResource(R.drawable.bookmark_add), prefs.tr("添加书签"), tint = fgColor)
                }
                Box {
                    IconButton(onClick = { options = true }, enabled = controls) {
                        Icon(painterResource(R.drawable.more_action), prefs.tr("更多"), tint = fgColor)
                    }
                    DropdownMenu(expanded = options, onDismissRequest = { options = false }) {
                        if (body != null) {
                            if (translationMode == null && passages.isEmpty()) {
                                DropdownMenuItem(
                                    text = { Text(prefs.tr("显示译文")) },
                                    onClick = {
                                        speech?.cancel()
                                        options = false
                                        mode = NovelTextMode.TRANSLATED
                                        setTranslationMode(ChapterTranslationMode.FULL)
                                    },
                                )
                            } else {
                                for (choice in NovelTextMode.entries) {
                                    if (choice != presentationMode) {
                                        DropdownMenuItem(
                                            text = { Text(prefs.tr(choice.label)) },
                                            onClick = {
                                                speech?.cancel()
                                                mode = choice
                                                options = false
                                                if (choice == NovelTextMode.ORIGINAL) setTranslationMode(null)
                                            },
                                        )
                                    }
                                }
                            }
                            for (choice in ChapterTranslationMode.entries) {
                                DropdownMenuItem(
                                    text = { Text(prefs.tr(choice.label)) },
                                    onClick = {
                                        speech?.cancel()
                                        if (mode == NovelTextMode.ORIGINAL) mode = NovelTextMode.TRANSLATED
                                        options = false
                                        setTranslationMode(choice)
                                    },
                                )
                            }
                        }
                        DropdownMenuItem(
                            text = { Text(prefs.tr("书签与标注")) },
                            enabled = body != null,
                            onClick = { options = false; showNotes = true },
                        )
                        DropdownMenuItem(
                            text = { Text(prefs.tr("本章搜索")) },
                            enabled = body != null,
                            onClick = { options = false; searchChapter = true },
                        )
                        if (!fromDownload && work.source != "local") {
                            DropdownMenuItem(
                                text = { Text(prefs.tr("下载本章")) },
                                onClick = { options = false; downloadCurrentChapter() },
                            )
                        }
                        if (scrolling && body != null) {
                            DropdownMenuItem(
                                text = { Text(prefs.tr(if (autoScroll) "停止自动滚动" else "自动滚动")) },
                                onClick = { options = false; autoScroll = !autoScroll },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(prefs.tr(if (speech == null) "朗读" else "停止朗读")) },
                            enabled = body != null,
                            onClick = {
                                options = false
                                val current = speech
                                if (current == null) speak() else current.cancel()
                            },
                        )
                    }
                }
            },
            bottom = {
                Column(Modifier.fillMaxWidth()) {
                    translationStatusBar()
                    if (body != null) {
                        val totalLen = body.text.length.coerceAtLeast(1)
                        ReaderProgress(
                            value = position.toFloat(),
                            max = body.text.length.toFloat(),
                            onSeek = { targetFloat -> jump(targetFloat.roundToInt()) },
                            label = { v -> percentFmt.format((v / totalLen).toDouble().coerceIn(0.0, 1.0)) },
                            onPrevious = if (hasPrevChapter) ({ switchChapter(work.chapters[chapterIndex - 1].id) }) else null,
                            onNext = if (hasNextChapter) ({ switchChapter(work.chapters[chapterIndex + 1].id, 0) }) else null,
                            foreground = fgColor,
                            prefs = prefs,
                        )
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = ParkGap.s, vertical = ParkGap.xs),
                        horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                    ) {
                        val btnColors = ButtonDefaults.outlinedButtonColors(
                            containerColor = fgColor.copy(alpha = 0.10f),
                            contentColor = fgColor,
                        )
                        OutlinedButton(
                            onClick = { contents = true },
                            enabled = work.chapters.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(0.dp, Color.Transparent),
                            colors = btnColors,
                        ) {
                            Text(prefs.tr("目录"))
                        }
                        OutlinedButton(
                            onClick = { typography = true },
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(0.dp, Color.Transparent),
                            colors = btnColors,
                        ) {
                            Text(prefs.tr("阅读设置"))
                        }
                    }
                }
            },
        ) {
            // Content area (full screen, dimmed underneath chrome)
            Box(Modifier.fillMaxSize()) {
                when {
                    body == null && error != null -> {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .windowInsetsPadding(WindowInsets.safeDrawing),
                            contentAlignment = Alignment.Center,
                        ) {
                            SourceRetry(work.source, prefs, accessProblem, error!!) { retry++ }
                        }
                    }

                    body == null || display == null -> {
                        CircularProgressIndicator(
                            modifier = Modifier.align(Alignment.Center),
                            color = fgColor.copy(alpha = 0.7f),
                        )
                    }

                    else -> {
                        // Centered maxWidth = 900.dp reading container with safe area
                        Box(
                            Modifier
                                .fillMaxSize()
                                .windowInsetsPadding(WindowInsets.safeDrawing),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Column(
                                Modifier
                                    .fillMaxHeight()
                                    .widthIn(max = 900.dp)
                                    .fillMaxWidth(),
                            ) {
                                var pagedNumber by remember { mutableIntStateOf(0) }
                                var pagedTotal by remember { mutableIntStateOf(0) }
                                BoxWithConstraints(
                                    Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .padding(horizontal = prefs.novelMargin.dp),
                                ) {
                                    val density = LocalDensity.current
                                    val fontResolver = LocalFontFamilyResolver.current
                                    val direction = LocalLayoutDirection.current
                                    val style = TextStyle(
                                        color = fgColor,
                                        fontSize = prefs.fontSize.sp,
                                        lineHeight = (prefs.fontSize * prefs.novelLineHeight).sp,
                                        fontFamily = when (prefs.novelFont) {
                                            "monospace" -> FontFamily.Monospace
                                            "system" -> FontFamily.Default
                                            else -> FontFamily.Serif
                                        },
                                        fontWeight = if (prefs.novelBold) FontWeight.SemiBold else FontWeight.Normal,
                                        letterSpacing = prefs.novelLetterSpacing.sp,
                                        textDirection = TextDirection.Content,
                                        textAlign = if (prefs.novelJustify) TextAlign.Justify else TextAlign.Start,
                                    )
                                    val widthPx = with(density) { maxWidth.roundToPx().coerceAtLeast(1) }
                                    val verticalPadPx = with(density) { (ParkGap.l * 2).roundToPx() }
                                    val heightPx = with(density) { (maxHeight.roundToPx() - verticalPadPx).coerceAtLeast(1) }
                                    val indent = prefs.novelIndent
                                    val gap = prefs.novelParagraphGap

                                    // Upfront full-chapter pagination cached by layout key (exact v0.15.6 behavior!)
                                    val pages by produceState<List<NovelPageSlice>>(
                                        initialValue = emptyList(),
                                        shown, style, widthPx, heightPx, indent, gap, scrolling,
                                    ) {
                                        if (scrolling || shown.isEmpty()) {
                                            value = emptyList()
                                            return@produceState
                                        }
                                        value = withContext(Dispatchers.Default) {
                                            val engine = TextMeasurer(fontResolver, density, direction, cacheSize = 0)
                                            val list = mutableListOf<NovelPageSlice>()
                                            var at = 0
                                            while (at < shown.length) {
                                                ensureActive()
                                                val cap = shown.safeOffset(minOf(shown.length, at + 16000))
                                                var until = shown.safeOffset(minOf(cap, at + 512))
                                                var nextEnd = cap
                                                while (until > at) {
                                                    val layout = engine.measure(
                                                        novelPage(shown, at, until, indent, gap),
                                                        style,
                                                        constraints = Constraints(maxWidth = widthPx),
                                                    )
                                                    if (layout.size.height > heightPx || until == cap) {
                                                        val line = layout.getLineForVerticalPosition((heightPx - 1).toFloat())
                                                        val last = if (line > 0 && layout.getLineBottom(line) > heightPx) line - 1 else line
                                                        nextEnd = shown.safeOffset(at + layout.getLineEnd(last))
                                                        break
                                                    }
                                                    until = shown.safeOffset(minOf(cap, at + 2 * (until - at)))
                                                }
                                                if (nextEnd <= at) nextEnd = shown.safeOffset(minOf(shown.length, at + 1))
                                                list.add(NovelPageSlice(at, nextEnd))
                                                at = nextEnd
                                            }
                                            if (list.isEmpty()) list.add(NovelPageSlice(0, shown.length))
                                            list
                                        }
                                    }

                                    val pagerState = rememberPagerState(
                                        initialPage = 0,
                                        pageCount = { pages.size.coerceAtLeast(1) },
                                    )

                                    // Sync pager position when pages recompute or jump/scrollCommand fires
                                    LaunchedEffect(pages, scrollCommand, scrolling) {
                                        if (scrolling || pages.isEmpty()) return@LaunchedEffect
                                        val targetIdx = if (requestedCursor >= shown.length) {
                                            pages.lastIndex
                                        } else {
                                            pages.indexOfLast { it.start <= requestedCursor }.coerceIn(0, pages.lastIndex)
                                        }
                                        if (pagerState.currentPage != targetIdx) {
                                            pagerState.scrollToPage(targetIdx)
                                        }
                                    }

                                    // Sync HorizontalPager swipe -> update position & schedule debounced save!
                                    LaunchedEffect(pagerState, pages, scrolling) {
                                        if (scrolling || pages.isEmpty()) return@LaunchedEffect
                                        snapshotFlow { pagerState.settledPage }.collect { idx ->
                                            val slice = pages.getOrNull(idx) ?: return@collect
                                            if (slice.start != requestedCursor) {
                                                val src = display.source(slice.start)
                                                position = body.text.safeOffset(src)
                                                displayCursor = slice.start
                                                scheduleSave(position)
                                            }
                                        }
                                    }

                                    fun turn(forward: Boolean) {
                                        if (scrolling) {
                                            if (if (forward) scrollState.canScrollForward else scrollState.canScrollBackward) {
                                                autoScroll = false
                                                val distance = heightPx * 0.85f * if (forward) 1 else -1
                                                scope.launch {
                                                    if (prefs.novelAnimate && ReaderMotion.duration(220) > 0) {
                                                        scrollState.animateScrollBy(distance)
                                                    } else {
                                                        scrollState.scrollBy(distance)
                                                    }
                                                }
                                                return
                                            }
                                        } else if (pages.isNotEmpty()) {
                                            val cur = pagerState.currentPage
                                            if (forward && cur < pages.lastIndex) {
                                                scope.launch {
                                                    if (prefs.novelAnimate && ReaderMotion.duration(200) > 0) {
                                                        pagerState.animateScrollToPage(cur + 1)
                                                    } else {
                                                        pagerState.scrollToPage(cur + 1)
                                                    }
                                                }
                                                return
                                            }
                                            if (!forward && cur > 0) {
                                                scope.launch {
                                                    if (prefs.novelAnimate && ReaderMotion.duration(200) > 0) {
                                                        pagerState.animateScrollToPage(cur - 1)
                                                    } else {
                                                        pagerState.scrollToPage(cur - 1)
                                                    }
                                                }
                                                return
                                            }
                                        }
                                        // Chapter boundary transition
                                        val adjacent = work.chapters.getOrNull(chapterIndex + if (forward) 1 else -1)
                                        if (forward) {
                                            jump(body.text.length, shown.length, moveViewport = false, flush = true) {
                                                adjacent?.let { switchChapter(it.id, 0, false) }
                                            }
                                        } else {
                                            adjacent?.let { switchChapter(it.id, null, true) }
                                        }
                                    }

                                    // Hardware keyboard + optional volume key paging (matches v0.15.6!)
                                    val handleKey by rememberUpdatedState<(Int) -> Boolean> { keyCode ->
                                        when (keyCode) {
                                            KeyEvent.KEYCODE_ESCAPE -> { back(); true }
                                            KeyEvent.KEYCODE_VOLUME_DOWN -> if (prefs.novelVolumeKeys) { turn(true); true } else false
                                            KeyEvent.KEYCODE_VOLUME_UP -> if (prefs.novelVolumeKeys) { turn(false); true } else false
                                            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN,
                                            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> { turn(true); true }
                                            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP,
                                            KeyEvent.KEYCODE_PAGE_UP -> { turn(false); true }
                                            else -> false
                                        }
                                    }
                                    val inputClear = readerActive && !options && !typography && !showNotes &&
                                        draft == null && deleting == null && !searchChapter &&
                                        !contents && selectedRange == null && translatingSelection == null
                                    if (inputClear) {
                                        DisposableEffect(activity) {
                                            val onKey: (Int) -> Boolean = { handleKey(it) }
                                            activity?.readerKey = onKey
                                            onDispose { if (activity?.readerKey === onKey) activity.readerKey = null }
                                        }
                                    }

                                    val onTap by rememberUpdatedState<(Float) -> Unit> { fraction ->
                                        when {
                                            selectedRange != null -> selectedRange = null
                                            controls -> controls = false
                                            prefs.novelTapToPage && fraction < 0.25f -> turn(false)
                                            prefs.novelTapToPage && fraction > 0.75f -> turn(true)
                                            else -> controls = !controls
                                        }
                                    }

                                    val tapArea = Modifier
                                        .fillMaxSize()
                                        .pointerInput(Unit) {
                                            awaitEachGesture {
                                                val first = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                                var moved = false
                                                do {
                                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                                    val point = event.changes.firstOrNull { it.id == first.id } ?: break
                                                    if (event.changes.size != 1 || (point.position - first.position).getDistance() > viewConfiguration.touchSlop) {
                                                        moved = true
                                                    }
                                                    if (!point.pressed && !moved && point.uptimeMillis - first.uptimeMillis < viewConfiguration.longPressTimeoutMillis) {
                                                        onTap(point.position.x / size.width.coerceAtLeast(1))
                                                    }
                                                } while (event.changes.any { it.pressed })
                                            }
                                        }

                                    if (scrolling) {
                                        NovelScrollContent(
                                            text = shown,
                                            anchor = requestedCursor,
                                            command = scrollCommand,
                                            state = scrollState,
                                            style = style,
                                            width = widthPx,
                                            indent = indent,
                                            gap = gap,
                                            highlights = highlightRanges,
                                            highlightColor = highlightColor,
                                            foreground = fgColor,
                                            prefs = prefs,
                                            auto = autoScroll,
                                            speed = prefs.novelAutoScroll,
                                            stopAuto = { autoScroll = false },
                                            moved = { at -> jump(display.source(at), at, moveViewport = false) },
                                            reachedEnd = { jump(body.text.length, shown.length, moveViewport = false) },
                                            select = { selection ->
                                                selectedRange = selection
                                                if (selection != null) autoScroll = false
                                            },
                                            modifier = tapArea,
                                        )
                                    } else if (pages.isEmpty() && shown.isNotEmpty()) {
                                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                            CircularProgressIndicator(color = fgColor.copy(alpha = 0.6f))
                                        }
                                    } else {
                                        // Real HorizontalPager with native finger-tracking swipe!
                                        HorizontalPager(
                                            state = pagerState,
                                            beyondViewportPageCount = 1,
                                            modifier = tapArea,
                                        ) { pageIdx ->
                                            val slice = pages.getOrNull(pageIdx) ?: return@HorizontalPager
                                            val annotated = remember(shown, slice, indent, gap, highlightRanges, highlightColor) {
                                                novelPage(shown, slice.start, slice.end, indent, gap, highlightRanges, highlightColor)
                                            }
                                            var field by remember(annotated, slice.start) { mutableStateOf(TextFieldValue(annotated)) }
                                            Column(
                                                Modifier
                                                    .fillMaxSize()
                                                    .verticalScroll(rememberScrollState())
                                                    .padding(vertical = ParkGap.l),
                                            ) {
                                                BasicTextField(
                                                    value = field,
                                                    onValueChange = { value ->
                                                        field = value
                                                        val sel = value.selection
                                                        selectedRange = if (sel.collapsed) null else slice.start + sel.min until slice.start + sel.max
                                                    },
                                                    readOnly = true,
                                                    textStyle = style,
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                                if (pageIdx == pages.lastIndex && position < body.text.length) {
                                                    Spacer(Modifier.height(ParkGap.l))
                                                    OutlinedButton(
                                                        onClick = { jump(body.text.length, shown.length, moveViewport = false, flush = true) },
                                                        modifier = Modifier.align(Alignment.CenterHorizontally),
                                                        border = BorderStroke(0.dp, Color.Transparent),
                                                        colors = ButtonDefaults.outlinedButtonColors(
                                                            containerColor = fgColor.copy(alpha = 0.10f),
                                                            contentColor = fgColor,
                                                        ),
                                                    ) {
                                                        Text(prefs.tr("标记本章已读"))
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    LaunchedEffect(pagerState.currentPage, pages.size, scrolling) {
                                        if (!scrolling && pages.isNotEmpty()) {
                                            pagedNumber = (pagerState.currentPage + 1).coerceIn(1, pages.size)
                                            pagedTotal = pages.size
                                        } else {
                                            pagedNumber = 0
                                            pagedTotal = 0
                                        }
                                    }
                                }

                                // Status footer (exact v0.15.6 NovelStatusLine: title ellipsizes on left, progress pinned on right!)
                                if (prefs.novelShowStatus) {
                                    val pct = percentFmt.format(
                                        (position.toDouble() / body.text.length.coerceAtLeast(1)).coerceIn(0.0, 1.0)
                                    )
                                    val progressLabel = if (!scrolling && pagedTotal > 0) "$pagedNumber/$pagedTotal · $pct" else pct
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = ParkGap.page, vertical = ParkGap.xs),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (fromDownload) {
                                            Icon(
                                                painterResource(R.drawable.offline_pin),
                                                contentDescription = prefs.tr("离线阅读"),
                                                modifier = Modifier.size(14.dp),
                                                tint = fgColor.copy(alpha = 0.7f),
                                            )
                                            Spacer(Modifier.width(ParkGap.xs))
                                        }
                                        Box(Modifier.weight(1f)) {
                                            val statusStyle = MaterialTheme.typography.labelSmall.copy(color = fgColor.copy(alpha = 0.7f))
                                            if (prefs.autoTranslate) {
                                                RemoteText(
                                                    original = chapterDisplayTitle,
                                                    active = true,
                                                    prefs = prefs,
                                                    style = statusStyle,
                                                    maxLines = 1,
                                                    cardTitle = true,
                                                    silentFailure = true,
                                                )
                                            } else {
                                                Text(
                                                    text = chapterDisplayTitle,
                                                    style = statusStyle,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                        Spacer(Modifier.width(ParkGap.s))
                                        Text(
                                            text = progressLabel,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                color = fgColor.copy(alpha = 0.7f),
                                                fontFeatureSettings = "tnum",
                                            ),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Floating translation status bar when controls are hidden (zero viewport reflow!)
                if (!controls && translationMode != null && (translated.busy || translated.failed)) {
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                            .padding(ParkGap.s),
                    ) {
                        Surface(
                            modifier = Modifier.widthIn(max = 720.dp),
                            shape = MaterialTheme.shapes.large,
                            color = chromeBarColor,
                            contentColor = fgColor,
                            shadowElevation = 3.dp,
                            border = BorderStroke(0.5.dp, fgColor.copy(alpha = 0.1f)),
                        ) {
                            translationStatusBar()
                        }
                    }
                }

                // Floating Selection Action Pill (Word Translation + Annotate + Copy!)
                selectedRange?.let { range ->
                    val snippet = remember(shown, range) {
                        val s = range.first.coerceIn(0, shown.length)
                        val e = (range.last + 1).coerceIn(s, shown.length)
                        shown.substring(s, e).trim()
                    }
                    if (snippet.isNotEmpty()) {
                        Surface(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                                .padding(top = if (controls) 64.dp else 12.dp),
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            shadowElevation = 6.dp,
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Row(
                                Modifier.padding(horizontal = ParkGap.s),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TextButton(onClick = { translatingSelection = snippet }) {
                                    Icon(painterResource(R.drawable.translate_action), null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(ParkGap.xs))
                                    Text(prefs.tr("翻译"))
                                }
                                TextButton(
                                    enabled = !writingNote,
                                    onClick = {
                                        originalTime = null
                                        draft = newNote(range.first, range.last + 1)
                                    },
                                ) {
                                    Icon(painterResource(R.drawable.edit_action), null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(ParkGap.xs))
                                    Text(prefs.tr("标注"))
                                }
                                TextButton(onClick = {
                                    context.getSystemService(ClipboardManager::class.java)
                                        .setPrimaryClip(ClipData.newPlainText("", snippet))
                                    showParkToast(context, prefs.tr("已复制"))
                                    selectedRange = null
                                }) {
                                    Icon(painterResource(R.drawable.copy_action), null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(ParkGap.xs))
                                    Text(prefs.tr("复制"))
                                }
                            }
                        }
                    }
                }

                // Dim overlay covers content + status line UNDERNEATH ReaderChrome!
                if (prefs.novelDim > 0f) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = prefs.novelDim)))
                }
            }
        }
    }

    // Word Translation Sheet ("划词翻译")
    translatingSelection?.let { snippet ->
        TextTranslationSheet(original = snippet, prefs = prefs) { translatingSelection = null }
    }

    // Settings Sheet (exact v0.15.6 NovelSettingsSheet!)
    if (typography) {
        NovelSettingsSheet(prefs = prefs, close = { typography = false }) {
            showParkToast(context, prefs.tr("保存失败，请重试"))
        }
    }

    // Chapter Directory Sheet (exact v0.15.6 NovelContentsSheet!)
    if (contents) {
        NovelContentsSheet(
            store = store,
            work = work,
            active = chapter.id,
            prefs = prefs,
            close = { contents = false },
        ) { id ->
            contents = false
            if (chapter.id != id) switchChapter(id)
        }
    }

    // In-Chapter Search Sheet
    if (searchChapter && body != null) {
        val searched = remember(body, passages, presentationMode) { NovelPresentation(body.text, passages, presentationMode) }
        DisposableEffect(searched) { onDispose { searched.close() } }
        ChapterSearchSheet(
            text = remember(searched) { searched.text() },
            prefs = prefs,
            close = { searchChapter = false },
        ) { offset ->
            val anchor = searched.source(offset)
            searchChapter = false
            jump(anchor)
        }
    }

    // Bookmarks & Annotations Sheet
    if (showNotes && body != null && draft == null && deleting == null) {
        val chapterTitles = remember(work.chapters) { work.chapters.associate { it.id to it.title } }
        AdaptiveSheet(onDismiss = { showNotes = false }, prefs = prefs, maxHeightFraction = 0.75f) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = ParkGap.page, end = ParkGap.xs, top = ParkGap.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    prefs.tr("书签与标注"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { showNotes = false }) {
                    Icon(painterResource(R.drawable.close_action), prefs.tr("关闭"))
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (notes.isEmpty()) {
                ParkEmptyState(
                    icon = R.drawable.bookmark_outline,
                    title = prefs.tr("暂无书签与标注"),
                    compact = true,
                )
            } else {
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f, fill = false),
                    contentPadding = PaddingValues(bottom = ParkGap.page),
                ) {
                    items(notes, key = { it.id }) { entry ->
                        val titleText = entry.note.ifBlank { entry.quote }
                        val chapTitle = chapterTitles[entry.chapterId].orEmpty()
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable {
                                val target = work.chapters.firstOrNull { it.id == entry.chapterId }
                                if (entry.chapterId == chapter.id) {
                                    showNotes = false
                                    jump(body.text.safeOffset(entry.offset.coerceAtMost(body.text.length.toLong()).toInt()))
                                } else if (target != null) {
                                    showNotes = false
                                    switchChapter(target.id, entry.offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), false)
                                } else {
                                    showParkToast(context, prefs.tr("章节已不在当前目录中"))
                                }
                            },
                            headlineContent = {
                                Text(titleText, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            },
                            supportingContent = {
                                Column {
                                    if (entry.note.isNotBlank() && entry.quote.isNotBlank()) {
                                        Text(
                                            entry.quote,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (chapTitle.isNotEmpty()) {
                                        Text(
                                            chapTitle,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                            trailingContent = {
                                Row {
                                    IconButton(onClick = { originalTime = entry.time; draft = entry }) {
                                        Icon(painterResource(R.drawable.edit_action), prefs.tr("编辑标注"))
                                    }
                                    IconButton(onClick = { deleting = entry }) {
                                        Icon(painterResource(R.drawable.delete_action), prefs.tr("删除"))
                                    }
                                }
                            },
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }

    // Add / Edit Note Dialog
    draft?.let { entry ->
        var value by remember(entry.id) { mutableStateOf(entry.note) }
        AlertDialog(
            onDismissRequest = { if (!writingNote) draft = null },
            title = { Text(prefs.tr(if (originalTime == null) "添加标注" else "编辑标注")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(ParkGap.m)) {
                    Text(
                        entry.quote,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Serif,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = value,
                        onValueChange = { value = it },
                        label = { Text(prefs.tr("备注")) },
                        minLines = 2,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = !writingNote,
                    onClick = {
                        writeNote(entry.copy(note = value, time = maxOf(System.currentTimeMillis(), entry.time + 1)), originalTime, false)
                    },
                ) { Text(prefs.tr("保存")) }
            },
            dismissButton = {
                TextButton(enabled = !writingNote, onClick = { draft = null }) { Text(prefs.tr("取消")) }
            },
        )
    }

    // Delete Note Confirmation Dialog
    deleting?.let { entry ->
        AlertDialog(
            onDismissRequest = { if (!writingNote) deleting = null },
            title = { Text(prefs.tr("删除")) },
            text = { Text(entry.quote, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            confirmButton = {
                TextButton(
                    enabled = !writingNote,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = { writeNote(entry, entry.time, true) },
                ) { Text(prefs.tr("删除")) }
            },
            dismissButton = {
                TextButton(enabled = !writingNote, onClick = { deleting = null }) { Text(prefs.tr("取消")) }
            },
        )
    }
}

@Composable
private fun NovelContentsSheet(
    store: ProgressStore,
    work: LibraryWork,
    active: String,
    prefs: ReaderPreferences,
    close: () -> Unit,
    choose: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var descending by remember { mutableStateOf(false) }
    var pageTranslation by remember { mutableStateOf(PageTranslation.Default) }
    val translateActive = pageTranslation.enabled(prefs)

    // Read chapter read & downloaded status from store
    val readIds by produceState(emptySet<String>(), work.source, work.workId) {
        value = runCatching {
            withContext(Dispatchers.IO) {
                work.chapters.filter { ch ->
                    store.read(ChapterKey(work.source, work.workId, ch.id))?.read == true
                }.map { it.id }.toSet()
            }
        }.getOrDefault(emptySet())
    }
    val downloadedIds by produceState(emptySet<String>(), work.source, work.workId) {
        value = runCatching {
            withContext(Dispatchers.IO) {
                if (work.downloaded) work.chapters.map { it.id }.toSet()
                else work.chapters.filter { ch ->
                    runCatching { store.offlineNovel(ChapterKey(work.source, work.workId, ch.id), prefs.copy.locale(), prefs.translateEngine) }.isSuccess
                }.map { it.id }.toSet()
            }
        }.getOrDefault(emptySet())
    }

    val visible = remember(work.chapters, query, descending) {
        val hits = if (query.isBlank()) work.chapters else work.chapters.filter { it.title.contains(query, ignoreCase = true) }
        if (descending) hits.asReversed() else hits
    }
    val listState = rememberLazyListState()
    LaunchedEffect(visible, active) {
        if (query.isBlank()) {
            val idx = visible.indexOfFirst { it.id == active }
            if (idx > 0) listState.scrollToItem((idx - 2).coerceAtLeast(0))
        }
    }

    AdaptiveSheet(onDismiss = close, prefs = prefs, maxHeightFraction = 0.80f) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = ParkGap.page, end = ParkGap.s, top = ParkGap.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                prefs.tr("目录"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            PageTranslationAction(prefs, pageTranslation, icon = true) { pageTranslation = it }
            OutlinedButton(
                onClick = { descending = !descending },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(prefs.tr(if (descending) "正序" else "倒序"))
            }
        }
        Box(Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.s)) {
            ParkSearchInput(query, { query = it }, prefs.tr("搜索章节"))
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(bottom = ParkGap.page),
        ) {
            items(visible, key = { it.id }) { item ->
                val isCurrent = item.id == active
                val isRead = item.id in readIds
                val isDownloaded = item.id in downloadedIds
                val colors = MaterialTheme.colorScheme
                ListItem(
                    colors = ListItemDefaults.colors(
                        containerColor = if (isCurrent) colors.secondaryContainer else Color.Transparent,
                        headlineColor = if (isCurrent) colors.onSecondaryContainer else colors.onSurface,
                    ),
                    modifier = Modifier.clickable { choose(item.id) },
                    headlineContent = {
                        val titleStyle = LocalTextStyle.current.copy(
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        if (translateActive) {
                            RemoteText(
                                original = item.title,
                                active = true,
                                prefs = prefs,
                                style = titleStyle,
                                maxLines = 2,
                                cardTitle = true,
                                silentFailure = true,
                            )
                        } else {
                            Text(item.title, style = titleStyle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    supportingContent = if (isRead) {
                        { Text(prefs.tr("已读"), style = MaterialTheme.typography.bodySmall) }
                    } else null,
                    trailingContent = if (isDownloaded) {
                        {
                            Icon(
                                painterResource(R.drawable.download_done),
                                contentDescription = prefs.tr("离线阅读"),
                                modifier = Modifier.size(18.dp),
                                tint = colors.onSurfaceVariant,
                            )
                        }
                    } else null,
                )
            }
        }
    }
}

@Composable
private fun ChapterSearchSheet(
    text: String,
    prefs: ReaderPreferences,
    close: () -> Unit,
    choose: (Int) -> Unit,
) {
    var query by remember(text) { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    val matches = remember(text, query) {
        buildList {
            if (query.isNotBlank()) {
                var start = 0
                while (size < 500) {
                    val found = text.indexOf(query, start, ignoreCase = true)
                    if (found < 0) break
                    add(found)
                    start = found + query.length
                }
            }
        }
    }
    AdaptiveSheet(onDismiss = close, prefs = prefs, maxHeightFraction = 0.75f) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = ParkGap.page, end = ParkGap.xs, top = ParkGap.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                prefs.tr("本章搜索"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = close) {
                Icon(painterResource(R.drawable.close_action), prefs.tr("关闭"))
            }
        }
        Box(Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.s)) {
            ParkSearchInput(
                value = query,
                onValueChange = { query = it },
                hint = prefs.tr("搜索正文"),
                modifier = Modifier.focusRequester(focusRequester),
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(bottom = ParkGap.page),
        ) {
            items(matches, key = { it }) { offset ->
                val start = text.safeOffset(maxOf(0, offset - 24))
                val end = text.safeOffset(minOf(text.length, offset + query.length + 70))
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { choose(offset) },
                    headlineContent = {
                        Text(
                            text.substring(start, end).replace('\n', ' '),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

/**
 * Direct Compose port of v0.15.6 `NovelSettingsSheet` (`lib/ui/novel/novel_settings_sheet.dart`):
 * Exact option ordering, inline `ReaderSelectionChip` pills (zero nested bottom sheets!),
 * live-preview sliders with formatted values, and clean transparent `ListItem` switches.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NovelSettingsSheet(
    prefs: ReaderPreferences,
    close: () -> Unit,
    failed: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val transparentRow = ListItemDefaults.colors(containerColor = Color.Transparent)

    fun save(write: suspend () -> Unit) {
        scope.launch {
            try {
                write()
            } catch (e: CancellationException) {
                throw e
            } catch (_: StorageException) {
                failed()
            }
        }
    }

    @Composable
    fun ChoiceGroup(
        label: String,
        options: List<Pair<String, String>>,
        selected: String,
        onSelect: suspend (String) -> Unit,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = ParkGap.page, vertical = ParkGap.s),
            verticalArrangement = Arrangement.spacedBy(ParkGap.s),
        ) {
            Text(prefs.tr(label), style = MaterialTheme.typography.bodyLarge)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                verticalArrangement = Arrangement.spacedBy(ParkGap.xs),
            ) {
                for ((key, text) in options) {
                    ReaderSelectionChip(
                        label = prefs.tr(text),
                        selected = selected == key,
                        onClick = { save { onSelect(key) } },
                    )
                }
            }
        }
    }

    @Composable
    fun LiveSlider(
        label: String,
        value: Float,
        range: ClosedFloatingPointRange<Float>,
        steps: Int = 0,
        onPreview: (Float) -> Unit,
        onCommit: suspend (Float) -> Unit,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = ParkGap.page, vertical = ParkGap.xs),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(prefs.tr(label), style = MaterialTheme.typography.bodyLarge)
                Text(
                    String.format(Locale.US, "%.1f", value),
                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Slider(
                value = value.coerceIn(range.start, range.endInclusive),
                onValueChange = onPreview,
                valueRange = range,
                steps = steps,
                onValueChangeFinished = { save { onCommit(value) } },
            )
        }
    }

    @Composable
    fun ToggleRow(label: String, checked: Boolean, onChange: suspend (Boolean) -> Unit) {
        ListItem(
            colors = transparentRow,
            modifier = Modifier.toggleable(checked, role = Role.Switch) { v -> save { onChange(v) } },
            headlineContent = { Text(prefs.tr(label)) },
            trailingContent = { Switch(checked = checked, onCheckedChange = null) },
        )
    }

    AdaptiveSheet(onDismiss = close, prefs = prefs, maxHeightFraction = 0.78f) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = ParkGap.page, end = ParkGap.xs, top = ParkGap.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                prefs.tr("阅读设置"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = close) {
                Icon(painterResource(R.drawable.close_action), prefs.tr("关闭"))
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(bottom = ParkGap.page),
        ) {
            // Exact v0.15.6 ordering: Reading Mode -> Theme -> Font -> Sliders -> Switches -> Orientation
            ChoiceGroup(
                "阅读模式",
                listOf("scroll" to "滚动阅读", "paged" to "分页阅读"),
                prefs.novelMode,
            ) { prefs.changeNovelMode(it) }

            ChoiceGroup(
                "阅读主题",
                listOf("paper" to "羊皮纸", "white" to "白色", "green" to "护眼绿", "dark" to "夜间", "system" to "跟随系统"),
                prefs.novelTheme,
            ) { prefs.changeNovelTheme(it) }

            ChoiceGroup(
                "字体",
                listOf("system" to "系统", "serif" to "衬线", "monospace" to "等宽"),
                prefs.novelFont,
            ) { prefs.setNovelFamily(it) }

            LiveSlider("字号", prefs.fontSize, 12f..42f, steps = 29, prefs::previewFontSize) { prefs.resize(prefs.fontSize) }
            LiveSlider("行距", prefs.novelLineHeight, 1.2f..2.8f, onPreview = prefs::previewNovelLineHeight) { prefs.setNovelLineHeight(prefs.novelLineHeight) }
            LiveSlider("字距", prefs.novelLetterSpacing, 0f..4f, onPreview = prefs::previewNovelLetterSpacing) { prefs.setNovelLetterSpacing(prefs.novelLetterSpacing) }
            LiveSlider("页边距", prefs.novelMargin, 8f..48f, steps = 39, onPreview = prefs::previewNovelMargin) { prefs.setNovelMargin(prefs.novelMargin) }
            LiveSlider("段间距", prefs.novelParagraphGap, 0f..36f, steps = 35, onPreview = prefs::previewNovelGap) { prefs.changeNovelGap(prefs.novelParagraphGap) }
            LiveSlider("调暗", prefs.novelDim, 0f..0.7f, onPreview = prefs::previewNovelDim) { prefs.changeNovelDim(prefs.novelDim) }

            ToggleRow("跟随系统亮度", prefs.novelBrightness < 0f) { follow ->
                prefs.changeNovelBrightness(if (follow) -1f else 0.5f)
            }
            if (prefs.novelBrightness >= 0f) {
                LiveSlider("屏幕亮度", prefs.novelBrightness, 0f..1f, onPreview = prefs::previewNovelBrightness) {
                    prefs.changeNovelBrightness(prefs.novelBrightness)
                }
            }

            LiveSlider("自动滚动速度", prefs.novelAutoScroll, 10f..100f, steps = 89, onPreview = prefs::previewNovelAutoScroll) {
                prefs.changeNovelAutoScroll(prefs.novelAutoScroll)
            }
            LiveSlider("朗读语速", prefs.novelSpeechRate, 0.2f..0.8f, onPreview = prefs::previewNovelSpeechRate) {
                prefs.changeNovelSpeechRate(prefs.novelSpeechRate)
            }

            ToggleRow("粗体", prefs.novelBold) { prefs.setNovelWeight(it) }
            ToggleRow("两端对齐", prefs.novelJustify) { prefs.setNovelAlignment(it) }
            ToggleRow("首行缩进", prefs.novelIndent) { prefs.changeNovelIndent(it) }
            ToggleRow("底部状态栏", prefs.novelShowStatus) { prefs.changeNovelShowStatus(it) }
            ToggleRow("保持屏幕常亮", prefs.novelKeepScreenOn) { prefs.changeNovelKeepScreenOn(it) }
            ToggleRow("音量键翻页", prefs.novelVolumeKeys) { prefs.changeNovelVolumeKeys(it) }
            ToggleRow("点击翻页", prefs.novelTapToPage) { prefs.changeNovelTapToPage(it) }
            ToggleRow("翻页动画", prefs.novelAnimate) { prefs.changeNovelAnimate(it) }

            ChoiceGroup(
                "屏幕方向",
                listOf("auto" to "跟随系统", "portrait" to "竖屏", "landscape" to "横屏"),
                prefs.novelOrientation,
            ) { prefs.changeNovelOrientation(it) }
        }
    }
}
