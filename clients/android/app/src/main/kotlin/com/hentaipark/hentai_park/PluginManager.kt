package com.hentaipark.hentai_park

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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

private fun JSONArray.rows() = List(length()) { getJSONObject(it) }

internal suspend fun <T> nativeRequest(
    onSiteProgress: ((Int, Int) -> Unit)? = null,
    run: (Request) -> T,
): T = coroutineScope {
    val request = Request()
    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { request.cancel() }
    }
    val progress = onSiteProgress?.let { report ->
        launch {
            while (isActive) {
                delay(200)
                request.siteBatchProgress()?.let { report(it.completed.toInt(), it.total.toInt()) }
            }
        }
    }
    try {
        withContext(Dispatchers.IO) { run(request) }
    } catch (e: SourceFailure.Cancelled) {
        // 如果用户已停止操作，原生请求先返回时也要走协程取消路径。
        currentCoroutineContext().ensureActive()
        throw e
    } finally {
        withContext(NonCancellable) {
            progress?.cancelAndJoin()
            watcher.cancelAndJoin()
            request.close()
        }
    }
}

internal suspend fun <T> sourceCall(
    context: Context,
    onSiteProgress: ((Int, Int) -> Unit)? = null,
    run: (SourceService, Request) -> T,
): T = nativeRequest(onSiteProgress) { request ->
    val service = try { AndroidSources.get(context) }
    catch (e: Exception) { RuntimeJournal.sourceFailure(RuntimeJournal.Event.SourceHost,e); throw e }
    run(service, request)
}

internal fun SourceService.applyPluginChange(context: Context, offer: PluginOffer, request: Request) {
    val info = JSONObject(offer.description())
    val source = info.optJSONObject("manifest")?.optString("key").orEmpty()
        .ifBlank { info.optJSONObject("existing")?.optString("key").orEmpty() }
    confirmPlugin(offer, AndroidRecoveryBrowser, request)
    if (source.isNotBlank()) HomeSnapshots.invalidate(context, source)
}

