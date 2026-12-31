package com.hentaipark.hentai_park

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else List(length()) { optJSONObject(it) }.filterNotNull()

internal val domainNames = mapOf("feed" to "吃瓜", "gallery" to "三次元美图", "illustration" to "二次元美图",
    "doujin" to "本子", "anime" to "里番", "jav" to "JAV", "adult" to "成人视频", "shortvideo" to "短视频",
    "aiDrama" to "AI短剧", "recording" to "录播", "live" to "直播", "asmr" to "音声", "novel" to "小说",
    "tavern" to "酒馆", "onlineGame" to "在线游戏", "game" to "游戏资源", "other" to "创作社区")

internal fun JSONObject.isOrdinarySite(): Boolean =
    !optBoolean("rankingOnly") && !optBoolean("metadata") && !optBoolean("reverseOnly") && (optBoolean("feed") || optBoolean("search") || optBoolean("unavailable"))

internal fun JSONObject.hasMetadataFor(domain: String): Boolean {
    if (!optBoolean("metadata") && !(optBoolean("rankingOnly") && optBoolean("metadataDetail"))) return false
    if (optString("category") == domain) return true
    val categories = optJSONArray("rankingCategories") ?: return false
    return (0 until categories.length()).any { categories.optString(it) == domain }
}

internal const val ADDRESS_REJECTED_MESSAGE = "解析地址被安全策略拒绝，请检查 DNS 或代理"

internal fun sourceMessage(e: Exception) = when (e) {
    is SourceFailure.ConfirmationRequired -> "站点需要在浏览器中确认后访问"
    is SourceFailure.FirewallBlocked -> "站点拒绝了当前网络的访问，请更换网络或代理后重试"
    is SourceFailure.AddressRejected -> ADDRESS_REJECTED_MESSAGE
    is SourceFailure.Proxy -> "代理连接失败，请检查代理设置"
    is SourceFailure.AccessDenied -> "访问受限，请在原站检查权限"
    is SourceFailure.NotFound -> "内容不存在或已被删除"
    is SourceFailure.Unsupported -> "不支持此操作"
    is SourceFailure.Timeout, is SourceFailure.ReceiveTimeout -> "请求超时"
    is SourceFailure.Network, is SourceFailure.Connection -> "网络连接失败"
    is SourceFailure.Dns -> "无法解析站点域名"
    is SourceFailure.Limit -> "响应大小超出限制"
    is SourceFailure.Parse -> "站点返回了无效结果"
    is SourceFailure.Configuration -> "请求参数无效"
    is SourceFailure.LoginRequired -> "这个站点需要登录后才能浏览"
    is ManualReadDismissed -> if (e.reviewed) "请核对原站操作结果" else "已取消"
    else -> "站点加载失败，请重试"
}

@Composable
internal fun UseReaderToolbar() {
    val change=LocalReaderToolbar.current
    DisposableEffect(change) {
        change?.invoke(true)
        onDispose { change?.invoke(false) }
    }
}

internal val LocalReaderToolbar=staticCompositionLocalOf<((Boolean)->Unit)?> { null }

private class DetailToolbar(val title: String?, val actions: @Composable () -> Unit)
private val LocalDetailActions = compositionLocalOf<MutableState<DetailToolbar?>?> { null }

@Composable
internal fun DetailBarActions(title: String? = null, content: @Composable () -> Unit) {
    val slot = LocalDetailActions.current
    if (slot == null) {
        Row(Modifier.fillMaxWidth().padding(start = if (title == null) 0.dp else ParkGap.page, end = ParkGap.iconEdge),
            horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            if (title != null) ParkBarTitle(title)
            content()
        }
    } else {
        val latest = rememberUpdatedState(content)
        DisposableEffect(slot, title) {
            val toolbar = DetailToolbar(title) { latest.value() }
            slot.value = toolbar
            onDispose { if (slot.value === toolbar) slot.value = null }
        }
    }
}

