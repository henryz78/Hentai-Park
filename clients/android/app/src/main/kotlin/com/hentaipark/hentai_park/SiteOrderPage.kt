package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject

@Composable
private fun SitePhoneTile(
    title: String, detail: String, summary: String = "", modifier: Modifier = Modifier,
    leading: @Composable () -> Unit, trailing: @Composable () -> Unit,
) {
    Row(modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        leading()
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (summary.isNotBlank()) Text(summary, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun SiteOrderPage(prefs: ReaderPreferences, review: (List<uniffi.park_ffi.PluginChange>) -> Unit, leave: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val filters = rememberScrollState()
    var settings by rememberSaveable { mutableStateOf(false) }
    var sites by remember { mutableStateOf(emptyList<JSONObject>()) }
    var loading by remember { mutableStateOf(true) }
    var bundled by remember { mutableStateOf(emptyMap<String, JSONObject>()) }
    val descriptions = remember { mutableStateMapOf<Pair<String,String>,JSONObject>() }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var probe by remember { mutableStateOf<Job?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    var categories by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var dragged by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var managing by rememberSaveable { mutableStateOf(false) }
    var picked by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var batchBusy by remember { mutableStateOf(false) }
    var batchFailures by remember { mutableStateOf(emptyList<String>()) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var updateNotice by remember { mutableStateOf<String?>(null) }
    val domains = remember(prefs.domainOrder) { uniffi.park_ffi.discoveryDomains(prefs.domainOrder, "all", "all") }
    fun identity(site: JSONObject) = site.getString("key") to
        site.optString("sha256").ifEmpty { site.optString("installGeneration", site.optString("version")) }
    fun info(site: JSONObject) = descriptions[identity(site)] ?: bundled[site.getString("key")]
    val filtering = category != null || query.isNotBlank()
    LaunchedEffect(sites, filtering, revision) {
        if (!filtering) return@LaunchedEffect
        // 筛选前也要读取屏外第三方站点的分类。
        for (site in sites) {
            val key = identity(site)
            if (key in descriptions) continue
            try {
                descriptions[key] = JSONObject(sourceCall(context) { service, request ->
                    service.pluginDescription(key.first, request)
                })
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* 无法加载的站点保留在全部列表中。 */ }
        }
    }
    val visibleSites = if (!filtering) sites else sites.filter { site ->
        matchesSite(prefs, info(site) ?: site, site.getString("key"), category, query)
    }
    val order = prefs.displayOrder
    LaunchedEffect(revision) {
        loading = true
        try {
            sites = JSONObject(sourceCall(context) { s,r -> s.pluginRegistry(r) })
                .getJSONArray("sources").objects().sortedBy { it.optLong("order") }
            if (bundled.isEmpty()) bundled = withContext(Dispatchers.IO) {
                context.assets.open("sources/index.json").bufferedReader().use { JSONObject(it.readText()) }
                    .getJSONArray("sources").objects().associateBy { it.getString("key") }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    fun write(action: suspend () -> Unit) {
        if (saving || probe != null) return
        saving = true
        scope.launch {
            try { action(); order.clear(); revision++; failed=false }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed=true }
            finally { saving=false }
        }
    }
    fun move(id: String, destination: String) {
        val before = sites.indexOfFirst { it.getString("key")==id }
        val after = sites.indexOfFirst { it.getString("key")==destination }
        if (before == after || before < 0 || after < 0) return
        write { sourceCall(context) { s,r -> s.movePlugin(id,destination,after > before,r) } }
    }
    selected?.let { id ->
        val site = sites.firstOrNull { it.getString("key") == id }
        if (site != null) {
            key(id) {
                SourceOptions(id, prefs, disabled = !site.optBoolean("enabled", true)) {
                    selected = null
                    revision++
                }
            }
            return
        }
    }
    if (categories) {
        DomainOrderPage(prefs) { categories = false }
        return
    }
    fun closePage() {
        when {
            settings -> settings = false
            managing -> if (!batchBusy) { managing = false; picked = emptyList(); batchFailures = emptyList() }
            else -> leave()
        }
    }
    BackHandler(onBack = ::closePage)
    val canEdit = !saving && probe == null && !batchBusy && !checking && !loading
    val phone = LocalConfiguration.current.smallestScreenWidthDp < 600
    if (settings) {
        SettingsScrollPage(prefs, prefs.tr("站点设置"), ::closePage) {
            if (failed) Failure("站点加载失败，请重试", prefs::tr) { failed = false; revision++ }
            Text(prefs.tr("站点测速排序"), style = MaterialTheme.typography.titleMedium)
            Text(prefs.tr("仅手动探测一次，按列表可用性和加载耗时调整资源站点的显示顺序；不改变默认或手动顺序，不含排行榜与反搜。结果仅本次运行有效。"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (probe == null) {
                    ParkTool(prefs.tr("测速并自动排序"), R.drawable.settings_network, canEdit && sites.isNotEmpty()) {
                        failed = false
                        probe = scope.launch {
                            try { order.measure(context) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { failed = true }
                            finally { probe = null }
                        }
                    }
                    if (order.results.isNotEmpty()) {
                        ParkTool(prefs.tr("恢复原显示顺序"), R.drawable.restore_order) { order.clear() }
                    }
                } else ParkTool(prefs.tr("取消探测"), R.drawable.close_action) { probe?.cancel() }
            }
            if (probe != null) Text(prefs.tr("正在探测：{done}/{total}",mapOf("done" to order.done.toString(),"total" to order.total.toString())))
            else if (order.results.isNotEmpty()) {
                val counts = order.results.values.groupingBy { it.group }.eachCount()
                Text(prefs.tr("探测完成：可用 {available}，未测速或需处理 {other}，加载失败 {unavailable}",
                    mapOf("available" to (counts[0] ?: 0).toString(),"other" to (counts[1] ?: 0).toString(),"unavailable" to (counts[2] ?: 0).toString())))
            }
            ListItem(headlineContent = { Text(prefs.tr("分类顺序")) },
                leadingContent = { Icon(painterResource(R.drawable.swap_vertical), null) },
                trailingContent = { SettingChevron() },
                modifier = Modifier.clickable(enabled = canEdit) { categories = true })
            ListItem(headlineContent = { Text(prefs.tr("恢复站点默认顺序")) },
                supportingContent = { Text(prefs.tr("按内容质量、站点口碑和接入完整度推荐排列。")) },
                leadingContent = { Icon(painterResource(R.drawable.restore_order), null) },
                modifier = Modifier.clickable(enabled = canEdit && sites.isNotEmpty()) { confirmReset = true })
            Text(prefs.tr("检查更新"), style = MaterialTheme.typography.titleMedium)
            ListItem(headlineContent={ Text(prefs.tr("启动时检查插件更新")) },
                supportingContent={ Text(prefs.tr("启动时检查官方和第三方插件，确认后才安装。")) },
                trailingContent={ Switch(prefs.autoSourceUpdates,onCheckedChange={ enabled ->
                    scope.launch {
                        try { prefs.updateChecks(false, enabled) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { updateNotice="保存失败，请重试" }
                    }
                }) })
            ParkTool(prefs.tr(if (checking) "正在检查更新…" else "立即检查更新"), R.drawable.refresh_action, !checking) {
                checking=true
                updateNotice=null
                scope.launch {
                    try {
                        val (changes, notice) = checkInstalledPlugins(context,prefs)
                        updateNotice=notice
                        if (changes.isNotEmpty()) review(changes)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { updateNotice="部分站点更新失败" }
                    finally { checking=false }
                }
            }
            updateNotice?.let { Text(prefs.tr(it)) }
        }
    } else SettingsLayout(prefs, prefs.tr("站点管理"), ::closePage, backEnabled = !batchBusy,
        showHeader = !compactSearchIme(), actions = {
        IconButton(onClick = { adding = true }, enabled = canEdit && !managing) {
            Icon(painterResource(R.drawable.add_action), prefs.tr("添加站点"))
        }
    }) {
        ParkSearchInput(query, { next ->
            if (!batchBusy) {
                query = next
                picked = emptyList()
                batchFailures = emptyList()
                scope.launch { list.scrollToItem(0) }
            }
        }, prefs.tr("搜索站点"), Modifier.pageSearchPadding())
        Row(Modifier.fillMaxWidth().pageGutter().horizontalScroll(filters),
            horizontalArrangement = Arrangement.spacedBy(ParkGap.s), verticalAlignment = Alignment.CenterVertically) {
            fun filter(next: String?) {
                if (!batchBusy && next != category) {
                    picked = emptyList()
                    batchFailures = emptyList()
                    category = next
                    scope.launch { list.scrollToItem(0) }
                }
            }
            if (filtering) Text("${visibleSites.size} / ${sites.size}", style = MaterialTheme.typography.labelMedium)
            ParkTab(prefs.tr("全部"), category == null) { filter(null) }
            for (domain in domains) ParkTab(prefs.tr(domainNames[domain] ?: domain), category == domain) { filter(domain) }
        }
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (managing) {
                val visibleKeys = visibleSites.map { it.getString("key") }
                val allPicked = visibleKeys.isNotEmpty() && visibleKeys.all { it in picked }
                ParkTool(prefs.tr(if (allPicked) "取消全选" else "全选"),
                    R.drawable.select_action, !batchBusy && visibleSites.isNotEmpty()) {
                    picked = if (allPicked) picked - visibleKeys.toSet() else (picked + visibleKeys).distinct()
                }
                ParkTool(prefs.tr("取消选择"), R.drawable.close_action, !batchBusy) { managing = false; picked = emptyList(); batchFailures = emptyList() }
            } else {
                ParkTool(prefs.tr("批量操作"), R.drawable.select_action, canEdit && visibleSites.isNotEmpty()) { managing = true }
                ParkTool(prefs.tr("站点设置"), R.drawable.tune) { settings = true }
            }
            if (probe != null) ParkTool(prefs.tr("取消探测"), R.drawable.close_action) { probe?.cancel() }
        }
        if (batchFailures.isNotEmpty()) Text(prefs.tr("保存失败，请重试") + " · " + batchFailures.joinToString(),
            Modifier.pageGutter(), color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
        updateNotice?.let { Text(prefs.tr(it), Modifier.pageGutter()) }
        if (probe != null || checking || (loading && sites.isEmpty())) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (failed) Failure("站点加载失败，请重试", prefs::tr) { failed = false; revision++ }
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (!managing && visibleSites.size > 1) item {
                Text(prefs.tr("拖动修改保存的站点顺序。测速只临时调整显示，恢复原显示顺序后按此排列。"),
                    Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (visibleSites.isEmpty() && !loading && !failed) item {
                Text(prefs.tr(if (filtering) "没有找到" else "暂无内容"), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            itemsIndexed(visibleSites,key={_,site->site.getString("key")}) { i,site ->
                val id=site.getString("key")
                val identity = identity(site)
                LaunchedEffect(identity, revision) {
                    if (identity !in descriptions) {
                        try {
                            descriptions[identity] = JSONObject(sourceCall(context) { service, request ->
                                service.pluginDescription(id, request)
                            })
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { /* 损坏的站点仍可按登记的标识管理。 */ }
                    }
                }
                val info = info(site)
                val enabled = site.optBoolean("enabled", true)
                val name = info?.optString("name")?.takeIf { it.isNotBlank() } ?: id
                Surface(color=if(dragged==id) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface) {
                    val categoryLabel=info?.optText("category")?.let { domainNames[it] }?.let(prefs::tr)
                    val summary=info?.optText("description").orEmpty()
                    val subtitle=listOfNotNull(
                        site.optText("version")?.let { "v$it" },
                        categoryLabel,
                        when(site.optString("origin")) { "builtin" -> prefs.tr("内置"); "official" -> prefs.tr("官方"); else -> null },
                    ).joinToString(" · ")
                    val wideSupporting=listOfNotNull(subtitle.takeIf(String::isNotBlank), summary.takeIf(String::isNotBlank)).joinToString("\n")
                    val tools:@Composable ()->Unit = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(enabled, onCheckedChange={ value ->
                                write {
                                    sourceCall(context) { service, request ->
                                        service.setPluginEnabled(id, value, request)
                                        HomeSnapshots.invalidate(context, id)
                                    }
                                }
                            }, enabled=canEdit)
                            Box(Modifier.size(48.dp), contentAlignment=Alignment.Center) {
                                OrderHandle(list,id,canEdit,prefs.tr("排序")+" "+name,
                                    moving={ active -> if (active) dragged=id else if (dragged==id) dragged=null }) {
                                    target -> (target as? String)?.let { move(id,it) }
                                }
                            }
                        }
                    }
                    val openSite=Modifier.combinedClickable(enabled=canEdit,
                        onClick={ selected=id },
                        onLongClick={ managing=true; picked=listOf(id) }
                    ).semantics {
                        customActions = buildList {
                            if (canEdit && i>0) add(CustomAccessibilityAction(prefs.tr("上移")) { move(id,visibleSites[i-1].getString("key")); true })
                            if (canEdit && i+1<visibleSites.size) add(CustomAccessibilityAction(prefs.tr("下移")) { move(id,visibleSites[i+1].getString("key")); true })
                        }
                    }
                    if (managing) {
                        // 批量多选：勾选框在行首，点整行切换；开关与拖动暂时让位。
                        val checked = id in picked
                        val pick = Modifier.toggleable(checked, !batchBusy, Role.Checkbox) {
                            picked = if (it) picked + id else picked - id
                        }
                        if (phone) SitePhoneTile(name, subtitle, summary, modifier = pick,
                            leading = { Checkbox(checked, null, enabled=!batchBusy) }, trailing = {})
                        else ListItem(headlineContent={Text(name)}, supportingContent={Text(wideSupporting, maxLines = 2, overflow = TextOverflow.Ellipsis)},
                            leadingContent={Checkbox(checked, null, enabled=!batchBusy)},
                            modifier=pick, colors=ListItemDefaults.colors(containerColor=androidx.compose.ui.graphics.Color.Transparent))
                    } else if (phone) SitePhoneTile(name, subtitle, summary, modifier = openSite,
                        leading = { SiteMark(id, info, prefs, 40.dp) }, trailing = tools)
                    else ListItem(headlineContent={Text(name)}, supportingContent={Text(wideSupporting, maxLines = 2, overflow = TextOverflow.Ellipsis)},trailingContent=tools,
                        modifier=openSite,colors=ListItemDefaults.colors(containerColor=androidx.compose.ui.graphics.Color.Transparent))
                }
            }
        }
        if (managing) {
            val chosen = visibleSites.filter { it.getString("key") in picked }
            SiteBatchBar(prefs, chosen, batchBusy, { batchBusy = it }) { failures ->
                batchFailures = failures
                picked = failures
                managing = failures.isNotEmpty()
                descriptions.clear()
                revision++
            }
        }
    }
    if (confirmReset) AlertDialog(onDismissRequest={confirmReset=false},title={Text(prefs.tr("恢复站点默认顺序"))},
        text={Text(prefs.tr("将替换当前手动排列的站点顺序，是否继续？"))}, dismissButton={TextButton(onClick={confirmReset=false}){Text(prefs.tr("取消"))}},
        confirmButton={TextButton(onClick={
            confirmReset=false
            write {
                sourceCall(context) { s,r ->
                    val index=context.assets.open("sources/index.json").bufferedReader().use { JSONObject(it.readText()) }
                    s.resetPluginOrder(index.getJSONArray("sources").objects().map { it.getString("key") },r)
                }
            }
        }) { Text(prefs.tr("恢复站点默认顺序")) }})
    SiteInstallFlow(prefs, adding, { adding = false }) { changes, notice ->
        adding = false
        descriptions.clear()
        revision++
        updateNotice = notice
        if (changes.isNotEmpty()) review(changes)
    }
}

@Composable
private fun DomainOrderPage(prefs: ReaderPreferences, leave: () -> Unit) {
    val defaults = remember { uniffi.park_ffi.discoveryDomains(emptyList(),"all","all") }
    val domains = remember(prefs.domainOrder) { uniffi.park_ffi.discoveryDomains(prefs.domainOrder,"all","all") }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var reset by rememberSaveable { mutableStateOf(false) }
    fun save(values: List<String>) {
        if (saving) return
        saving = true
        scope.launch {
            try { prefs.saveDomainOrder(values); failed = false }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { saving = false }
        }
    }
    fun move(from: Int, to: Int) {
        if (from in domains.indices && to in domains.indices && from != to)
            save(domains.toMutableList().apply { add(to, removeAt(from)) })
    }
    BackHandler { if (!saving) leave() }
    SettingsLayout(prefs, prefs.tr("分类顺序"), leave, backEnabled = !saving) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(prefs.tr("拖动调整分类的顺序；发现页、搜索和分类栏都会按这个顺序排列。"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ParkTool(prefs.tr("恢复默认顺序"), R.drawable.restore_order, !saving) { reset = true }
            if (failed) Text(prefs.tr("保存失败，请重试"), color = MaterialTheme.colorScheme.error)
        }
        LazyColumn(state=list) {
            itemsIndexed(domains,key={_,domain -> domain}) { i,domain ->
                val label = prefs.tr(domainNames[domain] ?: domain)
                ListItem(headlineContent={Text(label)},trailingContent={
                    OrderHandle(list,domain,!saving,prefs.tr("排序")+" "+label,moving={}) { target ->
                        move(i,domains.indexOf(target as? String))
                    }
                }, modifier=Modifier.semantics {
                    customActions = buildList {
                        if (!saving && i>0) add(CustomAccessibilityAction(prefs.tr("上移")) { move(i,i-1); true })
                        if (!saving && i+1<domains.size) add(CustomAccessibilityAction(prefs.tr("下移")) { move(i,i+1); true })
                    }
                })
            }
        }
    }
    if (reset) AlertDialog(onDismissRequest={reset=false},title={Text(prefs.tr("恢复默认顺序"))},
        text={Text(prefs.tr("将替换当前手动排列的分类顺序，是否继续？"))},
        dismissButton={TextButton(onClick={reset=false}) { Text(prefs.tr("取消")) }},
        confirmButton={TextButton(onClick={reset=false;save(defaults)}) { Text(prefs.tr("恢复")) }})
}

internal fun matchesSite(prefs: ReaderPreferences, entry: JSONObject, key: String, category: String?, query: String): Boolean {
    val domain = entry.optText("category") ?: "other"
    if (category != null && category != domain) return false
    val term = query.trim()
    return term.isEmpty() || listOf(key, entry.optString("name"), entry.optString("description"),
        domain, prefs.tr(domainNames[domain] ?: domain)).any { it.contains(term, ignoreCase = true) }
}
