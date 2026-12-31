package com.hentaipark.hentai_park

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.platform.LocalConfiguration
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class SearchPicture(val bitmap:Bitmap,val png:ByteArray)

internal fun readSearchPicture(resolver:ContentResolver,uri:Uri):SearchPicture {
    val bitmap=if(Build.VERSION.SDK_INT>=28){
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver,uri)){decoder,info,_->
            val size=info.size
            val ratio=(2048.0/maxOf(size.width,size.height)).coerceAtMost(1.0)
            decoder.setTargetSize((size.width*ratio).roundToInt().coerceAtLeast(1),(size.height*ratio).roundToInt().coerceAtLeast(1))
            decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
        }
    }else{
        val options=BitmapFactory.Options().apply{inJustDecodeBounds=true}
        resolver.openInputStream(uri)?.use{BitmapFactory.decodeStream(it,null,options)}
        require(options.outWidth>0 && options.outHeight>0)
        options.inJustDecodeBounds=false
        while(maxOf(options.outWidth,options.outHeight)/options.inSampleSize.coerceAtLeast(1)>2048)
            options.inSampleSize=options.inSampleSize.coerceAtLeast(1)*2
        val decoded=requireNotNull(resolver.openInputStream(uri)?.use{BitmapFactory.decodeStream(it,null,options)})
        val rotation=try{resolver.openInputStream(uri)?.use{ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION,1)}}catch(_:java.io.IOException){null}
        val transform=Matrix().apply{
            when(rotation){2->setScale(-1f,1f);3->setRotate(180f);4->setScale(1f,-1f)
                5->{setRotate(90f);postScale(-1f,1f)};6->setRotate(90f);7->{setRotate(-90f);postScale(-1f,1f)};8->setRotate(-90f)}
        }
        Bitmap.createBitmap(decoded,0,0,decoded.width,decoded.height,transform,true)
    }
    return encodeSearchPicture(bitmap)
}

internal fun encodeSearchPicture(bitmap:Bitmap):SearchPicture {
    var scaled=bitmap
    while(true){
        val bytes=ByteArrayOutputStream()
        check(scaled.compress(Bitmap.CompressFormat.PNG,100,bytes))
        if(bytes.size()<=1_800_000)return SearchPicture(scaled,bytes.toByteArray())
        val ratio=kotlin.math.sqrt(1_800_000.0/bytes.size())*.95
        scaled=Bitmap.createScaledBitmap(scaled,(scaled.width*ratio).toInt().coerceAtLeast(1),
            (scaled.height*ratio).toInt().coerceAtLeast(1),true)
    }
}

// One half-open interval per axis. Keep invalid drafts visible without
// exporting a stale selection or rounding the same edge in different ways.
private data class CropAxis(val size: Int, val start: String = "0", val end: String = size.toString()) {
    private fun pixel(text: String) = text.trim()
        .takeIf { it.length in 1..8 && it.all(Char::isDigit) }?.toIntOrNull()

    val first = pixel(start)?.takeIf { it in 0 until size }
    val limit = pixel(end)?.takeIf { it in 1..size }
    val pixels = if (first != null && limit != null && first < limit) first until limit else null
    fun range(leading: Boolean) = if (leading) 0 until (limit ?: size) else ((first ?: 0) + 1)..size
    fun edit(leading: Boolean, text: String) =
        if (leading) copy(start = text) else copy(end = text)

    fun dragged(a: Float, b: Float): CropAxis {
        val low = (minOf(a, b) * size).roundToInt().coerceIn(0, size - 1)
        val high = (maxOf(a, b) * size).roundToInt().coerceIn(low + 1, size)
        return CropAxis(size, low.toString(), high.toString())
    }
}

