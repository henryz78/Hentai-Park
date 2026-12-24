package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

private val punctuation = Regex("""[\s_\-:：/\\.,，。!?！？()（）\[\]【】]""")
private fun identity(text: String) = text.lowercase().replace(punctuation, "")

@Composable
internal fun RankingWorkInfo(
    store: ProgressStore,
    prefs: ReaderPreferences,
    board: RankingBoard,
    row: JSONObject,
    candidates: List<JSONObject>,
    preferred: String,
) {
    val context = LocalContext.current
    val reader = rememberSiteReader(prefs)
    val sites = remember(candidates, board.source) {
        candidates.sortedBy { if (it.optString("key") == board.source) 0 else 1 }
    }
    val pinned = preferred.takeIf { key -> sites.any { it.optString("key") == key } }
    var choice by rememberSaveable { mutableStateOf(pinned ?: sites.firstOrNull()?.getString("key")) }
    var translation by rememberSaveable { mutableStateOf(PageTranslation.Default) }
    val current = sites.find { it.getString("key") == choice }
    if (current == null) {
        DetailBarActions(title = prefs.tr("作品资料")) {}
        Box(Modifier.fillMaxSize()) {
            RankingEmptyState(title = prefs.tr("未找到作品资料"), icon = R.drawable.search_action)
        }
        return
    }
    val source = current.getString("key")
    val own = source == board.source
    val opensOwn = own && board.opensWork
    val metadata = !opensOwn && current.optBoolean("metadataDetail") && (own || current.optBoolean("metadataSearch"))
    val query = row.optString("keyword").trim().ifEmpty { row.optString("title") }
    var results by remember(source) { mutableStateOf<List<JSONObject>?>(null) }
    var failure by remember(source) { mutableStateOf<String?>(null) }
    var retry by remember(source) { mutableIntStateOf(0) }
    var selected by rememberSaveable(source) { mutableStateOf<String?>(null) }
    var automatic by rememberSaveable(source) { mutableStateOf(false) }
    LaunchedEffect(source, retry) {
        failure = null
        results = null
        if (own && (opensOwn || metadata)) {
            selected = if (opensOwn) row.optString("workId").ifBlank { row.getString("id") } else row.getString("id")
            automatic = true
            return@LaunchedEffect
        }
        try {
            val args = if (metadata) JSONArray().put(query).put(JSONObject().put("category", board.category))
            else JSONArray().put(JSONObject().put("keyword", query).put("page", 1))
            val raw = reader.read(context) { s, r ->
                s.browse(
                    source,
                    if (metadata) BrowseMethod.METADATA_SEARCH else BrowseMethod.SEARCH,
                    args.toString(),
                    r,
                )
            }
            val rows = if (metadata) JSONArray(raw).objects() else JSONObject(raw).optJSONArray("items").objects()
            results = rows
            val title = identity(row.optString("title"))
            val code = identity(query)
            val exact = rows.filter { item ->
                (title.isNotEmpty() && identity(item.optString("title")) == title) ||
                    (code.isNotEmpty() && (identity(item.optString("code")) == code || (!metadata && identity(item.optString("id")) == code)))
            }.singleOrNull()
            if (exact != null) {
                selected = exact.getString("id")
                automatic = true
            } else if (rows.isEmpty() && pinned == null) {
                sites.getOrNull(sites.indexOf(current) + 1)?.let { choice = it.getString("key") }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = sourceMessage(e)
        }
    }
    val id = selected
    BackHandler(id != null && !automatic) { selected = null }
    if (id != null) {
        val origin = if (own && metadata) {
            JSONObject().put("board", board.key).also {
                row.optString("url").takeIf(String::isNotBlank)?.let { url -> it.put("url", url) }
            }
        } else null
        key(source, id) {
            SiteBrowser(
                store = store,
                prefs = prefs,
                source = source,
                id = id,
                preview = results?.find { it.optString("id") == id },
                metadataView = metadata,
                metadataContext = origin,
            ) {}
        }
        return
    }
    TranslationPage(source) {
        val translated = translation.enabled(prefs)
        val tonal = rankingTonalFill()
        val colors = MaterialTheme.colorScheme
        DetailBarActions(title = prefs.tr("作品资料")) {
            PageTranslationAction(prefs, translation, icon = true) { translation = it }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = ParkGap.page, vertical = ParkGap.l),
            verticalArrangement = Arrangement.spacedBy(ParkGap.m),
        ) {
            item {
                RemoteText(
                    original = row.optString("title"),
                    active = translated,
                    prefs = prefs,
                    style = MaterialTheme.typography.titleLarge,
                    silentFailure = true,
                )
            }
            when {
                failure != null -> item {
                    SourceReadFailure(source, failure!!, prefs) { retry++ }
                }
                results == null -> item {
                    InlineLoading()
                }
                results!!.isEmpty() -> item {
                    RankingEmptyState(title = prefs.tr("未找到作品资料"), icon = R.drawable.search_action)
                }
                else -> {
                    item {
                        Text(prefs.tr("选择作品"), style = MaterialTheme.typography.titleMedium)
                    }
                    items(results!!) { item ->
                        ListItem(
                            headlineContent = {
                                RemoteText(item.optString("title"), translated, prefs, silentFailure = true)
                            },
                            supportingContent = {
                                val sub = item.optString("code").ifBlank { item.optString("id") }
                                if (sub.isNotBlank()) Text(sub)
                            },
                            trailingContent = { SettingChevron() },
                            modifier = Modifier.clickable {
                                selected = item.getString("id")
                                automatic = false
                            },
                        )
                    }
                }
            }
            if (pinned == null && (failure != null || results != null)) {
                items(sites.filter { it.getString("key") != source }) { site ->
                    Button(
                        onClick = { choice = site.getString("key") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = CircleShape,
                        elevation = null,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = tonal,
                            contentColor = colors.onSurface,
                        ),
                    ) {
                        Text(site.optString("name", site.getString("key")))
                    }
                }
            }
        }
    }
}