internal suspend fun checkInstalledPlugins(context: Context, prefs: ReaderPreferences): Pair<List<PluginChange>, String?> =
    sourceCall(context) { service, request ->
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        service.checkAllPluginUpdates(version, request).use { result ->
            val changes = result.items()
            val notice = when {
                result.incomplete() -> "部分站点更新失败"
                changes.isEmpty() -> "站点已是最新版本"
                else -> null
            }
            changes to notice
        }
    }

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PluginManager(prefs:ReaderPreferences,initial:List<PluginChange>,checkSoftware:()->Unit,leave:()->Unit) {
    val context=LocalContext.current
    val version=remember { context.packageManager.getPackageInfo(context.packageName,0).versionName.orEmpty() }
    val scope=rememberCoroutineScope()
    var revision by remember {mutableIntStateOf(0)}
    var busy by remember {mutableStateOf(false)}
    val toggles = rememberPreferenceWrites()
    var message by remember {mutableStateOf<String?>(null)}
    var rows by remember {mutableStateOf(emptyList<JSONObject>())}
    var changes by remember(initial) {mutableStateOf(initial)}
    val listState=rememberLazyListState()
    LaunchedEffect(changes){if(changes.isNotEmpty())listState.scrollToItem(0)}
    var offer by remember {mutableStateOf<PluginOffer?>(null)}
    var adding by rememberSaveable {mutableStateOf(false)}
    var selected by rememberSaveable {mutableStateOf<String?>(null)}
    var sorting by rememberSaveable {mutableStateOf(false)}
    var managing by rememberSaveable {mutableStateOf(false)}
    var batchPicked by rememberSaveable {mutableStateOf(emptyList<String>())}
    var batchBusy by remember { mutableStateOf(false) }
    var batchFailures by remember { mutableStateOf(emptyList<String>()) }
    var updating by remember {mutableStateOf(false)}
    DisposableEffect(offer) {val saved=offer;onDispose {saved?.close()}}
    val currentChanges by rememberUpdatedState(changes)
    DisposableEffect(changes) {
        val saved=changes
        onDispose {saved.filterNot { it in currentChanges }.forEach { it.close() }}
    }
    DisposableEffect(Unit) { onDispose { currentChanges.forEach { it.close() } } }
    fun work(action:suspend ()->Unit) {
        if (busy) return
        if (toggles.busy) { toggles.leave { work(action) }; return }
        busy=true
        message=null
        scope.launch {
            try {action()}
            catch (e:CancellationException) {throw e}
            catch (_:Exception) {message="站点加载失败，请重试"}
            finally {busy=false}
        }
    }
    LaunchedEffect(revision) {
        try {
            rows=JSONObject(sourceCall(context){s,r->s.pluginRegistry(r)})
                .getJSONArray("sources").rows().sortedBy { it.optInt("order") }
        } catch(e:CancellationException){throw e}
        catch(_:Exception){message="站点加载失败，请重试"}
    }
    val file = rememberPluginFilePicker(version) { preview -> work { offer = preview() } }
    if(sorting) { SiteOrderPage(prefs, { found -> changes=found; sorting=false }) { sorting=false; revision++ }; return }
    selected?.let { key ->
        val row = rows.firstOrNull { it.getString("key") == key }
        if (row != null) {
            key(key) { SourceOptions(key,prefs,disabled=!row.optBoolean("enabled",true)) { selected=null; revision++ } }
        } else {
            BackHandler { selected=null }
            if (message == null) PageLoading()
            else Failure(message.orEmpty(),prefs::tr) { selected=null; revision++ }
        }
        return
    }
    fun closePage() {
        if (batchBusy) return
        if (managing) {
            managing = false
            batchPicked = emptyList()
            batchFailures = emptyList()
        } else toggles.leave(leave)
    }
    BackHandler(onBack = ::closePage)
    SettingsLayout(prefs, prefs.tr("站点管理"), ::closePage, backEnabled = !batchBusy, actions = {
        ParkTool(prefs.tr("软件更新"), enabled = !busy && !managing, onClick = { toggles.leave(checkSoftware) })
    }) {
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (managing) {
                ParkTool(prefs.tr(if (batchPicked.size == rows.size) "取消全选" else "全选"),
                    R.drawable.select_action, !batchBusy && rows.isNotEmpty()) {
                    batchPicked = if (batchPicked.size == rows.size) emptyList() else rows.map { it.getString("key") }
                }
                ParkTool(prefs.tr("取消选择"), R.drawable.close_action, !batchBusy) {
                    managing = false; batchPicked = emptyList(); batchFailures = emptyList()
                }
            } else {
                ParkTool(prefs.tr("添加站点"), R.drawable.add_action, !busy) { toggles.leave { adding = true } }
                ParkTool(prefs.tr("文件"), R.drawable.folder_action, !busy) { file.launch(arrayOf("*/*")) }
                ParkTool(prefs.tr("检查更新"), R.drawable.refresh_action, !busy) {
                    work {
                        val (found, notice) = checkInstalledPlugins(context, prefs)
                        changes = found
                        message = notice
                    }
                }
                ParkTool(prefs.tr("批量操作"), R.drawable.select_action, !busy && rows.isNotEmpty()) { toggles.leave { managing = true } }
            }
            ParkTool(prefs.tr("排序"), R.drawable.swap_vertical, !busy && !managing) { toggles.leave { sorting = true } }
        }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (toggles.failed) Failure("保存失败，请重试", prefs::tr) { toggles.retry() }
        message?.let { Text(prefs.tr(it), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium) }
        val updates = remember(changes) { changes.filter { !JSONObject(it.description()).isNull("entry") } }
        if (!managing && updates.isNotEmpty()) {
            ParkButton(modifier = Modifier.padding(horizontal = 16.dp), enabled=!busy, onClick={ updating=true }) {
                Text(prefs.tr("更新全部") + " (${updates.size})")
            }
        }
        if (updating) {
            AlertDialog(onDismissRequest={updating=false},title={Text(prefs.tr("更新全部"))},text={
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(prefs.tr("确认前请核对插件来源和版本。"))
                    for (change in updates) {
                        val entry=JSONObject(change.description()).getJSONObject("entry")
                        Text(listOf(entry.optString("name",entry.getString("key")),entry.getString("version"),
                            android.net.Uri.parse(entry.getString("url")).host).joinToString(" · "))
                    }
                }
            },dismissButton={TextButton(onClick={updating=false}){ Text(prefs.tr("取消")) }},
                confirmButton={TextButton(onClick={
                    updating=false
                    work {
                        val applied = mutableSetOf<PluginChange>()
                        for (change in updates) {
                            try {
                                sourceCall(context) { service,request ->
                                    service.previewPluginChange(change,version,request).use { candidate ->
                                        service.applyPluginChange(context, candidate, request)
                                    }
                                }
                                applied.add(change)
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { message="部分站点更新失败" }
                        }
                        prefs.displayOrder.clear()
                        changes=changes.filterNot { it in applied }
                        revision++
                    }
                }){Text(prefs.tr("更新全部"))}})
        }
        if (batchFailures.isNotEmpty()) Text(prefs.tr("保存失败，请重试") + " · " + batchFailures.joinToString(),
            Modifier.pageGutter(), color = MaterialTheme.colorScheme.error, maxLines = 2)
        LazyColumn(state=listState, modifier=Modifier.weight(1f)) {
            if (!managing) items(changes){change->
                val info=remember(change){JSONObject(change.description())}
                val old=info.getJSONObject("existing")
                val next=info.optJSONObject("entry")
                ListItem(headlineContent={Text(next?.optString("name") ?: old.getString("key"))},
                    supportingContent={
                        Text(listOfNotNull(old.optString("version"),next?.optString("version")).joinToString(" → ") +
                            if(old.optString("origin")=="url") " · "+prefs.tr("第三方站点") else "")
                    },
                    trailingContent={TextButton(enabled=!busy,onClick={work {
                        offer=sourceCall(context){s,r->s.previewPluginChange(change,version,r)}
                    }}){Text(prefs.tr(if(next==null)"移除" else "预览"))}})
            }
            items(rows,key={it.getString("key")}) {row->
                val key=row.getString("key")
                val checked = key in batchPicked
                val modifier = if (managing) Modifier.toggleable(checked, !batchBusy, Role.Checkbox) {
                    batchPicked = if (checked) batchPicked - key else batchPicked + key
                } else Modifier.combinedClickable(enabled = !busy, onClick = { toggles.leave { selected = key } },
                    onLongClick = { toggles.leave { managing = true; batchPicked = listOf(key) } })
                ListItem(modifier = modifier,
                    leadingContent = if (managing) ({ Checkbox(checked, null, enabled = !batchBusy) }) else null,
                    headlineContent={Text(row.getString("key"))},supportingContent={
                        Text(listOfNotNull(row.optString("version"),prefs.tr(when(row.optString("origin","builtin")){
                            "builtin"->"内置站点";"official"->"官方站点仓库";else->"第三方站点"
                        }),prefs.tr("已停用").takeIf{!row.optBoolean("enabled",true)}).joinToString(" · "))
                    }, trailingContent = {
                        if (!managing) Switch(row.optBoolean("enabled", true), enabled = !busy, onCheckedChange = { enabled ->
                            toggles.save {
                                setSiteEnabled(context, prefs, key, enabled)
                                rows = rows.withSiteEnabled(key, enabled)
                            }
                        })
                    })
            }
        }
        if (managing) {
            val chosen = rows.filter { it.getString("key") in batchPicked }
            SiteBatchBar(prefs, chosen, batchBusy, { batchBusy = it }) { failures ->
                batchFailures = failures
                batchPicked = failures
                managing = failures.isNotEmpty()
                changes = emptyList()
                message = null
                revision++
            }
        }
    }
    SiteInstallFlow(prefs, adding, { adding = false }) { found, notice ->
        adding = false
        changes = found
        message = notice
        revision++
    }
    offer?.let {candidate->
        PluginReview(prefs,candidate,busy,message,{offer=null}) {
            work {
                sourceCall(context){s,r->s.applyPluginChange(context, candidate, r)}
                prefs.displayOrder.clear()
                offer=null;changes=emptyList();revision++
            }
        }
    }
}

