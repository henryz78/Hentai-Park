package com.hentaipark.hentai_park

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod

private data class TimedLine(val time: Double, val lane: Int, val text: String)

@Composable
internal fun TimedMessages(player: Player, source: String, work: String, episode: String, prefs: ReaderPreferences) {
    val context = LocalContext.current
    val reader = rememberSiteReader(prefs)
    var lines by remember { mutableStateOf(emptyList<TimedLine>()) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(source,work,episode,retry) {
        failed = false
        try {
            val options = JSONObject().put("episodeId",episode).put("context",JSONObject())
            val args = JSONArray().put(work).put(options).toString()
            val raw = reader.read(context) { s,r -> s.browse(source,BrowseMethod.DANMAKU,args,r) }
            lines = JSONObject(raw).getJSONArray("items").objects().map {
                TimedLine(it.getDouble("time"),it.getInt("lane"),it.getString("text"))
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failed = true }
    }
    if (failed) TextButton(onClick = { retry++ }) { Text(prefs.tr("重试弹幕")) }
    if (lines.isEmpty()) return
    var position by remember { mutableLongStateOf(0L) }
    LaunchedEffect(player) {
        while (true) {
            position = player.currentPosition
            delay(if (player.isPlaying) 32L else 200L)
        }
    }
    val paint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        setShadowLayer(4f,1f,1f,android.graphics.Color.BLACK)
    } }
    Canvas(Modifier.fillMaxSize()) {
        val now = position / 1000.0
        paint.textSize = 16.sp.toPx()
        var lo = 0
        var hi = lines.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (lines[mid].time <= now - 6) lo = mid + 1 else hi = mid
        }
        drawIntoCanvas { canvas ->
            while (lo < lines.size && lines[lo].time <= now) {
                val line = lines[lo++]
                val x = size.width - (size.width + paint.measureText(line.text)) * ((now - line.time) / 6).toFloat()
                canvas.nativeCanvas.drawText(line.text, x, paint.textSize * 1.4f * (1 + line.lane),paint)
            }
        }
    }
}
