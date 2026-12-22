package com.hentaipark.hentai_park

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.media3.common.MediaItem
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.park_ffi.*
import java.io.File
import java.io.IOException
import kotlin.math.abs

@Composable
internal fun BundleReader(
    store: ProgressStore,
    work: LibraryWork,
    chapter: OfflineChapter,
    prefs: ReaderPreferences,
    back: () -> Unit,
    openDetails: (() -> Unit)?,
) {
    val key = remember(work.source, work.workId, chapter.id) { ChapterKey(work.source, work.workId, chapter.id) }
    var contents by remember(key) { mutableStateOf<BundleContents?>(null) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var translation by rememberSaveable(work.source, work.workId, chapter.id) { mutableStateOf(PageTranslation.Default) }
    val translating = translation.enabled(prefs)

    LaunchedEffect(key, retry) {
        error = null
        try {
            contents = withContext(Dispatchers.IO) { store.offlineBundle(key) }
        } catch (e: StorageException) {
            error = storageMessage(e)
        }
    }

    fun up() {
        when {
            selected != null -> selected = null
            folder != null -> folder = contents?.entries?.find { it.id == folder }?.parent
            else -> back()
        }
    }
    BackHandler(selected != null || folder != null, onBack = ::up)

    val book = contents
    val byId = remember(book) { book?.entries?.associateBy(BundleEntry::id).orEmpty() }
    val entry = byId[selected]

    // 离线音声直接托管完整的 VoicePlayer，消除重复顶栏
    if (book != null && entry != null && book.kind == "voice" && entry.kind in setOf("audio", "video")) {
        val tracks = remember(book, entry.parent) {
            voiceTracks(
                book.entries.filter { it.parent == entry.parent }
                    .map { VoiceSibling(it.id, it.name, it.kind, it.subtitles) }
            )
        }
        VoicePlayer(store, prefs, work.source, work.workId, work.title, tracks, entry.id, key, ::up)
        return
    }

    // 离线图片/视频画廊：全屏深色样式，视频复用 OfflineVideoPlayer
    if (book != null && entry != null && entry.kind in setOf("image", "video")) {
        val mediaItems = remember(book, entry.parent) {
            book.entries.filter { it.kind in setOf("image", "video") && it.parent == entry.parent }
        }
        val pager = rememberPagerState(initialPage = mediaItems.indexOf(entry).coerceAtLeast(0)) { mediaItems.size }
        val scope = rememberCoroutineScope()
        var zoomed by remember(pager.currentPage) { mutableStateOf(false) }
        LaunchedEffect(pager.currentPage) {
            mediaItems.getOrNull(pager.currentPage)?.let { selected = it.id }
        }
        val activeEntry = mediaItems.getOrNull(pager.currentPage) ?: entry
        ReaderTheme(prefs, dark = true) {
            Column(Modifier.fillMaxSize().background(Color.Black)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = ParkGap.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = ::up) {
                        Icon(painterResource(R.drawable.back_action), prefs.tr("返回"), tint = Color.White)
                    }
                    Text(
                        text = if (mediaItems.size > 1) "${activeEntry.name}  ${pager.currentPage + 1}/${mediaItems.size}" else activeEntry.name,
                        modifier = Modifier.weight(1f).padding(end = ParkGap.page),
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                HorizontalPager(
                    state = pager,
                    modifier = Modifier.fillMaxSize().weight(1f),
                    userScrollEnabled = !zoomed,
                ) { page ->
                    val pageEntry = mediaItems[page]
                    if (pageEntry.kind == "image" || page == pager.settledPage) {
                        BundleResource(
                            store = store,
                            key = key,
                            entry = pageEntry,
                            prefs = prefs,
                            expanded = true,
                            translating = translating,
                            activePage = page == pager.currentPage,
                            onBack = ::up,
                            onZoom = { if (pager.currentPage == page) zoomed = it },
                            onStep = { step ->
                                (page + step).takeIf { it in mediaItems.indices }?.let {
                                    scope.launch { pager.animateScrollToPage(it) }
                                }
                            },
                        )
                    } else {
                        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                            Icon(
                                painterResource(R.drawable.play_action),
                                contentDescription = null,
                                tint = Color.White.copy(alpha = 0.7f),
                                modifier = Modifier.size(48.dp),
                            )
                        }
                    }
                }
            }
        }
        return
    }

    val body = MaterialTheme.typography.bodyLarge
    val bodyStyle = with(LocalDensity.current) {
        body.copy(lineHeight = 1.65.em, letterSpacing = body.letterSpacing.value.dp.toSp())
    }

    TranslationPage(work.source to "bundle:${work.workId}:${chapter.id}") {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = ParkGap.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ParkBackButton(prefs, onClick = ::up)
                ParkBarTitle(entry?.name ?: byId[folder]?.name ?: work.title)
                if (entry == null || entry.kind in setOf("subtitle", "script")) {
                    PageTranslationAction(prefs, translation, true) { translation = it }
                }
                if (book?.kind == "voice" && entry == null && openDetails != null) {
                    TextButton(onClick = openDetails) { Text(prefs.tr("作品详情")) }
                }
            }

            error?.let {
                Box(Modifier.fillMaxSize().padding(ParkGap.page), contentAlignment = Alignment.Center) {
                    Failure(it, prefs::tr) { retry++ }
                }
                return@Column
            }

            if (book == null) {
                PageLoading()
                return@Column
            }

            if (entry != null) {
                BundleResource(
                    store = store,
                    key = key,
                    entry = entry,
                    prefs = prefs,
                    expanded = true,
                    translating = translating,
                    activePage = true,
                    onBack = ::up,
                    onShareReturn = ::up,
                )
                return@Column
            }

            // Pinned previewOnly banner
            if (book.previewOnly) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = prefs.tr("受限内容，仅展示原站公开预览"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.s),
                    )
                }
            }

            // Determine missing local files when bundle is incomplete
            val missingIds by produceState(emptySet<String>(), key, book) {
                value = if (book.complete) emptySet() else withContext(Dispatchers.IO) {
                    book.entries.filter { e ->
                        e.kind != "directory" && runCatching { store.bundleFile(key, e.id) }.isFailure
                    }.mapTo(mutableSetOf()) { it.id }
                }
            }

            val attached = remember(book) { book.blocks.mapNotNull { it.asset }.toSet() }
            val currentEntries = remember(book, attached, folder) {
                book.entries.filter { it.id !in attached && it.parent == folder }
            }

            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                LazyColumn(
                    modifier = Modifier.widthIn(max = 900.dp).fillMaxSize(),
                    contentPadding = PaddingValues(vertical = ParkGap.s),
                ) {
                    if (folder != null) {
                        item(key = "parent-up") {
                            ListItem(
                                leadingContent = { Icon(painterResource(R.drawable.arrow_up), contentDescription = null) },
                                headlineContent = { Text(prefs.tr("返回上级目录")) },
                                modifier = Modifier.clickable { up() },
                            )
                        }
                    }
                    if (!book.complete) {
                        item(key = "incomplete") {
                            Text(
                                text = prefs.tr("未完成"),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.xs),
                            )
                        }
                    }
                    items(book.blocks) { block ->
                        when (block.kind) {
                            "text" -> Box(Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.xs)) {
                                RemoteText(block.text.orEmpty(), translating, prefs, bodyStyle, selectable = true)
                            }
                            else -> {
                                val asset = byId[block.asset]
                                if (asset == null) {
                                    Text(
                                        text = prefs.tr("本地文件已被删除"),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.s),
                                    )
                                } else if (asset.kind == "image") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = ParkGap.page, vertical = ParkGap.xs)
                                            .clip(RoundedCornerShape(ParkRadii.small))
                                            .clickable { selected = asset.id },
                                    ) {
                                        BundleResource(store, key, asset, prefs, expanded = false, translating = translating)
                                    }
                                } else {
                                    ListItem(
                                        leadingContent = { Icon(painterResource(voiceFileIcon(asset.kind)), contentDescription = null) },
                                        headlineContent = { Text(asset.name) },
                                        supportingContent = if (asset.id in missingIds) {
                                            { Text(prefs.tr("未完成")) }
                                        } else null,
                                        modifier = Modifier.clickable { selected = asset.id },
                                    )
                                }
                            }
                        }
                    }
                    items(currentEntries, key = { it.id }) { asset ->
                        ListItem(
                            leadingContent = { Icon(painterResource(voiceFileIcon(asset.kind)), contentDescription = null) },
                            headlineContent = { Text(asset.name) },
                            supportingContent = if (asset.kind != "directory" && asset.id in missingIds) {
                                { Text(prefs.tr("未完成")) }
                            } else null,
                            modifier = Modifier.clickable {
                                if (asset.kind == "directory") folder = asset.id else selected = asset.id
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BundleResource(
    store: ProgressStore,
    key: ChapterKey,
    entry: BundleEntry,
    prefs: ReaderPreferences,
    expanded: Boolean,
    translating: Boolean = false,
    activePage: Boolean = true,
    onBack: () -> Unit = {},
    onZoom: (Boolean) -> Unit = {},
    onStep: (Int) -> Unit = {},
    onShareReturn: () -> Unit = {},
) {
    var file by remember(key, entry.id) { mutableStateOf<BundleFile?>(null) }
    var bitmap by remember(key, entry.id) { mutableStateOf<Bitmap?>(null) }
    var cues by remember(key, entry.id) { mutableStateOf<List<VoiceCue>?>(null) }
    var textBody by remember(key, entry.id) { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var failed by remember(key, entry.id) { mutableStateOf(false) }

    LaunchedEffect(key, entry.id, retry) {
        failed = false
        try {
            val loaded = withContext(Dispatchers.IO) {
                val asset = store.bundleFile(key, entry.id)
                val image = if (entry.kind == "image") readBitmap(asset.path) ?: throw IOException() else null
                val subtitleCues = if (entry.kind == "subtitle") store.offlineSubtitles(key, entry.id) else null
                val scriptText = if (entry.kind == "script") {
                    val source = File(asset.path)
                    require(source.length() <= 2 * 1024 * 1024)
                    source.readBytes().decodeToString(throwOnInvalidSequence = true)
                } else null
                arrayOf(asset, image, subtitleCues, scriptText)
            }
            file = loaded[0] as BundleFile
            bitmap = loaded[1] as? Bitmap
            @Suppress("UNCHECKED_CAST")
            cues = loaded[2] as? List<VoiceCue>
            textBody = loaded[3] as? String
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }

    if (failed) {
        Box(Modifier.fillMaxWidth().padding(ParkGap.page), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                Text(entry.name, style = MaterialTheme.typography.titleSmall)
                Text(prefs.tr("本地文件已被删除"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = { retry++ }) { Text(prefs.tr("重试")) }
            }
        }
        return
    }
    val asset = file
    if (asset == null) {
        Box(
            modifier = if (expanded) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(180.dp),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator()
        }
        return
    }
    bitmap?.let { image ->
        ArticleBitmap(image, entry.name, expanded, onZoom, onStep, active = activePage)
        return
    }
    val body = MaterialTheme.typography.bodyLarge
    val bodyStyle = with(LocalDensity.current) {
        body.copy(lineHeight = 1.65.em, letterSpacing = body.letterSpacing.value.dp.toSp())
    }
    cues?.let { loadedCues ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(ParkGap.page),
            verticalArrangement = Arrangement.spacedBy(ParkGap.m),
        ) {
            items(loadedCues) { cue ->
                Column {
                    Text(
                        text = videoTime(cue.startMs),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFeatureSettings = "tnum",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    )
                    Spacer(Modifier.height(2.dp))
                    RemoteText(cue.text, translating, prefs, bodyStyle, selectable = true)
                }
            }
        }
        return
    }
    textBody?.let { content ->
        val paragraphs = remember(content) {
            content.split(Regex("\\r?\\n\\s*\\r?\\n")).filter { it.isNotBlank() }.ifEmpty { listOf(content) }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(ParkGap.page),
            verticalArrangement = Arrangement.spacedBy(ParkGap.m),
        ) {
            items(paragraphs) { paragraph ->
                RemoteText(paragraph.trim(), translating, prefs, bodyStyle, selectable = true)
            }
        }
        return
    }
    if (entry.kind == "audio" || entry.kind == "video") {
        OfflineVideoPlayer(
            asset = asset,
            title = entry.name,
            prefs = prefs,
            back = onBack,
            pageHorizontally = expanded,
        )
    } else {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { onShareReturn() }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { target ->
            if (target != null) scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val checked = store.bundleFile(key, entry.id)
                        context.contentResolver.openOutputStream(target, "wt")?.use { out ->
                            File(checked.path).inputStream().use { it.copyTo(out) }
                        } ?: throw IOException()
                    }
                    showParkToast(context, prefs.tr("已保存"))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    showParkToast(context, prefs.tr("导出失败，请重试"))
                }
            }
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Row(horizontalArrangement = Arrangement.spacedBy(ParkGap.m)) {
                FilledTonalButton(onClick = {
                    scope.launch {
                        try {
                            val uri = withContext(Dispatchers.IO) { ExportFileProvider.grantBundle(context, store, key, entry) }
                            val send = Intent(Intent.ACTION_SEND)
                                .setType(context.contentResolver.getType(uri))
                                .putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            chooser.launch(Intent.createChooser(send, prefs.tr("分享")))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            showParkToast(context, prefs.tr("导出失败，请重试"))
                        }
                    }
                }) {
                    Icon(painterResource(R.drawable.share_action), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(ParkGap.xs))
                    Text(prefs.tr("分享"))
                }
                OutlinedButton(onClick = { picker.launch(entry.name) }) {
                    Icon(painterResource(R.drawable.save_action), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(ParkGap.xs))
                    Text(prefs.tr("导出"))
                }
            }
        }
    }
}

@Composable
internal fun ArticleBitmap(
    image: Bitmap,
    description: String,
    expanded: Boolean,
    onZoom: (Boolean) -> Unit = {},
    onStep: (Int) -> Unit = {},
    maxScale: Float = 2.5f,
    active: Boolean = true,
) {
    if (!expanded) {
        Image(
            bitmap = image.asImageBitmap(),
            contentDescription = description,
            modifier = Modifier.fillMaxWidth().aspectRatio(image.width.toFloat() / image.height.coerceAtLeast(1)),
            contentScale = ContentScale.Fit,
        )
        return
    }

    val scope = rememberCoroutineScope()
    val zoomAnim = remember(image) { Animatable(1f) }
    val panAnim = remember(image) { Animatable(Offset.Zero, Offset.VectorConverter) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val turn by rememberUpdatedState(onStep)
    val notifyZoom by rememberUpdatedState(onZoom)

    fun clampPan(raw: Offset, scale: Float): Offset {
        if (scale <= 1f || containerSize.width <= 0 || containerSize.height <= 0) return Offset.Zero
        val cw = containerSize.width.toFloat()
        val ch = containerSize.height.toFloat()
        val imgAspect = image.width.toFloat() / image.height.coerceAtLeast(1)
        val boxAspect = cw / ch
        val fittedW = if (imgAspect > boxAspect) cw else ch * imgAspect
        val fittedH = if (imgAspect > boxAspect) cw / imgAspect else ch
        val maxX = ((fittedW * scale - cw) / 2f).coerceAtLeast(0f)
        val maxY = ((fittedH * scale - ch) / 2f).coerceAtLeast(0f)
        return Offset(raw.x.coerceIn(-maxX, maxX), raw.y.coerceIn(-maxY, maxY))
    }

    // Reset zoom cleanly when swiped away in HorizontalPager
    LaunchedEffect(active) {
        if (!active && (zoomAnim.value > 1f || panAnim.value != Offset.Zero)) {
            zoomAnim.snapTo(1f)
            panAnim.snapTo(Offset.Zero)
            notifyZoom(false)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { containerSize = it }
            .pointerInput(image, maxScale) {
                detectTapGestures(
                    onDoubleTap = { tap ->
                        scope.launch {
                            val current = zoomAnim.value
                            val targetScale = if (current > 1.05f) 1f else minOf(2.5f, maxScale)
                            val targetPan = if (targetScale <= 1f) {
                                Offset.Zero
                            } else {
                                val cx = containerSize.width / 2f
                                val cy = containerSize.height / 2f
                                val ratio = targetScale / current
                                val raw = Offset(
                                    (cx - tap.x) * (ratio - 1f) + panAnim.value.x * ratio,
                                    (cy - tap.y) * (ratio - 1f) + panAnim.value.y * ratio,
                                )
                                clampPan(raw, targetScale)
                            }
                            notifyZoom(targetScale > 1.01f)
                            val dur = ReaderMotion.duration(200)
                            launch { zoomAnim.animateTo(targetScale, tween(dur, easing = ReaderMotion.Emphasized)) }
                            launch { panAnim.animateTo(targetPan, tween(dur, easing = ReaderMotion.Emphasized)) }
                        }
                    },
                )
            }
            .pointerInput(image, maxScale, rtl) {
                awaitEachGesture {
                    val firstDown = awaitFirstDown(requireUnconsumed = false)
                    val initialZoom = zoomAnim.value
                    val initialPanX = panAnim.value.x
                    var multi = false
                    var startPos = firstDown.position
                    var lastPos = firstDown.position

                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size > 1) {
                            multi = true
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val centroid = event.calculateCentroid(useCurrent = true)
                            if (zoomChange != 1f || panChange != Offset.Zero) {
                                val oldScale = zoomAnim.value
                                val newScale = (oldScale * zoomChange).coerceIn(1f, maxScale)
                                val cx = containerSize.width / 2f
                                val cy = containerSize.height / 2f
                                val factor = newScale / oldScale
                                val nextPan = clampPan(
                                    Offset(
                                        (panAnim.value.x - (centroid.x - cx)) * factor + (centroid.x - cx) + panChange.x,
                                        (panAnim.value.y - (centroid.y - cy)) * factor + (centroid.y - cy) + panChange.y,
                                    ),
                                    newScale,
                                )
                                scope.launch {
                                    zoomAnim.snapTo(newScale)
                                    panAnim.snapTo(nextPan)
                                }
                                notifyZoom(newScale > 1.01f)
                                event.changes.forEach { it.consume() }
                            }
                        } else if (zoomAnim.value > 1.01f) {
                            val change = pressed.first()
                            lastPos = change.position
                            val delta = change.position - change.previousPosition
                            if (delta != Offset.Zero) {
                                val nextPan = clampPan(panAnim.value + delta, zoomAnim.value)
                                scope.launch { panAnim.snapTo(nextPan) }
                                change.consume()
                            }
                        } else {
                            lastPos = pressed.first().position
                        }
                    }

                    // Edge overscroll swipe-to-page when zoomed (exact v0.15.6 GalleryZoom behavior)
                    if (initialZoom > 1.01f && !multi) {
                        val delta = lastPos - startPos
                        val cw = containerSize.width.toFloat()
                        val ch = containerSize.height.toFloat()
                        val imgAspect = image.width.toFloat() / image.height.coerceAtLeast(1)
                        val boxAspect = if (ch > 0f) cw / ch else 1f
                        val fittedW = if (imgAspect > boxAspect) cw else ch * imgAspect
                        val maxX = ((fittedW * initialZoom - cw) / 2f).coerceAtLeast(0f)
                        val room = maxX + if (delta.x > 0f) -initialPanX else initialPanX
                        if (abs(delta.x) > abs(delta.y) && abs(delta.x) - room >= 48.dp.toPx()) {
                            turn(if ((delta.x < 0f) != rtl) 1 else -1)
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            bitmap = image.asImageBitmap(),
            contentDescription = description,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = zoomAnim.value
                    scaleY = zoomAnim.value
                    translationX = panAnim.value.x
                    translationY = panAnim.value.y
                },
        )
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun BundlePlayback(asset: BundleFile, title: String = "", prefs: ReaderPreferences? = null, back: () -> Unit = {}) {
    if (prefs != null) {
        OfflineVideoPlayer(asset = asset, title = title, prefs = prefs, back = back, pageHorizontally = false)
        return
    }
    val context = LocalContext.current
    val player = remember(asset) {
        createParkPlayer(context).apply {
            setMediaSource(offlineMediaSource(context, asset))
            prepare()
            playWhenReady = true
        }
    }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(player, lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) player.pause()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            player.release()
        }
    }
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { android.view.LayoutInflater.from(it).inflate(R.layout.offline_player, null) as androidx.media3.ui.PlayerView },
        update = { it.player = player },
        onRelease = { it.player = null },
        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
    )
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun offlineMediaSource(context: android.content.Context, asset: BundleFile): androidx.media3.exoplayer.source.MediaSource {
    val allowed = (asset.resources + asset.path).toHashSet()
    val data = ResolvingDataSource.Factory(FileDataSource.Factory()) { spec ->
        val path = spec.uri.path
        if (spec.uri.scheme != "file" || !spec.uri.authority.isNullOrEmpty() || path == null || File(path).canonicalPath !in allowed) {
            throw IOException()
        }
        spec
    }
    return DefaultMediaSourceFactory(context).setDataSourceFactory(data)
        .createMediaSource(MediaItem.fromUri(Uri.fromFile(File(asset.path))))
}
