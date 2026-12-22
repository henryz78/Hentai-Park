package com.hentaipark.hentai_park

import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod
import uniffi.park_ffi.SourceImages

@Suppress("DEPRECATION")
internal fun readPreviewBitmap(path: String, thumb: JSONObject?): android.graphics.Bitmap? {
    if (thumb == null || !thumb.has("offsetX") && !thumb.has("offsetY")) return readBitmap(path)
    val x = thumb.optInt("offsetX")
    val y = thumb.optInt("offsetY")
    val width = thumb.optInt("width")
    val height = thumb.optInt("height")
    if (x < 0 || y < 0 || width <= 0 || height <= 0) return null
    val decoder = BitmapRegionDecoder.newInstance(path, false)
    return try {
        if (width > decoder.width - x || height > decoder.height - y) null
        else decoder.decodeRegion(Rect(x, y, x + width, y + height), null)
    } finally {
        decoder.recycle()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DetailPreviews(
    source: String,
    id: String,
    detail: JSONObject,
    remote: Boolean,
    images: SourceImages?,
    prefs: ReaderPreferences,
    reader: ManualSiteReader,
    enabled: Boolean,
    open: (Int) -> Unit,
) {
    val context = LocalContext.current
    val local = remember(detail) { detail.optJSONArray("thumbnails").objects() }
    val total = (detail.opt("thumbnailsTotal") as? Number)?.toInt()
    var rows by remember(detail) { mutableStateOf(local.take(20)) }
    var more by remember(detail) { mutableStateOf(local.size > rows.size || remote && (total == null || total > rows.size)) }
    var automatic by remember(detail) { mutableStateOf(false) }
    var requested by remember(detail) { mutableIntStateOf(0) }
    var page by remember(detail) { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var columnsMenu by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(detail, requested) {
        if (requested == 0) return@LaunchedEffect
        loading = true
        failure = null
        try {
            if (local.size > rows.size) {
                rows = local.take(rows.size + 40)
                more = local.size > rows.size || remote && (total == null || total > rows.size)
            } else {
                val args = JSONArray().put(id).put(page + 1)
                val result = JSONObject(reader.read(context) { s, r -> s.browse(source, BrowseMethod.THUMBNAILS, args.toString(), r) })
                val previousSize = rows.size
                rows = (rows + result.optJSONArray("thumbnails").objects()).distinctBy {
                    if (!it.isNull("index")) "index:" + it.optInt("index")
                    else it.optString("url") + ":" + it.optInt("offsetX") + ":" + it.optInt("offsetY")
                }
                if (rows.size == previousSize) automatic = false
                page++
                more = result.optBoolean("hasNext")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = sourceMessage(e)
            failure = message
            showParkToast(context, prefs.tr("预览加载失败：{value0}", mapOf("value0" to prefs.tr(message))))
        } finally {
            loading = false
        }
    }

    if (rows.isEmpty() && !more) return
    Column(verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painterResource(R.drawable.grid_action),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(ParkGap.s))
            Text(prefs.tr("预览"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Box {
                fun columnLabel(n: Int) = if (n == 0) prefs.tr("自动") else prefs.tr("每行 {count} 个", mapOf("count" to n.toString()))
                ParkMenuChip(columnLabel(prefs.previewColumns), false, { columnsMenu = true })
                DropdownMenu(columnsMenu, { columnsMenu = false }) {
                    for (n in listOf(0, 2, 3, 4, 5, 6)) {
                        DropdownMenuItem(
                            text = { Text(columnLabel(n)) },
                            onClick = {
                                columnsMenu = false
                                scope.launch { prefs.changePreviewColumns(n) }
                            },
                        )
                    }
                }
            }
        }
        BoxWithConstraints {
            val columns = if (prefs.previewColumns in 2..6) prefs.previewColumns else (maxWidth.value / 110f).toInt().coerceIn(2, 8)
            val width = (maxWidth - 8.dp * (columns - 1)) / columns
            val shape = RoundedCornerShape(ParkRadii.small)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((position, thumb) in rows.withIndex()) {
                    val index = thumb.optInt("index", position)
                    Column(
                        modifier = Modifier
                            .width(width)
                            .clip(shape)
                            .clickable(enabled = enabled && index >= 0) { open(index) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(0.7f)
                                .clip(shape)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        ) {
                            OnlinePicture(
                                images = images,
                                url = thumb.optString("url"),
                                title = "",
                                prefs = prefs,
                                cover = true,
                                modifier = Modifier.fillMaxSize(),
                                thumb = thumb,
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = (index + 1).toString(),
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (more) key(rows.size) {
            var visible by remember { mutableStateOf(false) }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 36.dp)
                    .padding(top = ParkGap.xs)
                    .onGloballyPositioned {
                        val bounds = it.boundsInWindow()
                        visible = bounds.width > 0 && bounds.height > 0
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (loading) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                } else if (!automatic || failure != null) {
                    OutlinedButton(onClick = { automatic = true; loading = true; requested++ }) {
                        Icon(painterResource(R.drawable.expand_more), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(ParkGap.xs))
                        Text(prefs.tr("加载更多预览"))
                    }
                }
            }
            LaunchedEffect(visible, automatic, loading, failure) {
                if (visible && automatic && !loading && failure == null) {
                    loading = true
                    requested++
                }
            }
        }
    }
}