@Composable
internal fun PluginReview(prefs: ReaderPreferences, candidate: PluginOffer, busy: Boolean,
                          message: String?, cancel: () -> Unit, checkAfterInstall: Boolean = false,
                          confirm: () -> Unit) {
        val info=remember(candidate){JSONObject(candidate.description())}
        val manifest=info.optJSONObject("manifest")
        val old=info.optJSONObject("existing")
        val withdraw=info.optBoolean("withdrawn")
        val reset=info.optBoolean("resetPrivateState")
        val action=when { info.optBoolean("personal")->"卸载";withdraw->"移除";info.optString("origin")=="builtin"->"恢复内置版本";checkAfterInstall->"安装并检测";else->"安装" }
        AlertDialog(onDismissRequest={if(!busy)cancel()},title={Text(manifest?.optString("name") ?: old?.optString("key").orEmpty())},
            text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
                val key = manifest?.optString("key").orEmpty().ifBlank { old?.optString("key").orEmpty() }
                if (key.isNotEmpty()) ReviewField(key)
                if(reset) Text(prefs.tr("无法核实文件来源。替换后将清除该站点的设置、登录信息、Cookie 和私有数据，需重新登录。书库、阅读进度和下载会保留。"),color=MaterialTheme.colorScheme.error)
                ReviewField(listOfNotNull(old?.optText("version"),manifest?.optText("version")).joinToString(" → "))
                val meta = listOfNotNull(
                    manifest?.optText("category")?.let { prefs.tr(domainNames[it] ?: it) },
                    manifest?.optText("type")?.let { prefs.tr(typeName(it)) },
                ).joinToString(" · ")
                if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                manifest?.optText("description")?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if(withdraw) Text(prefs.tr("这个站点的设置、登录信息与 Cookie 都会被删除。书架中的收藏与下载不受影响。"))
                else {
                    ReviewField(info.optString("url").ifBlank {prefs.tr("文件")})
                    ReviewField("SHA-256 "+info.optString("sha256"))
                    val domains=manifest?.optJSONArray("domains")?:JSONArray()
                    if(domains.length()>0) ReviewField(prefs.tr("所属站点")+"\n"+List(domains.length()){domains.getString(it)}.joinToString(", "))
                    Text(prefs.tr("站点脚本会以你的身份访问上述站点。只安装你信任的来源。"))
                    if (checkAfterInstall) Text(prefs.tr("仅检测已启用站点的默认列表。检测不会更改站点的启用状态。"))
                }
                if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                message?.let{Text(prefs.tr(it))}
            }},dismissButton={TextButton(enabled=!busy,onClick=cancel){Text(prefs.tr("取消"))}},
            confirmButton={
                if(reset) ParkButton(enabled=!busy,onClick=confirm,colors=ButtonDefaults.buttonColors(
                    containerColor=MaterialTheme.colorScheme.error,contentColor=MaterialTheme.colorScheme.onError
                )){Text(prefs.tr("替换并重置"))}
                else ParkButton(enabled=!busy,onClick=confirm){Text(prefs.tr(action))}
            })
}


