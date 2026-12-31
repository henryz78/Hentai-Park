package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.park_ffi.HistoryPosition
import uniffi.park_ffi.LibraryWork
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.StorageException
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun HistoryPage(store: ProgressStore, prefs: ReaderPreferences, works: List<LibraryWork>,
    sites: List<JSONObject>, initialDomain: String, revision: Int, initialDomains: Set<String>?, resume: (LibraryWork) -> Unit,
    details: (LibraryWork) -> Unit, changed: () -> Unit, back: () -> Unit) {
    var positions by remember { mutableStateOf<List<HistoryPosition>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var domain by rememberSaveable { mutableStateOf(initialDomain) }
    var inheritedScope by rememberSaveable { mutableStateOf(initialDomains!=null) }
    var site by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var translation by rememberSaveable { mutableStateOf(PageTranslation.Default) }
    val translating = translation.enabled(prefs)
    var confirming by remember { mutableStateOf<List<HistoryPosition>?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    var reviewChanges by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(store, revision, reload) {
        failed = false
        try { positions = withContext(Dispatchers.IO) { store.historyPositions() } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val byId = remember(works) { works.associateBy { it.source to it.workId } }
    val manifests = remember(sites) { sites.associateBy { it.optString("key") } }
    fun name(key: String) = when (key) {
        "local" -> prefs.tr("本地导入")
        "tavern-session" -> prefs.tr("酒馆")
        else -> manifests[key]?.optString("name")?.takeIf { it.isNotBlank() } ?: key
    }
    fun category(row: LibraryWork) = row.contentDomain ?: manifests[row.source]?.optString("category")
    val visibleScope = remember(positions, byId, manifests, domain, site, inheritedScope, initialDomains) {
        positions.orEmpty().mapNotNull { p -> byId[p.source to p.work]?.let { row ->
            val matches = if (site.isNotEmpty()) site == p.source else domain.isEmpty() || category(row) == domain
            if (matches && (!inheritedScope || initialDomains==null || category(row) in initialDomains)) row to p else null
        } }
    }
    val term = query.trim()
    val visible = remember(visibleScope, term) {
        if (term.isEmpty()) visibleScope else visibleScope.filter { it.first.title.contains(term, ignoreCase = true) }
    }
    fun id(p: HistoryPosition) = p.source + ":" + p.work
    // 保留可恢复的选择顺序，用集合查找，避免全选后每行都扫描整个选中列表。
    val selectedIds = remember(selected) { selected.toHashSet() }
    val chosen = remember(visible, selectedIds) {
        if (selectedIds.isEmpty()) emptyList()
        else visible.mapNotNull { (_, p) -> p.takeIf { id(it) in selectedIds } }
    }
    fun cancelSelection() { selecting = false; selected = arrayListOf() }
    fun toggle(p: HistoryPosition) {
        selecting = true
        selected = ArrayList(if (id(p) in selected) selected - id(p) else selected + id(p))
    }
    fun remove(targets: List<HistoryPosition>) {
        if (saving || targets.isEmpty()) return
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { store.removeHistoryPositions(targets) }
                confirming = null; saveFailed = false; cancelSelection(); changed()
            } catch (e: CancellationException) { throw e }
            catch (_: StorageException.Conflict) {
                confirming = null
                saveFailed = false
                cancelSelection()
                positions = null
                reviewChanges = true
                changed()
            }
            catch (_: Exception) { saveFailed = true; confirming = targets }
            finally { saving = false }
        }
    }
    fun read(row: LibraryWork, p: HistoryPosition) {
        if (p.pageCount > 0 || p.position != null || row.media in setOf("video", "voice")) resume(row) else details(row)
    }
    BackHandler(selecting) { cancelSelection() }
    val locale = remember(prefs.language) { prefs.language.takeIf { it.isNotBlank() }?.let(Locale::forLanguageTag) ?: Locale.getDefault() }
    val dates = remember(locale) { DateFormat.getDateInstance(DateFormat.MEDIUM, locale) }
    val times = remember(locale) { java.text.SimpleDateFormat("HH:mm", locale) }
    val window = LocalConfiguration.current
    val stackTitle = window.screenWidthDp < 252 + 104 * window.fontScale && window.screenHeightDp >= 460
    val showBar = selecting || !compactSearchIme()
    if (showBar) Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.iconEdge),
        verticalAlignment = Alignment.CenterVertically) {
        if (selecting) {
            val all = visible.isNotEmpty() && chosen.size == visible.size
            IconButton(onClick=::cancelSelection) { Icon(painterResource(R.drawable.close_action), prefs.tr("取消选择")) }
            ParkBarTitle(prefs.tr("已选 {value0}", mapOf("value0" to chosen.size.toString())))
            ParkTool(prefs.tr(if (all) "取消全选" else "全选"), enabled=visible.isNotEmpty()) {
                selected = if (all) arrayListOf() else visible.mapTo(ArrayList(visible.size)) { id(it.second) }
            }
        } else {
            ParkBackButton(prefs, onClick=back)
            if (stackTitle) Spacer(Modifier.weight(1f)) else ParkBarTitle(prefs.tr("历史"))
            PageTranslationAction(prefs, translation, true) { translation = it }
            IconButton(onClick = { selecting = true }, enabled = visible.isNotEmpty()) { Icon(painterResource(R.drawable.select_action), prefs.tr("选择记录")) }
            IconButton(onClick = { scope.launch { prefs.setHistoryGridDisplay(!prefs.historyGrid) } }) {
                Icon(painterResource(if (prefs.historyGrid) R.drawable.list_action else R.drawable.grid_action), prefs.tr(if (prefs.historyGrid) "切换为列表" else "切换为网格"))
            }
            if (term.isEmpty()) IconButton(enabled = visibleScope.isNotEmpty() && !saving, onClick = { clearing = true; saveFailed = false; confirming = visibleScope.map { it.second } }) { Icon(painterResource(R.drawable.delete_action), prefs.tr("清空历史")) }
        }
    }
    if (!selecting && showBar && stackTitle) {
        Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page)) {
            ParkBarTitle(prefs.tr("历史"), maxLines = 2)
        }
    }
    val domains = remember(prefs.domainOrder) { uniffi.park_ffi.discoveryDomains(prefs.domainOrder, "all", "all") }
    val sources = remember(works, manifests, domain) {
        (works.filter { domain.isEmpty() || category(it) == domain }.map { it.source } +
            sites.filter { domain.isEmpty() || it.optString("category") == domain }.map { it.optString("key") }).distinct().sortedBy(::name)
    }
    val limitedDomains = initialDomains?.takeIf { inheritedScope && domain.isEmpty() && site.isEmpty() }
    val domainLabel = limitedDomains?.joinToString(" · ") { key -> domainNames[key]?.let { prefs.tr(it) } ?: key }
        ?.ifEmpty { prefs.tr("筛选") } ?: prefs.tr(domainNames[domain] ?: "全部域")
    val domainChoices = remember(prefs, domains) { listOf("" to prefs.tr("全部域")) + domains.map { it to prefs.tr(domainNames[it] ?: it) } }
    val sourceChoices = remember(prefs, sources, manifests) { listOf("" to prefs.tr("全部站点")) + sources.map { it to name(it) } }
    val domainMenu: @Composable () -> Unit = {
        HistoryScopeMenu(domainLabel, domain.isNotEmpty() || limitedDomains != null, domainChoices) {
            inheritedScope=false;domain = it; site = ""; cancelSelection()
        }
    }
    val sourceMenu: @Composable () -> Unit = {
        HistoryScopeMenu(if (site.isEmpty()) prefs.tr("全部站点") else name(site), site.isNotEmpty(), sourceChoices) {
            inheritedScope=false;site = it
            if (it.isNotEmpty()) domain = manifests[it]?.optString("category") ?: works.firstOrNull { row -> row.source == it }?.let(::category).orEmpty()
            cancelSelection()
        }
    }
    if (!selecting && window.screenHeightDp < 420 && window.screenWidthDp >= 560) {
        // Keep the first history row reachable above the fold in a short window.
        Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page, vertical = ParkGap.xs),
            horizontalArrangement = Arrangement.spacedBy(ParkGap.s), verticalAlignment = Alignment.CenterVertically) {
            val menuWidth = (window.screenWidthDp * 0.31f).dp
            ParkSearchInput(query, { query = it }, prefs.tr("搜索历史"), Modifier.weight(1f))
            Box(Modifier.widthIn(max = menuWidth)) { domainMenu() }
            Box(Modifier.widthIn(max = menuWidth)) { sourceMenu() }
        }
    } else {
        if (!selecting) ParkSearchInput(query, { query = it }, prefs.tr("搜索历史"), Modifier.pageSearchPadding())
        FlowRow(Modifier.padding(horizontal = ParkGap.page), horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
            domainMenu()
            sourceMenu()
        }
    }
    HorizontalDivider(Modifier.padding(horizontal=16.dp), color=MaterialTheme.colorScheme.outlineVariant)
    Column(Modifier.fillMaxSize()) {
        if (failed) TextButton(onClick = { reload++ }) { Text(prefs.tr("重试")) }
        else if (positions == null) PageLoading()
        else if (visible.isEmpty()) Text(prefs.tr(if (query.isBlank()) "暂无浏览记录" else "没有匹配的记录"), Modifier.padding(16.dp))
        val list = rememberLazyListState()
        if (visible.isNotEmpty()) BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val grid = prefs.historyGrid
            val columns = when {
                !grid -> 1
                prefs.gridColumns in 2..4 -> prefs.gridColumns
                else -> ((maxWidth - 16.dp * 2 + 10.dp) / (112.dp + 10.dp)).toInt().coerceAtLeast(1)
            }
            PreserveWorkAnchor(list, columns, visible.size, state = remember(list) { WorkAnchorState() })
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxSize(),
                contentPadding = if (grid) PaddingValues(16.dp) else PaddingValues(0.dp),
                verticalArrangement = Arrangement.spacedBy(if (grid) 10.dp else 0.dp),
            ) {
                if (grid) {
                    items((visible.size + columns - 1) / columns) { index ->
                        val start = index * columns
                        val group = visible.subList(start, minOf(start + columns, visible.size))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            for ((row, p) in group) key(id(p)) {
                                val action = if (selecting) Modifier.toggleable(id(p) in selectedIds, role = Role.Checkbox) { toggle(p) }
                                    else Modifier.combinedClickable(onClick = { read(row, p) },
                                        onLongClickLabel = prefs.tr("选择记录"), onLongClick = { toggle(p) })
                                Column(Modifier.weight(1f).then(action)) {
                                    Box {
                                        LibraryCover(store, row, prefs, Modifier.fillMaxWidth().aspectRatio(PORTRAIT_COVER_ASPECT))
                                        if (selecting) Checkbox(id(p) in selectedIds, null)
                                    }
                                    RemoteText(row.title, translating && row.source != "local", prefs, MaterialTheme.typography.bodyMedium)
                                    HistoryProgressLabel(row, p, prefs)
                                    Text(name(row.source), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                } else {
                    itemsIndexed(visible, key = { _, item -> id(item.second) }) { index, (row, p) ->
                        // 日期归入当日首个记录，列表与网格切换时作品序号保持一致。
                        val previous = visible.getOrNull(index - 1)?.second?.timeMs
                        val day = remember(dates, p.timeMs, previous) {
                            dates.format(Date(p.timeMs)).takeUnless { previous != null && it == dates.format(Date(previous)) }
                        }
                        if (day != null) {
                            Text(day, Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.labelLarge)
                        }
                        // Keep the row in place until the reader confirms. A remembered
                        // swipe callback must use the current progress after a refresh.
                        val currentPosition by rememberUpdatedState(p)
                        val swipe = rememberSwipeToDismissBoxState(confirmValueChange = { value ->
                            if (value == SwipeToDismissBoxValue.EndToStart && !saving && !selecting && confirming == null) {
                                clearing = false
                                saveFailed = false
                                confirming = listOf(currentPosition)
                            }
                            false
                        })
                        SwipeToDismissBox(swipe, backgroundContent = { Box(Modifier.fillMaxSize().padding(20.dp),contentAlignment = Alignment.CenterEnd) { Icon(painterResource(R.drawable.delete_action), null) } },
                            enableDismissFromStartToEnd = false, enableDismissFromEndToStart = !selecting && !saving) {
                            ListItem(headlineContent = { RemoteText(row.title,translating && row.source != "local",prefs,MaterialTheme.typography.bodyMedium) },
                                leadingContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (selecting) Checkbox(id(p) in selectedIds, null)
                                        val cover = Modifier.size(48.dp, 66.dp)
                                        if (row.media == "novel") CoverPlaceholder(row.media, null, cover)
                                        else LibraryCover(store, row, prefs, cover)
                                    }
                                }, supportingContent = {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        p.chapterTitle?.takeIf { it.isNotBlank() && !(row.source == "local" && row.chapters.size == 1) }?.let {
                                            Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        HistoryProgressLabel(row, p, prefs)
                                        Text(name(row.source) + " · " + times.format(Date(p.timeMs)),
                                            style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        if (p.pageCount > 0 && p.position == null) {
                                            val page = row.historyPage.coerceIn(0L, p.pageCount - 1) + 1
                                            LinearProgressIndicator(progress = { page.toFloat() / p.pageCount },
                                                modifier = Modifier.fillMaxWidth().height(3.dp).clearAndSetSemantics { },
                                                gapSize = 0.dp, drawStopIndicator = {})
                                        }
                                    }
                                }, trailingContent = {
                                    if (!selecting) IconButton(onClick = { read(row,p) }) { Icon(painterResource(R.drawable.play_action),prefs.tr("继续") + " · " + row.title) }
                                }, modifier = if (selecting) Modifier.toggleable(id(p) in selectedIds, role = Role.Checkbox) { toggle(p) }
                                    else Modifier.combinedClickable(onClick = { details(row) }, onLongClickLabel = prefs.tr("选择记录"), onLongClick = { toggle(p) }))
                        }
                    }
                }
            }
            if (!selecting) WorkScrollToTop(list, prefs, columns, visible.size, hideWhenIdle = !grid)
        }
        if (selecting) ParkButton(enabled = chosen.isNotEmpty() && !saving, onClick = { clearing = false; saveFailed = false; confirming = chosen },
            modifier = Modifier.fillMaxWidth().padding(horizontal = ParkGap.page, vertical = ParkGap.m)) { Text(if (chosen.size == 1) prefs.tr("移除记录") else prefs.tr("移除 {value0} 项", mapOf("value0" to chosen.size.toString()))) }
    }
    if (reviewChanges) AlertDialog(
        onDismissRequest = { reviewChanges = false },
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 16.dp),
        text = {
            Text(prefs.tr("历史记录已变化，本次未删除。请核对后重试。"),
                modifier = Modifier.verticalScroll(rememberScrollState()))
        },
        confirmButton = { TextButton(onClick = { reviewChanges = false }) { Text(prefs.tr("确定")) } }
    )
    confirming?.let { targets ->
        val label = if (site.isNotEmpty()) historySourceLabel(site, name(site)) else domainLabel
        AlertDialog(onDismissRequest = { if (!saving) confirming = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier.padding(horizontal = 16.dp),
            text = {
                // Scroll the heading and description together so long translations
                // cannot displace the cancel and confirm buttons in landscape.
                Column(Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                    Text(when {
                        clearing -> prefs.tr("清空历史记录？") + " · " + targets.size
                        targets.size == 1 -> prefs.tr("移除记录")
                        else -> prefs.tr("移除 {value0} 项？", mapOf("value0" to targets.size.toString()))
                    }, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface)
                    Text(if (clearing) prefs.tr("仅清空“{scope}”的浏览与阅读位置记录，章节已读状态保留。", mapOf("scope" to label))
                        else prefs.tr("从继续阅读与历史中移除，章节的已读状态会保留。"))
                    if (saveFailed) Text(prefs.tr("保存失败，请重试"), color = MaterialTheme.colorScheme.error)
                    if (!clearing || targets.size == 1) {
                        for (entry in targets.take(3)) {
                            HistoryRemovalItem(entry, byId[entry.source to entry.work]?.title, name(entry.source))
                        }
                        if (targets.size > 3) Text("…")
                    }
                }
            },
            confirmButton = { TextButton(enabled = !saving, onClick = { remove(targets) }) { Text(prefs.tr(if (saveFailed) "重试" else if (clearing) "清空" else "移除")) } },
            dismissButton = { TextButton(enabled = !saving, onClick = { confirming = null }) { Text(prefs.tr("取消")) } })
    }
}

