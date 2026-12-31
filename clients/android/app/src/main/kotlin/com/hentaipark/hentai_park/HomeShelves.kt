package com.hentaipark.hentai_park

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

internal class HomeShelves {
    var catalog by mutableStateOf<List<JSONObject>?>(null)
    var failed by mutableStateOf(false)
    var revision by mutableIntStateOf(0)
    var refreshAfter = 0L
    val previews = mutableStateMapOf<String,HomeFeed>()
    var showBlocked by mutableStateOf(false)
    var translation by mutableStateOf(PageTranslation.Default)
}

internal fun JSONArray?.names(): List<String> = buildList {
    val values = this@names ?: return@buildList
    for (i in 0 until values.length()) when (val value = values.opt(i)) {
        is String -> add(value)
        is JSONObject -> add(value.optString("name"))
    }
}.filter(String::isNotBlank)

internal fun JSONObject.filterTags(): List<String> = buildList {
    for (key in listOf("tags", "tagGroups")) {
        val values = optJSONArray(key) ?: continue
        for (i in 0 until values.length()) when (val tag = values.opt(i)) {
            is String -> add(tag)
            is JSONObject -> {
                val namespace = tag.optString("namespace")
                val names = tag.optJSONArray("tags")?.names() ?: listOf(tag.optString("name"))
                for (name in names.filter(String::isNotBlank)) add(if (namespace.isEmpty()) name else "$namespace:$name")
            }
        }
    }
}.distinct()

internal fun JSONObject.filterAuthors(): List<String> = buildList {
    addAll(optJSONArray("authors").names())
    for (key in listOf("uploader", "author")) (opt(key) as? String)?.let(::add)
    for (group in optJSONArray("tagGroups").objects()) if (group.optString("namespace") in setOf("artist","author","group"))
        addAll(group.optJSONArray("tags").names())
}.filter(String::isNotBlank).distinct()

internal fun ContentFilter.matchItem(source: String, item: JSONObject): String? =
    workMatch(source,item.optString("id"),item.optString("title"),item.filterTags(),item.filterAuthors())

private data class FilteredShelf(val generation: Int, val count: Int, val visible: List<JSONObject>)

