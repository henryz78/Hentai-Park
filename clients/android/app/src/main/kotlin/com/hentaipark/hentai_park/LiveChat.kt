package com.hentaipark.hentai_park

import android.graphics.Paint
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import uniffi.park_ffi.ChatMessage
import uniffi.park_ffi.LiveChatOutput

internal val danmakuAreaNames = linkedMapOf(
    "topQuarter" to "上方四分之一",
    "topHalf" to "上半屏",
    "bottomHalf" to "下半屏",
    "full" to "全屏",
)

@Composable
internal fun ChatArea(prefs: ReaderPreferences) {
    var menu by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Box {
        TextButton(onClick = { menu = true }) { Text(prefs.tr(danmakuAreaNames[prefs.danmakuArea] ?: "上半屏")) }
        DropdownMenu(menu, { menu = false }) {
            danmakuAreaNames.forEach { (key, label) ->
                DropdownMenuItem(text = { Text(prefs.tr(label)) }, onClick = {
                    menu = false
                    scope.launch {
                        try { prefs.saveDanmakuArea(key) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) {}
                    }
                })
            }
        }
    }
}

private data class RowText(val text: String, val received: Long)
private data class Flight(val row: RowText, val lane: Int, val start: Long, val width: Float)

private fun formatDanmakuLine(author: String, body: String): String {
    val cleanBody = body.replace('\n', ' ').replace('\r', ' ').trim().take(160)
    val cleanAuthor = author.replace('\n', ' ').replace('\r', ' ').trim().take(6)
    return if (cleanAuthor.isEmpty()) cleanBody else "$cleanAuthor: $cleanBody"
}

