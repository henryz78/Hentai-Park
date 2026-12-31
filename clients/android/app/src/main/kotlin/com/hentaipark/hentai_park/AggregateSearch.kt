package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

private data class SiteResults(
    val first: SearchFirstPage? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val needsConfirmation: Boolean = false,
)

private fun searchRank(row: JSONObject, words: List<String>): Int {
    val title = row.optString("title")
    val tags = row.filterTags()
    return when {
        words.any { row.optString("id").equals(it, true) || row.optString("workCode").equals(it, true) || title.equals(it, true) } -> 0
        words.any { word -> title.contains(word, true) || tags.any { it.contains(word, true) } } -> 1
        else -> 2
    }
}

private class ConfirmationNeeded : Exception()

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AggregateSearch(
    store: ProgressStore, prefs: ReaderPreferences, available: List<JSONObject>, initialKeyword: String = "",
    searchLabel: String = "搜索", initialDomain: String = "", referenceSites: List<JSONObject> = available,
    initialDimension: String = "all", initialMedia: String = "all",
) {
    val context = LocalContext.current
    var domain by rememberSaveable { mutableStateOf(initialDomain) }
    var dimension by rememberSaveable { mutableStateOf(initialDimension) }
    var media by rememberSaveable { mutableStateOf(initialMedia) }
    // The storage contract accepts ["all"] or ["domain", id]; a temporary
    // media/dimension refinement must not orphan existing search history.
    val bucket = remember(domain) { if (domain.isEmpty()) listOf("all") else listOf("domain", domain) }
    val showModeSwitch = remember(referenceSites) {
        referenceSites.any { it.optBoolean("metadata") || (it.optBoolean("rankingOnly") && it.optBoolean("metadataDetail")) }
    }
    var metadataMode by rememberSaveable { mutableStateOf(false) }
    val scopedDomains = remember(prefs.domainOrder, dimension, media, metadataMode) {
        searchScopeDomains(prefs.domainOrder, dimension, if (metadataMode) "all" else media)
    }
    val browseableMetadata = remember(referenceSites, domain, scopedDomains) {
        referenceSites.filter { site ->
            if (domain.isNotEmpty()) site.hasMetadataFor(domain)
            else site.optBoolean("metadata") && scopedDomains.any { site.hasMetadataFor(it) }
        }
    }
    val sites = remember(metadataMode, browseableMetadata, available, domain, scopedDomains) {
        if (metadataMode) {
            browseableMetadata.filter { !it.optBoolean("rankingOnly") && it.optBoolean("search") }
        } else {
            available.filter { site ->
                if (site.optBoolean("metadata")) {
                    if (domain.isEmpty()) scopedDomains.any { site.hasMetadataFor(it) }
                    else domain in scopedDomains && site.hasMetadataFor(domain)
                } else {
                    val category = site.optString("category")
                    category in scopedDomains && (domain.isEmpty() || category == domain)
                }
            }
        }
    }
    var showBlocked by rememberSaveable { mutableStateOf(false) }
    var hidePreviews by rememberSaveable { mutableStateOf(false) }
    val siteReader = rememberSiteReader(prefs)
    val scope=rememberCoroutineScope()
    var input by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(initialKeyword)) }
    var term by rememberSaveable{mutableStateOf(initialKeyword)}
    var expandFilters by rememberSaveable { mutableStateOf(false) }
    val compactResults = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 480 ||
        androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
    var keywords by rememberSaveable { mutableStateOf(arrayListOf(initialKeyword)) }
    var targets by rememberSaveable{mutableStateOf(if(initialKeyword.isBlank())emptyList() else sites.map{it.getString("key")}.filter{it !in prefs.aggregateExcluded})}
    var revision by rememberSaveable{mutableIntStateOf(0)}
    var settings by rememberSaveable{mutableStateOf(false)}
    var selectedSource by rememberSaveable{mutableStateOf<String?>(null)}
    var selectedId by rememberSaveable{mutableStateOf<String?>(null)}
    var fromGroup by rememberSaveable { mutableStateOf(false) }
    var siteQuery by rememberSaveable { mutableStateOf<String?>(null) }
    var preview by remember{mutableStateOf<JSONObject?>(null)}
    val active=remember(revision){targets.associateWith { mutableStateOf<SiteResults?>(null) }}
    val concurrent=remember{Semaphore(4)}
    val filter=remember(prefs.filterJson){if (prefs.hasBlockRules) prefs.contentFilter() else null}
    DisposableEffect(filter){onDispose{filter?.close()}}
    var saveError by remember{mutableStateOf(false)}
    val list=androidx.compose.foundation.lazy.rememberLazyListState()
    val serial=remember { Mutex() }
    var history by remember(bucket) { mutableStateOf<List<String>>(emptyList()) }
    val currentBucket by rememberUpdatedState(bucket)
    suspend fun historyChange(edit: KeywordHistoryEdit) {
        val selected=bucket
        serial.withLock {
            try {
                val result=withContext(Dispatchers.IO) { store.keywordHistory(selected,edit) }
                if (selected==currentBucket) history=result
            } catch(cancel:CancellationException) { throw cancel }
            catch(_:StorageException) { saveError=true }
        }
    }
    LaunchedEffect(bucket) { historyChange(KeywordHistoryEdit.Read) }
    val declared = remember(referenceSites, scopedDomains) {
        JSONArray(referenceSites.filter { it.optString("category") in scopedDomains }).toString()
    }
    var refs by remember(declared,input.text,domain){mutableStateOf<List<WorkReference>>(emptyList())}
    LaunchedEffect(declared,input.text,domain){
        if(input.text.isNotBlank()) refs=withContext(Dispatchers.Default){searchWorkRefs(declared,input.text,domain,false)}
    }
    fun openRef(ref:WorkReference){
        fromGroup=false;siteQuery=null;preview=null;selectedSource=ref.source;selectedId=ref.id
    }
    fun submit(terms: List<String> = listOf(input.text.trim()), record: Boolean=true){
        if (terms.isEmpty() || terms.first().isBlank()) return
        if (record && !prefs.incognito) scope.launch { historyChange(KeywordHistoryEdit.Remember(terms.first())) }
        expandFilters = false
        list.requestScrollToItem(0)
        keywords=ArrayList(terms)
        term=terms.first()
        if(terms.size==1 && referenceSites.isNotEmpty()) {
            val recognized=searchWorkRefs(declared,terms.first(),domain,true)
            if(recognized.isNotEmpty()){
                term="";targets=emptyList();revision++
                recognized.singleOrNull()?.let(::openRef)
                return
            }
        }
        targets=sites.map{it.getString("key")}.filter{it !in prefs.aggregateExcluded}
        revision++
    }
    suspend fun load(key:String, allowInteractive: Boolean = false){
        val result=active[key] ?: return
        val old=result.value ?: SiteResults()
        if(old.busy || old.first != null)return
        val epoch=revision
        result.value=old.copy(busy=true,error=null,needsConfirmation=false)
        try{
            val original = keywords.toList()
            val lang = sites.firstOrNull { it.optString("key") == key }?.optString("language").orEmpty()
            val terms = if (prefs.autoTranslateSearch && !prefs.incognito && !metadataMode && original.size == 1 && lang.isNotBlank()) {
                concurrent.withPermit {
                    try { sourceCall(context) { service, r -> service.searchTerms(original.first(), lang, r) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { original }
                }
            } else original
            if (epoch != revision) return
            val paging = KeywordPages(terms)
            val doc=paging.next { word, page, cursor ->
                val options=JSONObject().put("keyword",word).put("page",page).put("cursor",cursor)
                    .put("filters",JSONObject()).put("common",JSONObject())
                concurrent.withPermit {
                    val args = JSONArray().put(options).toString()
                    val body = if (allowInteractive) {
                        siteReader.read(context) { service, r ->
                            service.browse(key, BrowseMethod.SEARCH, args, r)
                        }
                    } else {
                        sourceCall(context) { service, r ->
                            val response = service.browse(key, BrowseMethod.SEARCH, args, r)
                            if (response.confirmation != null) {
                                response.confirmation?.close()
                                throw ConfirmationNeeded()
                            }
                            requireNotNull(response.content)
                        }
                    }
                    withContext(Dispatchers.Default) { JSONObject(body) }
                }
            }
            if(epoch!=revision)return
            result.value=SiteResults(first=SearchFirstPage(terms,doc,paging))
        }catch(e:CancellationException){throw e}
        catch(_:ConfirmationNeeded){if(epoch==revision){
            result.value=old.copy(busy=false,error="需要确认访问",needsConfirmation=true)
        }}
        catch(e:Exception){if(epoch==revision){
            RuntimeJournal.sourceFailure(RuntimeJournal.Event.SourceSearch,e)
            result.value=old.copy(error=sourceMessage(e))
        }}
    }
    // 切换检索词同时取消所有分页和首屏请求。状态只归属于提交时选中的站点。
    val searches=remember(revision){CoroutineScope(scope.coroutineContext+SupervisorJob(scope.coroutineContext[Job]))}
    DisposableEffect(searches){onDispose{searches.cancel()}}
    LaunchedEffect(revision){if(term.isNotBlank())for(key in targets)searches.launch{load(key)}}
    BackHandler(selectedSource!=null){
        if (siteQuery != null && selectedId != null) { selectedId=null;preview=null }
        else { selectedSource=null;selectedId=null;siteQuery=null;fromGroup=false;preview=null }
    }
    val source=selectedSource
    if(source!=null){key(source){SiteBrowser(store,prefs,source,selectedId,preview,initialSearch=siteQuery.orEmpty(),initialResults=if(fromGroup) active[source]?.value?.first else null,initialShowBlocked=fromGroup && showBlocked,initialHidePreviews=fromGroup && hidePreviews){preview=it;selectedId=it.optString("id")}};return}
    var historyRevision by remember { mutableIntStateOf(0) }
    val undoRevision = workUndoRevision()
    var translation by rememberSaveable { mutableStateOf(PageTranslation.Default) }
    val suggestions = remember(metadataMode, sites, prefs.aggregateExcluded) {
        if (metadataMode) emptyList() else sites
            .filter { it.optBoolean("searchSuggestions") && it.getString("key") !in prefs.aggregateExcluded }
            .map { SuggestionSite(it.getString("key"), it.optString("name", it.getString("key"))) }
    }
    val searchPlaceholder = when {
        metadataMode -> prefs.tr(if (domain == "jav") "搜索番号、作品名或演员" else "搜索作品名、标签或作者")
        searchLabel != "搜索" -> prefs.tr(searchLabel)
        domain.isEmpty() -> prefs.tr("作品、标签、链接或车号")
        else -> prefs.tr("在{category}中搜索", mapOf("category" to prefs.tr(domainNames.getValue(domain))))
    }
    fun clearResults() {
        term = ""
        keywords = arrayListOf()
        targets = emptyList()
        revision++
    }
    fun reconcileScope(preferMedia: Boolean = false) {
        fun choices() = searchScopeDomains(prefs.domainOrder, dimension, if (metadataMode) "all" else media)
        var compatible = choices()
        if (compatible.isEmpty()) {
            // For example, novels only exist in the 3D group. Keep the user's
            // latest choice rather than leaving an empty category dropdown.
            if (preferMedia) dimension = "all" else media = "all"
            compatible = choices()
        }
        if (domain !in compatible) domain = ""
    }
    // Filter and rank once per response. A hidden match must not move its shelf up.
    val shelves = sites.mapNotNull { site ->
        val id = site.getString("key")
        val state = active[id]?.value
        if (id !in active) return@mapNotNull null
        key(id) {
            remember(state, filter, showBlocked, hidePreviews) {
                val first = state?.first
                val ranked = first?.document?.optJSONArray("items").objects()
                    .filter { (showBlocked || filter?.matchItem(id,it)==null) && (!hidePreviews || !it.onlyPreviews()) }
                    .map { it to searchRank(it, first?.terms.orEmpty()) }
                    .sortedBy { it.second }
                val priority = ranked.firstOrNull()?.second ?: when {
                    state == null || state.busy -> 3
                    first != null -> 4
                    else -> 5
                }
                Triple(site, ranked.map { it.first }, priority)
            }
        }
    }.sortedBy { it.third }
    LazyColumn(state=list, contentPadding = PaddingValues(bottom = 16.dp)){
        item(key = "search-controls") {
            val foldFilters = compactResults && term.isNotBlank()
            if (showModeSwitch && !compactSearchIme() && (!foldFilters || expandFilters)) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ParkGap.page, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ParkTab(
                        label = prefs.tr("搜索作品"),
                        selected = !metadataMode,
                        onClick = {
                            if (metadataMode) {
                                metadataMode = false
                                reconcileScope()
                                clearResults()
                            }
                        },
                    )
                    ParkTab(
                        label = prefs.tr("作品资料"),
                        selected = metadataMode,
                        onClick = {
                            if (!metadataMode) {
                                metadataMode = true
                                clearResults()
                            }
                        },
                    )
                }
            }
            SearchField(
                value = input,
                change = { next ->
                    input = next
                    if (next.composition == null && next.text.isEmpty() && term.isNotEmpty()) clearResults()
                },
                sites = suggestions,
                prefs = prefs,
                showSource = !metadataMode,
                reader = siteReader,
                label = searchLabel,
                translatedHint = searchPlaceholder,
                multilingualSearch = if (metadataMode) null else { words -> submit(words) },
            ) { keyword, site ->
                if (site == null) submit(listOf(keyword))
                else { siteQuery=keyword;selectedSource=site;selectedId=null;preview=null }
            }
            if (term.isBlank() && sites.isNotEmpty()) {
                val included = sites.count { it.optString("key") !in prefs.aggregateExcluded }
                val scopeLabel = if (included == 0) prefs.tr("没有可参与本次聚合搜索的站点，请重新选择范围。")
                    else prefs.tr("搜索词可能发送至 {count} 个站点", mapOf("count" to included.toString()))
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable(role = Role.Button, onClickLabel = prefs.tr("参与搜索的站点")) { settings = true }
                    .padding(horizontal = ParkGap.page, vertical = ParkGap.s),
                    horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.tune), null, Modifier.size(18.dp))
                    Column(Modifier.weight(1f)) {
                        Text(scopeLabel, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        if (prefs.onlineSearchSuggestions && !prefs.incognito && suggestions.isNotEmpty()) {
                            Text(prefs.tr("输入时，{count} 个站点可能接收搜索词以提供建议",
                                mapOf("count" to suggestions.size.toString())), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            if (foldFilters) {
                TextButton(onClick = { expandFilters = !expandFilters }, modifier = Modifier.padding(horizontal = ParkGap.s)) {
                    Text(prefs.tr("筛选") + " · " + prefs.tr(if (expandFilters) "收起" else "展开") + " · " + targets.size)
                }
            }
            if (!foldFilters || expandFilters) FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ParkGap.page, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SearchDimensionChoice(prefs, dimension) { next ->
                    if (dimension != next) {
                        dimension = next
                        reconcileScope()
                        clearResults()
                    }
                }
                if (!metadataMode) SearchMediaChoice(prefs, media) { next ->
                    if (media != next) {
                        media = next
                        reconcileScope(preferMedia = true)
                        clearResults()
                    }
                }
                SearchDomainChoice(prefs, domain, scopedDomains) { next ->
                    if (domain != next) {
                        domain = next
                        clearResults()
                    }
                }
                if (!metadataMode) {
                    SearchVisibilityOptions(prefs, showBlocked, hidePreviews, { showBlocked = it }, { hidePreviews = it })
                    if (term.isNotBlank()) PageTranslationAction(prefs, translation, icon = false) { translation = it }
                }
                if (term.isNotBlank()) {
                    ParkTool(prefs.tr("站点") + " · " + targets.size + "/" + sites.size, R.drawable.tune, sites.isNotEmpty()) { settings = true }
                }
                if (term.isNotBlank() && input.text.trim() != term) {
                    Text(prefs.tr("搜索") + " · " + term, style = MaterialTheme.typography.bodySmall)
                }
            }
            HorizontalDivider(Modifier.padding(horizontal = ParkGap.page), color = MaterialTheme.colorScheme.outlineVariant)
            if(saveError)Text(prefs.tr("保存失败，请重试"))
        }
        if(!metadataMode && refs.isNotEmpty()) item {
            Text(prefs.tr("直达作品"),Modifier.padding(horizontal=16.dp, vertical = 4.dp),style=MaterialTheme.typography.titleMedium,fontFamily=FontFamily.Serif)
            FlowRow(Modifier.padding(horizontal=16.dp), horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                for(ref in refs) AssistChip(onClick={openRef(ref)},label={
                    Text((referenceSites.firstOrNull{it.optString("key")==ref.source}?.optString("name") ?: ref.source)+"  "+ref.id)
                })
            }
        }
        if(term.isBlank() && !prefs.incognito && history.isNotEmpty()) {
            item {
                Row(Modifier.fillMaxWidth().padding(start=16.dp, end=8.dp, top=4.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(prefs.tr("最近搜索"),Modifier.weight(1f),style=MaterialTheme.typography.titleSmall,fontWeight=FontWeight.SemiBold)
                    TextButton(onClick={ scope.launch { historyChange(KeywordHistoryEdit.Clear) } }) { Text(prefs.tr("清空")) }
                }
            }
            items(history,key={ "history:"+it }) { word ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { input = TextFieldValue(word); submit(listOf(word)) }
                        .padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painterResource(R.drawable.search_action),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = word,
                        modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    IconButton(onClick={ scope.launch { historyChange(KeywordHistoryEdit.Remove(word)) } }) {
                        Icon(painterResource(R.drawable.delete_action),prefs.tr("删除 {value0}",mapOf("value0" to word)))
                    }
                }
            }
        }
        if (metadataMode && term.isBlank()) {
            if (browseableMetadata.isEmpty()) {
                item {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(prefs.tr("没有启用的资料插件"), style = MaterialTheme.typography.titleSmall)
                        Text(prefs.tr("在站点管理中启用或安装资料插件"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else {
                item {
                    Text(
                        prefs.tr("作品资料"),
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                items(browseableMetadata, key = { "meta:" + it.getString("key") }) { site ->
                    val key = site.getString("key")
                    ListItem(
                        leadingContent = { SiteMark(key, site, prefs, 24.dp) },
                        headlineContent = { Text(site.optString("name", key)) },
                        modifier = Modifier.clickable { selectedSource = key; selectedId = null; preview = null },
                    )
                }
            }
        }
        if (term.isNotBlank() && targets.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(ParkGap.page)) {
                Text(prefs.tr(when {
                    sites.isNotEmpty() -> "没有可参与本次聚合搜索的站点，请重新选择范围。"
                    referenceSites.isEmpty() -> "还没有启用的站点"
                    else -> "这个范围没有可搜索的站点"
                }))
                if (sites.isNotEmpty()) TextButton(onClick = { settings = true }) { Text(prefs.tr("参与搜索的站点")) }
            }
        }
        val sharedFailures = active.keys.groupBy { active[it]?.value?.error }
            .filter { (reason, keys) -> keys.size > 1 && reason in setOf("无法解析站点域名", "网络连接失败") }
        if (term.isNotBlank()) for((site,rows) in shelves){
            val key=site.getString("key")
            val result=active[key] ?: continue
            item(key=key) {
                val state=result.value ?: SiteResults(busy=true)
                val group = sharedFailures[state.error]
                if (group?.first() == key) {
                    val details: @Composable () -> Unit = {
                        Text(prefs.tr("{count} 个站点搜索失败", mapOf("count" to group.size.toString())),
                            style = MaterialTheme.typography.titleSmall)
                        Text(prefs.tr(requireNotNull(state.error)), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val retry: @Composable () -> Unit = {
                        ParkSecondaryButton(onClick = {
                            group.forEach { failed -> searches.launch { load(failed) } }
                        }) { Text(prefs.tr("全部重试")) }
                    }
                    val padding = Modifier.fillMaxWidth().padding(horizontal = ParkGap.page, vertical = ParkGap.s)
                    if (androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f) {
                        Column(padding, verticalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
                            details()
                            retry()
                        }
                    } else {
                        Row(padding, verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                            Column(Modifier.weight(1f)) { details() }
                            retry()
                        }
                    }
                }
                val document = state.first?.document
                val loaded = remember(document) { document?.optJSONArray("items").objects() }
                val hidden = loaded.size - rows.size
                Row(
                    modifier = Modifier.fillMaxWidth().padding(
                        start = ParkGap.page, end = ParkGap.s, top = if (group == null) 6.dp else 0.dp,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SiteMark(key, site, prefs, 22.dp)
                    Text(
                        text = site.optString("name", key),
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (document != null && loaded.isNotEmpty()) {
                        val total = document.optLong("total", -1L).takeIf { it >= loaded.size }
                        val exact = total != null || !document.optBoolean("hasNext") && state.first.terms.size == 1
                        Text(prefs.tr(if (exact) "共 {count} 部" else "已加载 {count} 部",
                            mapOf("count" to (total ?: loaded.size).toString())),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (group != null) {
                        TextButton(
                            onClick = { searches.launch { load(key) } },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(prefs.tr("重试")) }
                    }
                    TextButton(
                        onClick = { fromGroup = true; siteQuery = term; selectedId = null; selectedSource = key },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(prefs.tr("全部"), color = if (group == null) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                when {
                    state.busy -> WorkShelfSkeleton(site, prefs)
                    state.needsConfirmation -> Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(prefs.tr("需要确认访问"), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { searches.launch { load(key, allowInteractive = true) } }) {
                            Text(prefs.tr("去确认"))
                        }
                    }
                    group != null -> HorizontalDivider(
                        modifier = Modifier.padding(start = 46.dp, end = ParkGap.page),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                    )
                    state.error != null -> SourceReadFailure(key, state.error, prefs) { searches.launch { load(key) } }
                    state.first != null -> {
                        if (hidden > 0) Text(prefs.tr("已隐藏 {count} 部", mapOf("count" to hidden.toString())),
                            Modifier.padding(horizontal = ParkGap.page), style = MaterialTheme.typography.bodySmall)
                        if (loaded.isEmpty()) Text(prefs.tr("没有找到相关作品"),Modifier.padding(horizontal=16.dp))
                        if (rows.isNotEmpty()) {
                            val progress = rememberWorkCardProgress(store, prefs, historyRevision + undoRevision, key, rows)
                            var images by remember { mutableStateOf<SourceImages?>(null) }
                            LaunchedEffect(key,store,state.first,rows) {
                                if (rows.any { it.optString("cover").startsWith("https://") }) {
                                    try {
                                        receiveHandle(context,{ service,request -> service.sourceImages(key,store,request) }) { images=it }
                                        awaitCancellation()
                                    } catch(e:CancellationException){throw e}
                                    catch(_:SourceFailure){ /* 仍可从作品标题打开详情。 */ }
                                    finally {images?.close();images=null}
                                }
                            }
                            SiteWorkShelf(
                                store = store, catalog = referenceSites, progress = progress, changed = { historyRevision++ },
                                openExisting = { target, id -> preview = null; selectedId = id; selectedSource = target },
                                site = site,
                                rows = rows,
                                images = images,
                                prefs = prefs,
                                translated = translation.enabled(prefs),
                            ) { row ->
                                preview=row;selectedId=row.getString("id");selectedSource=key
                            }
                        }
                    }
                }
            }
        }
    }
    if (settings) SearchSiteDialog(prefs, sites, { settings = false }) {
        settings = false
        if (term.isNotBlank()) submit(keywords, record = false)
    }
}

@Composable
internal fun SearchSiteDialog(prefs: ReaderPreferences, sites: List<JSONObject>, close: () -> Unit, saved: () -> Unit) {
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(prefs.aggregateExcluded) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!saving) close() },
        title = { Text(prefs.tr("参与搜索的站点")) },
        text = {
            LazyColumn {
                if (failed) item { Text(prefs.tr("保存失败，请重试"), color = MaterialTheme.colorScheme.error) }
                if (sites.isEmpty()) item { Text(prefs.tr("这个范围没有可搜索的站点")) }
                items(sites) { site ->
                    val key = site.getString("key")
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(key !in draft, enabled = !saving, role = Role.Checkbox) {
                        draft = if (key in draft) draft - key else draft + key
                    }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(key !in draft, null)
                        Text(site.optString("name", key), Modifier.padding(8.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !saving && sites.isNotEmpty(), onClick = {
                saving = true
                scope.launch {
                    try { prefs.aggregateScope(draft); saved() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed = true }
                    finally { saving = false }
                }
            }) { Text(prefs.tr("应用")) }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = close) { Text(prefs.tr("取消")) } },
    )
}