@Composable
private fun filteredShelf(session: HomeFeed, source: String, rules: String?, dates: LongRange?): State<FilteredShelf> {
    val result = remember(session, rules, dates) { mutableStateOf(FilteredShelf(-1, 0, emptyList())) }
    LaunchedEffect(session, rules, dates) {
        if (rules == null && dates == null) return@LaunchedEffect
        withContext(Dispatchers.Default) {
            rules?.let { ContentFilter(it) }.use { filter ->
                var last = FilteredShelf(-1, 0, emptyList())
                snapshotFlow { session.generation to session.items.toList() }.collect { (generation, items) ->
                    val before = last.takeIf { it.generation == generation && it.count <= items.size }
                    val added = items.subList(before?.count ?: 0, items.size).filter {
                        ensureActive()
                        filter?.matchItem(source, it) == null &&
                            (dates == null || it.workDay()?.let(dates::contains) == true)
                    }
                    last = FilteredShelf(generation, items.size, before?.visible.orEmpty() + added)
                    withContext(Dispatchers.Main.immediate) {
                        if (session.generation == generation) result.value = last
                    }
                }
            }
        }
    }
    return remember(session, rules, dates) {
        derivedStateOf {
            when {
                rules == null && dates == null -> FilteredShelf(session.generation, session.items.size, session.items.toList())
                result.value.generation == session.generation -> result.value
                else -> FilteredShelf(session.generation, 0, emptyList())
            }
        }
    }
}
@Composable
internal fun LoadHomeSites(home: HomeShelves, prefs: ReaderPreferences, active: Boolean) {
    val context = LocalContext.current
    LaunchedEffect(home, active, home.revision) {
        if (!active || home.catalog != null) return@LaunchedEffect
        home.failed = false
        try {
            val sites = sourceCall(context) { s,r -> JSONArray(s.discoverySources(r)).objects() }
            // A failed manifest yields only a key and unavailable, with no category to display.
            if (sites.isNotEmpty() && sites.all { it.optBoolean("unavailable") }) home.failed = true
            else home.catalog = sites
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            RuntimeJournal.sourceFailure(RuntimeJournal.Event.SourceManifest, e)
            home.failed = true
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
internal fun LazyListScope.homeShelves(home: HomeShelves, store: ProgressStore, prefs: ReaderPreferences,
                                      domain: String, active: Boolean, progress: WorkCardProgress, changed: () -> Unit,
                                      enter: (String) -> Unit, open: (String,JSONObject?) -> Unit,
                                      viewport: LazyListState, retryScope: kotlinx.coroutines.CoroutineScope,
                                      openDownloads: () -> Unit, inlineDomains: Boolean = false, directory: () -> Unit) {
    val catalog = home.catalog
    if (catalog == null) {
        if (home.failed) item { Failure("站点加载失败，请重试",prefs::tr) { home.revision++ } }
        else if (!prefs.dataSaver) {
            items(2, contentType = { "shelf-placeholder" }) {
                Spacer(Modifier.height(48.dp))
                ShelfPlaceholder(prefs, if (it == 0) 0.7f else 16f / 9f, true, viewport = viewport)
            }
        }
        return
    }
    val domains = if (domain.isEmpty()) prefs.homeDomains.filter { prefs.homeCategories.isEmpty() || it in prefs.homeCategories } else listOf(domain)
    val ordered = prefs.displayOrder.apply(catalog)
    val configurable = ordered.filter { it.optBoolean("feed") || it.optBoolean("subscription") }
        .groupBy { it.optString("category") }
    val grouped = ordered.filter { site ->
        !site.optBoolean("rankingOnly") && !site.optBoolean("metadata") && !site.optBoolean("reverseOnly") &&
            !site.optBoolean("unavailable") && (prefs.dataSaver || site.optBoolean("feed") || site.optBoolean("subscription"))
    }.groupBy { it.optString("category") }
    val errors = if (prefs.dataSaver) emptyList() else domains.flatMap { category ->
        val sites = grouped[category].orEmpty()
        if (domain.isNotEmpty() || category in prefs.expandedDomains) sites else sites.take(1)
    }.mapNotNull { site ->
        val id = site.getString("key")
        val feed = home.previews[id] ?: return@mapNotNull null
        val error = feed.error ?: return@mapNotNull null
        if (id in prefs.hiddenHomeSources || feed.items.isNotEmpty() ||
            error !in setOf("无法解析站点域名", "网络连接失败", ADDRESS_REJECTED_MESSAGE)) null else id to error
    }
    val outages = errors.groupBy({ it.second }, { it.first }).filterValues { it.size > 1 }
    val repeated = outages.values.flatten().toSet()
    for ((message, sources) in outages) item(key = "outage/$message") {
        val context = LocalContext.current
        val reader = rememberSiteReader(prefs)
        fun retry() {
            retryScope.launch {
                for (id in sources) home.previews[id]?.takeIf { it.error == message }?.load(context, id, true, reader, interactive = false) {}
            }
        }
        if (message == ADDRESS_REJECTED_MESSAGE) {
            Box(Modifier.pageGutter()) { AddressRejectedFailure(prefs, sources.size, ::retry) }
        } else Column(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page)) {
            var expanded by rememberSaveable { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = Role.Button) { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                Text(prefs.tr(message) + " · " + prefs.tr("站点") + " " + sources.size, Modifier.weight(1f))
                Text(prefs.tr(if (expanded) "收起" else "展开"), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary)
            }
            if (expanded) {
                Text(ordered.filter { it.optString("key") in sources }
                    .joinToString(" · ") { it.optString("name", it.optString("key")) },
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                TextButton(onClick = ::retry) { Text(prefs.tr("全部重试")) }
                TextButton(onClick = openDownloads) { Text(prefs.tr("查看下载")) }
            }
        }
    }
    var count = 0
    for (category in domains) {
        val sites = grouped[category].orEmpty()
        if (sites.isEmpty()) continue
        val expanded = category in prefs.expandedDomains
        val firstDomain = count == 0
        val heading: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth().padding(top = if (inlineDomains) 0.dp else if (firstDomain) ParkGap.xs else ParkGap.m)) {
                val title = prefs.tr(domainNames.getValue(category))
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = ParkGap.page, end = ParkGap.iconEdge),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier.weight(1f).heightIn(min = 48.dp)
                            .clickable(role = Role.Button, onClickLabel = prefs.tr("进入域")) { enter(category) }
                            .padding(vertical = ParkGap.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = title,
                            modifier = Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.width(ParkGap.xs))
                        Icon(painterResource(R.drawable.settings_next), null, Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val choices = configurable[category].orEmpty()
                    if (sites.size > 1 || choices.size > 1) {
                        CategoryMenu(home, prefs, category, title, choices, sites.size > 1, expanded)
                    }
                }
                if (!inlineDomains) HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                )
            }
        }
        if (domain.isEmpty() && !inlineDomains) item(key="domain/$category", contentType = "domain") { heading() }
        val visible = if (domain.isNotEmpty() || expanded) sites else sites.take(1)
        items(visible, key={ "site/"+it.getString("key") }, contentType = { "site" }) { site ->
            HomeShelf(home,store,prefs,site,active,progress,changed,open,site.getString("key") in repeated,viewport,
                if (inlineDomains && domain.isEmpty() && site === sites.first()) heading else null)
        }
        count += visible.size
    }
    if (count == 0) item {
        val enabled = ordered.any { site ->
            site.optString("category") in domains && !site.optBoolean("rankingOnly") &&
                !site.optBoolean("metadata") && !site.optBoolean("reverseOnly") && !site.optBoolean("unavailable")
        }
        LibraryEmptyState(prefs, R.drawable.nav_discovery,
            if (enabled) "暂时没有内容" else if (domain.isEmpty()) "还没有启用的站点" else "这个分类还没有启用的站点",
            if (enabled) "可切换分类，或通过站点入口浏览和搜索" else "在站点管理中启用或安装站点") {
            ParkButton(onClick = directory) { Text(prefs.tr(if (enabled) "站点" else "查看全部")) }
        }
    }
}