@Composable
internal fun LiveChat(
    source: String,
    work: String,
    prefs: ReaderPreferences,
    translateMessages: Boolean = false,
    vpnHint: Boolean = false,
) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appLocked = LocalAppLocked.current
    var visible by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    if (!visible || appLocked) return

    val density = LocalDensity.current
    val paint = remember(density) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = with(density) { 15.sp.toPx() }
            setShadowLayer(3f, 1f, 1f, android.graphics.Color.BLACK)
        }
    }
    val pending = remember(source, work) { ArrayDeque<RowText>() }
    val seenIds = remember(source, work) { LinkedHashSet<String>(1024) }
    val flights = remember { mutableStateListOf<Flight>() }
    var revision by remember { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var connected by remember { mutableStateOf(false) }
    val shouldTranslate by rememberUpdatedState(translateMessages)
    val targetLocale = remember(prefs.copy.locale()) { translationCode(prefs.copy.locale()) }

    LaunchedEffect(source, work, retry) {
        for (wait in listOf(0L, 1000L, 3000L, 7000L)) {
            connected = false
            failed = false
            pending.clear()
            flights.clear()
            delay(wait)
            try {
                coroutineScope {
                    val events = Channel<List<ChatMessage>>(32)
                    val consumer = launch {
                        for (rows in events) {
                            if (rows.isEmpty()) {
                                connected = true
                                continue
                            }
                            for (row in rows) {
                                // 按消息 ID 去重（最多保留最近 1024 条，对齐 v0.15.6）
                                val key = row.id.ifBlank { "${row.author}:${row.text}:${SystemClock.elapsedRealtime() / 2000}" }
                                if (!seenIds.add(key)) continue
                                while (seenIds.size > 1024) {
                                    val first = seenIds.iterator().next()
                                    seenIds.remove(first)
                                }
                                val rawBody = row.text.trim().take(160)
                                if (rawBody.isEmpty()) continue
                                val translatedBody = if (shouldTranslate) {
                                    runCatching { translate(context, rawBody, targetLocale) }.getOrDefault(rawBody)
                                } else rawBody
                                val line = formatDanmakuLine(row.author, translatedBody)
                                pending.addLast(RowText(line, SystemClock.elapsedRealtime()))
                                while (pending.size > 24) pending.removeFirst()
                            }
                            revision++
                        }
                    }
                    try {
                        sourceCall(context) { s, r ->
                            s.listenLiveChat(source, work, r, object : LiveChatOutput {
                                override fun connected() { events.trySend(emptyList()) }
                                override fun messages(rows: List<ChatMessage>) {
                                    if (events.trySend(rows).isFailure) r.cancel()
                                }
                            })
                        }
                    } finally {
                        events.close()
                        consumer.cancelAndJoin()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
        }
    }

    val reduce = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .padding(vertical = 56.dp)
            .clipToBounds()
    ) {
        val area = prefs.danmakuArea
        val areaHeight = maxHeight * when (area) {
            "topQuarter" -> 0.25f
            "full" -> 1f
            else -> 0.5f
        }
        val width = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val rowHeight = paint.textSize * 1.55f
        val maxLanes = if (area == "full") 8 else 4
        val lanes = (with(density) { areaHeight.toPx() } / rowHeight).toInt().coerceIn(1, maxLanes)
        val minSpeed = with(density) { 60.dp.toPx() } / 1000f
        val maxSpeed = with(density) { 140.dp.toPx() } / 1000f
        val speed = (width / 6000f).coerceIn(minSpeed, maxSpeed)
        val gapPx = with(density) { 28.dp.toPx() }

        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(width, area, lanes) { flights.clear() }
        LaunchedEffect(revision, width, area, lanes, reduce) {
            while (pending.isNotEmpty() || flights.isNotEmpty()) {
                now = SystemClock.elapsedRealtime()
                flights.removeAll { f -> if (reduce) now - f.start > 4000 else (now - f.start) * speed >= width + f.width }
                while (pending.firstOrNull()?.let { now - it.received > 4000 } == true) pending.removeFirst()
                for (lane in 0 until lanes) {
                    if (pending.isEmpty() || flights.size >= 16) break
                    if (flights.any { it.lane == lane && (reduce || (now - it.start) * speed < it.width + gapPx) }) continue
                    val row = pending.removeFirst()
                    flights.add(Flight(row, lane, now, paint.measureText(row.text)))
                }
                if (reduce) delay(100) else withFrameNanos {}
            }
        }

        val alignment = if (area == "bottomHalf") Alignment.BottomStart else Alignment.TopStart
        val text = flights.joinToString("\n") { it.row.text }
        if (reduce) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = areaHeight)
                    .align(alignment)
                    .padding(horizontal = ParkGap.m)
                    .semantics { contentDescription = text },
                verticalArrangement = Arrangement.spacedBy(ParkGap.xs),
            ) {
                flights.take(lanes).forEach { f ->
                    Text(
                        text = f.row.text,
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(areaHeight)
                    .align(alignment)
                    .clipToBounds()
                    .semantics { contentDescription = text }
            ) {
                flights.forEach { f ->
                    val x = width - (now - f.start) * speed
                    drawContext.canvas.nativeCanvas.drawText(f.row.text, x, (f.lane + 1) * rowHeight - paint.descent(), paint)
                }
            }
        }

        // Styled dark-scrim status pill at top-start (matching v0.15.6 LiveChatOverlay!)
        if (failed || !connected) {
            val baseLabel = prefs.tr(if (failed) "弹幕连接失败" else "弹幕连接中")
            val fullLabel = if (vpnHint) "$baseLabel · ${prefs.tr("在中国大陆访问可能需要 VPN 或代理")}" else baseLabel
            Surface(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = ParkGap.m, top = ParkGap.xs)
                    .then(if (failed) Modifier.clickable { retry++ } else Modifier),
                shape = RoundedCornerShape(ParkRadii.small),
                color = ParkScrims.strong,
                contentColor = ParkScrims.onScrim,
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (failed) {
                        Icon(painterResource(R.drawable.refresh_action), prefs.tr("重试弹幕"), Modifier.size(16.dp))
                    }
                    Text(fullLabel, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
