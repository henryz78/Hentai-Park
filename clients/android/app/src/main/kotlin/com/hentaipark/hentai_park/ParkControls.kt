package com.hentaipark.hentai_park

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val LocalParkPreferences = staticCompositionLocalOf<ReaderPreferences> { error("Missing Park preferences") }

// Material 3 按钮的默认全圆角不会跟随主题的 small 形状。
private val actionPadding = PaddingValues(horizontal = 20.dp, vertical = ParkGap.s)

@Composable
internal fun ParkButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    contentPadding: PaddingValues = actionPadding,
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick, modifier = modifier, enabled = enabled,
        shape = MaterialTheme.shapes.small, colors = colors, elevation = null,
        contentPadding = contentPadding, content = content,
    )
}

@Composable
internal fun ParkSecondaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.filledTonalButtonColors(
        containerColor = MaterialTheme.colorScheme.controlFill,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ),
    contentPadding: PaddingValues = actionPadding,
    content: @Composable RowScope.() -> Unit,
) {
    ParkButton(onClick, modifier, enabled, colors, contentPadding, content)
}

// 仅用于有明确高度的页面或内容区，分页和缩略图保留局部进度。
@Composable
internal fun PageLoading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(36.dp), strokeWidth = 3.dp)
    }
}

@Composable
internal fun InlineLoading() {
    Box(Modifier.fillMaxWidth().padding(vertical = ParkGap.m), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
    }
}

@Composable
internal fun RowScope.ParkBarTitle(title: String, modifier: Modifier = Modifier, maxLines: Int = 1) {
    Text(title, modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun ParkBackButton(prefs: ReaderPreferences, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(painterResource(R.drawable.back_action), prefs.tr("返回"))
    }
}

@Composable
internal fun ParkTab(
    label: String, selected: Boolean, enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)
            .combinedClickable(enabled = enabled, role = Role.Tab, onClick = onClick, onLongClick = onLongClick)
            .semantics { this.selected = selected },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, Modifier.padding(horizontal = ParkGap.xs, vertical = ParkGap.s),
            color = when {
                !enabled -> colors.onSurface.copy(alpha = 0.38f)
                selected -> colors.primary
                else -> colors.onSurfaceVariant
            },
            style = MaterialTheme.typography.titleSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (selected) Box(Modifier.align(Alignment.BottomCenter).width(24.dp).height(3.dp)
            .background(colors.primary, RoundedCornerShape(2.dp)))
    }
}

@Composable
internal fun ParkSegments(
    labels: List<String>, selected: Int, enabled: Boolean, choose: (Int) -> Unit,
) {
    if (labels.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.widthIn(max = 560.dp).fillMaxWidth().selectableGroup()) {
        // 等宽分段放不下译文时，按完整标签换行，保留单选语义。
        val cell = maxWidth / labels.size
        val labelWidth = with(LocalDensity.current) { (cell - 16.dp).roundToPx() }
        val fits = cell >= 48.dp && labels.all { measurer.measure(it, style, maxLines = 1).size.width <= labelWidth }
        if (fits) {
            Row(Modifier.fillMaxWidth().background(colors.controlFill, MaterialTheme.shapes.small)) {
                labels.forEachIndexed { index, label ->
                    val active = selected == index
                    Box(
                        Modifier.weight(1f).heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
                            .selectable(active, enabled, Role.RadioButton) { choose(index) }
                            .padding(ParkGap.xs).alpha(if (enabled) 1f else 0.38f),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (active) Box(Modifier.matchParentSize().background(colors.surface, MaterialTheme.shapes.extraSmall))
                        Text(label, Modifier.padding(ParkGap.xs), style = style,
                            color = if (active) colors.primary else colors.onSurfaceVariant)
                    }
                }
            }
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                labels.forEachIndexed { index, label ->
                    ParkFilterChip(selected == index, { choose(index) }, { Text(label) }, enabled, multi = false)
                }
            }
        }
    }
}

@Composable
internal fun ParkTool(label: String, icon: Int? = null, enabled: Boolean = true, onClick: () -> Unit) {
    ToolButton(label, icon, enabled, MaterialTheme.colorScheme.onSurfaceVariant, onClick)
}

