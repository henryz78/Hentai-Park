package com.hentaipark.hentai_park

import android.animation.ValueAnimator
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal val LocalAppLocked = compositionLocalOf { false }
internal val LocalWindowFocusCount = compositionLocalOf { 0 }

internal object ReaderMotion {
    const val SHORT_MS = 150
    const val MEDIUM_MS = 250
    const val LONG_MS = 380
    val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val Standard = CubicBezierEasing(0.33f, 1f, 0.68f, 1f)

    fun duration(ms: Int): Int = if (ValueAnimator.areAnimatorsEnabled()) ms else 0
}

internal object ReaderPalette {
    val Gray = Color(0xFF303030)
    val Warm = Color(0xFFFF9800)

    fun novel(theme: String, scheme: ColorScheme): Pair<Color, Color> = when (theme) {
        "white" -> Color(0xFFFFFFFF) to Color(0xFF252525)
        "green" -> Color(0xFFCCE2CB) to Color(0xFF243429)
        "dark" -> Color(0xFF191919) to Color(0xFFBCB7AD)
        "system" -> scheme.surface to scheme.onSurface
        else -> Color(0xFFF2E8D3) to Color(0xFF3E352B)
    }

    fun isLightNovelTheme(theme: String, scheme: ColorScheme): Boolean = when (theme) {
        "dark" -> false
        "system" -> scheme.surface.red * 0.299f + scheme.surface.green * 0.587f + scheme.surface.blue * 0.114f > 0.5f
        else -> true
    }
}