@Composable
private fun CropEdge(
    prefs: ReaderPreferences, key: String, axis: CropAxis, leading: Boolean, update: (CropAxis) -> Unit,
) {
    val label = prefs.tr(key)
    val range = axis.range(leading)
    val value = (if (leading) axis.first else axis.limit)?.takeIf { it in range }
    val hint = prefs.tr("请输入 {min} 到 {max} 之间的整数像素值。",
        mapOf("min" to range.first.toString(), "max" to range.last.toString()))
    val detail = if (value == null) " · \u2066${range.first}–${range.last} px\u2069" else " · ${(value * 100f / axis.size).roundToInt()}%"
    Column {
        Text(label + detail, style = MaterialTheme.typography.labelMedium,
            color = if (value == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
            // Pixel coordinates always run from the physical left/top of the image.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                ParkSlider(
                    value = (value ?: if (leading) 0 else axis.size).toFloat(),
                    onValueChange = { update(axis.edit(leading, it.roundToInt().coerceIn(range).toString())) },
                    valueRange = 0f..axis.size.toFloat(),
                    enabled = range.first < range.last,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                        contentDescription = label
                        stateDescription = if (value == null) hint else "$value px$detail"
                    }
                )
            }
            val fieldWidth = (80 * LocalDensity.current.fontScale.coerceIn(1f, 1.6f)).dp
            OutlinedTextField(
                value = if (leading) axis.start else axis.end,
                onValueChange = { update(axis.edit(leading, it)) },
                singleLine = true,
                isError = value == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(fieldWidth).semantics {
                    contentDescription = "$label · px"
                    if (value == null) error(hint)
                }
            )
        }
        if (value == null) Text(hint, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun CropPreview(
    bitmap: Bitmap, prefs: ReaderPreferences, horizontal: CropAxis, vertical: CropAxis,
    onChange: (CropAxis, CropAxis) -> Unit,
) {
    val previewHeight = minOf(280.dp, LocalConfiguration.current.screenHeightDp.dp * 0.30f)
    val x = horizontal.pixels
    val y = vertical.pixels
    val latestX by rememberUpdatedState(horizontal)
    val latestY by rememberUpdatedState(vertical)
    val update by rememberUpdatedState(onChange)
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(max = previewHeight), contentAlignment = Alignment.Center) {
        val aspect = bitmap.width.toFloat() / bitmap.height
        Box(Modifier.width(minOf(maxWidth, maxHeight * aspect)).aspectRatio(aspect)) {
            Image(bitmap.asImageBitmap(), prefs.tr("待反搜图片"), Modifier.fillMaxSize())
            Canvas(Modifier.fillMaxSize().pointerInput(bitmap) {
                fun norm(point: Offset) = Offset(
                    (point.x / size.width).coerceIn(0f, 1f),
                    (point.y / size.height).coerceIn(0f, 1f))
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val anchor = norm(down.position)
                    // A vertical swipe through the preview must still reach the
                    // controls below. Claim diagonal drags for drawing a rectangle.
                    val first = awaitTouchSlopOrCancellation(down.id) { change, _ ->
                        val delta = change.position - down.position
                        if (abs(delta.x) >= abs(delta.y) * 0.2f) change.consume()
                    } ?: return@awaitEachGesture
                    val oldX = latestX
                    val oldY = latestY
                    fun select(position: Offset) {
                        val point = norm(position)
                        update(oldX.dragged(anchor.x, point.x), oldY.dragged(anchor.y, point.y))
                    }
                    select(first.position)
                    val finished = drag(first.id) { change ->
                        select(change.position)
                        change.consume()
                    }
                    if (!finished) update(oldX, oldY)
                }
            }) {
                if (x != null && y != null) {
                    val dx = size.width / bitmap.width
                    val dy = size.height / bitmap.height
                    val origin = Offset(x.first * dx, y.first * dy)
                    val box = androidx.compose.ui.geometry.Size(x.count() * dx, y.count() * dy)
                    clipRect(origin.x, origin.y, origin.x + box.width, origin.y + box.height,
                        clipOp = ClipOp.Difference) { drawRect(Color.Black.copy(alpha = 0.55f)) }
                    drawRect(Color.Black, origin, box, style = Stroke(4.dp.toPx()))
                    drawRect(Color.White, origin, box, style = Stroke(2.dp.toPx()))
                }
            }
        }
    }
}

@Composable
internal fun CropPicture(bitmap: Bitmap, prefs: ReaderPreferences, close: () -> Unit, apply: (Bitmap) -> Unit) {
    var horizontal by remember(bitmap) { mutableStateOf(CropAxis(bitmap.width)) }
    var vertical by remember(bitmap) { mutableStateOf(CropAxis(bitmap.height)) }
    var failed by remember(bitmap) { mutableStateOf(false) }
    val x = horizontal.pixels
    val y = vertical.pixels
    val valid = x != null && y != null
    val sizeLabel = if (x != null && y != null) prefs.tr("选区 {width} × {height} 像素", mapOf(
        "width" to "\u2066${x.count()}", "height" to "${y.count()}\u2069"
    )) else prefs.tr("检查裁剪范围")

    @Composable fun Actions() {
        Text(if (failed) prefs.tr("无法生成裁剪图片。请缩小选区后重试。") else sizeLabel,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.labelLarge,
            color = if (failed || !valid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(modifier = Modifier.heightIn(min = 48.dp), onClick = close) { Text(prefs.tr("取消")) }
            TextButton(modifier = Modifier.heightIn(min = 48.dp), enabled = valid, onClick = {
                val columns = horizontal.pixels ?: return@TextButton
                val rows = vertical.pixels ?: return@TextButton
                val cropped = try {
                    Bitmap.createBitmap(bitmap, columns.first, rows.first, columns.count(), rows.count())
                } catch (_: IllegalArgumentException) {
                    failed = true
                    return@TextButton
                }
                apply(cropped)
            }) { Text(prefs.tr("应用裁剪")) }
        }
    }

    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Surface(
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
                .widthIn(max = 560.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                // When the keyboard leaves very little height, let the focused
                // field scroll into view instead of reserving the entire footer.
                val inlineActions = maxHeight < 160.dp || (maxHeight < 240.dp && maxWidth < 360.dp)
                Column(verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                        Text(prefs.tr("裁剪图片"), Modifier.semantics { heading() },
                            style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
                        Text(prefs.tr("拖动选区或调整四条边界，只保留要搜索的部分。"))
                        CropPreview(bitmap, prefs, horizontal, vertical) { nextX, nextY ->
                            horizontal = nextX
                            vertical = nextY
                            failed = false
                        }
                        CropEdge(prefs, "裁剪左边界", horizontal, true) { horizontal = it; failed = false }
                        CropEdge(prefs, "裁剪右边界", horizontal, false) { horizontal = it; failed = false }
                        CropEdge(prefs, "裁剪上边界", vertical, true) { vertical = it; failed = false }
                        CropEdge(prefs, "裁剪下边界", vertical, false) { vertical = it; failed = false }
                        TextButton(modifier = Modifier.heightIn(min = 48.dp), onClick = {
                            horizontal = CropAxis(bitmap.width)
                            vertical = CropAxis(bitmap.height)
                            failed = false
                        }) { Text(prefs.tr("重置")) }
                        if (inlineActions) Actions()
                    }
                    if (!inlineActions) Actions()
                }
            }
        }
    }
}
