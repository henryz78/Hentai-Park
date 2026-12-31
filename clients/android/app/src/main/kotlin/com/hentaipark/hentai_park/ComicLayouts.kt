package com.hentaipark.hentai_park

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.widget.ImageView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlin.math.roundToInt
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.park_ffi.Request
import uniffi.park_ffi.SourceFailure
import uniffi.park_ffi.StorageException
import java.io.File
import java.io.IOException

internal data class ComicSpread(val first: Int, val last: Int, val half: Int = 0)

internal fun comicSpreads(
    aspects: List<Double>,
    dual: Boolean,
    cover: Boolean,
    split: Boolean,
    rtl: Boolean,
): List<ComicSpread> = buildList {
    var i = 0
    while (i < aspects.size) {
        if (dual && !(cover && i == 0) && aspects[i] <= 1.0 && i + 1 < aspects.size && aspects[i + 1] <= 1.0) {
            add(ComicSpread(i, i + 1))
            i += 2
        } else {
            if (!dual && split && aspects[i] > 1.0) {
                add(ComicSpread(i, i, if (rtl) 1 else -1))
                add(ComicSpread(i, i, if (rtl) -1 else 1))
            } else {
                add(ComicSpread(i, i))
            }
            i++
        }
    }
}

internal sealed interface DecodedPage {
    val width: Int
    val height: Int
    val aspect: Double get() = if (height > 0) width.toDouble() / height else 0.7

    data class Static(val bitmap: Bitmap) : DecodedPage {
        override val width: Int get() = bitmap.width
        override val height: Int get() = bitmap.height
    }

    data class Animated(val drawable: Drawable, override val width: Int, override val height: Int) : DecodedPage
}

internal fun decodeAnimatedOrBitmap(path: String, maxPixels: Long = 16_000_000L): DecodedPage? {
    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, info)
    if (info.outWidth <= 0 || info.outHeight <= 0) return null
    val mime = info.outMimeType
    if (Build.VERSION.SDK_INT >= 28 && (mime == "image/gif" || mime == "image/webp")) {
        try {
            val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(File(path)))
            if (drawable is AnimatedImageDrawable) {
                return DecodedPage.Animated(drawable, info.outWidth, info.outHeight)
            }
        } catch (_: Exception) {
            // 退回静态 BitmapFactory 解码
        }
    }
    return readBitmap(path, maxPixels)?.let { DecodedPage.Static(it) }
}

internal fun decodePage(pages: ComicPages, index: Int, crop: Boolean, request: Request): DecodedPage {
    pages.folder?.let { return DecodedPage.Static(it.decode(index, crop)) }
    val native = checkNotNull(pages.native)
    repeat(2) {
        native.image(index, crop, false, request).use { asset ->
            decodeAnimatedOrBitmap(asset.path())?.let { return it }
            asset.invalidate()
        }
    }
    throw IOException()
}

internal class ComicPageCache(private val maxEntries: Int = 24) {
    private val map = LinkedHashMap<Pair<Int, Boolean>, DecodedPage>(maxEntries, 0.75f, true)
    @Synchronized fun get(index: Int, crop: Boolean): DecodedPage? = map[index to crop]
    @Synchronized fun put(index: Int, crop: Boolean, value: DecodedPage) {
        map[index to crop] = value
        while (map.size > maxEntries) {
            val oldest = map.entries.firstOrNull()?.key ?: break
            map.remove(oldest)
        }
    }
    @Synchronized fun evict(index: Int, crop: Boolean) { map.remove(index to crop) }
}

internal class ComicZoomActions {
    var scale by mutableFloatStateOf(1f)
    var change by mutableStateOf<((Float) -> Unit)?>(null)
}

@Composable
internal fun ComicZoomButtons(actions: ComicZoomActions, maxScale: Float, prefs: ReaderPreferences) {
    val change = actions.change ?: return
    val reset = prefs.tr("重置缩放")
    val color = LocalContentColor.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { change(-0.25f) }, enabled = actions.scale > 1f) {
            Text("−", Modifier.semantics { contentDescription = prefs.tr("缩小") })
        }
        TextButton(onClick = { change(0f) }, modifier = Modifier.semantics { contentDescription = reset }) {
            Text("${(actions.scale * 100).roundToInt()}%", color = color)
        }
        IconButton(onClick = { change(0.25f) }, enabled = actions.scale < maxScale) {
            Text("+", Modifier.semantics { contentDescription = prefs.tr("放大") })
        }
    }
}