internal fun showParkToast(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

// The host, not the reading paper, supplies the system bar background on inset routes.
internal val LocalInsetReader = staticCompositionLocalOf { false }
@Composable
internal fun ReaderTheme(
    prefs: ReaderPreferences,
    dark: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scheme = remember(dark, prefs.accentSeed) { parkColors(context, dark, prefs.accentSeed) }
    MaterialTheme(colorScheme = scheme, shapes = parkShapes, content = content)
}

/**
 * Direct Compose port of v0.15.6 `ReaderChrome` (`lib/ui/kit/reader_chrome.dart`).
 * Top bar and bottom floating rounded card overlay content without reflowing it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderChrome(
    visible: Boolean,
    title: String,
    prefs: ReaderPreferences,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    subtitleNote: String? = null,
    translateTitle: Boolean = true,
    barColor: Color = ParkScrims.strong,
    foreground: Color = ParkScrims.onScrim,
    fade: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
    bottom: (@Composable () -> Unit)? = null,
    onBottomMeasured: ((Int) -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val animMs = ReaderMotion.duration(ReaderMotion.MEDIUM_MS)
    val progress by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(animMs, easing = ReaderMotion.Emphasized),
        label = "readerChromeProgress",
    )
    val bottomAlpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(animMs, easing = ReaderMotion.Standard),
        label = "readerChromeBottomAlpha",
    )
    val density = LocalDensity.current
    val fontScale = density.fontScale

    BoxWithConstraints(modifier.fillMaxSize()) {
        val horizontalInsets = with(density) {
            val ins = WindowInsets.safeDrawing
            (ins.getLeft(density, androidx.compose.ui.unit.LayoutDirection.Ltr) +
                ins.getRight(density, androidx.compose.ui.unit.LayoutDirection.Ltr)).toDp()
        }
        val availableWidth = maxWidth - horizontalInsets
        val stackActions = fontScale * 14f > 20f || availableWidth < 360.dp

        content()

        // Top Bar
        if (visible || progress > 0.001f) {
            val topModifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .graphicsLayer {
                    translationY = -size.height * (1f - progress)
                }
                .then(
                    if (!visible) Modifier.semantics { hideFromAccessibility() } else Modifier
                )
            val topContent: @Composable () -> Unit = {
                CompositionLocalProvider(LocalContentColor provides foreground) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing.only(
                                    WindowInsetsSides.Top + WindowInsetsSides.Horizontal
                                )
                            )
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .padding(end = ParkGap.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = onBack, enabled = visible) {
                                Icon(
                                    painterResource(R.drawable.back_action),
                                    prefs.tr("返回"),
                                    tint = foreground,
                                )
                            }
                            Column(
                                Modifier
                                    .weight(1f)
                                    .padding(vertical = ParkGap.xs),
                                verticalArrangement = Arrangement.Center,
                            ) {
                                val titleStyle = MaterialTheme.typography.titleMedium.copy(
                                    color = foreground,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (translateTitle && prefs.autoTranslate) {
                                    RemoteText(
                                        original = title,
                                        active = true,
                                        prefs = prefs,
                                        style = titleStyle,
                                        maxLines = 1,
                                        cardTitle = true,
                                        silentFailure = true,
                                    )
                                } else {
                                    Text(
                                        text = title,
                                        style = titleStyle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                val cleanSub = subtitle?.trim().orEmpty()
                                val cleanNote = subtitleNote?.trim().orEmpty()
                                if (cleanSub.isNotEmpty() || cleanNote.isNotEmpty()) {
                                    val subStyle = MaterialTheme.typography.bodySmall.copy(
                                        color = foreground.copy(alpha = 0.7f),
                                    )
                                    val combined = listOf(cleanSub, cleanNote)
                                        .filter(String::isNotEmpty)
                                        .joinToString(" · ")
                                    if (translateTitle && prefs.autoTranslate && cleanSub.isNotEmpty()) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Box(Modifier.weight(1f, fill = false)) {
                                                RemoteText(
                                                    original = cleanSub,
                                                    active = true,
                                                    prefs = prefs,
                                                    style = subStyle,
                                                    maxLines = 1,
                                                    cardTitle = true,
                                                    silentFailure = true,
                                                )
                                            }
                                            if (cleanNote.isNotEmpty()) {
                                                Text(
                                                    text = " · $cleanNote",
                                                    style = subStyle,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    } else {
                                        Text(
                                            text = combined,
                                            style = subStyle,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            if (!stackActions) {
                                actions()
                            }
                        }
                        if (stackActions) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = ParkGap.xs),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                                content = actions,
                            )
                        }
                    }
                }
            }

            if (fade) {
                Box(
                    topModifier.background(
                        Brush.verticalGradient(listOf(barColor, barColor.copy(alpha = 0f)))
                    )
                ) { topContent() }
            } else {
                Surface(
                    modifier = topModifier,
                    color = barColor,
                    contentColor = foreground,
                    shadowElevation = 2.dp,
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        topContent()
                        HorizontalDivider(thickness = 0.5.dp, color = foreground.copy(alpha = 0.12f))
                    }
                }
            }
        }

        // Bottom Floating Card / Scrim Bar
        val showBottom = visible || progress > 0.001f
        if (bottom != null && (showBottom || onBottomMeasured != null)) {
            val bottomModifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                // Measure the end-of-chapter clearance before the first toggle. An unplaced
                // slider cannot take pointer or keyboard input while the chrome is hidden.
                .layout { measurable, constraints ->
                    val panel = measurable.measure(constraints)
                    layout(panel.width, panel.height) {
                        if (showBottom) panel.placeRelative(0, 0)
                    }
                }
                .graphicsLayer {
                    translationY = size.height * 1.2f * (1f - progress)
                    alpha = bottomAlpha
                }
                .then(
                    if (!visible) Modifier.semantics { hideFromAccessibility() } else Modifier
                )

            if (fade) {
                Box(
                    bottomModifier
                        .background(
                            Brush.verticalGradient(listOf(barColor.copy(alpha = 0f), barColor))
                        )
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                            )
                        )
                        .padding(horizontal = ParkGap.xs, vertical = 6.dp)
                ) {
                    CompositionLocalProvider(LocalContentColor provides foreground) {
                        bottom()
                    }
                }
            } else {
                // Floating rounded card lifted away from screen edge (exact v0.15.6 spec)
                Box(
                    bottomModifier
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                            )
                        )
                        .padding(start = ParkGap.s, end = ParkGap.s, bottom = ParkGap.s),
                    contentAlignment = Alignment.Center,
                ) {
                    val panelColor = foreground.copy(alpha = 0.06f).compositeOver(barColor)
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 720.dp)
                            .onSizeChanged { onBottomMeasured?.invoke(it.height) },
                        shape = RoundedCornerShape(ParkRadii.large),
                        color = panelColor,
                        contentColor = foreground,
                        shadowElevation = 3.dp,
                        border = BorderStroke(0.5.dp, foreground.copy(alpha = 0.10f)),
                    ) {
                        CompositionLocalProvider(LocalContentColor provides foreground) {
                            Box(Modifier.padding(horizontal = ParkGap.xs, vertical = ParkGap.xs)) {
                                bottom()
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Direct Compose port of v0.15.6 `ReaderProgress` (`lib/ui/kit/reader_chrome.dart`).
 */
@Composable
internal fun ReaderProgress(
    value: Float,
    max: Float,
    onSeek: (Float) -> Unit,
    label: (Float) -> String,
    prefs: ReaderPreferences,
    modifier: Modifier = Modifier,
    trailingLabel: String? = null,
    onPrevious: (() -> Unit)? = null,
    onNext: (() -> Unit)? = null,
    previousTooltip: String = "上一章",
    nextTooltip: String = "下一章",
    foreground: Color = LocalContentColor.current,
    enabled: Boolean = true,
) {
    var drag by remember { mutableStateOf<Float?>(null) }
    val safeMax = max.coerceAtLeast(0f)
    val shown = (drag ?: value).coerceIn(0f, safeMax)
    val numStyle = MaterialTheme.typography.labelLarge.copy(
        color = foreground,
        fontFeatureSettings = "tnum",
        textDirection = TextDirection.Ltr,
    )
    val trailingStyle = numStyle.copy(color = foreground.copy(alpha = 0.6f))
    val fontScale = LocalDensity.current.fontScale

    val sliderColors = SliderDefaults.colors(
        thumbColor = foreground,
        activeTrackColor = foreground,
        inactiveTrackColor = foreground.copy(alpha = 0.20f),
        disabledThumbColor = foreground.copy(alpha = 0.35f),
        disabledActiveTrackColor = foreground.copy(alpha = 0.35f),
        disabledInactiveTrackColor = foreground.copy(alpha = 0.12f),
    )

    val prevBtn: @Composable () -> Unit = {
        IconButton(
            onClick = { onPrevious?.invoke() },
            enabled = onPrevious != null,
        ) {
            Icon(
                painterResource(R.drawable.previous_chapter),
                prefs.tr(previousTooltip),
                tint = foreground.copy(alpha = if (onPrevious != null) 1f else 0.25f),
            )
        }
    }
    val nextBtn: @Composable () -> Unit = {
        IconButton(
            onClick = { onNext?.invoke() },
            enabled = onNext != null,
        ) {
            Icon(
                painterResource(R.drawable.next_chapter),
                prefs.tr(nextTooltip),
                tint = foreground.copy(alpha = if (onNext != null) 1f else 0.25f),
            )
        }
    }
    val slider: @Composable RowScope.() -> Unit = {
        Slider(
            value = if (safeMax <= 0f) 0f else shown,
            onValueChange = { if (safeMax > 0f) drag = it },
            onValueChangeFinished = {
                val target = drag
                drag = null
                if (target != null && safeMax > 0f) onSeek(target)
            },
            valueRange = 0f..(if (safeMax <= 0f) 1f else safeMax),
            enabled = enabled && safeMax > 0f,
            colors = sliderColors,
            modifier = Modifier.weight(1f),
        )
    }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val compact = maxWidth.value / fontScale.coerceAtLeast(1f) < 360f
        if (compact) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(horizontalArrangement = Arrangement.spacedBy(ParkGap.m)) {
                    Text(label(shown), style = numStyle)
                    if (trailingLabel != null) Text(trailingLabel, style = trailingStyle)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    prevBtn()
                    slider()
                    nextBtn()
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                prevBtn()
                Text(label(shown), style = numStyle, modifier = Modifier.padding(end = ParkGap.xs))
                slider()
                if (trailingLabel != null) {
                    Text(trailingLabel, style = trailingStyle, modifier = Modifier.padding(start = ParkGap.xs))
                }
                nextBtn()
            }
        }
    }
}

