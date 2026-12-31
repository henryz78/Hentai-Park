package com.hentaipark.hentai_park

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** Keep the thumb slot constant while pressed so the seek coordinates never jump. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ParkSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    marker: Float? = null,
    color: Color = MaterialTheme.colorScheme.primary,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val interactions = remember { MutableInteractionSource() }
    val dragged by interactions.collectIsDraggedAsState()
    val pressed by interactions.collectIsPressedAsState()
    val ink = if (enabled) color else color.copy(alpha = 0.38f)
    Slider(
        value = value, onValueChange = onValueChange, onValueChangeFinished = onValueChangeFinished,
        valueRange = valueRange, steps = steps, enabled = enabled,
        interactionSource = interactions, modifier = modifier.heightIn(min = 48.dp),
        thumb = {
            Canvas(Modifier.size(20.dp)) {
                drawCircle(ink, (if (enabled && (pressed || dragged)) 10.dp else 8.dp).toPx())
            }
        },
        track = { state ->
            Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                val span = valueRange.endInclusive - valueRange.start
                if (span <= 0f) return@Canvas
                fun point(v: Float): Offset {
                    val fraction = ((v - valueRange.start) / span).coerceIn(0f, 1f)
                    return Offset(size.width * (if (layoutDirection == LayoutDirection.Rtl) 1f - fraction else fraction), center.y)
                }
                val start = point(valueRange.start)
                val end = point(valueRange.endInclusive)
                drawLine(ink.copy(alpha = ink.alpha * 0.24f), start, end, size.height, StrokeCap.Round)
                drawLine(ink, start, point(state.value), size.height, StrokeCap.Round)
                if (marker != null && marker in valueRange) {
                    drawCircle(ink, 3.dp.toPx(), point(marker))
                } else if (steps in 1..7) {
                    for (k in 1..steps) drawCircle(ink, 1.dp.toPx(), point(valueRange.start + span * k / (steps + 1)))
                }
            }
        },
    )
}