private fun historySourceLabel(source: String, name: String?) =
    if (name.isNullOrBlank() || name == source) source else "$name ($source)"

@Composable
internal fun HistoryRemovalItem(entry: HistoryPosition, title: String?, site: String?) {
    Column {
        Text(historySourceLabel(entry.source, site) + " · " + entry.work,
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!title.isNullOrBlank() && title != entry.work) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun HistoryProgressLabel(row: LibraryWork, position: HistoryPosition, prefs: ReaderPreferences) {
    val seconds = position.position
    val text = when {
        seconds != null -> historyClock(seconds)
        position.pageCount > 0 -> row.historyPageLabel(position.pageCount, prefs)
        else -> return
    }
    val label = if (seconds != null) prefs.tr("播放进度 {seconds} 秒", mapOf("seconds" to seconds.toString()))
        else prefs.tr("阅读进度") + " · " + text
    Text(text, modifier = Modifier.clearAndSetSemantics { contentDescription = label },
        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
}

@Composable
private fun HistoryScopeMenu(label: String, active: Boolean, choices: List<Pair<String,String>>, change: (String)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ParkMenuChip(label, active, { expanded = true })
        DropdownMenu(expanded, onDismissRequest={expanded=false}) {
            choices.forEach { (key,name) -> DropdownMenuItem(text={Text(name)}, onClick={expanded=false;change(key)}) }
        }
    }
}