/**
 * Direct Compose port of v0.15.6 `ReaderBadge` (`lib/ui/kit/reader_chrome.dart`).
 */
@Composable
internal fun ReaderBadge(label: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = ParkScrims.medium,
        contentColor = ParkScrims.onScrim,
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall.copy(
                color = ParkScrims.onScrim,
                fontFeatureSettings = "tnum",
                textDirection = TextDirection.Ltr,
            ),
            maxLines = 1,
        )
    }
}

/**
 * Direct Compose port of v0.15.6 `ReaderChapterEnd` (`lib/ui/kit/reader_chrome.dart`).
 */
@Composable
internal fun ReaderChapterEnd(
    prefs: ReaderPreferences,
    hasNext: Boolean,
    onNext: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    foreground: Color = MaterialTheme.colorScheme.onSurface,
) {
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = 240.dp)
            .padding(ParkGap.page),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                painterResource(if (hasNext) R.drawable.auto_stories else R.drawable.check_circle),
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = foreground.copy(alpha = 0.6f),
            )
            Spacer(Modifier.height(ParkGap.s))
            Text(
                text = prefs.tr(if (hasNext) "本章完" else "全部读完啦"),
                style = MaterialTheme.typography.titleLarge,
                color = foreground,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(ParkGap.l))
            if (hasNext) {
                Button(onClick = onNext) {
                    Icon(painterResource(R.drawable.next_chapter), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(ParkGap.s))
                    Text(prefs.tr("下一章"))
                }
            } else {
                OutlinedButton(
                    onClick = onBack,
                    border = BorderStroke(0.dp, Color.Transparent),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = foreground.copy(alpha = 0.10f),
                        contentColor = foreground,
                    ),
                ) {
                    Text(prefs.tr("返回详情"))
                }
            }
        }
    }
}

