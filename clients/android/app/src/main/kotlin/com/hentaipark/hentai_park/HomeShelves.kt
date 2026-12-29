package com.hentaipark.hentai_park

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

internal fun LazyListScope.homeShelves(home: HomeShelves, store: ProgressStore, prefs: ReaderPreferences,
                                      domain: String, active: Boolean, progress: WorkCardProgress, changed: () -> Unit,
                                      enter: (String) -> Unit, open: (String,JSONObject?) -> Unit,
                                      viewport: LazyListState, inlineDomains: Boolean = false, directory: () -> Unit) {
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
            error !in setOf("无法解析站点域名", "网络连接失败")) null else id to error
    }
    // Keep the shared explanation in the first affected row so it cannot scroll out
    // of view when a second request fails and the lazy list preserves its anchor.
    val repeated = errors.groupBy({ it.second }, { it.first }).values.flatMap { it.drop(1) }.toSet()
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
                    if (choices.isNotEmpty()) FeaturedSite(home, prefs, choices)
                    if (sites.size > 1) ShelfToggle(prefs, category, true, expanded)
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
            Button(onClick = directory) { Text(prefs.tr(if (enabled) "站点" else "查看全部")) }
        }
    }
}

@Composable
private fun FeaturedSite(home: HomeShelves, prefs: ReaderPreferences, sites: List<JSONObject>) {
    var choosing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    IconButton(onClick={choosing=true}) {
        Icon(
            painterResource(R.drawable.tune),
            prefs.tr("选择展示站点"),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (!choosing) return
    AlertDialog(onDismissRequest={if(!saving) choosing=false}, title={Text(prefs.tr("选择展示站点"))}, text={
        Column {
            if (failed) Text(prefs.tr("保存失败，请重试"))
            LazyColumn {
                items(sites,key={it.getString("key")}) { site ->
                    val id = site.getString("key")
                    Row(Modifier.fillMaxWidth().clickable(enabled=!saving) {
                        saving=true
                        scope.launch {
                            try {
                                val first = home.catalog.orEmpty().first { it.optString("category") == site.optString("category") }
                                sourceCall(context) { s,r -> s.movePlugin(id,first.getString("key"),false,r) }
                                prefs.displayOrder.clear()
                                home.catalog=null
                                home.revision++
                                choosing=false
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { failed=true }
                            finally { saving=false }
                        }
                    }.padding(vertical=8.dp), verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(site === sites.first(),onClick=null)
                        Text(site.optString("name",id),Modifier.padding(start=12.dp))
                    }
                }
            }
        }
    },confirmButton={TextButton(enabled=!saving,onClick={choosing=false}) { Text(prefs.tr("取消")) }})
}

@Composable
private fun ShelfToggle(prefs: ReaderPreferences, id: String, domain: Boolean, selected: Boolean,
                        siteName: String = "") {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val action = if (domain) {
        if (selected) "收起为仅显示首个站点" else "展开域内全部站点"
    } else if (selected) "隐藏该站点的作品并停止自动加载" else "显示该站点的作品并自动加载"
    val run = {
        saving = !domain
        val targetVisible = !selected
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                prefs.toggleHomeSection(id, domain)
                failed = false
                if (!domain) {
                    val toastText = prefs.tr(
                        if (targetVisible) "显示该站点的作品并自动加载"
                        else "隐藏该站点的作品并停止自动加载"
                    )
                    android.widget.Toast.makeText(context, toastText, android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (_: StorageException) {
                failed = true
            } finally {
                saving = false
            }
        }
        Unit
    }
    if (domain) {
        ParkTool(prefs.tr(if (selected) "收起" else "展开"), enabled = !saving, onClick = run)
    } else {
        IconButton(onClick = run, enabled = !saving) {
            Icon(
                painterResource(if (selected) R.drawable.visibility else R.drawable.visibility_off),
                "$siteName · ${prefs.tr(action)}",
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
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
    fun Header(retryInline: (() -> Unit)? = null) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(end = ParkGap.iconEdge),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (domainHeading != null) {
                Box(Modifier.weight(1f)) { domainHeading() }
                VerticalDivider(Modifier.height(24.dp))
            }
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
            if (retryInline != null) {
                TextButton(onClick = retryInline) { Text(prefs.tr("重试")) }
            }
            if (!prefs.dataSaver && arguments != null) ShelfToggle(prefs, id, false, visible, name)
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
    LaunchedEffect(session, active, rules) {
        if (!active) return@LaunchedEffect
        var fills = 0
        var first = -1
        var refreshRequested = false
        snapshotFlow {
            val layout = position.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()
            val shown = filtered.visible
            val nearEnd = (!session.deferredRefresh || shown.isEmpty() || position.canScrollBackward) &&
                filtered.count == session.items.size && (shown.isEmpty() || (last != null &&
                last.index >= shown.lastIndex && last.offset + last.size - layout.viewportEndOffset < layout.viewportSize.width / 2))
            // A whole page can be hidden by filters. Count raw progress so the
            // bounded fill below can still advance to the next visible page.
            Triple(position.firstVisibleItemIndex, filtered.count, nearEnd)
        }.collect { (index,_,nearEnd) ->
            if (index != first) { first=index; fills=0 }
            // Restore once. The session decides whether this snapshot needs a network refresh.
            if (!refreshRequested && session.needsRefresh && !session.loading) {
                refreshRequested = true
                load()
                return@collect
            }
            // 纵向滚动重新挂载首屏时不重新请求；横向到尾部再取得实时分页游标。
            if (nearEnd && fills < 3) { fills++; load() }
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
    Header(if (inlineRetry) retry else null)
    if (inlineRetry) return
    if (rows.isEmpty()) {
        when {
            session.error == "这个站点需要登录后才能浏览" -> Column(Modifier.padding(horizontal = ParkGap.page)) {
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
                if (session.more || session.error != null) item("tail/$id") {
                    Box(Modifier.width(104.dp).padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                        if (session.loading) CircularProgressIndicator(Modifier.size(24.dp))
                        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            session.error?.let { Text(prefs.tr(it), style = MaterialTheme.typography.bodySmall) }
                            OutlinedButton(onClick = retry) {
                                Text(prefs.tr(if (session.error == null) "加载更多" else "重试"))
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
