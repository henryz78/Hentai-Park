package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

internal val rootLabels = listOf("发现", "收藏", "下载", "我的")
private val rootIcons = listOf(R.drawable.nav_discovery, R.drawable.nav_favorites, R.drawable.nav_downloads, R.drawable.nav_account)
private val activeIcons = listOf(R.drawable.discover_selected, R.drawable.favorites_selected, R.drawable.download_selected, R.drawable.account_selected)

@Composable
internal fun RootNavigation(
    selected: Int,
    prefs: ReaderPreferences,
    select: (Int) -> Unit,
    badges: List<Int> = emptyList(),
    bottomBarOverride: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val window = LocalConfiguration.current
    val haptics = LocalHapticFeedback.current
    val undo = LocalWorkUndo.current
    val compactRail = window.screenWidthDp >= 540 && window.screenHeightDp < 420 && bottomBarOverride == null
    val rail = compactRail || (window.screenWidthDp >= 840 && window.screenHeightDp >= 600)
    val shortLabels = window.screenWidthDp < 360 && window.fontScale >= 1.3f
    DisposableEffect(rail, bottomBarOverride != null) {
        undo.bottomClearance = if (rail) 0.dp else 80.dp
        onDispose { undo.bottomClearance = 0.dp }
    }
    fun choose(index: Int) {
        if (index != selected) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        select(index)
    }
    val icon: @Composable (Int) -> Unit = { i -> Icon(painterResource(if (i == selected) activeIcons[i] else rootIcons[i]), contentDescription = if (compactRail) prefs.tr(rootLabels[i]) else null) }
    if (rail) {
        Row(Modifier.fillMaxSize()) {
            NavigationRail(
                windowInsets = WindowInsets(0.dp),
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                rootLabels.forEachIndexed { i, label ->
                    NavigationRailItem(selected == i, { choose(i) }, {
                        BadgedBox(badge = { if (badges.getOrNull(i)?.let { it > 0 } == true) Badge { Text(badges[i].toString()) } }) { icon(i) }
                    }, modifier = if (compactRail) Modifier.weight(1f) else Modifier,
                        colors = NavigationRailItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = Color.Transparent,
                        ),
                        label = if (compactRail) null else {{ RootLabel(prefs.tr(label)) }})
                }
            }
            VerticalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
            Box(Modifier.weight(1f).fillMaxHeight()) { content() }
        }
    } else {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()) { content() }
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
            if (bottomBarOverride != null) {
                bottomBarOverride()
            } else {
                NavigationBar(
                    windowInsets = WindowInsets(0.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    tonalElevation = 0.dp,
                ) {
                    rootLabels.forEachIndexed { i, label ->
                        NavigationBarItem(
                            selected = selected == i,
                            onClick = { choose(i) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                indicatorColor = Color.Transparent,
                            ),
                            icon = {
                                BadgedBox(badge = { if (badges.getOrNull(i)?.let { it > 0 } == true) Badge { Text(badges[i].toString()) } }) { icon(i) }
                            },
                            label = {
                                val name = prefs.tr(label)
                                val short = if (shortLabels) prefs.tr(shortRootLabels[i]) else name
                                RootLabel(name, if (short.length < name.length) short else name)
                            },
                        )
                    }
                }
            }
        }
    }
}

private val shortRootLabels = listOf("首页", "收藏夹简称", "下载简称", "我的")

@Composable
private fun RootLabel(label: String, visible: String = label) {
    Text(visible, modifier = Modifier.clearAndSetSemantics {
        contentDescription = if (visible == label) label else "$visible · $label"
    }, softWrap = false, maxLines = 1, overflow = TextOverflow.Ellipsis,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
}