@Composable
internal fun ReviewField(value: String) {
    androidx.compose.foundation.text.selection.SelectionContainer { Text(value) }
}

@Composable
internal fun PluginMaintenance(source:String,prefs:ReaderPreferences,leave:()->Unit,updated:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var record by remember(source){mutableStateOf<JSONObject?>(null)}
    var file by remember(source){mutableStateOf<String?>(null)}
    var attempt by remember(source){mutableIntStateOf(0)}
    var active by remember(source){mutableStateOf(false)}
    var error by remember(source){mutableStateOf<String?>(null)}
    var offer by remember(source){mutableStateOf<PluginOffer?>(null)}
    DisposableEffect(offer){val previous=offer;onDispose{previous?.close()}}
    LaunchedEffect(source,attempt) {
        error=null
        try {
            record=JSONObject(sourceCall(context){s,r->s.pluginRegistry(r)}).getJSONArray("sources").objects().find {it.optString("key")==source}
            file=withContext(Dispatchers.IO){
                val text=context.assets.open("sources/index.json").bufferedReader().use {it.readText()}
                JSONObject(text).getJSONArray("sources").objects().find {it.getString("key")==source}?.getString("file")
            }
        } catch(e:CancellationException){throw e}
        catch(_:Exception){error="站点加载失败，请重试"}
    }
    val row=record
    val managed=row?.optString("origin","builtin") in setOf("builtin","official")
    fun select(action:String) {
        if(active || row==null) return
        active=true;error=null
        scope.launch {
            try {
                val version=context.packageManager.getPackageInfo(context.packageName,0).versionName.orEmpty()
                val bytes=if(action=="restore") withContext(Dispatchers.IO){
                    val name=requireNotNull(file)
                    require(name==name.substringAfterLast('/') && name==name.substringAfterLast('\\') && name.endsWith(".js"))
                    context.assets.open("sources/"+name).use {it.readBytes()}
                } else null
                offer=sourceCall(context){s,r->s.previewInstalledPlugin(row.toString(),action,bytes,version,r)}
            } catch(e:CancellationException){throw e}
            catch(_:Exception){error="站点加载失败，请重试"}
            finally{active=false}
        }
    }
    if(row!=null) {
        if(managed && file!=null) ParkTool(prefs.tr("恢复内置版本"), R.drawable.restore_order, !active) { select("restore") }
        if(!managed) {
            if(row.optString("url").isNotBlank()) ParkTool(prefs.tr("从原地址更新"), R.drawable.refresh_action, !active) { select("update") }
            TextButton(enabled=!active,onClick={select("uninstall")}){Text(prefs.tr("卸载"))}
        }
    }
    if(offer==null) error?.let{Failure(it,prefs::tr){attempt++}}
    offer?.let { chosen->
        PluginReview(prefs,chosen,active,error,{offer=null}) {
            active=true
            scope.launch {
                try {
                    val removing=JSONObject(chosen.description()).optBoolean("personal")
                    sourceCall(context){s,r->s.applyPluginChange(context, chosen, r)}
                    prefs.displayOrder.clear();offer=null
                    if(removing) leave() else {attempt++;updated()}
                } catch(e:CancellationException){throw e}
                catch(_:Exception){error="站点加载失败，请重试"}
                finally{active=false}
            }
        }
    }
}
