package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class WorkAnchor(val index: Int, val offset: Int)

private fun LazyListLayoutInfo.firstWork(columns: Int, count: Int, headers: Int): WorkAnchor? {
    var partial: WorkAnchor? = null
    for (row in visibleItemsInfo) {
        val index = (row.index - headers) * columns
        if (index !in 0 until count || row.offset >= viewportEndOffset || row.offset + row.size <= viewportStartOffset) continue
        if (row.offset >= viewportStartOffset && row.offset + row.size <= viewportEndOffset) {
            return WorkAnchor(index, row.offset)
        }
        if (partial == null) partial = WorkAnchor(index, row.offset)
    }
    return partial
}

/** 列表与网格都以作品序号定位。换列只改变行号，屏幕上的纵向位置尽量保持不变。 */
internal class WorkAnchorState {
    private var columns = 0
    private var headers = 0
    private var last: WorkAnchor? = null

    fun reset() {
        columns = 0
        last = null
    }

    fun update(list: LazyListState, newColumns: Int, count: Int, newHeaders: Int) {
        if (columns > 0 && (columns != newColumns || headers != newHeaders) && list.canScrollBackward) {
            val layout = list.layoutInfo
            // 网格切回列表时，只要用户没有滚动，仍以之前选中的那一项为准。
            val anchor = last?.takeIf { previous ->
                previous.index < count && layout.visibleItemsInfo.any {
                    it.index == headers + previous.index / columns && it.offset == previous.offset
                }
            } ?: layout.firstWork(columns, count, headers)
            if (anchor != null) {
                list.requestScrollToItem(newHeaders + anchor.index / newColumns, -anchor.offset)
            }
            last = anchor
        }
        columns = newColumns
        headers = newHeaders
    }
}

@Composable
internal fun PreserveWorkAnchor(
    list: LazyListState, columns: Int, count: Int, headerCount: Int = 0,
    state: WorkAnchorState = remember(list) { WorkAnchorState() },
) {
    SideEffect { state.update(list, columns, count, headerCount) }
}

@Composable
internal fun BoxScope.WorkScrollToTop(
    list: LazyListState, prefs: ReaderPreferences, columns: Int, count: Int, headerCount: Int = 0,
    hideWhenIdle: Boolean = false,
    pageAt: ((Int) -> Int)? = null, choosePage: ((Int) -> Unit)? = null,
) {
    // 回顶按钮在动画结束前就会消失，滚动任务必须跟随列表的生命周期。
    val scope = rememberCoroutineScope()
    val position by remember(list, columns, count, headerCount) {
        derivedStateOf {
            val first = (list.firstVisibleItemIndex - headerCount).coerceAtLeast(0)
            val index = list.layoutInfo.firstWork(columns, count, headerCount)?.index
                ?: (first * columns).coerceAtMost(count - 1)
            (first >= maxOf(3, 8 / columns)) to index
        }
    }
    val (showTop, index) = position
    if (index < 0 || !showTop && pageAt == null) return
    val scrolling = list.isScrollInProgress
    var expanded by remember(list) { mutableStateOf(true) }
    if (pageAt == null) {
        LaunchedEffect(list, scrolling) {
            if (!scrolling) delay(1600)
            expanded = scrolling
        }
        if (hideWhenIdle && !expanded) return
    }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Surface(
        shape = CircleShape,
        color = if (pageAt == null) MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f) else MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = if (pageAt == null) 1.dp else 0.dp,
        modifier = if (pageAt != null) Modifier.align(Alignment.CenterEnd).padding(horizontal = ParkGap.page)
            else Modifier.align(Alignment.BottomEnd).padding(ParkGap.page),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (pageAt != null && choosePage != null) {
                val page = pageAt(index)
                TextButton(onClick = { choosePage(page) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(prefs.tr("第 {value0} 页", mapOf("value0" to page.toString())), maxLines = 1)
                    Icon(painterResource(R.drawable.back_action), prefs.tr("跳转指定页"),
                        Modifier.size(18.dp).rotate(if (rtl) 90f else -90f))
                }
            }
            if (showTop) TextButton(onClick = {
                scope.launch {
                    if (motionAllowed()) list.animateScrollToItem(0) else list.scrollToItem(0)
                }
            }, modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)) {
                Icon(painterResource(R.drawable.back_action), prefs.tr("回到顶部"),
                    Modifier.size(20.dp).rotate(if (rtl) -90f else 90f))
                if (pageAt == null && expanded) Text("${index + 1} / $count", style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        }
    }
}
