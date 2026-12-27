package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CompletableFuture

internal object BrowserProgress {
    data class Step(val source: String, val stage: AndroidSources.Event)
    private val active = linkedMapOf<CompletableFuture<String>, Step>()
    val visible = MutableStateFlow<Step?>(null)

    @Synchronized
    fun update(request: CompletableFuture<String>, source: String, stage: AndroidSources.Event) {
        if (request.isDone) return
        val first = active.put(request, Step(source, stage)) == null
        publish()
        if (first) request.whenComplete { _, _ ->
            synchronized(this) {
                active.remove(request)
                publish()
            }
        }
    }

    private fun publish() {
        visible.value = active.values.firstOrNull { it.stage != AndroidSources.Event.WEBVIEW }
            ?: active.values.firstOrNull()
    }
}

@Composable
internal fun BoxScope.BrowserProgressBanner(prefs: ReaderPreferences) {
    val step by BrowserProgress.visible.collectAsState()
    val current = step ?: return
    // 普通浏览器请求往往很快。仅延迟初始提示，验证与重试立即显示。
    var show by remember(current.source) { mutableStateOf(false) }
    LaunchedEffect(current) {
        if (current.stage == AndroidSources.Event.WEBVIEW) delay(700)
        show = true
    }
    if (!show) return
    val label = when (current.stage) {
        AndroidSources.Event.WEBVIEW -> "正在通过内置浏览器加载"
        AndroidSources.Event.CHALLENGE -> "正在自动处理人机验证"
        AndroidSources.Event.CONFIRM -> "正在处理站点确认"
        AndroidSources.Event.READY -> "验证完成"
        AndroidSources.Event.RETRY -> "正在重新请求内容"
    }
    Surface(
        modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
            .padding(horizontal = ParkGap.page, vertical = 84.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = CircleShape, tonalElevation = 4.dp, shadowElevation = 2.dp,
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(current.source + " · " + prefs.tr(label), style = MaterialTheme.typography.labelMedium)
        }
    }
}
