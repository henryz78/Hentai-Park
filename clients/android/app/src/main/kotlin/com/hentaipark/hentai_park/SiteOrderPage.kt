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

private data class SiteIdentity(val key: String, val digest: String?, val generation: String?, val category: String?)

private fun JSONObject.identity(key: String = getString("key")) = SiteIdentity(
    key, optText("sha256")?.lowercase(), optText("installGeneration"), optText("categoryOverride"),
)

private fun JSONObject.matchesStatus(status: String) = when (status) {
    "" -> true
    "enabled" -> optBoolean("enabled", true)
    "disabled" -> !optBoolean("enabled", true)
    else -> optString("availability", "unchecked") == status
}

internal suspend fun setSiteEnabled(context: android.content.Context, prefs: ReaderPreferences, key: String, enabled: Boolean) {
    sourceCall(context) { service, request ->
        service.setPluginEnabled(key, enabled, request)
        HomeSnapshots.invalidate(context, key)
    }
    prefs.displayOrder.clear()
}

internal fun List<JSONObject>.withSiteEnabled(key: String, enabled: Boolean) = map { row ->
    if (row.getString("key") == key) JSONObject(row.toString()).put("enabled", enabled) else row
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
    val descriptions = remember { mutableStateMapOf<SiteIdentity, JSONObject>() }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val toggles = rememberPreferenceWrites()
    var probe by remember { mutableStateOf<Job?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    var categories by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var reordering by remember { mutableStateOf(false) }
    var dragged by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var managing by rememberSaveable { mutableStateOf(false) }
    var ordering by rememberSaveable { mutableStateOf(false) }
    var picked by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var batchBusy by remember { mutableStateOf(false) }
    var batchFailures by remember { mutableStateOf(emptyList<String>()) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var updateNotice by remember { mutableStateOf<String?>(null) }
    val domains = remember(prefs.domainOrder) { uniffi.park_ffi.discoveryDomains(prefs.domainOrder, "all", "all") }
    fun info(site: JSONObject) = descriptions[site.identity()] ?: bundled[site.getString("key")]
    var status by rememberSaveable { mutableStateOf("") }
    var statusMenu by remember { mutableStateOf(false) }
    var confirmCheck by remember { mutableStateOf<List<JSONObject>?>(null) }
    var checkProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    val searchActive = category != null || query.isNotBlank()
    val filtering = searchActive || status.isNotEmpty()
    LaunchedEffect(sites, searchActive) {
        val installed = sites.map { it.identity() }
        val reusable = installed.filterNot { it.digest.isNullOrBlank() }.toSet()
        (descriptions.keys - reusable).forEach { descriptions.remove(it) }
        // 普通浏览只加载可见行，筛选时也要读取屏外第三方站点的分类。
        snapshotFlow {
            if (searchActive) installed else {
                val visible = list.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }.toSet()
                installed.filter { it.key in visible }
            }
        }.collect { wanted ->
            for (batch in wanted.filterNot { it in descriptions }.chunked(16)) {
                try {
                    val details = JSONObject(sourceCall(context) { service, request ->
                        service.pluginDescriptions(batch.map { it.key }, request)
                    })
                    for (id in batch) {
                        val info = details.optJSONObject(id.key) ?: continue
                        if (info.identity(id.key) == id) descriptions[id] = info
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* 仍可按登记标识管理损坏的站点。 */ }
            }
        }
    }
    val candidates = if (!searchActive) sites else sites.filter { site ->
        matchesSite(prefs, info(site) ?: site, site.getString("key"), category, query)
    }
    val visibleSites = if (status.isEmpty()) candidates else candidates.filter { it.matchesStatus(status) }
    val checkable = visibleSites.filterNot { it.matchesStatus("disabled") || (managing && it.getString("key") !in picked) }
    val order = prefs.displayOrder
    LaunchedEffect(revision) {
        loading = true
        try {
            sites = JSONObject(sourceCall(context) { s,r -> s.pluginRegistry(r) })
                .getJSONArray("sources").objects().sortedBy { it.optLong("order") }
            if (reordering) list.keepPositionOnReorder()
            if (bundled.isEmpty()) bundled = withContext(Dispatchers.IO) {
                context.assets.open("sources/index.json").bufferedReader().use { JSONObject(it.readText()) }
                    .getJSONArray("sources").objects().associateBy { it.getString("key") }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        finally { loading = false; reordering = false }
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
        write {
            sourceCall(context) { s,r -> s.movePlugin(id,destination,after > before,r) }
            reordering = true
        }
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
        if (toggles.busy) { toggles.leave { closePage() }; return }
        when {
            settings -> settings = false
            ordering -> ordering = false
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
        IconButton(onClick = { toggles.leave { adding = true } }, enabled = canEdit && !managing && !ordering) {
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
            Box {
                ParkMenuChip(prefs.tr(availabilityLabels.getValue(status)), status.isNotEmpty(), { statusMenu = true })
                DropdownMenu(statusMenu, onDismissRequest = { statusMenu = false }) {
                    availabilityLabels.forEach { (key, label) ->
                        DropdownMenuItem(text = { Text(prefs.tr(label) + " (" + candidates.count { it.matchesStatus(key) } + ")") },
                            enabled = !batchBusy, onClick = {
                                statusMenu = false
                                status = key
                                picked = emptyList()
                                batchFailures = emptyList()
                                scope.launch { list.scrollToItem(0) }
                            })
                    }
                }
            }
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
            } else if (ordering) {
                ParkTool(prefs.tr("完成")) { if (!saving) ordering = false }
            } else {
                ParkTool(prefs.tr("排序"), enabled = canEdit && visibleSites.size > 1) {
                    if (!list.canScrollBackward) list.requestScrollToItem(0)
                    toggles.leave { ordering = true }
                }
                ParkTool(prefs.tr("批量操作"), R.drawable.select_action, canEdit && visibleSites.isNotEmpty()) { toggles.leave { managing = true } }
                ParkTool(prefs.tr("站点设置"), R.drawable.tune, canEdit) { toggles.leave { settings = true } }
            }
            if (!ordering && probe == null) ParkTool(prefs.tr("检测可用性"), R.drawable.settings_network,
                canEdit && !toggles.busy && checkable.isNotEmpty()) { confirmCheck = checkable }
            if (probe != null) ParkTool(prefs.tr("取消探测"), R.drawable.close_action) { probe?.cancel() }
        }
        if (batchFailures.isNotEmpty()) Text(prefs.tr("保存失败，请重试") + " · " + batchFailures.joinToString(),
            Modifier.pageGutter(), color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
        updateNotice?.let { Text(prefs.tr(it), Modifier.pageGutter()) }
        if (toggles.failed) Failure("保存失败，请重试", prefs::tr) { toggles.retry() }
        val progress = checkProgress
        if (progress != null) {
            val (done, total) = progress
            Text(prefs.tr("正在探测：{done}/{total}", mapOf("done" to done.toString(), "total" to total.toString())),
                Modifier.pageGutter())
            LinearProgressIndicator(progress = { done.toFloat() / total.coerceAtLeast(1) }, modifier = Modifier.fillMaxWidth())
        } else if (probe != null || checking || (loading && sites.isEmpty())) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (failed) Failure("站点加载失败，请重试", prefs::tr) { failed = false; revision++ }
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (ordering && visibleSites.size > 1) item {
                Text(prefs.tr("拖动排序，或点按手柄上移、下移。测速只会临时改变显示顺序。"),
                    Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (visibleSites.isEmpty() && !loading && !failed) item {
                Text(prefs.tr(if (filtering) "没有找到" else "暂无内容"), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            itemsIndexed(visibleSites,key={_,site->site.getString("key")}) { i,site ->
                val id=site.getString("key")
                val info = info(site)
                val enabled = site.optBoolean("enabled", true)
                val name = info?.optText("name") ?: id
                Surface(color=if(dragged==id) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface) {
                    val categoryLabel=info?.optText("category")?.let { domainNames[it] }?.let(prefs::tr)
                    val summary=info?.optText("description").orEmpty()
                    val subtitle=listOfNotNull(
                        prefs.tr(availabilityLabels[site.optString("availability", "unchecked")] ?: "未检测"),
                        if (!enabled) prefs.tr("已停用") else null,
                        site.optText("version")?.let { "v$it" },
                        categoryLabel,
                        when(site.optString("origin")) { "builtin" -> prefs.tr("内置"); "official" -> prefs.tr("官方"); else -> null },
                    ).joinToString(" · ")
                    val wideSupporting=listOfNotNull(subtitle.takeIf(String::isNotBlank), summary.takeIf(String::isNotBlank)).joinToString("\n")
                    val tools:@Composable ()->Unit = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (!ordering) Switch(enabled, onCheckedChange = { value ->
                                toggles.save {
                                    setSiteEnabled(context, prefs, id, value)
                                    sites = sites.withSiteEnabled(id, value)
                                }
                            }, enabled = canEdit)
                            else Box(Modifier.size(48.dp), contentAlignment=Alignment.Center) {
                                OrderHandle(list, id, canEdit, prefs.tr("排序") + " " + name, prefs,
                                    visibleSites.getOrNull(i - 1)?.getString("key"), visibleSites.getOrNull(i + 1)?.getString("key"),
                                    moving={ active -> if (active) dragged=id else if (dragged==id) dragged=null }) {
                                    target -> (target as? String)?.let { move(id,it) }
                                }
                            }
                        }
                    }
                    val openSite = (if (ordering) Modifier else Modifier.combinedClickable(
                        enabled = canEdit,
                        onClick = { toggles.leave { selected = id } },
                        onLongClick = { toggles.leave { managing = true; picked = listOf(id) } },
                    )).semantics(mergeDescendants = ordering) {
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
    confirmCheck?.let { rows ->
        val keys = rows.map { it.getString("key") }
        AlertDialog(onDismissRequest = { confirmCheck = null },
            title = { Text(prefs.tr("检测可用性") + " (${keys.size})") },
            text = { Text(prefs.tr("仅检测已启用站点的默认列表。检测不会更改站点的启用状态。")) },
            dismissButton = { TextButton(onClick = { confirmCheck = null }) { Text(prefs.tr("取消")) } },
            confirmButton = { Button(enabled = canEdit && keys.isNotEmpty(), onClick = {
                confirmCheck = null
                failed = false
                updateNotice = null
                managing = false
                picked = emptyList()
                batchFailures = emptyList()
                checkProgress = 0 to keys.size
                probe = scope.launch {
                    try {
                        updateNotice = checkSiteAvailability(context, prefs, keys) { done, total ->
                            checkProgress = done to total
                        }
                    }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        updateNotice = prefs.tr("未完成：{items}", mapOf("items" to prefs.tr("检测可用性")))
                    }
                    finally { checkProgress = null; probe = null; revision++ }
                }
            }) { Text(prefs.tr("检测可用性")) } })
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
        status = ""
        category = null
        query = ""
        scope.launch { list.scrollToItem(0) }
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
            try {
                prefs.saveDomainOrder(values)
                list.keepPositionOnReorder()
                failed = false
            }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { saving = false }
        }
    }
    fun move(from: Int, to: Int) {
        if (from in domains.indices && to in domains.indices && from != to)
            save(domains.toMutableList().apply { add(to, removeAt(from)) })
    }
    fun close() { if (!saving) leave() }
    BackHandler(onBack = ::close)
    SettingsLayout(prefs, prefs.tr("分类顺序"), ::close) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(prefs.tr("拖动排序，或点按手柄上移、下移。发现页、搜索和分类栏都会采用这个顺序。"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ParkTool(prefs.tr("恢复默认顺序"), R.drawable.restore_order) { if (!saving) reset = true }
            if (failed) Text(prefs.tr("保存失败，请重试"), color = MaterialTheme.colorScheme.error)
        }
        LazyColumn(state=list) {
            itemsIndexed(domains,key={_,domain -> domain}) { i,domain ->
                val label = prefs.tr(domainNames[domain] ?: domain)
                ListItem(headlineContent={Text(label)},trailingContent={
                    OrderHandle(list, domain, !saving, prefs.tr("排序") + " " + label, prefs,
                        domains.getOrNull(i - 1), domains.getOrNull(i + 1)) { target ->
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
    return term.isEmpty() || listOf(key, entry.optText("name").orEmpty(), entry.optText("description").orEmpty(),
        domain, prefs.tr(domainNames[domain] ?: domain)).any { it.contains(term, ignoreCase = true) }
}
