package com.hentaipark.hentai_park

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.util.TypedValue
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.widget.TextView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt

/**
 * Direct Compose port of v0.15.6 `_TextTranslationSheet` (`lib/ui/widgets/text_translation.dart`).
 */
@Composable
internal fun TextTranslationSheet(
    original: String,
    prefs: ReaderPreferences,
    dismiss: () -> Unit,
) {
    val context = LocalContext.current
    var result by remember(original) { mutableStateOf<String?>(null) }
    var failed by remember(original) { mutableStateOf(false) }
    var attempt by remember(original) { mutableIntStateOf(0) }
    LaunchedEffect(original, attempt, prefs.copy.locale()) {
        failed = false
        result = null
        try {
            result = translate(context, original, translationCode(prefs.copy.locale()))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    AdaptiveSheet(onDismiss = dismiss, prefs = prefs, maxHeightFraction = 0.72f) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = ParkGap.page, vertical = ParkGap.s),
            verticalArrangement = Arrangement.spacedBy(ParkGap.m),
        ) {
            Text(
                prefs.tr("划词翻译"),
                style = MaterialTheme.typography.titleMedium,
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold,
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(ParkGap.m),
            ) {
                SelectionContainer {
                    Text(
                        original,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                when {
                    failed -> Column(
                        Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(ParkGap.s),
                    ) {
                        Text(prefs.tr("翻译失败，请重试"), color = MaterialTheme.colorScheme.error)
                        ParkSecondaryButton(onClick = { attempt++ }) { Text(prefs.tr("重试")) }
                    }

                    result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())

                    else -> SelectionContainer {
                        Text(result!!, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { attempt++ }) { Text(prefs.tr("重试")) }
                Spacer(Modifier.width(ParkGap.xs))
                TextButton(
                    enabled = result != null,
                    onClick = {
                        result?.let {
                            context.getSystemService(ClipboardManager::class.java)
                                .setPrimaryClip(ClipData.newPlainText("", it))
                            showParkToast(context, prefs.tr("已复制"))
                        }
                    },
                ) { Text(prefs.tr("复制译文")) }
                Spacer(Modifier.width(ParkGap.xs))
                TextButton(onClick = dismiss) { Text(prefs.tr("关闭")) }
            }
        }
    }
}

@Composable
internal fun SelectableArticleText(
    body: String,
    prefs: ReaderPreferences,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    val color = LocalContentColor.current.toArgb()
    val currentLabel by rememberUpdatedState(prefs.tr("翻译"))
    var selected by remember(body) { mutableStateOf<String?>(null) }
    val select by rememberUpdatedState<(String) -> Unit> { selected = it }

    AndroidView(
        factory = { ctx ->
            TextView(ctx).apply {
                setTextIsSelectable(true)
                setPadding(0, 0, 0, 0)
                customSelectionActionModeCallback = object : ActionMode.Callback {
                    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                        menu.add(Menu.NONE, android.R.id.custom, Menu.NONE, currentLabel)
                        return true
                    }

                    override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                        menu.findItem(android.R.id.custom)?.title = currentLabel
                        return false
                    }

                    override fun onDestroyActionMode(mode: ActionMode) {}

                    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                        if (item.itemId != android.R.id.custom) return false
                        val start = minOf(selectionStart, selectionEnd)
                        val end = maxOf(selectionStart, selectionEnd)
                        if (start >= 0 && end > start && end <= text.length) {
                            select(text.subSequence(start, end).toString())
                        }
                        mode.finish()
                        return true
                    }
                }
            }
        },
        update = { view ->
            view.setTextColor(color)
            val baseTypeface = when (style.fontFamily) {
                FontFamily.Serif -> Typeface.SERIF
                FontFamily.Monospace -> Typeface.MONOSPACE
                else -> Typeface.DEFAULT
            }
            val tfStyle = if ((style.fontWeight?.weight ?: 400) >= 600) Typeface.BOLD else Typeface.NORMAL
            view.setTypeface(baseTypeface, tfStyle)
            if (style.fontSize.isSpecified) {
                view.setTextSize(TypedValue.COMPLEX_UNIT_SP, style.fontSize.value)
            }
            val metrics = view.resources.displayMetrics
            view.letterSpacing = when {
                style.letterSpacing.isEm -> style.letterSpacing.value
                style.letterSpacing.isSp && view.textSize > 0f ->
                    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, style.letterSpacing.value, metrics) / view.textSize
                else -> 0f
            }
            if (style.lineHeight.isSpecified) {
                val height = if (style.lineHeight.isEm) view.textSize * style.lineHeight.value
                else TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, style.lineHeight.value, metrics)
                val target = height.roundToInt()
                androidx.core.widget.TextViewCompat.setLineHeight(view, target)
                view.minHeight = target
                view.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
            if (view.text.toString() != body) view.text = body
        },
        modifier = modifier.fillMaxWidth(),
    )

    val text = selected ?: return
    TextTranslationSheet(original = text, prefs = prefs) { selected = null }
}