@Composable
private fun CategoryMenu(
    home: HomeShelves, prefs: ReaderPreferences, category: String, title: String,
    sites: List<JSONObject>, expandable: Boolean, expanded: Boolean,
) {
    var choosing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    val toggle = prefs.tr(if (expanded) "收起为仅显示首个站点" else "展开域内全部站点")
    Box {
        IconButton(onClick = { if (!saving) menu = true }) {
            Icon(painterResource(R.drawable.more_action), "$title · " + prefs.tr("更多"),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (expandable) DropdownMenuItem(text = { Text(toggle) }, onClick = {
                menu = false
                saving = true
                scope.launch {
                    try { prefs.toggleHomeSection(category, true) }
                    catch (_: StorageException) {
                        android.widget.Toast.makeText(context, prefs.tr("保存失败，请重试"), android.widget.Toast.LENGTH_SHORT).show()
                    } finally { saving = false }
                }
            })
            if (sites.size > 1) DropdownMenuItem(
                text = { Text(prefs.tr("选择展示站点")) },
                leadingIcon = { Icon(painterResource(R.drawable.tune), null) },
                onClick = { menu = false; failed = false; choosing = true },
            )
        }
    }
    if (!choosing) return
    AlertDialog(onDismissRequest={if(!saving) choosing=false}, title={Text(prefs.tr("选择展示站点"))}, text={
        Column {
            if (failed) Text(prefs.tr("保存失败，请重试"))
            LazyColumn {
                items(sites,key={it.getString("key")}) { site ->
                    val id = site.getString("key")
                    val current = site === sites.first()
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                        selected = current, role = Role.RadioButton,
                    ) {
                        if (saving) return@selectable
                        if (current) { choosing = false; return@selectable }
                        saving=true
                        scope.launch {
                            try {
                                val catalog = home.catalog.orEmpty()
                                val first = catalog.first { it.optString("category") == category }
                                sourceCall(context) { s, r -> s.movePlugin(id, first.getString("key"), false, r) }
                                prefs.displayOrder.clear()
                                // Keep other shelves and their loaded previews while changing the first site.
                                if (home.catalog === catalog && site !== first && site in catalog) {
                                    home.catalog = catalog.toMutableList().apply {
                                        remove(site)
                                        add(indexOf(first), site)
                                    }
                                }
                                choosing=false
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { failed=true }
                            finally { saving=false }
                        }
                    }.padding(vertical=8.dp), verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(current, onClick = null)
                        Text(site.optString("name",id),Modifier.padding(start=12.dp))
                    }
                }
            }
        }
    },confirmButton={TextButton(onClick={if (!saving) choosing=false}) { Text(prefs.tr("取消")) }})
}

