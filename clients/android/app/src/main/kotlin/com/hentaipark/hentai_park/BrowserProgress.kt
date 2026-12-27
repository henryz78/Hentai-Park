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
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CompletableFuture

internal object BrowserProgress {
    data class Step(val source: String, val stage: AndroidSources.Event)
    private val handler = Handler(Looper.getMainLooper())
    private class Pending(val started: Long, var step: Step, var shown: Boolean = false)
    private val active = linkedMapOf<CompletableFuture<String>, Pending>()
    val visible = MutableStateFlow<Step?>(null)

    @Synchronized
    fun update(request: CompletableFuture<String>, source: String, stage: AndroidSources.Event) {
        if (request.isDone) return
        val step = Step(source, stage)
        val previous = active[request]
        val pending = previous ?: Pending(SystemClock.uptimeMillis(), step)
        pending.step = step
        active[request] = pending
        handler.removeCallbacksAndMessages(pending)
        if (pending.shown) publish()
        else if (stage != AndroidSources.Event.READY) {
            // 同一请求切换阶段不重置计时。连续翻页不能继承前一次的提示。
            val threshold = if (stage == AndroidSources.Event.WEBVIEW) 6_000L else 2_500L
            handler.postAtTime({
                synchronized(this) {
                    if (!request.isDone && active[request] === pending && pending.step == step) {
                        pending.shown = true
                        publish()
                    }
                }
            }, pending, pending.started + threshold)
        }
        if (previous == null) request.whenComplete { _, _ ->
            synchronized(this) {
                handler.removeCallbacksAndMessages(pending)
                active.remove(request)
                publish()
            }
        }
    }

    private fun publish() {
        visible.value = active.values.firstOrNull { it.shown && it.step.stage != AndroidSources.Event.WEBVIEW }?.step
            ?: active.values.firstOrNull { it.shown }?.step
    }
}

@Composable
internal fun BoxScope.BrowserProgressBanner(prefs: ReaderPreferences) {
    val step by BrowserProgress.visible.collectAsState()
    val current = step ?: return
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