/**
 * Direct Compose port of v0.15.6 `SelectionChip` (`lib/ui/kit/selection_chip.dart`).
 * Capsule shape, NO checkmark, centered text, emphasized secondaryContainer fill when selected.
 */
@Composable
internal fun ReaderSelectionChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val container = if (selected) colors.secondaryContainer else colors.surfaceContainerHighest
    val content = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant
    Box(
        modifier = modifier
            .heightIn(min = 44.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics {
                this.selected = selected
                role = Role.RadioButton
            },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = container.copy(alpha = if (enabled) 1f else 0.45f),
            contentColor = content.copy(alpha = if (enabled) 1f else 0.45f),
        ) {
            Text(
                text = label,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * Direct Compose port of v0.15.6 `showAdaptiveSheet` (`lib/ui/kit/adaptive_sheet.dart`).
 * ModalBottomSheet on phones (< 720dp), centered Dialog(maxWidth = 600dp) on wide screens.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AdaptiveSheet(
    onDismiss: () -> Unit,
    prefs: ReaderPreferences,
    darkTheme: Boolean = false,
    maxHeightFraction: Float = 0.78f,
    content: @Composable ColumnScope.() -> Unit,
) {
    val config = LocalConfiguration.current
    val wide = config.screenWidthDp >= 720
    val maxHeight = (config.screenHeightDp * maxHeightFraction).dp

    val body: @Composable () -> Unit = {
        val colors = MaterialTheme.colorScheme
        if (wide) {
            Dialog(
                onDismissRequest = onDismiss,
                properties = DialogProperties(usePlatformDefaultWidth = false),
            ) {
                Surface(
                    modifier = Modifier
                        .padding(ParkGap.xl)
                        .widthIn(max = 600.dp)
                        .fillMaxWidth()
                        .heightIn(max = maxHeight),
                    shape = RoundedCornerShape(ParkRadii.large),
                    color = colors.surfaceContainerHigh,
                    contentColor = colors.onSurface,
                    tonalElevation = 0.dp,
                ) {
                    Column(Modifier.fillMaxWidth(), content = content)
                }
            }
        } else {
            val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            ModalBottomSheet(
                onDismissRequest = onDismiss,
                sheetState = state,
                shape = RoundedCornerShape(topStart = ParkRadii.large, topEnd = ParkRadii.large),
                containerColor = colors.surfaceContainerHigh,
                contentColor = colors.onSurface,
                tonalElevation = 0.dp,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxHeight),
                    content = content,
                )
            }
        }
    }

    if (darkTheme) {
        ReaderTheme(prefs, dark = true) { body() }
    } else {
        body()
    }
}

/**
 * Direct Compose port of v0.15.6 `EmptyState` (`lib/ui/kit/components.dart`).
 */
@Composable
internal fun ParkEmptyState(
    icon: Int,
    title: String,
    modifier: Modifier = Modifier,
    message: String? = null,
    compact: Boolean = false,
    action: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(if (compact) ParkGap.l else ParkGap.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier
                .size(if (compact) 48.dp else 64.dp)
                .clip(CircleShape)
                .background(colors.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(if (compact) 24.dp else 30.dp),
                tint = colors.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(if (compact) ParkGap.m else ParkGap.l))
        Text(
            text = title,
            style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurface,
            textAlign = TextAlign.Center,
        )
        if (!message.isNullOrBlank()) {
            Spacer(Modifier.height(ParkGap.s))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium.copy(lineBreak = androidx.compose.ui.text.style.LineBreak.Heading),
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (action != null) {
            Spacer(Modifier.height(ParkGap.l))
            action()
        }
    }
}
