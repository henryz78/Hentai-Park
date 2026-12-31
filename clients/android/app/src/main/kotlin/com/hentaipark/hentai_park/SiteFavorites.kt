package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

@Composable
internal fun SiteFavorites(store: ProgressStore, prefs: ReaderPreferences, catalog: List<JSONObject>,
                           back: () -> Unit, open: (String, JSONObject) -> Unit) {
    val sites = catalog.filter { it.optBoolean("favorites") && it.optBoolean("enabled", true) }
    var selected by rememberSaveable { mutableStateOf("") }
    val current = sites.firstOrNull { it.optString("key") == selected }
    LaunchedEffect(current, sites.isNotEmpty()) {
        if (current == null && sites.isNotEmpty()) selected = ""
    }
    BackHandler { if (current == null) back() else selected = "" }
    Column(Modifier.fillMaxSize().padding(horizontal = ParkGap.page)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = back) { Text(prefs.tr("本地收藏")) }
            if (current != null) ParkSecondaryButton(onClick = { selected = "" }) {
                Text(current.optString("name", selected) + " · " + prefs.tr("切换站点"))
            }
        }
        if (current == null) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(prefs.tr(if (sites.isEmpty()) "暂无内容" else "选择站点"), style = MaterialTheme.typography.titleMedium)
                for (site in sites) TextButton(onClick = { selected = site.getString("key") }) {
                    Text(site.optString("name", site.getString("key")))
                }
            }
        }
        if (current != null) key(current.getString("key")) { FavoritePages(store, prefs, current, open) }
    }
}

@Composable
private fun FavoritePages(store: ProgressStore, prefs: ReaderPreferences, site: JSONObject,
                          open: (String, JSONObject) -> Unit) {
    val context = LocalContext.current
    val source = site.getString("key")
    val reader = rememberSiteReader(prefs)
    var folders by remember { mutableStateOf(emptyList<JSONObject>()) }
    var query by rememberSaveable { mutableStateOf("") }
    var folder by rememberSaveable { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    Row {
        OutlinedTextField(query, { query = it }, Modifier.weight(1f), singleLine = true,
            label = { Text(prefs.tr("搜索已加载的收藏")) })
        TextButton(onClick = { refresh++ }) { Text(prefs.tr("刷新")) }
    }
    if (folders.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ParkFilterChip(folder.isEmpty(), { folder = "" }, { Text(prefs.tr("全部收藏")) }, multi = false)
        for (group in folders) ParkFilterChip(folder == group.optString("id"), { folder = group.getString("id") },
            { Text(group.optString("name")) }, multi = false)
    }
    var images by remember { mutableStateOf<SourceImages?>(null) }
    LaunchedEffect(source) {
        try {
            receiveHandle(context, { s,r -> s.sourceImages(source,store,r) }) { images = it }
            awaitCancellation()
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: SourceFailure) { images = null }
        finally { images?.close() }
    }
    key(folder, refresh, prefs.filterJson) {
        var page by remember { mutableIntStateOf(1) }
        var retry by remember { mutableIntStateOf(0) }
        var rows by remember { mutableStateOf(emptyList<JSONObject>()) }
        var next by remember { mutableStateOf(false) }
        var cursor by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(true) }
        var error by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(page, retry) {
            busy = true
            error = null
            try {
                if (page == 1 && site.optBoolean("favoriteFolders")) {
                    val raw = reader.read(context) { s,r -> s.browse(source,BrowseMethod.FAVORITE_FOLDERS,"[]",r) }
                    ensureActive()
                    folders = JSONArray(raw).objects()
                    if (folder.isNotEmpty() && folders.none { it.optString("id") == folder }) {
                        folder = ""
                        return@LaunchedEffect
                    }
                }
                val options = JSONObject().put("page", page).put("cursor",cursor)
                if (folder.isNotEmpty()) options.put("folder",folder)
                val raw = reader.read(context) { s,r ->
                    s.browse(source,BrowseMethod.FAVORITES,JSONArray().put(options).toString(),r)
                }
                val result = JSONObject(raw)
                val added = result.getJSONArray("items").objects()
                val visible = if (!prefs.hasBlockRules) added else withContext(Dispatchers.Default) {
                    ContentFilter(prefs.filterJson).use { filter -> added.filter { filter.matchItem(source,it) == null } }
                }
                ensureActive()
                rows = (rows + visible).distinctBy { it.getString("id") }
                val token = (result.opt("cursor") as? String)?.takeIf(String::isNotBlank)
                next = result.optBoolean("hasNext") && (token == null || token != cursor)
                cursor = token
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { error = sourceMessage(e) }
            finally { busy = false }
        }
        val visible = remember(rows, query) { rows.filter { it.optString("title").contains(query.trim(), true) } }
        LazyVerticalGrid(if (!prefs.favoritesGrid) GridCells.Fixed(1) else if (prefs.gridColumns > 0)
            GridCells.Fixed(prefs.gridColumns) else GridCells.Adaptive(108.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(visible, key = { it.getString("id") }) { row ->
                BoxWithConstraints(Modifier.fillMaxWidth().clickable { open(source,row) }) {
                    if (prefs.favoritesGrid) BrowseTileContent(source,row,site.optString("type"),site.optString("category"),
                        images,prefs,0.7f,maxWidth,prefs.autoTranslate,rememberCoverOrigin(source,row),false)
                    else RankingResultRow(row,site,prefs,images,site.optString("category"),"work",
                        PageTranslation.Default,{ open(source,row) },null,rememberCoverOrigin(source,row))
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    if (busy) CircularProgressIndicator()
                    else if (error != null) SourceReadFailure(source,requireNotNull(error),prefs) { retry++ }
                    else {
                        if (visible.isEmpty()) Text(prefs.tr("暂无内容"))
                        if (next) TextButton(onClick = { if (!busy) { busy = true; page++ } }) { Text(prefs.tr("加载更多")) }
                    }
                }
            }
        }
    }
}
