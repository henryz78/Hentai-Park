package com.hentaipark.hentai_park

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.roundToInt

private fun scrollSegments(text: String): List<Int> = buildList {
    add(0)
    while (last() + 6000 < text.length) {
        val limit = text.safeOffset(last() + 6000)
        val earliest = last() + 2000
        var paragraph = limit - 2
        while (paragraph >= earliest && (text[paragraph] != '\n' || text[paragraph + 1] != '\n')) paragraph--
        add(if (paragraph >= earliest) paragraph + 2 else limit)
    }
}

@Composable
internal fun NovelScrollContent(
    text: String,
    anchor: Int,
    command: Int,
    state: LazyListState,
    style: TextStyle,
    width: Int,
    indent: Boolean,
    gap: Float,
    highlights: List<IntRange>,
    highlightColor: Color,
    foreground: Color,
    prefs: ReaderPreferences,
    auto: Boolean,
    speed: Float,
    stopAuto: () -> Unit,
    moved: (Int) -> Unit,
    reachedEnd: () -> Unit,
    select: (IntRange?) -> Unit,
    modifier: Modifier,
) {
    val starts = remember(text) { scrollSegments(text) }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val onMoved by rememberUpdatedState(moved)
    val onReachedEnd by rememberUpdatedState(reachedEnd)
    val onStop by rememberUpdatedState(stopAuto)
    val onSelect by rememberUpdatedState(select)
    val latestAnchor by rememberUpdatedState(anchor)
    var ready by remember(text, command, style, width, indent, gap) { mutableStateOf(false) }

    fun content(index: Int) = novelPage(
        text = text,
        start = starts[index],
        end = starts.getOrNull(index + 1) ?: text.length,
        indent = indent,
        gap = gap,
        highlights = highlights,
        highlightColor = highlightColor,
    )

    fun layout(index: Int) = measurer.measure(content(index), style, constraints = Constraints(maxWidth = width))

    fun visibleOffset(): Int {
        val index = state.firstVisibleItemIndex.coerceIn(starts.indices)
        val lines = layout(index)
        val line = lines.getLineForVerticalPosition(state.firstVisibleItemScrollOffset.toFloat())
        return starts[index] + lines.getLineStart(line)
    }

    LaunchedEffect(text, command, style, width, indent, gap) {
        val position = latestAnchor.coerceIn(0, text.length)
        if (position >= text.length && starts.isNotEmpty()) {
            state.scrollToItem(starts.size)
        } else {
            val match = starts.binarySearch(position)
            val index = if (match >= 0) match else (-match - 2).coerceAtLeast(0)
            val lines = layout(index)
            val line = lines.getLineForOffset((position - starts[index]).coerceIn(0, lines.layoutInput.text.length))
            state.scrollToItem(index, lines.getLineTop(line).roundToInt())
        }
        ready = true
    }

    LaunchedEffect(ready, state) {
        if (!ready) return@LaunchedEffect
        var scrolled = false
        snapshotFlow {
            Triple(
                state.isScrollInProgress,
                state.firstVisibleItemIndex,
                state.layoutInfo.visibleItemsInfo.any { it.key == "chapter-end" },
            )
        }.distinctUntilChanged().collect { (active, _, endVisible) ->
            if (active) {
                scrolled = true
                // 随滚动实时更新阅读位置，支持随滚动翻译及时响应
                onMoved(visibleOffset())
            } else if (scrolled) {
                scrolled = false
                if (endVisible) onReachedEnd() else onMoved(visibleOffset())
            }
        }
    }

    LaunchedEffect(ready, auto, speed, state, density) {
        if (!ready || !auto) return@LaunchedEffect
        val pixelsPerSecond = with(density) { speed.dp.toPx() }
        var previous = withFrameNanos { it }
        var lastSaved = previous
        try {
            state.scroll {
                while (state.canScrollForward) {
                    val now = withFrameNanos { it }
                    val elapsed = (now - previous).coerceIn(0L, 100_000_000L)
                    previous = now
                    scrollBy(pixelsPerSecond * (elapsed / 1_000_000_000f))
                    if (now - lastSaved >= 900_000_000L) {
                        onMoved(visibleOffset())
                        lastSaved = now
                    }
                }
            }
            if (!state.canScrollForward) onReachedEnd()
        } finally {
            onStop()
        }
    }

    LazyColumn(
        state = state,
        contentPadding = PaddingValues(vertical = ParkGap.l),
        modifier = modifier.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                onStop()
            }
        },
    ) {
        items(starts.size, key = { starts[it] }) { index ->
            val start = starts[index]
            val piece = remember(text, index, indent, gap, highlights, highlightColor) { content(index) }
            var field by remember(text, start) {
                mutableStateOf(TextFieldValue(text.substring(start, start + piece.length)))
            }
            BasicTextField(
                value = field,
                visualTransformation = remember(piece) { novelLayout(piece) },
                onValueChange = { next ->
                    field = next
                    val selected = next.selection
                    onSelect(if (selected.collapsed) null else start + selected.min until start + selected.max)
                },
                modifier = Modifier.fillMaxWidth(),
                readOnly = true,
                textStyle = style,
            )
        }
        item(key = "chapter-end") {
            Text(
                text = prefs.tr("本章结束"),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = ParkGap.xl),
                style = MaterialTheme.typography.bodyMedium,
                color = foreground.copy(alpha = 0.6f),
                textAlign = TextAlign.Center,
            )
        }
    }
}