@Composable
private fun ShelfToggle(prefs: ReaderPreferences, id: String, selected: Boolean, siteName: String) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val action = if (selected) "隐藏该站点的作品并停止自动加载" else "显示该站点的作品并自动加载"
    val run = {
        saving = true
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                prefs.toggleHomeSection(id, false)
                failed = false
                android.widget.Toast.makeText(context, prefs.tr(action), android.widget.Toast.LENGTH_SHORT).show()
            } catch (_: StorageException) {
                failed = true
            } finally {
                saving = false
            }
        }
        Unit
    }
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { if (!saving) menu = true }) {
            Icon(
                painterResource(if (selected) R.drawable.more_action else R.drawable.visibility_off),
                "$siteName · " + prefs.tr("更多"),
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(prefs.tr(action)) },
                leadingIcon = { Icon(painterResource(if (selected) R.drawable.visibility_off else R.drawable.visibility), null) },
                onClick = { menu = false; run() },
            )
        }
    }
    if (failed) Text(prefs.tr("保存失败，请重试"), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun HomeShelf(home: HomeShelves, store: ProgressStore, prefs: ReaderPreferences, site: JSONObject,
                      active: Boolean, progress: WorkCardProgress, changed: () -> Unit, open: (String,JSONObject?) -> Unit,
                      repeatedError: Boolean, viewport: LazyListState, domainHeading: (@Composable () -> Unit)?) {
    val id = site.getString("key")
    val name = site.optString("name", id)
    val visible = id !in prefs.hiddenHomeSources
    val arguments = remember(site, prefs.homePreferLatest) { site.entryArguments(prefs.homePreferLatest) }
    @Composable
    fun Header() {
        domainHeading?.invoke()
        Row(
            modifier = Modifier.fillMaxWidth().padding(end = ParkGap.iconEdge),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.width(ParkGap.page))
            Row(
                modifier = Modifier.weight(1f).clickable(role = Role.Button) { open(id, null) }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.clearAndSetSemantics {}) { SiteMark(id, site, prefs, 20.dp) }
                Text(
                    text = name,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(prefs.tr("进入"), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Icon(painterResource(R.drawable.settings_next), null, Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!prefs.dataSaver && arguments != null) ShelfToggle(prefs, id, visible, name)
        }
    }
    LaunchedEffect(visible) { if (!visible) home.previews.remove(id) }
    if (prefs.dataSaver || !visible || arguments == null) {
        Header()
        return
    }
    val context = LocalContext.current
    val feed = site.homeFeedSpec(prefs.homePreferLatest) ?: return
    val preset = prefs.filterPreset(JSONArray().put(id).put(feed.getString("key")).toString())
    val saved = remember(preset) { preset?.toString() }
    val session = remember(home, id, arguments, saved, home.revision) {
        home.previews[id]?.takeIf { it.defaults == arguments && it.preset == saved }
            ?: HomeFeed(arguments, store.takeUnless { prefs.incognito }, home.refreshAfter, feed, saved)
                .also { home.previews[id] = it }
    }
    val position = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val siteReader = rememberSiteReader(prefs)
    suspend fun load(retry: Boolean = false) {
        session.load(context, id, retry, siteReader) {
            // 实时首屏重排后，未滑动过的列表应从新首项开始，不能追随旧首项滚到尾部。
            if (!position.isScrollInProgress && !position.canScrollBackward) position.requestScrollToItem(0)
        }
    }
    val retry = { scope.launch { load(retry = true) }; Unit }
    val rules = prefs.filterJson.takeIf { !home.showBlocked && prefs.hasBlockRules }
    val dates = remember(preset) { preset?.filterDateRange() }
    val filtered by filteredShelf(session, id, rules, dates)
    val rows = filtered.visible
    val filtering = filtered.count != session.items.size
    LaunchedEffect(session, active, rules, dates, viewport) {
        if (!active) return@LaunchedEffect
        var previous: FilteredShelf? = null
        var hiddenBatches = 0
        snapshotFlow {
            if (session.loading || session.error != null || session.automaticPaused || !session.more ||
                viewport.layoutInfo.visibleItemsInfo.none { it.key == "site/$id" }) return@snapshotFlow null
            val batch = filtered
            if (batch.count != session.items.size) return@snapshotFlow null
            if (session.needsRefresh || batch.visible.isEmpty()) return@snapshotFlow batch

            // Wait for this batch to be measured. A short cached row may never receive a scroll event.
            val layout = position.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()
            batch.takeIf {
                layout.viewportSize.width > 0 && layout.totalItemsCount == batch.visible.size &&
                    last != null && last.index == batch.visible.lastIndex &&
                    last.offset + last.size - layout.viewportEndOffset < layout.viewportSize.width / 2
            }
        }.collect { batch ->
            if (batch == null) return@collect
            // Only bound consecutive batches hidden by local filters, never pages that grow the row.
            val before = previous
            hiddenBatches = if (before != null && batch.generation == before.generation &&
                batch.count > before.count && batch.visible.size == before.visible.size) hiddenBatches + 1 else 0
            if (hiddenBatches >= 4) {
                previous = null
                session.pauseAutomaticLoading()
            } else {
                previous = batch
                load()
            }
        }
    }
    var images by remember(session) { mutableStateOf<SourceImages?>(null) }
    val needsImages by remember(session) {
        derivedStateOf { session.items.any { it.optString("cover").startsWith("https://") } }
    }
    LaunchedEffect(session,active,needsImages) {
        if (!active || !needsImages) return@LaunchedEffect
        try {
            receiveHandle(context,{ s,r -> s.sourceImages(id,store,r) }) { images=it }
            awaitCancellation()
        } catch (e: CancellationException) { throw e }
        catch (_: SourceFailure) { images=null }
        finally { images?.close(); images=null }
    }
    val inlineRetry = rows.isEmpty() && repeatedError && session.error != null
    Header()
    if (inlineRetry) return
    if (rows.isEmpty()) {
        when {
            session.error == "这个站点需要登录后才能浏览" || session.error == ADDRESS_REJECTED_MESSAGE -> Column(Modifier.padding(horizontal = ParkGap.page)) {
                SourceReadFailure(id, requireNotNull(session.error), prefs, retry)
            }
            session.error != null -> Row(
                modifier = Modifier.fillMaxWidth().padding(start = 42.dp, end = ParkGap.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    prefs.tr(requireNotNull(session.error)),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = retry) { Text(prefs.tr("重试")) }
            }
            filtering || session.restoring || session.loading || (session.needsRefresh && !session.automaticPaused) -> WorkShelfSkeleton(site, prefs, viewport)
            else -> Failure("暂时没有内容", prefs::tr, retry)
        }
    } else {
        SiteWorkShelf(
            viewport = viewport,
            store = store, catalog = home.catalog.orEmpty(), progress = progress, changed = changed,
            openExisting = { source, work -> open(source, JSONObject().put("id", work)) },
            site = site,
            rows = rows,
            images = images,
            prefs = prefs,
            translated = home.translation.enabled(prefs),
            position = position,
            initialBatch = remember(session) { derivedStateOf { session.items.take(session.firstBatchSize) } }.value,
            tail = {
                if (session.loading || session.automaticPaused || session.error != null) item("tail/$id") {
                    Box(Modifier.width(104.dp).padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                        if (session.loading) CircularProgressIndicator(Modifier.size(24.dp))
                        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            session.error?.let { Text(prefs.tr(it), style = MaterialTheme.typography.bodySmall) }
                            ParkSecondaryButton(onClick = retry) {
                                Text(prefs.tr(if (session.error == null) "继续加载" else "重试"))
                            }
                        }
                    }
                }
            },
        ) { open(id, it) }
    }
}

@Composable
internal fun WorkShelfSkeleton(site: JSONObject, prefs: ReaderPreferences, viewport: LazyListState? = null) {
    val category = site.optString("category")
    val kind = site.optString("type")
    ShelfPlaceholder(prefs, coverFrameAspect(kind, category), category != "live", kind, viewport)
}

@Composable
private fun shelfColumns(width: Dp, fixed: Int, aspect: Float, kind: String, coverOnly: Boolean,
                         viewport: LazyListState?): Int {
    val window = LocalConfiguration.current
    val base = adaptiveGridColumns(width.value.toInt(), window.fontScale, fixed, aspect > 1f)
    if (viewport == null || fixed in 2..4 || window.screenHeightDp >= window.screenWidthDp) return base
    // Read only the viewport size. Scrolling the parent must not recompose every visible shelf.
    val heightPx by remember(viewport) { derivedStateOf { viewport.layoutInfo.viewportSize.height } }
    if (heightPx <= 0) return base
    val height = with(LocalDensity.current) { heightPx.toDp() }
    val scale = window.fontScale.coerceIn(1f, 1.5f)
    val caption = when {
        coverOnly -> 0.dp
        kind == "game" && height < 320.dp -> 74.dp
        kind == "game" -> 88.dp
        kind == "voice" || kind == "novel" -> 72.dp
        else -> 56.dp
    }
    // One site header plus row padding. Preserve a usable text width at large font sizes.
    val available = height - 52.dp - caption * scale
    val minWidth = when {
        aspect > 1f -> 144.dp
        aspect < 0.65f -> 76.dp
        kind == "novel" || kind == "game" -> 96.dp
        else -> 86.dp
    } * scale
    val span = width - ParkGap.page * 2 + ParkGap.s
    val needed = kotlin.math.ceil(span / ((available * aspect).coerceAtLeast(minWidth) + ParkGap.s)).toInt()
    val limit = (span / (minWidth + ParkGap.s)).toInt()
    return maxOf(base, minOf(needed, limit))
}

@Composable
private fun ShelfPlaceholder(prefs: ReaderPreferences, aspect: Float, showText: Boolean,
                             kind: String = "", viewport: LazyListState? = null) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        val columns = shelfColumns(maxWidth, prefs.gridColumns, aspect, kind, !showText || kind == "novel", viewport)
        val width = shelfWidth(maxWidth, columns)
        ShelfSkeletonRow(aspect, width, columns, showText)
    }
}

