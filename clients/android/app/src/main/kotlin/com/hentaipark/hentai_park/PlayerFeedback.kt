package com.hentaipark.hentai_park

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal sealed interface GestureHint {
    data class Speed(val speed: Float) : GestureHint
    data class Seek(val forward: Boolean, val stepMs: Long, val targetMs: Long, val durationMs: Long, val dragging: Boolean) : GestureHint
}

@Composable
internal fun rememberGestureHint(): MutableState<GestureHint?> {
    val hint = remember { mutableStateOf<GestureHint?>(null) }
    LaunchedEffect(hint.value) {
        val current = hint.value
        if (current is GestureHint.Seek && !current.dragging) {
            delay(700)
            if (hint.value == current) hint.value = null
        }
    }
    return hint
}

private fun gestureTime(ms: Long): String {
    val total = ms.coerceAtLeast(0) / 1000
    return if (total >= 3600) "%d:%02d:%02d".format(total / 3600, total / 60 % 60, total % 60)
    else "%d:%02d".format(total / 60, total % 60)
}

@Composable
private fun HintPill(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier.background(Color.Black.copy(alpha = .68f), RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
internal fun GestureHintOverlay(hint: GestureHint?, prefs: ReaderPreferences, modifier: Modifier = Modifier) {
    if (hint == null) return
    when (hint) {
        is GestureHint.Speed -> {
            val speed = if (hint.speed % 1f == 0f) hint.speed.toInt().toString() else hint.speed.toString()
            Box(modifier, contentAlignment = Alignment.TopCenter) {
                HintPill(Modifier.padding(top = 12.dp)) {
                    Text(prefs.tr("{speed} 倍速播放中", mapOf("speed" to speed)), color = Color.White,
                        style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                }
            }
        }
        is GestureHint.Seek -> if (hint.dragging) {
            Box(modifier, contentAlignment = Alignment.Center) {
                HintPill {
                    Text("${gestureTime(hint.targetMs)} / ${gestureTime(hint.durationMs)}",
                        color = Color.White, style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center)
                }
            }
        } else {
            val seconds = ((hint.stepMs.coerceAtLeast(0) + 500) / 1000).toString()
            Box(modifier, contentAlignment = if (hint.forward) Alignment.CenterEnd else Alignment.CenterStart) {
                HintPill(Modifier.padding(horizontal = 32.dp)) {
                    Text(prefs.tr(if (hint.forward) "快进 {seconds} 秒" else "快退 {seconds} 秒",
                        mapOf("seconds" to seconds)), color = Color.White,
                        style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                }
            }
        }
    }
}
