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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.sync.withLock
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.LineHeightStyle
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

// A Compose ParagraphStyle boundary already starts a new line. A literal LF at
// that boundary would add another empty line to the preceding paragraph.
// Keep one code unit per LF for pagination, selection and saved offsets.
internal fun novelLayout(text: AnnotatedString) = VisualTransformation {
    TransformedText(text, OffsetMapping.Identity)
}

private val novelLineHeight = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Proportional,
    trim = LineHeightStyle.Trim.None,
)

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
    val result = AnnotatedString.Builder(content.replace('\n', '\u2060'))
    var at = 0
    while (at < content.length) {
        val newline = content.indexOf('\n', at)
        var until = if (newline < 0) content.length else newline + 1
        if (newline == at) {
            val height = gap.coerceAtLeast(0.1f).sp
            result.addStyle(SpanStyle(fontSize = 0.1f.sp), at, until)
            result.addStyle(ParagraphStyle(lineHeight = height, lineHeightStyle = novelLineHeight), at, until)
        } else {
            if (gap <= 0f) while (until < content.length && content[until] == '\n') until++
            val globalAt = start + at
            val isParagraphStart = globalAt == 0 ||
                (globalAt >= 2 && text[globalAt - 1] == '\n' && text[globalAt - 2] == '\n')
            result.addStyle(ParagraphStyle(
                textIndent = if (indent && isParagraphStart) TextIndent(firstLine = 2.em) else null,
                lineHeightStyle = novelLineHeight,
            ), at, until)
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
    var translationMode by rememberSaveable(work.source, work.workId, prefs.autoTranslate) {
        mutableStateOf(if (prefs.autoTranslate) ChapterTranslationMode.NEAR_SAVED else null)
    }
    val controlsState = rememberSaveable(work.source, work.workId) { mutableStateOf(false) }
    val chapterCache = remember(work.source, work.workId, prefs.copy.locale(), prefs.translateEngine) { NovelChapterCache() }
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
    var chapterEngine by remember { mutableStateOf(prefs.translateEngine) }
    var fromDownload by remember { mutableStateOf(work.downloaded) }
    var position by remember { mutableIntStateOf(0) }

    var mode by remember { mutableStateOf(NovelTextMode.ORIGINAL) }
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

    val writes = rememberPageWrites(store, prefs, key, chapter) {
        autoScroll = false
        speech?.cancel()
    }
    fun leave() = writes.flush(back)
    LaunchedEffect(appLocked) { if (appLocked) writes.flush() }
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

    val sheetOpen = typography || contents || showNotes || searchChapter || translatingSelection != null
    DisposableEffect(activity, controls, sheetOpen, isLightPalette, bgColor, windowFocusCount) {
        activity?.novelSystemBarLight = isLightPalette
        activity?.novelSystemBarColor = bgColor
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
            activity?.novelSystemBarLight = null
            activity?.novelSystemBarColor = null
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
            writes.awaitPrevious()
            val locale = prefs.copy.locale()
            val engine = if (prefs.translateEngine == "custom") {
                TranslationService.config(context).optString("chapterEngine", "custom")
            } else prefs.translateEngine
            chapterEngine = engine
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
            val updated = last?.pageUpdatedMs ?: 0L
            // Peeking at the end of a previous chapter is not a read event.
            val first = !openFromEnd && (selectedChapter || (!offline && updated == 0L))
            writes.start(if (first) -1 else position, updated)
            if (first) writes.note(position, body.text.length + 1L, 0)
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
    val translated = chapterTranslation(store, prefs, body, position, translationMode, chapterEngine)
    val passages = translated.passages
    LaunchedEffect(body, passages) {
        if (body != null && passages != body.translation) {
            chapterCache.put(chapter.id, body.copy(translation = passages), fromDownload)
        }
    }
    val presentationMode = if (translationMode != null && mode == NovelTextMode.ORIGINAL) NovelTextMode.TRANSLATED else mode
    val showOriginal = presentationMode == NovelTextMode.ORIGINAL
    val display = remember(body, passages, presentationMode) {
        body?.let { NovelPresentation(it.text, passages, presentationMode) }
    }
    var displayCursor by remember(display) { mutableStateOf<Int?>(null) }
    DisposableEffect(display) { onDispose { display?.close() } }
    val shown = remember(display) { display?.text().orEmpty() }
    val requestedCursor = displayCursor ?: display?.displayed(position) ?: 0
    var scrollCommand by remember { mutableIntStateOf(0) }
    val scrollState = rememberLazyListState()
    val scrolling = prefs.novelMode == "scroll"

    fun scheduleSave(target: Int) {
        val current = document ?: return
        writes.note(current.text.safeOffset(target), current.text.length + 1L, 500)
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
        scheduleSave(offset)
        if (flush) writes.flush(after) else after()
    }

    fun switchChapter(id: String, offset: Int? = null, end: Boolean = false) {
        autoScroll = false
        speech?.cancel()
        writes.flush { changeChapter(id, offset, end) }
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

    // 朗读继续使用开始时的文本，进度只按原文位置交给当前版面。
    val advanceSpeech by rememberUpdatedState<(NovelPresentation, Int, Int) -> Unit> { original, source, at ->
        jump(source, at.takeIf { display === original }, followingSpeech = true)
    }

    fun speak() {
        if (body == null || display == null || speech != null) return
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
                NovelPresentation(body.text, passages, presentationMode).use { spoken ->
                    readNovelAloud(context, shown, requestedCursor, language, prefs.novelSpeechRate) { at ->
                        advanceSpeech(display, spoken.source(at), at)
                    }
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
                    val label = translated.error ?: if (translationMode == ChapterTranslationMode.FULL) {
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
            translateTitle = !showOriginal,
            subtitleNote = prefs.tr("离线阅读").takeIf { fromDownload },
            barColor = chromeBarColor,
            foreground = fgColor,
            prefs = prefs,
            onBack = ::leave,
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
                            } else if (translationMode != null || passages.isNotEmpty()) {
                                for (choice in NovelTextMode.entries) {
                                    if (choice != presentationMode) {
                                        DropdownMenuItem(
                                            text = { Text(prefs.tr(choice.label)) },
                                            onClick = {
                                                speech?.cancel()
                                                mode = choice
                                                options = false
                                                if (choice == NovelTextMode.ORIGINAL) {
                                                    setTranslationMode(null)
                                                } else if (translationMode == null && prefs.autoTranslate) {
                                                    setTranslationMode(ChapterTranslationMode.NEAR_SAVED)
                                                }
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
                        val btnColors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = fgColor.copy(alpha = 0.10f),
                            contentColor = fgColor,
                        )
                        ParkSecondaryButton(
                            onClick = { contents = true },
                            enabled = work.chapters.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            colors = btnColors,
                        ) {
                            Text(prefs.tr("目录"))
                        }
                        ParkSecondaryButton(
                            onClick = { typography = true },
                            modifier = Modifier.weight(1f),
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

                                    // 新译文可能更短，测量期间不能拿旧切片读取新文本。
                                    val pagination = remember(shown, style, widthPx, heightPx, indent, gap, scrolling, density, direction, fontResolver) {
                                        mutableStateOf(emptyList<NovelPageSlice>())
                                    }
                                    val pages by pagination
                                    LaunchedEffect(pagination) {
                                        if (scrolling || shown.isEmpty()) return@LaunchedEffect
                                        pagination.value = withContext(Dispatchers.Default) {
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
                                                if (nextEnd <= at) nextEnd = at + Character.charCount(shown.codePointAt(at))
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

                                    // 先恢复原文锚点，再监听手动翻页。版面变化本身不应写回页首。
                                    LaunchedEffect(display, pages, scrollCommand, scrolling) {
                                        if (scrolling || pages.isEmpty()) return@LaunchedEffect
                                        var settled = pages.indexOfLast { it.start <= requestedCursor }.coerceAtLeast(0)
                                        if (pagerState.currentPage != settled) {
                                            try {
                                                pagerState.scrollToPage(settled)
                                            } catch (_: CancellationException) {
                                                // 手势可以中断定位，版面被替换时才退出监听。
                                                ensureActive()
                                            }
                                        }
                                        snapshotFlow { pagerState.settledPage }.collect { index ->
                                            if (index == settled) return@collect
                                            val slice = pages.getOrNull(index) ?: return@collect
                                            settled = index
                                            jump(display.source(slice.start), slice.start, moveViewport = false)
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
                                        } else {
                                            if (pages.isEmpty()) return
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
                                            KeyEvent.KEYCODE_ESCAPE -> { leave(); true }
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
                                            var field by remember(shown, slice) {
                                                mutableStateOf(TextFieldValue(shown.substring(slice.start, slice.end)))
                                            }
                                            Column(
                                                Modifier
                                                    .fillMaxSize()
                                                    .verticalScroll(rememberScrollState())
                                                    .padding(vertical = ParkGap.l),
                                            ) {
                                                BasicTextField(
                                                    value = field,
                                                    visualTransformation = remember(annotated) { novelLayout(annotated) },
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
                                                    ParkSecondaryButton(
                                                        onClick = { jump(body.text.length, shown.length, moveViewport = false, flush = true) },
                                                        modifier = Modifier.align(Alignment.CenterHorizontally),
                                                        colors = ButtonDefaults.filledTonalButtonColors(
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
                                            if (prefs.autoTranslate && !showOriginal) {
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
                if (!controls && translationMode != null && (translationMode == ChapterTranslationMode.FULL || !prefs.autoTranslate) && (translated.busy || translated.failed)) {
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

                // 选文操作浮栏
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
                            shape = MaterialTheme.shapes.small,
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
    if (searchChapter && display != null) {
        ChapterSearchSheet(
            text = shown,
            prefs = prefs,
            close = { searchChapter = false },
        ) { offset ->
            val anchor = display.source(offset)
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
                ParkButton(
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
            ParkSecondaryButton(
                onClick = { descending = !descending },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(prefs.tr(if (descending) "正序" else "倒序"))
            }
        }
        Box(Modifier.pageSearchPadding()) {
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
        Box(Modifier.pageSearchPadding()) {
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
    fun SectionLabel(key: String) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Text(
            prefs.tr(key),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.m).semantics { heading() },
        )
    }

    @Composable
    fun LiveSlider(
        label: String,
        value: Float,
        range: ClosedFloatingPointRange<Float>,
        initial: Float,
        onPreview: (Float) -> Unit,
        onCommit: suspend (Float) -> Unit,
        steps: Int = 0,
    ) {
        val title = prefs.tr(label)
        val reset = prefs.tr("重置")
        val locale = remember(prefs.locale) { java.util.Locale.forLanguageTag(prefs.locale) }
        var dragged by remember(label) { mutableStateOf<Float?>(null) }
        var saved by remember(label) { mutableFloatStateOf(value) }
        val writes = remember(label) { kotlinx.coroutines.sync.Mutex() }
        fun commit(next: Float) {
            dragged = null
            save {
                writes.withLock {
                    try {
                        onCommit(next)
                        saved = next
                        dragged?.let(onPreview)
                    } catch (e: StorageException) {
                        onPreview(dragged ?: saved)
                        throw e
                    }
                }
            }
        }
        val formatted = when (label) {
            "调暗", "亮度" -> java.text.NumberFormat.getPercentInstance(locale).format(value)
            "字号", "字距" -> String.format(locale, "%.1f sp", value)
            "页边距", "段间距" -> String.format(locale, "%.0f dp", value)
            "自动滚动速度" -> String.format(locale, "%.0f dp/s", value)
            "朗读速度" -> String.format(locale, "%.2f×", value * 2)
            else -> String.format(locale, "%.2f×", value)
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page, vertical = ParkGap.xs)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        formatted,
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(
                    onClick = { commit(initial) },
                    enabled = value != initial,
                    modifier = Modifier.semantics { contentDescription = "$reset · $title" },
                ) { Text(reset) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (label == "字号") IconButton(enabled = value > range.start, onClick = {
                    commit((value - 1f).coerceAtLeast(range.start))
                }, modifier = Modifier.semantics { contentDescription = "$title −" }) { Text("−") }
                ParkSlider(
                    marker = initial.takeIf { steps > 7 },
                    modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {
                        contentDescription = title
                        stateDescription = formatted
                    }.heightIn(min = 48.dp),
                    value = value.coerceIn(range.start, range.endInclusive),
                    onValueChange = { next ->
                        // A tap can finish before Compose renders its preview.
                        val preview = if (steps == 0) next else kotlin.math.round(next)
                        dragged = preview
                        onPreview(preview)
                    },
                    valueRange = range,
                    steps = steps,
                    onValueChangeFinished = { dragged?.let(::commit) },
                )
                if (label == "字号") IconButton(enabled = value < range.endInclusive, onClick = {
                    commit((value + 1f).coerceAtMost(range.endInclusive))
                }, modifier = Modifier.semantics { contentDescription = "$title +" }) { Text("+") }
            }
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
            ChoiceGroup(
                "阅读模式",
                listOf("scroll" to "滚动阅读", "paged" to "分页阅读"),
                prefs.novelMode,
            ) { prefs.changeNovelMode(it) }

            ChoiceGroup(
                "阅读主题",
                listOf("paper" to "纸张", "white" to "白色", "green" to "护眼绿", "dark" to "夜间", "system" to "跟随系统"),
                prefs.novelTheme,
            ) { prefs.changeNovelTheme(it) }

            SectionLabel("文字排版")
            ChoiceGroup(
                "字体",
                listOf("system" to "系统字体", "serif" to "衬线字体", "monospace" to "等宽字体"),
                prefs.novelFont,
            ) { prefs.setNovelFamily(it) }

            LiveSlider("字号", prefs.fontSize, 12f..42f, 22f, prefs::previewFontSize, prefs::resize, steps = 29)
            LiveSlider("行距", prefs.novelLineHeight, 1.2f..2.8f, 1.8f, prefs::previewNovelLineHeight, prefs::setNovelLineHeight)
            LiveSlider("字距", prefs.novelLetterSpacing, 0f..4f, 0f, prefs::previewNovelLetterSpacing, prefs::setNovelLetterSpacing)
            LiveSlider("页边距", prefs.novelMargin, 8f..48f, 20f, prefs::previewNovelMargin, prefs::setNovelMargin, steps = 39)
            LiveSlider("段间距", prefs.novelParagraphGap, 0f..36f, 12f, prefs::previewNovelGap, prefs::changeNovelGap, steps = 35)
            ToggleRow("粗体", prefs.novelBold) { prefs.setNovelWeight(it) }
            ToggleRow("两端对齐", prefs.novelJustify) { prefs.setNovelAlignment(it) }
            ToggleRow("首行缩进", prefs.novelIndent) { prefs.changeNovelIndent(it) }

            SectionLabel("外观")
            LiveSlider("调暗", prefs.novelDim, 0f..0.7f, 0f, prefs::previewNovelDim, prefs::changeNovelDim)
            ToggleRow("亮度跟随系统", prefs.novelBrightness < 0f) { follow ->
                prefs.changeNovelBrightness(if (follow) -1f else 0.5f)
            }
            if (prefs.novelBrightness >= 0f) {
                LiveSlider("亮度", prefs.novelBrightness, 0f..1f, -1f, prefs::previewNovelBrightness, prefs::changeNovelBrightness)
            }

            SectionLabel("自动滚动与朗读")
            LiveSlider("自动滚动速度", prefs.novelAutoScroll, 10f..100f, 30f, prefs::previewNovelAutoScroll, prefs::changeNovelAutoScroll, steps = 89)
            LiveSlider("朗读速度", prefs.novelSpeechRate, 0.2f..0.8f, 0.5f, prefs::previewNovelSpeechRate, prefs::changeNovelSpeechRate)

            SectionLabel("屏幕与翻页")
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