@Composable
internal fun workTileTitleStyle(width: Dp) =
    (if (width >= 136.dp) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall)
        .copy(fontFamily = FontFamily.Serif, fontWeight = FontWeight.Medium)

private fun shelfWidth(available: Dp, columns: Int): Dp =
    ((available - ParkGap.page * 2 - ParkGap.s * (columns - 1)) / columns).coerceAtLeast(48.dp)

@Composable
internal fun SiteWorkShelf(
    store: ProgressStore,
    catalog: List<JSONObject>,
    progress: WorkCardProgress,
    changed: () -> Unit,
    openExisting: (String, String) -> Unit,
    site: JSONObject,
    rows: List<JSONObject>,
    images: SourceImages?,
    prefs: ReaderPreferences,
    translated: Boolean,
    initialBatch: List<JSONObject> = rows,
    position: LazyListState = rememberLazyListState(),
    viewport: LazyListState? = null,
    tail: LazyListScope.() -> Unit = {},
    open: (JSONObject) -> Unit,
) {
    val kind = site.optString("type")
    val category = site.optString("category")
    val source = site.getString("key")
    val config = LocalConfiguration.current
    val tightCaption = viewport != null && config.screenHeightDp < 520 &&
        config.screenHeightDp < config.screenWidthDp && prefs.gridColumns == 0
    val shelfAspect = remember(initialBatch, kind) { siteGridAspect(initialBatch, kind) }
    val coverOnly = category == "live" || (kind == "novel" && !prefs.blurCovers &&
        initialBatch.all { it.optString("cover").isBlank() && !it.optBoolean("coverBlurred") })
    var selected by remember(source) { mutableStateOf<JSONObject?>(null) }
    selected?.let { row ->
        BrowseWorkActions(store, prefs, site, catalog, row, progress, { selected = null }, changed, openExisting, open)
    }
    val translatedActive = translated && category != "live"
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = shelfColumns(maxWidth, prefs.gridColumns, shelfAspect, kind, coverOnly, viewport)
        val width = shelfWidth(maxWidth, columns)
        val audioWidth = width.coerceIn(264.dp, 300.dp).coerceAtMost((maxWidth - ParkGap.page * 2).coerceAtLeast(48.dp))
        ShelfRow(
            state = position,
            modifier = Modifier.fillMaxWidth().pageGutter(),
            horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
            verticalAlignment = Alignment.Top,
        ) {
            items(rows, key = { it.getString("id") }) { row ->
                val compact = kind == "voice" && row.optString("cover").isBlank()
                val cardWidth = if (compact) audioWidth else width
                val origin = rememberCoverOrigin(source, row)
                Column(
                    modifier = Modifier
                        .width(cardWidth)
                        .combinedClickable(
                            onClick = { origin.capture(); open(row) },
                            onLongClick = { selected = row },
                        )
                        .padding(bottom = 4.dp),
                ) {
                    BrowseTileContent(
                        source, row, kind, category, images, prefs, shelfAspect, cardWidth, translatedActive,
                        origin, progress.isFavorite(source, row.getString("id")), compact = compact,
                        tightCaption = tightCaption,
                    )
                }
            }
            tail()
        }
    }
}
