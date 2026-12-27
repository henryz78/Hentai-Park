package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.PluginChange
import uniffi.park_ffi.PluginOffer

// 添加站点流程：地址输入 → 源仓库列表（可勾选多个）→ 逐个确认安装。页面和弹窗共用同一套状态，
// 避免为了加一个站点跳转到其它页面。
@Composable
internal fun SiteInstallFlow(
    prefs: ReaderPreferences,
    visible: Boolean,
    onDismiss: () -> Unit,
    onInstalled: (List<PluginChange>, String?) -> Unit,
) {
    if (!visible) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    var address by rememberSaveable { mutableStateOf("") }
    var repository by remember { mutableStateOf<List<JSONObject>?>(null) }
    var installedOrigins by remember { mutableStateOf(emptyMap<String, String>()) }
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf(emptySet<Int>()) }
    var offer by remember { mutableStateOf<PluginOffer?>(null) }
    var changed by remember { mutableStateOf(false) }
    // 仓库可能有重复 key 或无 key 条目。只保留当前脚本，按列表位置逐个校验和确认。
    var batch by remember { mutableStateOf(emptyList<Int>()) }
    var position by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf<String?>(null) }
    DisposableEffect(offer) { val saved = offer; onDispose { saved?.close() } }
    suspend fun previewNext() {
        val entries = repository ?: return
        while (position < batch.size) {
            val entry = entries[batch[position]]
            if (batch[position] !in selected) { position++; continue }
            progress = "${prefs.tr("正在下载并检查站点脚本…")} ${position + 1} / ${batch.size}"
            try {
                offer = sourceCall(context) { s, r ->
                    s.previewRepositoryPlugin(entry.getString("url"), entry.optText("sha256"),
                        entry.getString("repositoryUrl"), entry.optText("key"), version, r)
                }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                position++
            }
        }
        if (selected.isEmpty()) {
            onInstalled(emptyList(), null)
        } else {
            val failed = selected.map { entries[it].optText("name") ?: entries[it].optString("key") }
            message = prefs.tr("未完成：{items}", mapOf("items" to failed.joinToString("、")))
        }
    }
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        progress = null
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "站点加载失败，请重试" }
            finally { busy = false; progress = null }
        }
    }
    fun close() {
        if (busy) return
        if (changed) onInstalled(emptyList(), null) else onDismiss()
    }
    if (offer == null && repository == null) {
        var pasteFailed by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = ::close, title = { Text(prefs.tr("添加站点")) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = address, onValueChange = { address = it; pasteFailed = false; message = null },
                    enabled = !busy, singleLine = true, placeholder = { Text("https://") },
                    supportingText = { Text(prefs.tr("输入站点脚本（.js）或站点仓库（index.json）的地址。")) },
                    trailingIcon = {
                        TextButton(enabled = !busy, onClick = {
                            try {
                                val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                                val clip = clipboard?.primaryClip
                                if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.let { address = it.toString().trim() }
                                pasteFailed = false
                            } catch (_: SecurityException) { pasteFailed = true }
                        }) { Text(prefs.tr("粘贴")) }
                    })
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (pasteFailed) Text(prefs.tr("无法读取剪贴板，请重试"), color = MaterialTheme.colorScheme.error)
                message?.let { Text(prefs.tr(it), color = MaterialTheme.colorScheme.error) }
            }
        }, dismissButton = { TextButton(enabled = !busy, onClick = ::close) { Text(prefs.tr("取消")) } }, confirmButton = {
            TextButton(enabled = address.isNotBlank() && !busy, onClick = {
                val target = address.trim()
                work {
                    if (android.net.Uri.parse(target).lastPathSegment?.endsWith(".json", true) == true) {
                        val entries = JSONArray(sourceCall(context) { s, r -> s.pluginRepository(target, r) }).objects()
                        installedOrigins = JSONObject(sourceCall(context) { s, r -> s.pluginRegistry(r) })
                            .getJSONArray("sources").objects().associate { it.getString("key") to it.optString("origin") }
                        selected = entries.indices.filter { entries[it].optText("key") !in installedOrigins }.toSet()
                        repository = entries
                    } else offer = sourceCall(context) { s, r -> s.previewPluginUrl(target, null, version, r) }
                }
            }) { Text(prefs.tr("预览")) }
        })
    }
    if (offer == null) repository?.let { entries ->
        val linked = entries.filterNot { it.isNull("linkVersion") }.mapNotNull { it.optText("key") }
        val available = entries.indices.filter { entries[it].optText("key") !in installedOrigins }
        val allSelected = if (available.isEmpty()) selected.isNotEmpty() else available.all { it in selected }
        val domains = remember(entries) { entries.map { it.optText("category") ?: "other" }.distinct() }
        val visibleIds = entries.indices.filter {
            matchesSite(prefs, entries[it], entries[it].optString("key"), category, query)
        }
        val results = visibleIds.intersect(available.toSet())
        AlertDialog(onDismissRequest = ::close, title = { Text(prefs.tr("选择要安装的站点")) }, text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (entries.isNotEmpty()) item(key = "controls") {
                    Text(prefs.tr("新站点默认全选，安装后启用。"), style = MaterialTheme.typography.bodySmall)
                    ParkSearchInput(query, { query = it }, prefs.tr("搜索站点"), Modifier.padding(vertical = ParkGap.s))
                    if (domains.size > 1) Row(Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                        ParkTab(prefs.tr("全部分类"), category == null) { category = null }
                        for (id in domains) ParkTab(prefs.tr(domainNames[id] ?: id), category == id) { category = id }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val enabled = !busy && (available.isNotEmpty() || selected.isNotEmpty())
                        Row(Modifier.weight(1f).toggleable(allSelected, enabled, Role.Checkbox) {
                            selected = if (allSelected) emptySet() else selected + available
                        }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(allSelected, null, enabled = enabled, modifier = Modifier.size(44.dp))
                            Text(prefs.tr("全选"))
                        }
                        Text(prefs.tr("已选 {count}", mapOf("count" to selected.size.toString())),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (category != null || query.isNotBlank()) TextButton(
                        enabled = !busy && results.isNotEmpty(), onClick = { selected = results }
                    ) { Text(prefs.tr("仅选当前结果") + " (${results.size})") }
                }
                if (busy || message != null) item {
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    progress?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    message?.let { Text(prefs.tr(it), color = MaterialTheme.colorScheme.error,
                        maxLines = 3, overflow = TextOverflow.Ellipsis) }
                }
                if (linked.isNotEmpty() && category == null && query.isBlank()) item {
                    Text(linked.joinToString(" · "), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Button(enabled = !busy, onClick = {
                        work {
                            sourceCall(context) { service, request ->
                                service.linkPluginRepository(entries.first().getString("repositoryUrl"), linked, request)
                            }
                            val (changes, notice) = try { checkInstalledPlugins(context, prefs) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { emptyList<PluginChange>() to "部分站点更新失败" }
                            onInstalled(changes, notice)
                        }
                    }) { Text(prefs.tr("关联已安装站点并检查更新")) }
                }
                if (visibleIds.isEmpty()) item {
                    Text(prefs.tr(if (entries.isEmpty()) "暂无内容" else "没有找到"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(visibleIds, key = { it }) { id ->
                    val entry = entries[id]
                    val checked = id in selected
                    val origin = entry.optText("key")?.let { installedOrigins[it] }
                    // 外部仓库不能覆盖内置和官方站点。
                    val selectable = !busy && (origin == null || origin == "url")
                    Row(
                        Modifier.fillMaxWidth()
                            .toggleable(value = checked, enabled = selectable, role = Role.Checkbox) {
                                selected = if (checked) selected - id else selected + id
                            }
                            .padding(horizontal = 4.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.weight(1f)) {
                            RepositoryEntrySummary(prefs, entry, origin = origin)
                        }
                        Checkbox(checked = checked, onCheckedChange = null, enabled = selectable)
                    }
                }
            }
        }, dismissButton = {
            TextButton(enabled = !busy, onClick = ::close) { Text(prefs.tr("取消")) }
        }, confirmButton = {
            Button(enabled = !busy && selected.isNotEmpty(), onClick = {
                work {
                    batch = selected.sorted()
                    position = 0
                    previewNext()
                }
            }) { Text(prefs.tr("安装")) }
        })
    }
    offer?.let { candidate ->
        key(candidate) {
            PluginReview(prefs, candidate, busy, message, cancel = {
                offer = null
                message = null
                batch = emptyList()
            }) {
                work {
                    val pluginKey = JSONObject(candidate.description()).getJSONObject("manifest").getString("key")
                    sourceCall(context) { s, r -> s.applyPluginChange(context, candidate, r) }
                    prefs.displayOrder.clear()
                    changed = true
                    offer = null
                    if (repository == null) {
                        onInstalled(emptyList(), null)
                    } else {
                        installedOrigins = installedOrigins + (pluginKey to "url")
                        val installed = batch[position]
                        selected = selected.filterNot { it == installed || repository?.get(it)?.optText("key") == pluginKey }.toSet()
                        position++
                        previewNext()
                    }
                }
            }
        }
    }
}

@Composable
internal fun RepositoryEntrySummary(prefs: ReaderPreferences, entry: JSONObject, origin: String?) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(entry.optText("name") ?: entry.optText("key").orEmpty(),
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary)
        val detail = listOfNotNull(
            entry.optText("category")?.let { prefs.tr(domainNames[it] ?: it) },
            entry.optText("version")?.let { "v$it" },
            entry.optText("type")?.let { type -> prefs.tr(typeName(type)) },
            if (origin != null) prefs.tr("已安装") else null,
            when (origin) {
                "builtin" -> prefs.tr("内置")
                "official" -> prefs.tr("官方")
                else -> null
            },
        ).joinToString(" · ")
        if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        entry.optText("description")?.let { summary ->
            Text(summary, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

internal fun JSONObject.optText(field: String): String? =
    if (isNull(field)) null else optString(field).trim().takeIf(String::isNotEmpty)

// 内容类型的中文名。与发现页分类名保持同一套叫法。
internal fun typeName(type: String): String = when (type) {
    "video" -> "视频"
    "comic" -> "漫画"
    "novel" -> "小说"
    "voice" -> "音频"
    "game" -> "游戏"
    "tavern" -> "酒馆"
    "article" -> "文章"
    else -> type
}
