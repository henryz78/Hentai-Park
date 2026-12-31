package com.hentaipark.hentai_park

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.roundToInt

internal class ComicOptions(data: JSONObject, private val write: suspend (String, Any) -> Unit) {
    private val values = mutableStateMapOf<String, Any>()
    init {
        val defaults = mapOf(
            "readerCoverSingle" to true,
            "readerSplitWide" to false,
            "readerCrop" to false,
            "tapToPage" to true,
            "readerTapInvertH" to false,
            "readerTapInvertV" to false,
            "volumeKeyPaging" to true,
            "readerShowPageNumber" to true,
            "keepScreenOn" to true,
            "readerGrayscale" to false,
            "readerInvert" to false,
            "readerAnimate" to true,
        )
        defaults.forEach { (k, v) -> values[k] = data.optBoolean(k, v) }
        values["readerTapLayout"] = data.optInt("readerTapLayout").coerceIn(0, 5)
        values["readerGap"] = data.optDouble("readerGap", 0.0).coerceIn(0.0, 32.0).toFloat()
        values["readerWarm"] = data.optDouble("readerWarm", 0.0).coerceIn(0.0, 0.5).toFloat()
        values["readerDim"] = data.optDouble("readerDim", 0.0).coerceIn(0.0, 0.8).toFloat()
        values["readerBackground"] = data.optString("readerBackground", "black")
        values["readerOrientation"] = data.optString("readerOrientation", "auto")
    }
    fun flag(key: String) = values.getValue(key) as Boolean
    fun amount(key: String) = (values.getValue(key) as Number).toFloat()
    fun choice(key: String) = values.getValue(key).toString()

    /** 立即更新内存状态用于实时预览，再由调用方持久化。 */
    fun preview(key: String, value: Any) {
        require(key in values)
        values[key] = value
    }

    suspend fun set(key: String, value: Any) {
        require(key in values)
        val previous = values[key]
        values[key] = value
        try {
            write(key, if (value is String) JSONObject.quote(value) else value)
        } catch (e: Exception) {
            if (previous != null) values[key] = previous
            throw e
        }
    }

    fun tapDirection(horizontal: Float, vertical: Float, mode: Int): Int {
        if (!flag("tapToPage")) return 0
        val x = if ((mode == 2) != flag("readerTapInvertH")) 1f - horizontal else horizontal
        val y = if (flag("readerTapInvertV")) 1f - vertical else vertical
        val a = 1f / 3f
        val b = 2f / 3f
        val selected = amount("readerTapLayout").toInt()
        return when (if (selected == 0) (if (mode == 0) 2 else 1) else selected) {
            1 -> when {
                x < a -> -1
                x > b -> 1
                else -> 0
            }
            2 -> when {
                x in a..b && y in a..b -> 0
                y < a || (x < a && y <= b) -> -1
                else -> 1
            }
            3 -> when {
                y < a -> 0
                x < a -> -1
                else -> 1
            }
            4 -> when {
                x !in a..b -> 1
                y > b -> -1
                else -> 0
            }
            else -> 0
        }
    }
}

internal val comicModes = listOf("上下滚动（条漫）", "左右翻页（从左到右）", "左右翻页（日漫，从右到左）")