/**
 * Direct Compose port of v0.15.6 `ReaderImage` (`lib/ui/reader/reader_image.dart`):
 * - Loading placeholder: 26dp spinner + 10dp + titleLarge page number
 * - Error placeholder: 40dp broken_image + "第 {value0} 页加载失败\n{value1}" + tonal retry button ("重试" -> "再试一次")
 * - Supports static Bitmap, split-wide half-page, and AnimatedImageDrawable (GIF/WebP).
 */
@Composable
internal fun ReaderPageImage(
    pages: ComicPages,
    cache: ComicPageCache,
    index: Int,
    count: Int,
    knownAspect: Double,
    crop: Boolean,
    prefs: ReaderPreferences,
    filter: ColorFilter?,
    foreground: Color,
    fillHeight: Boolean,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.Center,
    half: Int = 0,
    retrySeed: Int = 0,
    rendered: MutableMap<Pair<Int, Int>, Double>,
    onAspect: (Double) -> Unit = {},
) {
    val cached = remember(pages, index, crop, retrySeed) { cache.get(index, crop) }
    var decoded by remember(pages, index, crop, retrySeed) { mutableStateOf(cached) }
    var errorMessage by remember(pages, index, crop, retrySeed) { mutableStateOf<String?>(null) }
    var retries by remember(pages, index, crop, retrySeed) { mutableIntStateOf(0) }

    LaunchedEffect(pages, index, crop, retries, retrySeed) {
        if (retries == 0) {
            cache.get(index, crop)?.let {
                decoded = it
                onAspect(it.aspect)
                return@LaunchedEffect
            }
        } else {
            cache.evict(index, crop)
            decoded = null
        }
        errorMessage = null
        val req = Request()
        try {
            val loaded = withContext(Dispatchers.IO) { decodePage(pages, index, crop, req) }
            cache.put(index, crop, loaded)
            decoded = loaded
            onAspect(loaded.aspect)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: SourceFailure) {
            errorMessage = prefs.tr(sourceMessage(e))
        } catch (e: StorageException) {
            errorMessage = prefs.tr(storageMessage(e))
        } catch (_: Exception) {
            errorMessage = prefs.tr("图片加载失败")
        } finally {
            req.cancel()
            req.close()
        }
    }

    val current = decoded
    if (current != null) {
        DisposableEffect(rendered, index, half, current) {
            val key = index to half
            rendered[key] = current.aspect
            onDispose { rendered.remove(key) }
        }
    }
    val aspectFallback = knownAspect.takeIf { it > 0.0 }?.toFloat() ?: 0.7f
    val containerMod = if (fillHeight) modifier.fillMaxSize() else {
        modifier.fillMaxWidth().aspectRatio(current?.aspect?.toFloat() ?: aspectFallback)
    }

    Box(containerMod, contentAlignment = alignment) {
        when {
            current is DecodedPage.Static -> {
                val bitmap = current.bitmap
                val painter = remember(bitmap, half) {
                    val img = bitmap.asImageBitmap()
                    if (half == 0) {
                        BitmapPainter(img)
                    } else {
                        val mid = img.width / 2
                        val left = if (half > 0) mid else 0
                        val right = if (half < 0 && mid > 0) mid else img.width
                        BitmapPainter(img, IntOffset(left, 0), IntSize((right - left).coerceAtLeast(1), img.height))
                    }
                }
                Image(
                    painter = painter,
                    contentDescription = "${index + 1} / $count",
                    modifier = if (fillHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth(),
                    alignment = alignment,
                    contentScale = if (fillHeight) ContentScale.Fit else ContentScale.FillWidth,
                    colorFilter = filter,
                )
            }

            current is DecodedPage.Animated -> {
                DisposableEffect(current.drawable) {
                    if (Build.VERSION.SDK_INT >= 28 && current.drawable is AnimatedImageDrawable) {
                        current.drawable.start()
                    }
                    onDispose {
                        if (Build.VERSION.SDK_INT >= 28 && current.drawable is AnimatedImageDrawable) {
                            current.drawable.stop()
                        }
                    }
                }
                AndroidView(
                    factory = { ctx ->
                        ImageView(ctx).apply {
                            scaleType = if (fillHeight) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.FIT_XY
                            adjustViewBounds = !fillHeight
                        }
                    },
                    update = { iv ->
                        if (iv.drawable !== current.drawable) iv.setImageDrawable(current.drawable)
                    },
                    modifier = if (fillHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth(),
                )
            }

            errorMessage != null -> {
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = ParkGap.xl, vertical = ParkGap.l),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        painterResource(R.drawable.broken_image),
                        contentDescription = null,
                        modifier = Modifier.size(40.dp),
                        tint = foreground.copy(alpha = 0.55f),
                    )
                    Spacer(Modifier.height(ParkGap.s))
                    Text(
                        text = prefs.tr(
                            "第 {value0} 页加载失败\n{value1}",
                            mapOf("value0" to (index + 1).toString(), "value1" to errorMessage.orEmpty()),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = foreground.copy(alpha = 0.72f),
                        textAlign = TextAlign.Center,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(ParkGap.m))
                    ParkSecondaryButton(onClick = { retries++ }) {
                        Icon(painterResource(R.drawable.refresh_action), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(ParkGap.s))
                        Text(prefs.tr(if (retries > 0) "再试一次" else "重试"))
                    }
                }
            }

            else -> {
                Column(
                    Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(26.dp),
                        strokeWidth = 2.4.dp,
                        color = foreground.copy(alpha = 0.65f),
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = (index + 1).toString(),
                        style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                        color = foreground.copy(alpha = 0.45f),
                    )
                }
            }
        }
    }
}