@Composable
internal fun Discovery(store: ProgressStore, prefs: ReaderPreferences, initialSource: String?, initialId: String?, initialEpisode:String?=null, initialAggregate:Boolean=false, searchDomain:String="", initialPreview:JSONObject?=null, initialSpecial:String="", initialCatalog: List<JSONObject> = emptyList(), manageSites:()->Unit, enterDomain:(String)->Unit, leave: () -> Unit) {
    val context = LocalContext.current
    var sources by remember { mutableStateOf<List<JSONObject>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var source by rememberSaveable(initialSource) { mutableStateOf(initialSource) }
    var id by rememberSaveable(initialSource, initialId) { mutableStateOf(initialId) }
    var preview by remember(initialSource, initialId) {
        mutableStateOf(initialPreview?.takeIf { source == initialSource && id != null && it.optString("id") == id })
    }
    val directoryList = rememberLazyListState()
    val accounts = remember { mutableStateMapOf<String,SiteAccount>() }
    var optionsSite by rememberSaveable { mutableStateOf<String?>(null) }
    var promptManaged by rememberSaveable { mutableStateOf(false) }
    var initialFeed by rememberSaveable { mutableStateOf<String?>(null) }
    var dedicatedSearch by rememberSaveable { mutableStateOf(false) }
    var randomSite by rememberSaveable { mutableStateOf<String?>(null) }
    var randomResult by rememberSaveable { mutableStateOf(false) }
    val domain = searchDomain
    var aggregate by rememberSaveable {mutableStateOf(initialAggregate)}
    var reverse by rememberSaveable {mutableStateOf(initialSpecial=="图片反搜")}
    var special by rememberSaveable {mutableStateOf(initialSpecial.takeIf { it=="排行榜" || it=="搜索作品资料" }.orEmpty())}
    var metadataInput by rememberSaveable(stateSaver = androidx.compose.ui.text.input.TextFieldValue.Saver) {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue())
    }
    var metadataSearch by rememberSaveable { mutableStateOf<String?>(null) }
    val domains = remember(prefs.domainOrder) {
        discoveryDomains(prefs.domainOrder,"all","all")
    }
    fun up() {
        if (optionsSite != null) optionsSite=null
        else if (randomSite != null || randomResult) {
            randomSite=null; randomResult=false; id=null; preview=null; source=null
        }
        else if(reverse){ if(initialSpecial=="图片反搜") leave() else reverse=false }
        else if(aggregate && source==null) { if(initialAggregate) leave() else aggregate=false }
        else if (source==null && metadataSearch!=null) metadataSearch=null
        else if (source==null && special.isNotEmpty()){ if(initialSpecial==special) leave() else special="" }
        else if (initialId != null || source == null || (initialSource != null && id == null)) leave()
        else if (id != null) { id = null; preview = null }
        else { source = null; initialFeed=null; dedicatedSearch=false }
    }
    BackHandler(onBack = ::up)
    val dispatcher=androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    LaunchedEffect(attempt) {
        if (initialSource != null) return@LaunchedEffect
        failed = false
        try { sources = JSONArray(sourceCall(context) { s,r -> s.discoverySources(r) }).objects() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    var readerToolbar by remember { mutableStateOf(false) }
    val changeToolbar=remember { { active:Boolean -> readerToolbar=active } }
    optionsSite?.let { key ->
        SourceOptions(key,prefs,promptManaged=promptManaged){accounts.remove(key);optionsSite=null;promptManaged=false}
        return
    }
    // The toolbar slot must belong to the current route.  A failed manifest
    // load returns before DetailBarActions is composed, so an unkeyed slot
    // otherwise keeps the previous site's title and actions.
    val toolbarActions = remember(source, id, aggregate, reverse, special) { mutableStateOf<DetailToolbar?>(null) }
    val mainActivity = androidx.activity.compose.LocalActivity.current as? MainActivity
    val rootSurface = mainActivity?.novelSystemBarColor ?: MaterialTheme.colorScheme.surface
    CompositionLocalProvider(
        LocalReaderToolbar provides changeToolbar,
        LocalDetailActions provides toolbarActions.takeUnless { readerToolbar },
        LocalInsetReader provides true,
    ) {
    Column(Modifier.fillMaxSize().background(rootSurface).systemBarsPadding()) {
        val editing = (aggregate || special == "搜索作品资料" || source != null && id == null) && compactSearchIme()
        // 标题操作从子页注册。键盘弹出时保留组合，避免切换任务后复用上一个页面的命令。
        if (!readerToolbar) Row(
            Modifier.fillMaxWidth().layout { measurable, constraints ->
                val bar = measurable.measure(constraints)
                layout(bar.width, if (editing) 0 else bar.height) {
                    if (!editing) bar.placeRelative(0, 0)
                }
            }.padding(horizontal = ParkGap.iconEdge),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ParkBackButton(prefs) { if (dispatcher != null) dispatcher.onBackPressed() else up() }
            val toolbar = toolbarActions.value
            if (toolbar?.title != null) ParkBarTitle(toolbar.title)
            else if (source == null) ParkBarTitle(
                prefs.tr(if (reverse) "图片反搜" else if (aggregate) "搜索" else special.ifEmpty { "全部站点" }),
                maxLines = if (reverse || special == "排行榜") 2 else 1,
            )
            if(toolbar?.title==null && source==null && !reverse && !aggregate && special.isEmpty())
                ParkTool(prefs.tr("站点管理"), onClick = manageSites)
            if (toolbar != null) {
                if (toolbar.title == null && source != null) Spacer(Modifier.weight(1f))
                toolbar.actions()
            }
        }
        val key = source
        if (key != null) {
            key(key) { SiteBrowser(store, prefs, key, id, preview,initialEpisode,catalog=sources ?: initialCatalog,
                initialFeed=initialFeed,dedicatedSearch=dedicatedSearch) { item -> preview = item; id = item.getString("id") } }
            return@Column
        }
        if (failed) { Failure("站点加载失败，请重试",prefs::tr) { attempt++ }; return@Column }
        val baseline = sources ?: run { PageLoading(); return@Column }
        val catalog = remember(baseline,prefs.displayOrder.results) { prefs.displayOrder.apply(baseline) }
        randomSite?.let { selected ->
            val row=catalog.find { it.optString("key")==selected }
            val reader=rememberSiteReader(prefs)
            var problem by remember(selected){mutableStateOf<String?>(null)}
            var retry by remember(selected){mutableIntStateOf(0)}
            LaunchedEffect(selected,retry) {
                problem=null
                try {
                    suspend fun reference(method:BrowseMethod,args:JSONArray):String {
                        val raw=reader.read(context){s,r->s.browse(selected,method,args.toString(),r)}
                        val value=org.json.JSONTokener(raw).nextValue()
                        val text=when(value){is String->value;is Number->value.toString();else->""}
                        require(text.isNotBlank() && text.length<=4096 && text.none { it.code<32 })
                        return text
                    }
                    val ref=reference(BrowseMethod.RANDOM,JSONArray().put(JSONObject()))
                    val target=if(row?.optBoolean("resolveLink")==true)reference(BrowseMethod.RESOLVE_LINK,JSONArray().put(ref)) else ref
                    randomResult=true; randomSite=null; id=target; source=selected
                } catch(e:CancellationException){throw e}
                catch(e:Exception){problem=sourceMessage(e)}
            }
            problem?.let { SourceReadFailure(selected,it,prefs){retry++} } ?: PageLoading()
            return@Column
        }
        if(reverse){ReverseSearch(store,prefs,catalog,manageSites);return@Column}
        if(aggregate){
            AggregateSearch(store, prefs, catalog.filter { it.optBoolean("search") && !it.optBoolean("metadata") },
                initialDomain = domain, referenceSites = catalog,
                initialDimension = prefs.homeDimension, initialMedia = prefs.homeMedia)
            return@Column
        }
        if(special=="排行榜"){
            Rankings(store,prefs,baseline,catalog,domain) { special = "" }
            return@Column
        }
        if(special.isNotEmpty()){
            val scoped=special=="搜索作品资料"
            val sites=baseline.filter { if(scoped) it.hasMetadataFor(domain) else it.optBoolean("metadata") }
            val keyword=metadataSearch
            if (keyword!=null) {
                AggregateSearch(store,prefs,catalog.filter { it.optBoolean("metadata") && !it.optBoolean("rankingOnly") &&
                    it.optBoolean("search") },keyword,searchLabel="搜索作品资料",initialDomain=domain,referenceSites=emptyList())
                return@Column
            }
            if(sites.isEmpty()) {
                Text(prefs.tr("没有启用的资料插件"), Modifier.padding(16.dp))
                Text(prefs.tr("在站点管理中启用或安装资料插件"), Modifier.padding(horizontal=16.dp))
            } else if(scoped) {
                SearchField(metadataInput,{metadataInput=it},emptyList(),prefs,false,
                    label=if(domain=="jav") "搜索番号、作品名或演员" else "搜索作品名、标签或作者") { term,_ ->
                    if(term.isNotBlank()) metadataSearch=term
                }
            }
            LazyColumn(state=directoryList){items(sites,key={it.getString("key")}){site->
                ListItem(headlineContent={Text(site.optString("name",site.getString("key")))},modifier=Modifier.clickable{source=site.getString("key")})
            }}
            return@Column
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .pageGutter()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
        ) {
            ParkTool(prefs.tr("搜索"), R.drawable.search_action) { aggregate = true }
            if (catalog.any { it.optBoolean("rankings") }) {
                ParkTool(prefs.tr("排行榜"), R.drawable.ranking_action) { special = "排行榜" }
            }
            if (catalog.any { it.optBoolean("metadata") }) {
                ParkTool(prefs.tr("作品资料"), R.drawable.read_action) { special = "作品资料" }
            }
            if (catalog.any { it.optBoolean("reverse") }) {
                ParkTool(prefs.tr("图片反搜"), R.drawable.image_search_action) { reverse = true }
            }
        }
        val ordinary = catalog.filterNot {
            it.optBoolean("metadata") || it.optBoolean("rankingOnly") || it.optBoolean("reverseOnly")
        }.groupBy { it.optString("category") }
        var saveFailure by remember { mutableStateOf(false) }
        var opening by remember { mutableStateOf(false) }
        val navScope = rememberCoroutineScope()
        if (saveFailure) Text(prefs.tr("保存失败，请重试"), Modifier.padding(horizontal = ParkGap.page))
        LazyColumn(state=directoryList) {
            (domains + ordinary.keys.filterNot { it in domains }).forEach { category ->
                val rows = ordinary[category].orEmpty()
                if (rows.isNotEmpty()) {
                    item(key = "domain/"+category) {
                        Row(Modifier.fillMaxWidth().padding(horizontal=16.dp), verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                            Text(prefs.tr(domainNames[category] ?: "站点"), Modifier.weight(1f), style=MaterialTheme.typography.titleMedium)
                            if (category in domains) TextButton(enabled=!opening, onClick={
                                opening = true
                                navScope.launch {
                                    try {
                                        if (category !in prefs.homeDomains) prefs.setHomeScope("all","all")
                                        enterDomain(category)
                                    } catch (_:StorageException) { saveFailure = true }
                                    finally { opening = false }
                                }
                            }) { Text(prefs.tr("进入域")) }
                        }
                    }
                    items(rows, key={it.getString("key")}) { site ->
                        val siteKey=site.getString("key")
                        DirectorySiteRow(site,prefs,accounts,open={source=siteKey},settings={promptManaged=it;optionsSite=siteKey},
                            search={dedicatedSearch=true;source=siteKey},ranking={initialFeed=it;source=siteKey},
                            random={randomSite=siteKey})
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun DirectorySiteRow(site:JSONObject,prefs:ReaderPreferences,accounts:MutableMap<String,SiteAccount>,
                             open:()->Unit,settings:(Boolean)->Unit,
                             search:()->Unit,ranking:(String)->Unit,random:()->Unit) {
    val context=LocalContext.current
    val key=site.getString("key")
    val name=(site.opt("name") as? String)?.takeIf(String::isNotBlank) ?: key
    var menu by remember { mutableStateOf(false) }
    val account=accounts[key]
    LaunchedEffect(menu,key) {
        if((menu || account==null) && site.optBoolean("accountStatus")) try {
            accounts[key]=sourceCall(context){s,r->s.siteAccount(key,r)}
        } catch(e:CancellationException){throw e} catch(_:Exception){ /* 保留最近一次确认的状态。 */ }
    }
    val needsAccount=site.optBoolean("accountRequired") && account?.loggedIn!=true
    val status=when {
        site.optBoolean("unavailable")->prefs.tr("站点加载失败，请重试")
        account?.loggedIn==true->account.name.takeIf(String::isNotBlank)?.let{prefs.tr("已登录：{name}",mapOf("name" to it))} ?: prefs.tr("已登录")
        needsAccount->prefs.tr("需要登录")
        else->null
    }
    val description=listOfNotNull(status,site.opt("description") as? String).filter(String::isNotBlank).joinToString(" · ")
    ListItem(headlineContent={Text(name)},leadingContent={SiteMark(key,site,prefs,36.dp)},
        supportingContent=description.takeIf(String::isNotEmpty)?.let { {Text(it,maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)} },
        modifier=Modifier.combinedClickable(onClick=open,onLongClick={settings(false)}),
        trailingContent={Box {
            IconButton(onClick={menu=true}){Icon(painterResource(R.drawable.more_action),prefs.tr("更多"))}
            DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                if(site.optBoolean("search"))DropdownMenuItem({Text(prefs.tr("在此站点搜索"))},{menu=false;search()})
                if(prefs.dataSavingMode!="super") {
                    (site.opt("rankFeed") as? String)?.let {feed->DropdownMenuItem({Text(prefs.tr("排行"))},{menu=false;ranking(feed)})}
                    if(site.optBoolean("random"))DropdownMenuItem({Text(prefs.tr("随机一部"))},{menu=false;random()})
                }
                if(needsAccount)DropdownMenuItem({Text(prefs.tr("登录或配置账号"))},{menu=false;settings(true)})
                DropdownMenuItem({Text(prefs.tr("站点设置"))},{menu=false;settings(false)})
            }
        }})
}

@Composable
private fun SiteAccountAction(source: String, manifest: JSONObject, prefs: ReaderPreferences, changed: () -> Unit) {
    val context = LocalContext.current
    var open by rememberSaveable(source) { mutableStateOf(false) }
    var revision by remember(source) { mutableIntStateOf(0) }
    val account by produceState<SiteAccount?>(null, source, revision) {
        if (manifest.optJSONObject("capabilities")?.optBoolean("status") == true) {
            value = try { sourceCall(context) { service, request -> service.siteAccount(source, request) } }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    val loggedIn = account?.loggedIn == true
    val required = manifest.optJSONObject("account")?.optBoolean("required") == true
    val label = when {
        loggedIn -> account?.name?.takeIf(String::isNotBlank) ?: prefs.tr("已登录")
        required -> prefs.tr("需要登录")
        else -> prefs.tr("登录")
    }
    val description = when {
        loggedIn -> "$label · ${prefs.tr("账号管理")}"
        required -> prefs.tr("这个站点需要登录后才能浏览")
        else -> prefs.tr("登录")
    }
    val config = LocalConfiguration.current
    if (config.screenWidthDp < 380 || config.fontScale > 1.3f) {
        IconButton(onClick = { open = true }) {
            Icon(painterResource(if (loggedIn) R.drawable.account_selected else R.drawable.nav_account),
                description, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
        }
    } else {
        TextButton(onClick = { open = true },
            modifier = Modifier.heightIn(min = 48.dp).widthIn(max = 104.dp).semantics { contentDescription = description },
            contentPadding = PaddingValues(horizontal = ParkGap.s)) {
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (open) {
        var dirty by rememberSaveable(source) { mutableStateOf(false) }
        val close: () -> Unit = {
            open = false
            revision++
            if (dirty) changed()
        }
        androidx.compose.ui.window.Dialog(onDismissRequest = close,
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                SourceOptions(source, prefs, onSignedIn = { dirty = true; close() }, openLogin = !loggedIn,
                    onSourceChanged = { dirty = true }, leave = close)
            }
        }
    }
}

@Composable
private fun SiteSettingsDialog(source: String, prefs: ReaderPreferences, closeDialog: () -> Unit, changed: () -> Unit) {
    var dirty by rememberSaveable(source) { mutableStateOf(false) }
    val close: () -> Unit = {
        closeDialog()
        if (dirty) changed()
    }
    androidx.compose.ui.window.Dialog(
        onDismissRequest = close,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize()) {
            SourceOptions(source, prefs, onSourceChanged = { dirty = true }, leave = close)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SiteBrowser(store:ProgressStore, prefs:ReaderPreferences, source:String, id:String?, preview:JSONObject?, initialEpisode:String?=null,catalog:List<JSONObject> = emptyList(), initialSearch:String="", chart:RankingBoard?=null, chartOptions:String="{}", openChartSearch:((String)->Unit)?=null, chartDetails:((JSONObject)->Unit)?=null, chartHeader:(@Composable () -> Unit)?=null, chartTranslation:PageTranslation=PageTranslation.Default, metadataView:Boolean=false, metadataContext:JSONObject?=null, initialFilters:String="{}", searchLink:String?=null, initialFeed:String?=null, dedicatedSearch:Boolean=false, initialResults:SearchFirstPage?=null, initialShowBlocked:Boolean=false, initialHidePreviews:Boolean=false, chartShowBlocked:Boolean=false, postTarget:String?=null, linkHeader:(@Composable () -> Unit)?=null, linkTranslation:Boolean=false, select:(JSONObject)->Unit) {
    val context=LocalContext.current
    val siteReader = rememberSiteReader(prefs)
    var manifest by remember(source, chart) { mutableStateOf<JSONObject?>(null) }
    var images by remember(source) { mutableStateOf<SourceImages?>(null) }
    var error by remember(source) { mutableStateOf<String?>(null) }
    var reload by remember(source) { mutableIntStateOf(0) }
    var showSettings by rememberSaveable(source) { mutableStateOf(false) }
    if (showSettings) SiteSettingsDialog(source, prefs, { showSettings = false }) { reload++ }
    LaunchedEffect(source, chart, reload) {
        error=null
        manifest=null
        var acquired:SourceImages?=null
        var stage=RuntimeJournal.Event.SourceManifest
        try {
            val loaded=chart?.manifest ?: JSONObject(sourceCall(context){s,r->s.sourceManifest(source,r)})
            loaded.getJSONObject("capabilities")
            stage=RuntimeJournal.Event.SourceImages
            sourceCall(context){s,r->acquired=s.sourceImages(source,store,r)}
            images=acquired
            manifest=loaded
            kotlinx.coroutines.awaitCancellation()
        } catch(e:CancellationException){throw e}
        catch(e:Exception){RuntimeJournal.sourceFailure(stage,e); error=sourceMessage(e)}
        finally { images=null; acquired?.close() }
    }
    val site = manifest
    if (site == null || error != null) {
        if (id == null && chart == null && linkHeader == null && postTarget == null && searchLink == null) {
            val name = catalog.firstOrNull { it.optString("key") == source }?.optString("name").orEmpty()
            DetailBarActions(title = name.ifBlank { source }) {
                IconButton(onClick = { showSettings = true }) {
                    Icon(painterResource(R.drawable.tune), prefs.tr("站点设置"))
                }
            }
        }
        error?.let { Failure(it,prefs::tr){reload++} } ?: PageLoading()
        return
    }
    if(chart==null && (site.optBoolean("metadataOnly") || metadataView)) {
        MetadataPage(store,prefs,source,id,preview,site,catalog,initialSearch,metadataContext,images)
        return
    }
    val feeds=remember(site,chart){if(chart!=null)emptyList() else site.optJSONArray("feeds").objects()}
    val boards=remember(site){site.optJSONArray("rankings").objects()}
    val copy=remember(site){CopyCatalog(prefs.copy.locale(), site.optJSONObject("i18n")?.toString())}
    DisposableEffect(copy){onDispose{copy.close()}}
    val capabilities=site.getJSONObject("capabilities")
    val subscription=site.optJSONObject("subscription")
    val hasSubscriptionEntry=id==null && capabilities.optBoolean("subscription") && chart==null && searchLink==null &&
        !dedicatedSearch && initialSearch.isEmpty() && postTarget==null && !metadataView && prefs.dataSavingMode!="super"
    var joined by rememberSaveable(source) { mutableStateOf<Boolean?>(null) }
    if (hasSubscriptionEntry && feeds.isEmpty()) {
        SubscriptionSource(store,prefs,source,site,false)
        return
    }
    if (hasSubscriptionEntry && joined!=null) {
        androidx.compose.ui.window.Dialog(onDismissRequest={joined=null},
            properties=androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth=false)) {
            Surface(Modifier.fillMaxSize()) {
                SubscriptionSource(store,prefs,source,site,joined==true) { joined=null }
            }
        }
    }
    var input by rememberSaveable(stateSaver = androidx.compose.ui.text.input.TextFieldValue.Saver) {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(initialSearch))
    }
    var query by rememberSaveable { mutableStateOf(initialSearch) }
    var needsFocus by rememberSaveable {
        mutableStateOf(dedicatedSearch && initialSearch.isBlank() &&
            JSONObject(initialFilters).length() == 0 && initialResults == null)
    }
    var keywords by rememberSaveable { mutableStateOf(ArrayList(initialResults?.terms.orEmpty())) }
    var firstPage by remember { mutableStateOf(initialResults) }
    var board by rememberSaveable { mutableStateOf(false) }
    var feed by rememberSaveable { mutableStateOf(chart?.key ?: initialFeed
        ?: listOf("latest", "recent", "new").firstOrNull { key ->
            prefs.homePreferLatest && feeds.any { it.optString("key") == key }
        } ?: site.optString("defaultFeed").takeIf { f->feeds.any{it.optString("key")==f} }
        ?: feeds.firstOrNull()?.optString("key") ?: boards.firstOrNull()?.optString("key").orEmpty()) }
    var useInitialFilters by rememberSaveable { mutableStateOf(JSONObject(initialFilters).length() > 0) }
    var shortSearch by rememberSaveable(source) { mutableStateOf(false) }
    // 目录查找只过滤候选。明确点“搜索作品”后，单独进入站内搜索并保留原目录。
    var searchFromDirectory by rememberSaveable(source) { mutableStateOf(false) }
    val searchOnly=dedicatedSearch || shortSearch || searchFromDirectory || (postTarget==null && prefs.dataSavingMode=="super" && chart==null && searchLink==null && !metadataView)
    val searching = query.isNotEmpty() || useInitialFilters || searchOnly
    val ranking = postTarget == null && !searching && (board || feeds.isEmpty() && boards.isNotEmpty())
    val metadata=metadataView || site.optBoolean("metadataOnly")
    val method=when {
        postTarget != null -> BrowseMethod.SUBSCRIPTION_POSTS
        searchLink != null -> BrowseMethod.SEARCH_LINK
        searching && metadata && !capabilities.optBoolean("search") -> BrowseMethod.METADATA_SEARCH
        searching -> BrowseMethod.SEARCH
        ranking -> BrowseMethod.RANKING
        else -> BrowseMethod.FEED
    }
    val spec=(if(ranking) boards else feeds).find{it.optString("key")==feed}
    var accountRevision by remember(source) { mutableIntStateOf(0) }
    val sessions = remember(site, source, accountRevision, prefs.incognito, postTarget, searchLink) {
        SiteBrowseTabs()
    }
    var rankingQuery by rememberSaveable{mutableStateOf<String?>(null)}
    BackHandler(rankingQuery!=null){rankingQuery=null}
    rankingQuery?.let{keyword->
        val domain=spec?.optString("category")?.ifBlank{null} ?: site.optString("category")
        AggregateSearch(store,prefs,catalog.filter{it.optBoolean("search") && !it.optBoolean("metadata")},keyword,initialDomain=domain,referenceSites=catalog)
        return
    }
    val options=(if(searching) site.optJSONArray("searchFilters") else spec?.optJSONArray("options")).objects()
    val common=(if(searching) site.optJSONObject("searchCommonFilters") else spec?.optJSONObject("commonFilters")) ?: JSONObject()
    val presetKey = if (postTarget == null && chart == null && searchLink == null && !ranking)
        JSONArray().put(source).put(if (searching) JSONObject.NULL else feed).toString() else null
    val tab = remember(sessions, method, feed) {
        if (chart == null && (method == BrowseMethod.FEED || method == BrowseMethod.RANKING)) {
            sessions.select(method, feed)
        } else SiteBrowseTab()
    }
    val directory = remember(spec, method) {
        if (method == BrowseMethod.FEED) siteDirectory(spec, options) else null
    }
    val directoryKeys = directory?.keys.orEmpty()
    var directoryOpen by rememberSaveable(tab) { mutableStateOf(tab.directoryOpen ?: (directory?.first == true && tab.directoryLabel == null)) }
    var directoryLabel by rememberSaveable(tab) { mutableStateOf(tab.directoryLabel) }
    var shortcutOrigin by rememberSaveable(tab) { mutableStateOf(tab.shortcutOrigin) }
    var parentFeed by rememberSaveable(source) { mutableStateOf<String?>(null) }
    var parentRanking by rememberSaveable(source) { mutableStateOf(false) }
    val inDirectory = directory != null && directoryOpen
    var localFilter by rememberSaveable(tab, presetKey) {
        val saved = presetKey?.let(prefs::filterPreset)
        val selection = when {
            searching && useInitialFilters -> JSONObject().put("options",JSONObject(initialFilters))
            saved != null && !(searching && initialResults != null) ->
                JSONObject(saved.toString()).apply {
                    // A legacy preset may predate this channel's directory declaration.
                    val fields = optJSONObject("filters") ?: JSONObject()
                    remove("filters")
                    put("options", rememberedOptions(options, directory?.presetExclusions.orEmpty(), fields))
                }
            else -> JSONObject()
        }
        mutableStateOf(tab.filters ?: selection.toString())
    }
    var optionsReady by rememberSaveable(tab, presetKey) {
        mutableStateOf(tab.optionsReady || presetKey==null || searching && (useInitialFilters || initialResults!=null) ||
            (JSONObject(localFilter).optJSONObject("options")?.length() ?: 0)==0)
    }
    var restoreIssue by remember(tab, presetKey, query) { mutableStateOf<RestoredFilters?>(null) }
    var checkAttempt by remember(tab) { mutableIntStateOf(0) }
    LaunchedEffect(tab, presetKey, query, optionsReady, checkAttempt) {
        if (!optionsReady) {
            restoreIssue = null
            val next = JSONObject(localFilter)
            val restored = restoreFilterValues(options, next.optJSONObject("options") ?: JSONObject()) { key, parents ->
                readFilterChoices(context, siteReader, source, feed, query, searching, key, parents)
            }
            if (restored.invalidKey == null) {
                localFilter = next.put("options", restored.values).toString()
                optionsReady = true
            } else {
                restoreIssue = restored
                if (restored.invalidKey in directoryKeys) directoryOpen = true
            }
        }
    }
    var submittedFilter by rememberSaveable(source,method) { mutableStateOf(false) }
    val filterText=if(chart!=null) chartOptions else localFilter
    val selection = remember(filterText) { JSONObject(filterText) }
    val canLoad = !inDirectory && optionsReady && (!searchOnly || query.isNotBlank() || useInitialFilters || submittedFilter)
    val dateRange = remember(filterText) { selection.filterDateRange() }
    var filtering by rememberSaveable{mutableStateOf(false)}
    val filter=remember(prefs.filterJson){if (prefs.hasBlockRules) prefs.contentFilter() else null}
    DisposableEffect(filter){onDispose{filter?.close()}}
    val pages = remember(tab, query, filterText, keywords) {
        tab.pages?.takeIf { !searching && it.filters == filterText } ?: SiteBrowsePages(
            filterText,
            firstPage?.takeIf { query == it.terms.first() && filterText == "{}" }?.paging?.fork()
                ?: KeywordPages(keywords.takeIf { it.firstOrNull()==query } ?: listOf(query))
        )
    }
    val keywordPages = pages.keywords
    val allRows = pages.rows.toList()
    var showBlocked by rememberSaveable { mutableStateOf(initialShowBlocked) }
    var hidePreviews by rememberSaveable { mutableStateOf(initialHidePreviews) }
    val feedPage = method == BrowseMethod.FEED
    val rankedFeed = feedPage && spec != null && boards.any { it.mirrorsFeed(spec) }
    var postType by rememberSaveable(postTarget) { mutableStateOf("all") }
    val scopedVisibility = searching || feedPage || postTarget != null
    val supportsPreviews = capabilities.optBoolean("previewContent")
    val revealBlocked = if (chart != null) chartShowBlocked else (scopedVisibility || ranking) && showBlocked
    val voiceFilter=site.optString("type")=="voice" && (searching || feedPage || searchLink!=null)
    var voiceForm by rememberSaveable(tab) { mutableStateOf(tab.voiceForm) }
    var voiceLanguage by rememberSaveable(tab) { mutableStateOf(tab.voiceLanguage) }
    fun voiceMatch(row:JSONObject):Boolean {
        fun label(key:String,values:Set<String>)=row.optString(key).takeIf { it in values } ?: "unknown"
        return !voiceFilter || (voiceForm=="all" || voiceForm==label("voiceMediaForm",setOf("audioOnly","videoOnly","mixed"))) &&
            (voiceLanguage=="all" || voiceLanguage==label("voiceLanguageStatus",setOf("chineseSpoken","chineseSubtitled","foreignOriginal")))
    }
    fun matchesPostType(row: JSONObject): Boolean {
        val attachments = row.optJSONArray("media").objects()
        return when (postType) {
            "image", "video" -> attachments.any { it.optString("type") == postType }
            "text" -> attachments.isEmpty() && row.optString("text").isNotBlank()
            "media" -> attachments.isNotEmpty()
            else -> true
        }
    }
    fun visible(row: JSONObject) =
        voiceMatch(row) && (postType == "all" || matchesPostType(row)) &&
            (revealBlocked || ranking && row.optString("kind", "work") != "work" || filter?.matchItem(source, row) == null) &&
            (!scopedVisibility || !hidePreviews || !row.onlyPreviews()) &&
            (dateRange == null || row.workDay()?.let { it in dateRange } == true)
    val visibleNow by rememberUpdatedState<(JSONObject) -> Boolean>(::visible)
    // 仅在筛选条件改变时重建视图。翻页时对新作品执行一次筛选，列表快照共享已有数据。
    val filtered = remember(pages, filter, scopedVisibility, ranking, revealBlocked, hidePreviews, dateRange,
        postType, voiceFilter, voiceForm, voiceLanguage) { allRows.filter(::visible).toMutableStateList() }
    val currentFiltered by rememberUpdatedState(filtered)
    val view = filtered.toList()
    var page by pages.page
    var cursor by pages.cursor
    var offset by pages.offset
    var more by pages.more
    var busy by pages.busy
    var problem by pages.problem
    var retry by pages.retry
    var delivered by pages.delivered
    val list = rememberSaveable(pages, saver = LazyListState.Saver) { pages.list ?: LazyListState() }
    SideEffect {
        tab.directoryOpen = directoryOpen
        tab.directoryLabel = directoryLabel
        tab.shortcutOrigin = shortcutOrigin
        tab.filters = localFilter
        tab.optionsReady = optionsReady
        tab.voiceForm = voiceForm
        tab.voiceLanguage = voiceLanguage
        tab.pages = pages
        pages.list = list
    }
    var jumpTarget by pages.jumpTarget
    var totalPages by pages.totalPages
    var choosingPage by remember(pages) { mutableStateOf(false) }
    var selectedPage by remember(pages) { mutableIntStateOf(1) }
    val feedScope = rememberCoroutineScope()
    fun restartFeed(target: Int = 1) = pages.restart(target)
    val article = site.optString("type") == "article"
    var translation by rememberSaveable(source) { mutableStateOf(PageTranslation.Default) }
    var showTranslation by remember(source) { mutableStateOf(false) }
    var workMenu by remember(source,query,feed) { mutableStateOf<JSONObject?>(null) }
    var similarArticle by rememberSaveable(source) { mutableStateOf<String?>(null) }
    similarArticle?.let { target ->
        BackHandler { similarArticle=null }
        DetailDestination(store,prefs,source,site,catalog,JSONObject(target)) { similarArticle=null }
        return
    }
    val defaultList = site.optString("browseLayout") == "list" ||
        (site.optString("browseLayout") != "grid" && site.optString("type") == "novel")
    var listMode by rememberSaveable(source) { mutableStateOf(defaultList) }
    val short=!metadata && site.optString("category")=="shortvideo"
    var albumScope by rememberSaveable(source) { mutableStateOf<String?>(null) }
    albumScope?.let { snapshot ->
        UseReaderToolbar()
        MediaAlbum(store,prefs,source,if(searching) query else site.optString("name",source),snapshot) { albumScope=null }
        return
    }
    if (id != null && !short) {
        key(source, id) {
            var path by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
            val history = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            // 网络正文和分页只随当前详情栈保存在内存，返回上级无需再次请求，也不会把远端内容写入系统状态。
            val detailStates = remember { mutableMapOf<String, OnlineDetailState>() }
            fun discard(work: String) {
                detailStates.remove(work)
                history.removeState(work)
            }
            val related = remember(path) { path.lastOrNull()?.let(::JSONObject) }
            val current = related?.getString("id") ?: id
            BackHandler(path.isNotEmpty()) {
                discard(current)
                path = ArrayList(path.dropLast(1))
            }
            history.SaveableStateProvider(current) {
                var sourcePage by rememberSaveable { mutableStateOf(false) }
                var sourceEntry by rememberSaveable { mutableStateOf<String?>(null) }
                if(sourcePage) {
                    BackHandler { if(sourceEntry!=null)sourceEntry=null else sourcePage=false }
                    val entry=remember(sourceEntry){sourceEntry?.let(::JSONObject)}
                    SiteBrowser(store,prefs,source,entry?.optString("id"),entry,catalog=catalog){sourceEntry=it.toString()}
                    return@SaveableStateProvider
                }
                TranslationPage(current) {
                    OnlineDetail(store, source, current, related ?: preview, metadata && related == null,
                        site, images, prefs, catalog, initialEpisode.takeIf { related == null }, metadataContext,
                        detailStates.getOrPut(current) { OnlineDetailState() },
                        { detailStates.remove(current); sourcePage=true }) { row ->
                        val next = row.getString("id")
                        if (next != current) {
                            val index = path.indexOfFirst { JSONObject(it).getString("id") == next }
                            if (next == id || index >= 0) {
                                val keep = if (next == id) 0 else index + 1
                                path.drop(keep).forEach { discard(JSONObject(it).getString("id")) }
                                path = ArrayList(path.take(keep))
                            } else {
                                path = ArrayList(path + row.toString())
                            }
                        }
                    }
                }
            }
        }
        return
    }
    LaunchedEffect(pages,page,retry,canLoad) {
        if (problem != null || delivered == page to retry) return@LaunchedEffect
        busy=true
        try {
            if(!canLoad){more=false;return@LaunchedEffect}
            if (feed.isEmpty() && !searching && searchLink==null && postTarget==null) {more=false;return@LaunchedEffect}
            val chosen=selection.optJSONObject("options") ?: JSONObject()
            val options=JSONObject().put("page",page).put("cursor",cursor).put("options",chosen).put("common",selection.optJSONObject("common") ?: JSONObject())
            val args=when(method) {
                BrowseMethod.SUBSCRIPTION_POSTS -> JSONArray().put(postTarget).put(JSONObject().put("cursor",cursor ?: JSONObject.NULL))
                BrowseMethod.SEARCH_LINK -> JSONArray().put(searchLink).put(options)
                BrowseMethod.SEARCH -> JSONArray().put(options.put("keyword",query).put("filters",chosen))
                BrowseMethod.METADATA_SEARCH -> JSONArray().put(query).put(JSONObject().put("category",site.optString("category")))
                BrowseMethod.RANKING -> JSONArray().put(feed).put(options.put("offset",offset))
                else -> JSONArray().put(feed).put(options)
            }
            val initial = firstPage?.takeIf { page == 1 && query == it.terms.first() && filterText == "{}" }
            firstPage = null
            val result=if (initial != null) initial.document else if (method==BrowseMethod.SEARCH && (initialResults!=null || keywords.size>1)) {
                keywordPages.next { word, number, token ->
                    val opts=JSONObject(options.toString()).put("keyword",word).put("page",number).put("cursor",token)
                    val raw = siteReader.read(context){s,r->s.browse(source,method,JSONArray().put(opts).toString(),r)}
                    withContext(Dispatchers.Default) { JSONObject(raw) }
                }
            } else {
                val raw=siteReader.read(context){s,r->s.browse(source,method,args.toString(),r)}
                withContext(Dispatchers.Default) {
                    if (method==BrowseMethod.METADATA_SEARCH) JSONObject().put("items",JSONArray(raw)) else JSONObject(raw)
                }
            }
            ensureActive()
            val fetched=(result.optJSONArray("items").objects() + result.optJSONArray("sections").objects().flatMap { it.optJSONArray("items").objects() })

            // Match the ranking adapter's offsets before applying local filters or deduplication.
            if (rankedFeed) fetched.forEachIndexed { index, work ->
                if (work.isNull("rank")) work.put("rank", offset + index + 1)
            }
            val fresh = if (postTarget == null) fetched else fetched.map { post ->
                JSONObject(post.toString()).apply {
                    put("presentation","post");put("downloadScope",JSONObject().put("target",postTarget))
                    if (optString("title").isBlank()) put("title",optString("text").lineSequence().firstOrNull()?.take(120).orEmpty().ifBlank { getString("id") })
                }
            }
            val next=if(result.isNull("cursor")) null else result.optString("cursor")
            val hasNext = result.optBoolean("hasNext")
            if (hasNext && !pages.acceptCursor(result.opt("cursor"), required = postTarget != null)) {
                problem = "分页链接无效"
                return@LaunchedEffect
            }
            more = hasNext
            offset+=result.optJSONArray("items")?.length() ?: 0
            cursor=next
            totalPages = result.optInt("totalPages").takeIf { it > 0 } ?: totalPages
            val jumping = jumpTarget
            delivered=page to retry
            // 逐页追踪游标时仍展示跳转前的列表，仅在到达目标后替换。
            if (jumping != null && page < jumping && more) {
                page++
                return@LaunchedEffect
            }
            val replace = page == 1 || jumping != null
            val visibleNew = pages.merge(fresh, replace, site.optString("type")).filter(visibleNow)
            pages.emptyPages = if (visibleNew.isNotEmpty()) 0 else pages.emptyPages + 1
            // 空结果时唯一的可见项是页脚，出现首批作品后不能继续锚定在页脚上。
            if (jumping != null || page > 1 && visibleNew.isNotEmpty() && currentFiltered.isEmpty()) {
                list.requestScrollToItem(0)
            }
            if (replace) currentFiltered.clear()
            currentFiltered.addAll(visibleNew)
            jumpTarget = null
        } catch(e:CancellationException){throw e}
        catch(e:Exception){
            RuntimeJournal.sourceFailure(if (searching) RuntimeJournal.Event.SourceSearch else RuntimeJournal.Event.SourceFeed,e)
            problem=sourceMessage(e)
        }
        finally { busy = problem == null && jumpTarget != null && delivered?.first != page }
    }
    suspend fun moviePage(number:Int,token:String?,post:Boolean):JSONObject {
        if(!post && prefs.dataSavingMode=="super") return JSONObject().put("items",JSONArray())
        val chosen=selection.optJSONObject("options") ?: JSONObject()
        val params=JSONObject().put("page",number).put("cursor",token).put("options",chosen)
            .put("common",selection.optJSONObject("common") ?: JSONObject())
        val route=when { postTarget!=null->BrowseMethod.SUBSCRIPTION_POSTS;searching->BrowseMethod.SEARCH;else->BrowseMethod.FEED }
        val args=when(route) {
            BrowseMethod.SUBSCRIPTION_POSTS -> JSONArray().put(postTarget).put(JSONObject().put("cursor",token ?: JSONObject.NULL))
            BrowseMethod.SEARCH -> JSONArray().put(params.put("filters",chosen).put("keyword",query))
            else -> JSONArray().put(feed).put(params)
        }
        val raw = JSONObject(siteReader.read(context){service,r->service.browse(source,route,args.toString(),r)})
        if (postTarget != null) {
            val items = raw.optJSONArray("items")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    item.put("presentation", "post")
                    item.put("downloadScope", JSONObject().put("target", postTarget))
                    if (item.optString("title").isBlank()) {
                        item.put("title", item.optString("text").lineSequence().firstOrNull()?.take(120).orEmpty().ifBlank { item.optString("id") })
                    }
                }
            }
        }
        return raw
    }
    BackHandler(shortSearch && id == null) { shortSearch = false; query = ""; input = androidx.compose.ui.text.input.TextFieldValue("") }
    if (short && (id != null || (!searching && !shortSearch && postTarget == null && searchLink == null && chart == null && prefs.dataSavingMode != "super"))) {
        val dispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
        if (id != null) {
            key(id) {
                var seed by remember { mutableStateOf(preview ?: allRows.find { it.optString("id") == id }) }
                var problemSeed by remember { mutableStateOf<String?>(null) }
                var fetchSeed by remember { mutableIntStateOf(0) }
                LaunchedEffect(id, fetchSeed) {
                    if (seed == null) try {
                        problemSeed = null
                        seed = withContext(Dispatchers.IO) { store.storedWork(source, id)?.let(::JSONObject) }
                        if (seed == null) seed = JSONObject(siteReader.read(context) { service, r ->
                            service.browse(source, BrowseMethod.DETAIL, JSONArray().put(id).toString(), r)
                        })
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { problemSeed = sourceMessage(e) }
                }
                val selected = seed
                if (selected != null) PostVideoSequence(
                    store = store,
                    prefs = prefs,
                    source = source,
                    initialRows = allRows,
                    initialPage = delivered?.first ?: 0,
                    initialCursor = cursor,
                    initialMore = delivered == null || more,
                    post = false,
                    initialItem = selected,
                    requiresCursor = false,
                    blocked = { filter?.matchItem(source, it) },
                    load = { n, t -> moviePage(n, t, false) },
                    scopeTitle = site.optString("name", source),
                    site = site,
                    images = images,
                    catalog = catalog,
                    onSearch = if (capabilities.optBoolean("search")) ({ shortSearch = true; dispatcher?.onBackPressed() }) else null,
                    onOpenDetail = select,
                    onSettingsChanged = { reload++ },
                ) { dispatcher?.onBackPressed() }
                else if (problemSeed != null) Failure(problemSeed!!, prefs::tr) { fetchSeed++ }
                else PageLoading()
            }
        } else {
            PostVideoSequence(
                store = store,
                prefs = prefs,
                source = source,
                initialRows = allRows,
                initialPage = delivered?.first ?: 0,
                initialCursor = cursor,
                initialMore = delivered == null || more,
                post = false,
                initialItem = null,
                requiresCursor = false,
                blocked = { filter?.matchItem(source, it) },
                load = { n, t -> moviePage(n, t, false) },
                scopeTitle = site.optString("name", source),
                site = site,
                images = images,
                catalog = catalog,
                onSearch = if (capabilities.optBoolean("search")) ({ shortSearch = true }) else null,
                onOpenDetail = select,
                onSettingsChanged = { reload++ },
            ) { dispatcher?.onBackPressed() }
        }
        return
    }
    val sitePage = chart == null && linkHeader == null
    val currentTranslation = if (chart != null) chartTranslation else translation
    val translated = currentTranslation.enabled(prefs)
    if (showTranslation) PageTranslationSheet(prefs, translation, { showTranslation = false }) { translation = it }
    val browseTools = postTarget == null && searchLink == null && chart == null
    val siteName = site.optString("name", source)
    val canSearch = browseTools && (capabilities.optBoolean("search") || capabilities.optBoolean("metadataSearch"))
    val ordinaryResults = !inDirectory && (feedPage || method == BrowseMethod.SEARCH && !metadata && !short)
    val pagedResults = ordinaryResults || searchLink != null || postTarget != null || ranking
    val switchLayout = ordinaryResults && !article
    if (sitePage || feedPage || postTarget != null) {
        DetailBarActions(title = siteName.takeIf { sitePage }) {
            if (browseTools && site.optJSONObject("account") != null) {
                SiteAccountAction(source, site, prefs) { accountRevision++ }
            }
            if (inDirectory && canSearch) {
                val openSearch = {
                    input = androidx.compose.ui.text.input.TextFieldValue()
                    needsFocus = true
                    searchFromDirectory = true
                }
                val config = LocalConfiguration.current
                if (config.screenWidthDp / config.fontScale >= 360) {
                    ParkTool(prefs.tr("搜索作品"), R.drawable.search_action, onClick = openSearch)
                } else IconButton(onClick = openSearch) {
                    Icon(painterResource(R.drawable.search_action), prefs.tr("在此站点搜索"))
                }
            }
            if (browseTools && sitePage && !ordinaryResults) {
                IconButton(onClick = { showSettings = true }) {
                    Icon(painterResource(R.drawable.tune), prefs.tr("站点设置"))
                }
            }
            if (searching && !ranking && !ordinaryResults) PageTranslationAction(prefs, translation, true) { translation = it }
            if (ordinaryResults || postTarget != null || searchLink != null) {
                SiteBrowseActions(prefs, busy || !canLoad, ordinaryResults, switchLayout, listMode, showBlocked, supportsPreviews, hidePreviews,
                    settings = if (browseTools && sitePage) ({ showSettings = true }) else null,
                    translate = { showTranslation = true },
                    refresh = { restartFeed() }, toggleLayout = { listMode = !listMode },
                    toggleBlocked = { showBlocked = !showBlocked }, togglePreviews = { hidePreviews = !hidePreviews },
                    choosePage = { selectedPage = delivered?.first ?: 1; choosingPage = true }, scrollUp = { feedScope.launch { list.animateScrollToItem(0) } })
            }
        }
    }
    if (canSearch && !inDirectory) {
        fun endSearch() {
            query = ""
            keywords = arrayListOf()
            firstPage = null
            useInitialFilters = false
            submittedFilter = false
            searchFromDirectory = false
        }
        BackHandler(searchFromDirectory && !filtering) {
            input = androidx.compose.ui.text.input.TextFieldValue()
            endSearch()
        }
        fun submit(words: List<String>) {
            val word = words.firstOrNull() ?: return
            if (word.isBlank()) { endSearch(); return }
            if (searching && word != query) {
                val next = JSONObject(localFilter)
                val values = next.optJSONObject("options")
                val roots = options.filter { it.optBoolean("dynamic") && it.optBoolean("keywordDependent") }
                    .map { it.getString("key") }.toSet()
                dependentFilters(options, roots).forEach { values?.remove(it) }
                localFilter = next.toString()
            } else if (word == query && words == keywords.ifEmpty { listOf(query) }) restartFeed()
            submittedFilter=true
            keywords = ArrayList(words)
            useInitialFilters=false
            query=word
        }
        val suggestions = if (capabilities.optBoolean("searchSuggestions")) listOf(SuggestionSite(source,site.optString("name",source))) else emptyList()
        val requester=remember { androidx.compose.ui.focus.FocusRequester() }
        LaunchedEffect(Unit){if(needsFocus){requester.requestFocus();needsFocus=false}}
        SearchField(input, { next ->
            input = next
            if (next.composition == null && next.text.isEmpty() && query.isNotEmpty()) endSearch()
        }, suggestions, prefs, false, focusOnEntry = requester, reader = siteReader,
            translatedHint = if (sitePage) prefs.tr("在此站点搜索")
                else prefs.tr("在{category}中搜索", mapOf("category" to siteName)),
            multilingualSearch = if (!metadata && capabilities.optBoolean("search")) ::submit else null,
        ) { keyword, _ ->
            input = androidx.compose.ui.text.input.TextFieldValue(keyword, androidx.compose.ui.text.TextRange(keyword.length))
            submit(listOf(keyword))
        }
        if (query.isNotBlank() && input.text.trim() != query) {
            Text(prefs.tr("搜索") + " · " + query, Modifier.pageGutter(), style = MaterialTheme.typography.bodySmall)
        }
    }
    val localCount = if (voiceFilter) listOf(voiceForm, voiceLanguage).count { it != "all" } else 0
    fun resetVoice() { voiceForm = "all"; voiceLanguage = "all" }
    if (filtering) DiscoveryFilters(source, feed, query, options, common, filterText, copy, prefs,
        { filtering = false }, presetKey, searching, directory = directory, voice = if (voiceFilter) voiceForm to voiceLanguage else null,
        applyVoice = { form, language -> voiceForm = form; voiceLanguage = language }, pageOverride = currentTranslation.pageOverride) {
        if (it != filterText) { submittedFilter = true; localFilter = it }
        if (!optionsReady) checkAttempt++
        filtering = false
    }
    val postScope = !ranking && !metadata && searchLink == null && site.optString("category") == "other" &&
        (if (searching) keywords.size <= 1 && (query.isNotBlank() || useInitialFilters || submittedFilter) else postTarget != null || feed.isNotBlank())
    var postMode by rememberSaveable(source,method,query,feed) { mutableStateOf(false) }
    val hasAlbum = postScope && capabilities.optBoolean("album")
    val hasShortVideos = postScope && site.optBoolean("postShortVideos")
    val hasFilters = voiceFilter || browseTools && (presetKey != null || options.isNotEmpty() || common.length() > 0)
    val siteCount = remember(options, selection) {
        val criteria = JSONObject(selection.toString())
        directoryKeys.forEach { criteria.optJSONObject("options")?.remove(it) }
        activeFilterCount(options, criteria)
    }
    val filterCount = siteCount + localCount
    val hasJoined = browseTools && hasSubscriptionEntry && subscription?.optBoolean("joinedTargets") == true
    val tabs = remember(feeds, boards, searchOnly, browseTools) {
        if (!browseTools || searchOnly) emptyList() else
            feeds.map { false to it } + boards.filterNot { boardSpec -> feeds.any { boardSpec.mirrorsFeed(it) } }.map { true to it }
    }
    val editing = (inDirectory || canSearch) && compactSearchIme()
    if (!editing && (tabs.isNotEmpty() || hasFilters || hasJoined || hasAlbum || hasShortVideos)) {
        SiteNavigation(tabs, feed.takeUnless { searching }, ranking, { copy.text(it, emptyMap()) },
            activeFilter = filterCount > 0 && !inDirectory && restoreIssue == null,
            select = { rank, key ->
                if (feed != key || ranking != rank) {
                    parentFeed = feed
                    parentRanking = ranking
                } else if (!rank && directory?.first == true) directoryOpen = true
                useInitialFilters = false
                board = rank
                feed = key
                query = ""
                keywords = arrayListOf()
                firstPage = null
                submittedFilter = false
                input = androidx.compose.ui.text.input.TextFieldValue("")
            },
        ) {
            if (directory != null && !inDirectory && restoreIssue == null) {
                val label = copy.text(directory.field.optString("label", directory.key), emptyMap())
                val action = if (tabs.any { copy.text(it.second.optString("label"), emptyMap()) == label }) prefs.tr("目录") else label
                val count = selection.optJSONObject("options")?.optJSONArray(directory.key)?.length()
                    ?.takeIf { it > 0 && directory.rememberSelection }
                ParkTool(listOfNotNull(action, directoryLabel ?: count?.toString()).joinToString(" · ").take(48), R.drawable.folder_action, optionsReady) {
                    if (!directory.first && shortcutOrigin == null) {
                        shortcutOrigin = localFilter
                        tab.shortcutPages = pages
                    }
                    directoryOpen = true
                }
            }
            if (hasFilters && !inDirectory && restoreIssue == null) {
                val label = prefs.tr("筛选") + if (filterCount > 0) " · $filterCount" else ""
                ParkClearableTool(
                    label, R.drawable.tune, filterCount > 0, prefs.tr("清除筛选"), optionsReady,
                    onClear = {
                        // 只清除当前查询，保留用户显式保存的筛选预设。
                        resetVoice()
                        if (siteCount > 0) {
                            val retained = directoryValues(selection.optJSONObject("options"), directoryKeys)
                            localFilter = if (retained.length() == 0) "{}" else JSONObject().put("options", retained).toString()
                            submittedFilter = !searchOnly || query.isNotBlank()
                        }
                    },
                ) { filtering = true }
            }
            if (hasAlbum && !inDirectory && optionsReady) ParkTool(prefs.tr("相册"), R.drawable.album_action) {
                val values = selection.optJSONObject("options") ?: JSONObject()
                val shared = selection.optJSONObject("common") ?: JSONObject()
                albumScope = when {
                    postTarget != null -> JSONObject().put("target",postTarget)
                    searching -> JSONObject().put("search",JSONObject().put("keyword",query).put("filters",values).put("common",shared))
                    else -> JSONObject().put("feed",feed).put("options",values).put("common",shared)
                }.toString()
            }
            if (hasShortVideos && !inDirectory && optionsReady) ParkTool(prefs.tr("短视频模式"), R.drawable.play_action) { postMode = true }
            if (hasJoined) {
                val creators = subscription.optBoolean("joinedCreators")
                val channels = subscription.optBoolean("communities")
                if (creators || !channels) ParkTool(prefs.tr(if (creators) "已关注博主" else "已加入或已关注"),
                    R.drawable.nav_account) { joined = false }
                if (channels) ParkTool(prefs.tr("已加入频道"), R.drawable.subscription_alert) { joined = true }
            }
        }
    }
    BackHandler(directory != null && !filtering && !postMode && optionsReady &&
        (inDirectory && (!directory.first || parentFeed != null) || !inDirectory && (directory.first || shortcutOrigin != null))) {
        if (!inDirectory) directoryOpen = true
        else if (!directory.first) {
            shortcutOrigin?.let {
                localFilter = it
                directoryLabel = null
                tab.pages = tab.shortcutPages
                tab.shortcutPages = null
                tab.directoryDraft = null
                shortcutOrigin = null
            }
            directoryOpen = false
        }
        else {
            feed = parentFeed ?: feed
            board = parentRanking
            parentFeed = null
        }
    }
    val issue = restoreIssue
    val reviewDirectory = issue?.invalidKey?.let { it in directoryKeys } == true
    if (issue != null && !reviewDirectory) {
        Column(Modifier.fillMaxWidth().padding(ParkGap.page), verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
            Text(prefs.tr(if (issue.failed) "站点加载失败，请重试" else "已失效的选项"), color = MaterialTheme.colorScheme.error)
            if (issue.failed) TextButton(onClick = { checkAttempt++ }) { Text(prefs.tr("重试")) }
            ParkButton(onClick = { filtering = true }) { Text(prefs.tr("筛选")) }
        }
        return
    }
    if (directory != null && inDirectory) {
        if (!optionsReady && !reviewDirectory) PageLoading() else SiteDirectoryPage(source, feed, directory, tab, options, selection, copy, prefs, currentTranslation.pageOverride) { values, label ->
            val next = JSONObject(selection.toString())
            if (values.length() == 0) next.remove("options") else next.put("options", values)
            localFilter = next.toString()
            directoryLabel = label
            if (!optionsReady) checkAttempt++
            directoryOpen = false
        }
        return
    }
    if (postScope && postMode) PostVideoSequence(
        store = store,
        prefs = prefs,
        source = source,
        initialRows = allRows,
        initialPage = delivered?.first ?: 0,
        initialCursor = cursor,
        initialMore = delivered == null || more,
        post = true,
        initialItem = null,
        requiresCursor = postTarget != null,
        blocked = { filter?.matchItem(source, it) },
        load = { n, t -> moviePage(n, t, true) },
        scopeTitle = if (searching) query else site.optString("name", source),
        site = site,
        images = images,
        catalog = catalog,
        onOpenDetail = { postMode = false; select(it) },
        onSettingsChanged = { reload++ },
    ) { postMode = false }
    if (postTarget != null) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .pageGutter()
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
        ) {
            SearchVisibilityOptions(prefs, showBlocked, hidePreviews, { showBlocked = it }, if (supportsPreviews) { value -> hidePreviews = value } else null)
            for ((type, label) in listOf("all" to "全部", "image" to "图片", "video" to "视频", "text" to "纯文本", "media" to "仅有媒体")) {
                ParkTab(prefs.tr(label), postType == type) { postType = type }
            }
        }
    }
    if (searching && !ordinaryResults) {
        Box(Modifier.padding(horizontal = ParkGap.page, vertical = 2.dp)) {
            SearchVisibilityOptions(prefs, showBlocked, hidePreviews, { showBlocked = it },
                if (supportsPreviews) { value -> hidePreviews = value } else null)
        }
    }
    if (ranking && chart == null) {
        Box(Modifier.padding(horizontal = ParkGap.page, vertical = 2.dp)) {
            SearchVisibilityOptions(prefs, showBlocked, false, { showBlocked = it })
        }
    }
    var historyRevision by remember { mutableIntStateOf(0) }
    val progress = rememberWorkCardProgress(store, prefs, historyRevision + workUndoRevision(), source, view)
    workMenu?.let { selected ->
        BrowseWorkActions(store, prefs, site, catalog, selected, progress, { workMenu = null }, { historyRevision++ },
            openExisting = { siteId, workId ->
                similarArticle = JSONObject().put("type","work").put("source",siteId).put("id",workId).toString()
            }, open = select)
    }
    val grid = linkHeader != null || switchLayout && !listMode
    val authorGrid = linkHeader != null
    val configuration = LocalConfiguration.current
    val kind = site.optString("type")
    val category = site.optString("category")
    val live = category == "live"
    val gridAspect = when {
        authorGrid -> 16f / 9f
        grid -> pages.aspect ?: coverFrameAspect(kind, category)
        else -> coverFrameAspect(kind, category)
    }
    val columns = if (grid) adaptiveGridColumns(
        screenWidthDp = configuration.screenWidthDp,
        fontScale = configuration.fontScale,
        fixedColumns = if (authorGrid) 0 else prefs.gridColumns,
        landscape = gridAspect > 1f,
    ) else 1
    val tileWidth = (configuration.screenWidthDp.dp - ParkGap.page * 2 - ParkGap.s * (columns - 1)) / columns
    val headerCount = (if (authorGrid) 1 else 0) + (if (chartHeader != null) 1 else 0)
    if (choosingPage) {
        var value by remember { mutableStateOf(selectedPage.toString()) }
        val number = value.toIntOrNull()?.takeIf { it > 0 && it <= (totalPages ?: Int.MAX_VALUE) }
        AlertDialog(onDismissRequest = { choosingPage = false }, title = { Text(prefs.tr("跳转指定页")) },
            text = { OutlinedTextField(value, { value = it }, label = { Text(prefs.tr("页码")) }, singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number)) },
            confirmButton = {
                TextButton(enabled = !busy && number != null, onClick = {
                    val target = number ?: return@TextButton
                    val index = view.indexOfFirst { pages.pageOf(it) == target }
                    if (index >= 0) {
                        list.requestScrollToItem(if (index == 0) 0 else headerCount + index / columns)
                    } else restartFeed(target)
                    choosingPage = false
                }) { Text(prefs.tr("跳转")) }
            },
            dismissButton = { TextButton(onClick = { choosingPage = false }) { Text(prefs.tr("取消")) } })
    }
    PreserveWorkAnchor(list, columns, view.size, headerCount, pages.anchor)
    PullToRefreshBox(
        isRefreshing = busy && jumpTarget == 1 && (chartHeader == null || view.isNotEmpty()),
        onRefresh = {
            if (canLoad) restartFeed()
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        if (linkHeader == null && chartHeader == null && view.isEmpty() && problem == null && (!optionsReady || busy && canLoad)) {
            SiteBrowseSkeleton(prefs, grid, columns, gridAspect, live)
            return@PullToRefreshBox
        }
        val results: androidx.compose.foundation.lazy.LazyListScope.() -> Unit = {
            if (linkHeader != null) item(key = "link-header") { linkHeader() }
            if (chartHeader != null) item(key = "chart-header") {
                Column(Modifier.fillMaxWidth()) {
                    chartHeader()
                    val hidden = (allRows.size - view.size).coerceAtLeast(0)
                    if (hidden > 0) {
                        Text(
                            prefs.tr("（已屏蔽 {value0} 部）", mapOf("value0" to hidden.toString())),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = ParkGap.page, vertical = ParkGap.s),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (view.isEmpty() && problem == null && (!optionsReady || busy && canLoad)) {
                        Box(Modifier.fillMaxWidth().padding(ParkGap.xl), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
                        }
                    }
                }
            }
            if (grid) {
                items((view.size + columns - 1) / columns) { rowIndex ->
                    val start = rowIndex * columns
                    val group = view.subList(start, minOf(start + columns, view.size))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = ParkGap.page),
                        horizontalArrangement = Arrangement.spacedBy(if (authorGrid) 12.dp else 8.dp),
                    ) {
                        for (row in group) {
                            val workId = row.optString("id")
                            val title = row.optString("title").ifBlank { row.optString("name") }
                            val badge = if (authorGrid || live) "" else row.optString("badge").ifBlank {
                                if (rankedFeed && row.has("rank")) prefs.tr("第 {rank} 名", mapOf("rank" to row.optString("rank"))) else ""
                            }
                            val origin = rememberCoverOrigin(source, row)
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .combinedClickable(
                                        enabled = workId.isNotBlank() &&
                                            (metadata || short || capabilities.optBoolean("detail")),
                                        onClick = { origin.capture(); select(row) },
                                        onLongClick = { workMenu = row },
                                    )
                                    .padding(top = ParkGap.xs, bottom = if (authorGrid) ParkGap.l else ParkGap.m),
                            ) {
                                if (authorGrid) {
                                    WorkCoverBox(images, row.optString("cover"), title, "video", prefs, gridAspect,
                                        row.optBoolean("coverBlurred"), live = false, origin = origin,
                                        favorite = progress.isFavorite(source, workId))
                                    Spacer(Modifier.height(6.dp))
                                    RemoteText(title, linkTranslation, prefs,
                                        MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Serif), maxLines = 2)
                                } else {
                                    BrowseTileContent(source, row, kind, category, images, prefs, gridAspect,
                                        tileWidth, translated, origin, progress.isFavorite(source, workId), badge = badge)
                                }
                            }
                        }
                        repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            } else items(view){item->
                val key=if(ranking) item.optString("workId").ifBlank {item.optString("id")} else item.optString("id")
                val boardKind=spec?.optString("kind","work")
                val keyword=item.optString("keyword").ifBlank{item.optString("title")}
                val searchRank=ranking && (boardKind!="work" || spec.optString("feed").isBlank())
                val allowed=(!ranking || boardKind!="seller") && (if(searchRank)keyword.isNotBlank() else key.isNotEmpty() && (postTarget!=null || metadata || short || capabilities.optBoolean("detail")))
                val origin = rememberCoverOrigin(source, item, key)
                val open: () -> Unit = {
                    if (searchRank) {
                        if (openChartSearch != null) openChartSearch(keyword) else rankingQuery = keyword
                    } else {
                        origin.capture()
                        select(if (key == item.optString("id")) item else JSONObject(item.toString()).put("id", key))
                    }
                }
                if(site.optString("type")=="article" && !ranking) {
                    Column(
                        modifier = Modifier.fillMaxWidth().combinedClickable(
                            enabled = allowed,
                            onClick = open,
                            onLongClick = { workMenu = item },
                        ).padding(horizontal = ParkGap.page, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RemoteText(item.optString("title"), translated, prefs, MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Serif), cardTitle = true)
                        item.optString("uploaded").takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        item.optString("cover").takeIf { it.startsWith("https://") }?.let { url ->
                            val shape = RoundedCornerShape(ParkRadii.small)
                            OnlinePicture(
                                images, url, item.optString("title"), prefs, cover = true,
                                sourceBlurred = item.optBoolean("coverBlurred"), origin = origin,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(16f / 9f)
                                    .clip(shape)
                                    .border(coverBorderStroke(MaterialTheme.colorScheme), shape),
                            )
                        }
                    }
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = ParkGap.page),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                } else if(ranking || rankedFeed) key(key,item.optString("rank"),item.optString("title")) {
                    val itemKind = item.optString("kind").ifBlank { boardKind ?: "work" }
                    val opensWork = rankedFeed || (ranking && !(spec?.optString("feed").isNullOrBlank()) && (boardKind ?: "work") == "work")
                    val rowCategory = spec?.optString("category")?.ifBlank { null } ?: site.optString("category")
                    val onDetail: (() -> Unit)? = when {
                        itemKind != "work" -> null
                        chartDetails != null -> { { chartDetails(item) } }
                        opensWork && allowed -> open
                        else -> null
                    }
                    val onSearch: (() -> Unit)? = if (boardKind != "seller" && !opensWork && allowed) open else null
                    RankingResultRow(item, site, prefs, images, rowCategory, itemKind, currentTranslation, onDetail, onSearch, origin)
                } else {
                    val synopsis = remember(item, prefs.copy, kind, category) {
                        workListMetadata(item, kind, category, prefs)
                    }
                    ListItem(headlineContent={
                        RemoteText(item.optString("title").ifBlank { item.optString("name") }, translated, prefs,
                            LocalTextStyle.current.copy(fontFamily = FontFamily.Serif), cardTitle = true)
                    },
                    supportingContent = if (synopsis.isEmpty()) null else {{
                        Text(synopsis, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }},
                    trailingContent = if (!live && progress.isFavorite(source, key) && prefs.favoriteOptions["badgeFavorite"] == true)
                        {{ FavoriteMark(prefs) }} else null,
                    leadingContent=item.optString("cover").takeIf { it.startsWith("https://") }?.let { url ->
                        {
                            val aspect = item.optDouble("coverAspect").takeIf { it.isFinite() && it > 0.0 }
                                ?.coerceIn(0.5, 1.9)?.toFloat() ?: gridAspect
                            val thumbModifier = Modifier.width(if (aspect > 1f) 96.dp else 64.dp).aspectRatio(aspect)
                                .clip(RoundedCornerShape(8.dp))
                                .border(coverBorderStroke(MaterialTheme.colorScheme), RoundedCornerShape(8.dp))
                            OnlinePicture(images, url, item.optString("title"), prefs, cover = true,
                                sourceBlurred = item.optBoolean("coverBlurred"), origin = origin, modifier = thumbModifier)
                        }
                    },
                    modifier=Modifier.combinedClickable(enabled=allowed, onClick=open, onLongClick={ workMenu=item }))
                }
            }
            item(key = SITE_FOOTER) {
                val locallyEmpty = localCount > 0 && view.isEmpty() && allRows.isNotEmpty()
                if (locallyEmpty) Column(Modifier.fillMaxWidth().pageGutter(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(prefs.tr("已加载的作品中没有符合条件的结果。"))
                    ParkTool(prefs.tr("清除筛选") + " · " + prefs.tr("当前结果"), onClick = ::resetVoice)
                }
                when {
                    problem != null -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        SourceReadFailure(source, problem!!, prefs) {
                            when (problem) {
                                "这个站点需要登录后才能浏览" -> accountRevision++
                                "分页链接无效" -> restartFeed()
                                else -> {
                                    problem = null
                                    busy = true
                                    retry++
                                }
                            }
                        }
                    }
                    busy -> if (chartHeader == null || view.isNotEmpty()) Box(Modifier.fillMaxWidth().padding(ParkGap.l), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp))
                    }
                    more -> SiteLoadMore(pages, list, prefs,
                        active = !locallyEmpty && !postMode && !filtering && !choosingPage && joined == null && workMenu == null && !showTranslation)
                    searchOnly && !canLoad && canSearch && (input.text.isNotBlank() || editing) -> Unit
                    allRows.isEmpty() -> if (chartHeader != null) RankingEmptyState(prefs.tr("暂无可用排行榜")) else Text(prefs.tr(when {
                        searchOnly && !capabilities.optBoolean("search")->"此站点不支持搜索"
                        searchOnly && !canLoad && prefs.dataSavingMode == "super" -> "站点页不自动加载作品，输入关键词后搜索"
                        searchOnly && !canLoad -> "请先输入搜索关键词"
                        else->"暂无内容"
                    }),Modifier.padding(16.dp))
                    else -> {
                        val hidden = (allRows.size - view.size).coerceAtLeast(0)
                        val suffix = if (hidden > 0) prefs.tr("（已隐藏 {value0} 部）", mapOf("value0" to hidden.toString())) else ""
                        Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                            Text(prefs.tr("· 已经到底了 · 共 {value0} 部{value1} ·", mapOf(
                                "value0" to view.size.toString(), "value1" to suffix)),
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
        Column(Modifier.fillMaxSize()) {
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
                content = results,
            )
            if (pagedResults && view.isNotEmpty()) {
                HorizontalDivider()
                Box(Modifier.fillMaxWidth()) {
                    WorkScrollToTop(list, prefs, columns, view.size, headerCount,
                        pageAt = { pages.pageOf(view[it]) },
                        choosePage = { selectedPage = it; choosingPage = true })
                }
            }
        }
        if (!pagedResults) WorkScrollToTop(list, prefs, columns, view.size, headerCount)
    }
}