internal fun comicModeIcon(mode: Int): Int = when (mode) {
    1 -> R.drawable.reader_ltr
    2 -> R.drawable.reader_rtl
    else -> R.drawable.reader_vertical
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ComicSettings(
    prefs: ReaderPreferences,
    mode: Int,
    overridden: Boolean,
    select: suspend (Int?) -> Unit,
    editingDefault: Boolean = false,
    dismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val settings = prefs.comicOptions
    val pager = rememberPagerState(initialPage = 0, pageCount = { 3 })
    var failure by remember { mutableStateOf(false) }

    fun change(action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
                failure = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failure = true
            }
        }
    }

    val transparentRow = ListItemDefaults.colors(containerColor = Color.Transparent)

    @Composable
    fun FlagRow(key: String, label: String, available: Boolean = true, description: String? = null) {
        val checked = settings.flag(key)
        ListItem(
            colors = transparentRow,
            modifier = Modifier.toggleable(checked, enabled = available, role = Role.Switch) { value ->
                change { settings.set(key, value) }
            },
            headlineContent = {
                Text(
                    prefs.tr(label),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (available) 1f else 0.38f),
                )
            },
            supportingContent = description?.let { text ->
                {
                    Text(
                        prefs.tr(text),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (available) 1f else 0.38f),
                    )
                }
            },
            trailingContent = { Switch(checked = checked, enabled = available, onCheckedChange = null) },
        )
    }

    @Composable
    fun ChoicesRow(
        label: String,
        options: List<Pair<String, String>>,
        selected: String,
        available: Boolean = true,
        update: suspend (String) -> Unit,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = ParkGap.page, vertical = ParkGap.s),
            verticalArrangement = Arrangement.spacedBy(ParkGap.s),
        ) {
            Text(
                prefs.tr(label),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                verticalArrangement = Arrangement.spacedBy(ParkGap.xs),
            ) {
                for ((key, text) in options) {
                    ReaderSelectionChip(
                        label = prefs.tr(text),
                        selected = selected == key,
                        enabled = available,
                        onClick = { change { update(key) } },
                    )
                }
            }
        }
    }

    @Composable
    fun SliderRow(
        key: String,
        label: String,
        max: Float,
        steps: Int,
        format: (Float) -> String,
    ) {
        val value = settings.amount(key)
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = ParkGap.page, vertical = ParkGap.xs),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(prefs.tr(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                if (key == "readerGap") {
                    TextButton(enabled = value != 0f, onClick = { change { settings.set(key, 0f) } }) {
                        Text(prefs.tr("重置"))
                    }
                }
                Text(
                    format(value),
                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val title = prefs.tr(label)
            ParkSlider(
                modifier = Modifier.semantics {
                    contentDescription = title
                    stateDescription = format(value)
                },
                value = value,
                onValueChange = { settings.preview(key, it) },
                valueRange = 0f..max,
                steps = steps,
                onValueChangeFinished = { change { settings.set(key, settings.amount(key)) } },
            )
        }
    }

    AdaptiveSheet(onDismiss = dismiss, prefs = prefs, darkTheme = true, maxHeightFraction = 0.75f) {
        // Tab bar directly under handle (matching v0.15.6 SheetTabs)
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = ParkGap.page)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(ParkGap.m),
        ) {
            listOf("阅读模式", "通用", "滤镜").forEachIndexed { i, label ->
                ParkTab(prefs.tr(label), selected = pager.currentPage == i) {
                    scope.launch { pager.animateScrollToPage(i) }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (failure) {
            Text(
                prefs.tr("保存失败，请重试"),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.s),
            )
        }

        val scroll0 = rememberScrollState()
        val scroll1 = rememberScrollState()
        val scroll2 = rememberScrollState()

        HorizontalPager(
            state = pager,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            verticalAlignment = Alignment.Top,
        ) { tab ->
            when (tab) {
                0 -> Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(scroll0)
                        .padding(bottom = ParkGap.page),
                ) {
                    Column(Modifier.selectableGroup()) {
                        comicModes.forEachIndexed { index, label ->
                            ListItem(
                                colors = transparentRow,
                                headlineContent = { Text(prefs.tr(label)) },
                                leadingContent = { RadioButton(selected = mode == index, onClick = null) },
                                trailingContent = {
                                    Icon(
                                        painterResource(comicModeIcon(index)),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                                modifier = Modifier.selectable(mode == index, role = Role.RadioButton) {
                                    change { select(index) }
                                },
                            )
                        }
                    }
                    val defaultMode = prefs.tr(comicModes[prefs.readerMode])
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = ParkGap.page, vertical = ParkGap.xs),
                        verticalArrangement = Arrangement.spacedBy(ParkGap.s),
                    ) {
                        Text(
                            if (editingDefault) prefs.tr("默认阅读模式")
                            else if (overridden) prefs.tr("仅对本作生效（默认：{value0}）", mapOf("value0" to defaultMode))
                            else prefs.tr("使用默认阅读模式"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (overridden) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                                verticalArrangement = Arrangement.spacedBy(ParkGap.s),
                            ) {
                                if (prefs.readerMode != mode) {
                                    ParkSecondaryButton(onClick = { change { prefs.readingDirection(mode) } }) {
                                        Text(prefs.tr("设为默认"))
                                    }
                                }
                                ParkSecondaryButton(onClick = { change { select(null) } }) {
                                    Text(prefs.tr("跟随默认"))
                                }
                            }
                        }
                    }
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = ParkGap.s),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                    if (mode != 0) {
                        ChoicesRow(
                            "双页显示",
                            listOf("off" to "关", "landscape" to "横屏时", "always" to "总是"),
                            prefs.readerDual,
                        ) { prefs.dualMode(it) }
                        FlagRow(
                            "readerCoverSingle",
                            "首页单独显示",
                            prefs.readerDual != "off",
                            "双页时让封面独占一屏，使后续页面正确配对",
                        )
                        FlagRow("readerSplitWide", "拆分宽页", description = "单页显示时把跨页大图拆成两屏")
                        FlagRow("readerAnimate", "翻页动画")
                    } else {
                        SliderRow("readerGap", "页间距", 32f, 7) { "${it.roundToInt()} dp" }
                    }
                    FlagRow("readerCrop", "裁剪白边", description = "去掉页面四周的纯色空白")
                }

                1 -> Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(scroll1)
                        .padding(bottom = ParkGap.page),
                ) {
                    FlagRow("tapToPage", "点击翻页")
                    val tapEnabled = settings.flag("tapToPage")
                    val layouts = listOf("自动（随阅读模式）", "左右分区", "L 形", "Kindle 式", "边缘", "已关闭")
                    val currentLayout = settings.amount("readerTapLayout").toInt().coerceIn(0, layouts.lastIndex)
                    var pickingLayout by remember { mutableStateOf(false) }
                    ListItem(
                        colors = transparentRow,
                        modifier = Modifier.selectable(
                            selected = false,
                            enabled = tapEnabled,
                            role = Role.Button,
                            onClick = { pickingLayout = true },
                        ),
                        headlineContent = {
                            Text(
                                prefs.tr("点击区域"),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (tapEnabled) 1f else 0.38f),
                            )
                        },
                        supportingContent = {
                            Text(
                                prefs.tr(layouts[currentLayout]),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (tapEnabled) 1f else 0.38f),
                            )
                        },
                        trailingContent = {
                            Icon(
                                painterResource(R.drawable.settings_next),
                                null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (tapEnabled) 1f else 0.38f),
                            )
                        },
                    )
                    if (pickingLayout) {
                        AdaptiveSheet(onDismiss = { pickingLayout = false }, prefs = prefs, darkTheme = true, maxHeightFraction = 0.6f) {
                            Text(
                                prefs.tr("点击区域"),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.m),
                            )
                            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = ParkGap.page)) {
                                layouts.forEachIndexed { idx, key ->
                                    val chosen = idx == currentLayout
                                    ListItem(
                                        colors = ListItemDefaults.colors(
                                            containerColor = if (chosen) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                                            headlineColor = if (chosen) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                                        ),
                                        headlineContent = { Text(prefs.tr(key)) },
                                        modifier = Modifier.selectable(chosen, role = Role.RadioButton) {
                                            pickingLayout = false
                                            change { settings.set("readerTapLayout", idx) }
                                        },
                                    )
                                }
                            }
                        }
                    }
                    FlagRow("readerTapInvertH", "左右反转点击区域", tapEnabled)
                    FlagRow("readerTapInvertV", "上下反转点击区域", tapEnabled)
                    FlagRow("volumeKeyPaging", "音量键翻页")
                    ChoicesRow(
                        "背景颜色",
                        listOf("black" to "黑", "gray" to "灰", "white" to "白"),
                        settings.choice("readerBackground"),
                    ) { settings.set("readerBackground", it) }
                    ChoicesRow(
                        "屏幕方向",
                        listOf("auto" to "跟随系统", "portrait" to "竖屏", "landscape" to "横屏"),
                        settings.choice("readerOrientation"),
                    ) { settings.set("readerOrientation", it) }
                    FlagRow("readerShowPageNumber", "显示页码")
                    FlagRow("keepScreenOn", "保持屏幕常亮")
                }

                2 -> Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(scroll2)
                        .padding(bottom = ParkGap.page),
                ) {
                    SliderRow("readerDim", "调暗", 0.8f, 15) { "${(it * 100).roundToInt()}%" }
                    SliderRow("readerWarm", "护眼（暖色）", 0.5f, 9) { "${(it * 200).roundToInt()}%" }
                    FlagRow("readerGrayscale", "灰度")
                    FlagRow("readerInvert", "反色")
                    ParkSecondaryButton(
                        onClick = {
                            change {
                                settings.set("readerDim", 0f)
                                settings.set("readerWarm", 0f)
                                settings.set("readerGrayscale", false)
                                settings.set("readerInvert", false)
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = ParkGap.page, end = ParkGap.page, top = ParkGap.m),
                    ) {
                        Text(prefs.tr("重置滤镜"))
                    }
                }
            }
        }
    }
}