/**
 * Direct Compose port of v0.15.6 `ReaderZoom` / `ZoomablePage`:
 * - Real live 2-finger midpoint pinch zoom (`maxScale = 5f` paged, `4f` vertical)
 * - Optional animated 200ms double-tap zoom (`1f <-> 2.5f` anchored on tap point)
 * - Smooth 1-finger panning while zoomed; releases 1-finger drags to parent pager/list when scale == 1f.
 */
@Composable
internal fun ComicZoomContainer(
    maxScale: Float,
    actions: ComicZoomActions?,
    enableDoubleTap: Boolean,
    resetKey: Any?,
    onZoomedChanged: (Boolean) -> Unit,
    onTap: (xFraction: Float, yFraction: Float) -> Unit,
    onLongPress: (localPosition: Offset, viewport: IntSize, scale: Float, pan: Offset) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val scaleAnim = remember(resetKey) { Animatable(1f) }
    var pan by remember(resetKey) { mutableStateOf(Offset.Zero) }

    val zoomed by remember(scaleAnim) { derivedStateOf { scaleAnim.value > 1.01f } }
    LaunchedEffect(zoomed, resetKey) { onZoomedChanged(zoomed) }

    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnLongPress by rememberUpdatedState(onLongPress)

    fun clampPan(raw: Offset, scale: Float): Offset {
        if (scale <= 1f || viewport.width == 0 || viewport.height == 0) return Offset.Zero
        return Offset(
            raw.x.coerceIn(viewport.width * (1f - scale), 0f),
            raw.y.coerceIn(viewport.height * (1f - scale), 0f),
        )
    }

    fun changeZoom(step: Float, focus: Offset) {
        val before = scaleAnim.value
        val after = if (step == 0f) 1f else (before + step).coerceIn(1f, maxScale)
        pan = clampPan((pan - focus) * (after / before) + focus, after)
        scope.launch { scaleAnim.snapTo(after) }
    }
    if (actions != null) {
        DisposableEffect(actions, resetKey) {
            actions.change = { step -> changeZoom(step, Offset(viewport.width / 2f, viewport.height / 2f)) }
            onDispose { actions.change = null }
        }
        LaunchedEffect(actions, resetKey) {
            snapshotFlow { scaleAnim.value }.collect { actions.scale = it }
        }
    }

    Box(
        modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { viewport = it }
            .pointerInput(resetKey) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type != PointerEventType.Scroll || !event.keyboardModifiers.isCtrlPressed) continue
                        val change = event.changes.firstOrNull() ?: continue
                        if (change.scrollDelta.y != 0f) {
                            changeZoom(if (change.scrollDelta.y < 0) 0.1f else -0.1f, change.position)
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
            }
            // Tap / double-tap / long-press
            .pointerInput(resetKey, enableDoubleTap) {
                if (enableDoubleTap) {
                    detectTapGestures(
                        onTap = { pos ->
                            currentOnTap(
                                pos.x / size.width.coerceAtLeast(1),
                                pos.y / size.height.coerceAtLeast(1),
                            )
                        },
                        onDoubleTap = { tapPos ->
                            val curScale = scaleAnim.value
                            val targetScale = if (curScale > 1.01f) 1f else 2.5f
                            val startPan = pan
                            val targetPan = if (targetScale <= 1f) {
                                Offset.Zero
                            } else {
                                clampPan((startPan - tapPos) * (targetScale / curScale) + tapPos, targetScale)
                            }
                            val ms = ReaderMotion.duration(200)
                            scope.launch {
                                if (ms == 0) {
                                    scaleAnim.snapTo(targetScale)
                                    pan = targetPan
                                } else {
                                    val startScale = curScale
                                    scaleAnim.animateTo(targetScale, tween(ms, easing = ReaderMotion.Standard)) {
                                        val frac = if (targetScale == startScale) 1f else (value - startScale) / (targetScale - startScale)
                                        pan = Offset(
                                            startPan.x + (targetPan.x - startPan.x) * frac,
                                            startPan.y + (targetPan.y - startPan.y) * frac,
                                        )
                                    }
                                }
                            }
                        },
                        onLongPress = { pos -> currentOnLongPress(pos, viewport, scaleAnim.value, pan) },
                    )
                } else {
                    // 竖屏条漫：单击零延迟，不挂 onDoubleTap
                    detectTapGestures(
                        onTap = { pos ->
                            currentOnTap(
                                pos.x / size.width.coerceAtLeast(1),
                                pos.y / size.height.coerceAtLeast(1),
                            )
                        },
                        onLongPress = { pos -> currentOnLongPress(pos, viewport, scaleAnim.value, pan) },
                    )
                }
            }
            // Live 2-finger midpoint pinch zoom + 1-finger pan when zoomed
            .pointerInput(resetKey, maxScale) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var pinchActive = false
                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.count { it.pressed }
                        val curScale = scaleAnim.value
                        if (pressed >= 2) {
                            pinchActive = true
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val centroid = event.calculateCentroid(useCurrent = true)
                            if (centroid != Offset.Unspecified) {
                                val nextScale = (curScale * zoomChange).coerceIn(1f, maxScale)
                                val ratio = if (curScale > 0f) nextScale / curScale else 1f
                                val nextPan = clampPan((pan - centroid) * ratio + centroid + panChange, nextScale)
                                scope.launch { scaleAnim.snapTo(nextScale) }
                                pan = nextPan
                            }
                            event.changes.forEach { if (it.pressed) it.consume() }
                        } else if (pressed == 1 && (curScale > 1.01f || pinchActive)) {
                            val panChange = event.calculatePan()
                            if (curScale > 1.01f && panChange != Offset.Zero) {
                                val next = clampPan(pan + panChange, curScale)
                                pan = next
                                event.changes.forEach { it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .graphicsLayer {
                transformOrigin = TransformOrigin(0f, 0f)
                val s = scaleAnim.value
                scaleX = s
                scaleY = s
                translationX = pan.x
                translationY = pan.y
            },
        content = content,
    )
}

@Composable
internal fun ComicStrip(
    pages: ComicPages,
    cache: ComicPageCache,
    aspects: List<Double>,
    prefs: ReaderPreferences,
    filter: ColorFilter?,
    foreground: Color,
    scroll: LazyListState,
    canScroll: Boolean,
    retry: Int,
    rendered: MutableMap<Pair<Int, Int>, Double>,
    onAspect: (Int, Double) -> Unit,
    onVisiblePage: (Int) -> Unit,
    end: @Composable () -> Unit,
) {
    val currentOnVisible by rememberUpdatedState(onVisiblePage)
    LaunchedEffect(scroll) {
        snapshotFlow {
            val layout = scroll.layoutInfo
            val height = layout.viewportEndOffset - layout.viewportStartOffset
            val last = layout.visibleItemsInfo.lastOrNull { it.index < aspects.size }
            if (!scroll.canScrollForward && scroll.canScrollBackward && last?.index == aspects.lastIndex) {
                return@snapshotFlow last.index
            }
            layout.visibleItemsInfo.firstOrNull {
                it.index < aspects.size &&
                    it.offset + it.size > layout.viewportStartOffset + height * 0.1f &&
                    it.offset < layout.viewportEndOffset - height * 0.1f
            }?.index
        }.collect { index ->
            if (index != null) currentOnVisible(index)
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 880.dp).fillMaxSize(),
            state = scroll,
            userScrollEnabled = canScroll,
            verticalArrangement = Arrangement.spacedBy(prefs.comicOptions.amount("readerGap").dp),
        ) {
            items(aspects.size, key = { it }) { index ->
                ReaderPageImage(
                    pages = pages,
                    cache = cache,
                    index = index,
                    count = aspects.size,
                    knownAspect = aspects.getOrElse(index) { 0.7 },
                    crop = prefs.crop,
                    prefs = prefs,
                    filter = filter,
                    foreground = foreground,
                    fillHeight = false,
                    retrySeed = retry,
                    rendered = rendered,
                    onAspect = { onAspect(index, it) },
                )
            }
            item(key = "chapter-end") { end() }
        }
    }
}

/**
 * Spine-aligned spread page matching v0.15.6 `_spreadView`:
 * Left page leans right (`CenterEnd`) and right page leans left (`CenterStart`) so paired pages meet flush at the spine.
 */
@Composable
internal fun ComicSpreadView(
    pages: ComicPages,
    cache: ComicPageCache,
    spread: ComicSpread,
    aspects: List<Double>,
    rtl: Boolean,
    prefs: ReaderPreferences,
    filter: ColorFilter?,
    foreground: Color,
    retry: Int,
    rendered: MutableMap<Pair<Int, Int>, Double>,
    onAspect: (Int, Double) -> Unit,
) {
    if (spread.first != spread.last) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            val leftIndex = if (rtl) spread.last else spread.first
            val rightIndex = if (rtl) spread.first else spread.last
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.fillMaxHeight().weight(1f)) {
                    ReaderPageImage(
                        pages = pages,
                        cache = cache,
                        index = leftIndex,
                        count = aspects.size,
                        knownAspect = aspects.getOrElse(leftIndex) { 0.7 },
                        crop = prefs.crop,
                        prefs = prefs,
                        filter = filter,
                        foreground = foreground,
                        fillHeight = true,
                        alignment = Alignment.CenterEnd,
                        retrySeed = retry,
                        rendered = rendered,
                        onAspect = { onAspect(leftIndex, it) },
                    )
                }
                Box(Modifier.fillMaxHeight().weight(1f)) {
                    ReaderPageImage(
                        pages = pages,
                        cache = cache,
                        index = rightIndex,
                        count = aspects.size,
                        knownAspect = aspects.getOrElse(rightIndex) { 0.7 },
                        crop = prefs.crop,
                        prefs = prefs,
                        filter = filter,
                        foreground = foreground,
                        fillHeight = true,
                        alignment = Alignment.CenterStart,
                        retrySeed = retry,
                        rendered = rendered,
                        onAspect = { onAspect(rightIndex, it) },
                    )
                }
            }
        }
    } else {
        ReaderPageImage(
            pages = pages,
            cache = cache,
            index = spread.first,
            count = aspects.size,
            knownAspect = aspects.getOrElse(spread.first) { 0.7 },
            crop = prefs.crop,
            prefs = prefs,
            filter = filter,
            foreground = foreground,
            fillHeight = true,
            half = spread.half,
            retrySeed = retry,
            rendered = rendered,
            onAspect = { onAspect(spread.first, it) },
        )
    }
}