@Composable
private fun ToolButton(label: String, icon: Int?, enabled: Boolean, tint: Color, onClick: () -> Unit) {
    TextButton(
        onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp),
        shape = MaterialTheme.shapes.extraSmall,
        contentPadding = PaddingValues(horizontal = 6.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = tint),
    ) {
        if (icon != null) {
            Icon(painterResource(icon), null, Modifier.size(17.dp))
            Spacer(Modifier.width(ParkGap.xs))
        }
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

// FlowRow 应把条件和清除键当作一项。先给清除键留足触控宽度，长标签在组内折行。
@Composable
internal fun ParkClearableTool(
    label: String, icon: Int, active: Boolean, clearLabel: String, enabled: Boolean = true,
    onClear: () -> Unit, onClick: () -> Unit,
) {
    if (!active) {
        ParkTool(label, icon, enabled, onClick)
        return
    }
    val colors = MaterialTheme.colorScheme
    Box {
        Box(Modifier.matchParentSize().padding(vertical = ParkGap.xs)
            .background(colors.secondaryContainer, MaterialTheme.shapes.small))
        Row(Modifier.padding(start = ParkGap.xs), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f, fill = false)) { ToolButton(label, icon, enabled, colors.onSecondaryContainer, onClick) }
            VerticalDivider(Modifier.height(18.dp), color = colors.onSecondaryContainer.copy(alpha = 0.25f))
            IconButton(onClick = onClear, enabled = enabled, modifier = Modifier.size(48.dp),
                colors = IconButtonDefaults.iconButtonColors(contentColor = colors.onSecondaryContainer)) {
                Icon(painterResource(R.drawable.close_action), clearLabel, Modifier.size(18.dp))
            }
        }
    }
}

// 横屏和分屏不能只看宽度。键盘上方放不下标题、页签、搜索行和一条候选时，
// 输入期间先让出导航空间。读取实际输入法遮挡高度，外接键盘仍保留工具栏。
@Composable
internal fun compactSearchIme(): Boolean {
    val height = LocalConfiguration.current.screenHeightDp.dp
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val bars = WindowInsets.statusBars
    return remember(height, density, ime, bars) {
        derivedStateOf {
            val keyboard = ime.getBottom(density)
            keyboard > 0 && with(density) {
                height - (keyboard + bars.getTop(density)).toDp() < 224.dp
            }
        }
    }.value
}

// 页面搜索栏的外间距由整行统一处理。弹窗与表单已有边距，不再套用。
internal fun Modifier.pageSearchPadding(
    trailingAction: Boolean = false, top: Dp = ParkGap.s, bottom: Dp = ParkGap.s,
) = padding(
    start = ParkGap.page, end = if (trailingAction) ParkGap.iconEdge else ParkGap.page,
    top = top, bottom = bottom,
)

@Composable
internal fun ParkSearchSurface(
    focused: Boolean, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.small,
        color = colors.surfaceContainerHigh,
        border = BorderStroke(if (focused) 1.dp else 0.8.dp, if (focused) colors.primary else colors.outlineVariant),
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

@Composable
internal fun ParkSearchInput(
    value: String, onValueChange: (String) -> Unit, hint: String,
    modifier: Modifier = Modifier, resultCount: String? = null, onSearch: (() -> Unit)? = null,
) {
    val prefs = LocalParkPreferences.current
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val submit = { focus.clearFocus(); onSearch?.invoke(); Unit }
    ParkSearchSurface(focused, modifier.fillMaxWidth()) {
        BasicTextField(value, onValueChange, Modifier.weight(1f).heightIn(min = 48.dp)
            .semantics { if (value.isNotEmpty()) contentDescription = hint }
            .onFocusChanged { focused = it.isFocused },
            singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() }),
            decorationBox = { field ->
                // 放大镜和数量属于同一输入区域，点击它们也能定位到文本框。
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (onSearch == null) {
                        Icon(painterResource(R.drawable.search_action), null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                        Spacer(Modifier.width(ParkGap.s))
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        field()
                    }
                    if (resultCount != null) Text(
                        resultCount, Modifier.padding(start = ParkGap.s, end = if (value.isEmpty()) ParkGap.m else ParkGap.xs),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1,
                    )
                }
            },
        )
        if (value.isNotEmpty()) IconButton(onClick = { onValueChange("") }) {
            Icon(painterResource(R.drawable.close_action), prefs.tr("清空"), Modifier.size(18.dp))
        }
        if (onSearch != null) IconButton(onClick = submit) {
            Icon(painterResource(R.drawable.search_action), prefs.tr("搜索"), Modifier.size(22.dp), tint = colors.primary)
        }
    }
}
