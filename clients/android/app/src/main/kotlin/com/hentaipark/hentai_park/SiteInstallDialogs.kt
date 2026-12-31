package com.hentaipark.hentai_park

import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.PluginChange
import uniffi.park_ffi.PluginOffer
import java.io.ByteArrayOutputStream

@Composable
internal fun rememberPluginFilePicker(
    version: String, onPicked: (suspend () -> PluginOffer) -> Unit,
): ManagedActivityResultLauncher<Array<String>, Uri?> {
    val context = LocalContext.current
    return rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) onPicked {
            sourceCall(context) { service, request ->
                val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(out.size() + count <= 4 * 1024 * 1024)
                        out.write(buffer, 0, count)
                    }
                    out.toByteArray()
                }
                service.previewPluginFile(bytes, version, request)
            }
        }
    }
}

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
    var checkNotice by remember { mutableStateOf<String?>(null) }
    var reviewing by remember { mutableStateOf<BatchReview?>(null) }
    var operation by remember { mutableStateOf<Job?>(null) }
    var stopping by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf<BatchProgress?>(null) }
    DisposableEffect(offer) { val saved = offer; onDispose { saved?.close() } }
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        stopping = false
        operation = scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "站点加载失败，请重试" }
            finally { busy = false; progress = null; reviewing = null }
        }
    }
    val file = rememberPluginFilePicker(version) { preview -> work { offer = preview() } }
    suspend fun checkInstalled(installed: Collection<String>) {
        checkNotice = if (stopping) prefs.tr("未检测") else try {
            progress = BatchProgress(0, installed.size, installing = false, checking = true)
            checkSiteAvailability(context, prefs, installed) { done, total ->
                progress = BatchProgress(done, total, installing = false, checking = true)
            }
        } catch (e: CancellationException) {
            if (!stopping) throw e
            prefs.tr("检测可用性") + " · " + prefs.tr("已取消")
        } catch (_: Exception) {
            prefs.tr("未完成：{items}", mapOf("items" to prefs.tr("检测可用性")))
        }
    }
    suspend fun installSelection(entries: List<JSONObject>) {
        val ids = selected.sorted()
        fun unfinished(ids: Collection<Int>): String {
            val names = ids.map { entries[it].optText("name") ?: entries[it].optString("key") }
            return prefs.tr("未完成：{items}", mapOf("items" to names.joinToString("、")))
        }
        RepositoryBatch().use { batch ->
            val failed = mutableListOf<Int>()
            for ((index, id) in ids.withIndex()) {
                progress = BatchProgress(index, ids.size, installing = false)
                val entry = entries[id]
                val replacing = entry.optText("key") in installedOrigins
                try {
                    val key = sourceCall(context) { s, r ->
                        batch.inspect(id, entry, replacing) { s.previewEntry(entry, version, r) }
                    }
                    // 补齐仓库未声明的标识，让同站别名、全选和重试沿用本次校验结果。
                    if (entry.optText("key") == null) entry.put("key", key)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { failed.add(id) }
            }
            if (batch.sites.isEmpty()) {
                message = unfinished(failed)
                return
            }
            val reviewedKeys = batch.sites.values.mapTo(mutableSetOf()) { it.key }
            val rejected = failed.filterNot { entries[it].optText("key") in reviewedKeys }
            val review = BatchReview(batch.sites, rejected.takeIf { it.isNotEmpty() }?.let(::unfinished))
            reviewing = review
            if (!review.confirmed.await()) return
            reviewing = null
            val installed = mutableSetOf<String>()
            for ((index, item) in batch.sites.entries.withIndex()) {
                if (stopping) break
                progress = BatchProgress(index, batch.sites.size, installing = true)
                try {
                    sourceCall(context) { s, r ->
                        batch.install(context, s, r, entries[item.key], version, item.value)
                    }
                    installed.add(item.value.key)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* 保留失败项，继续安装其余已确认的站点。 */ }
            }
            if (installed.isNotEmpty()) {
                changed = true
                prefs.displayOrder.clear()
                installedOrigins = installedOrigins + installed.associateWith { "url" }
                val completed = batch.sites.filterValues { it.key in installed }
                val urls = completed.keys.mapTo(mutableSetOf()) { entries[it].getString("url") }
                val digests = completed.values.mapTo(mutableSetOf()) { it.digest.lowercase() }
                selected = ids.filterNot { id ->
                    val entry = entries[id]
                    entry.optText("key") in installed || entry.optText("url")?.let(urls::contains) == true ||
                        entry.optText("sha256")?.lowercase() in digests
                }.toSet()
                checkInstalled(installed)
            }
            if (selected.isEmpty()) onInstalled(emptyList(), checkNotice) else message = unfinished(selected)
        }
    }
    fun close() {
        if (busy) return
        if (changed) onInstalled(emptyList(), checkNotice) else onDismiss()
    }
    val status = progress
    if (status != null && reviewing == null) {
        fun stop() {
            // 校验可直接取消，安装时先等当前站点提交或回滚。
            stopping = true
            if (!status.installing) operation?.cancel()
        }
        AlertDialog(onDismissRequest = ::stop, text = {
            Column(verticalArrangement = Arrangement.spacedBy(ParkGap.m)) {
                val action = when {
                    status.checking -> prefs.tr("检测可用性")
                    status.installing -> prefs.tr("正在安装…")
                    else -> prefs.tr("正在下载并检查站点脚本…")
                }
                Text("$action ${status.done} / ${status.total}")
                LinearProgressIndicator(progress = { status.done.toFloat() / status.total.coerceAtLeast(1) },
                    modifier = Modifier.fillMaxWidth())
            }
        }, confirmButton = {
            TextButton(enabled = !stopping, onClick = ::stop) { Text(prefs.tr("停止")) }
        })
        return
    }
    if (offer == null && repository == null) {
        var pasteFailed by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = ::close, title = { Text(prefs.tr("添加站点")) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ParkTool(prefs.tr("文件") + " (.js)", R.drawable.folder_action, !busy) {
                    file.launch(arrayOf("*/*"))
                }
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
        }, dismissButton = {
            TextButton(onClick = { if (busy) operation?.cancel() else close() }) { Text(prefs.tr("取消")) }
        }, confirmButton = {
            TextButton(enabled = address.isNotBlank() && !busy, onClick = {
                val target = address.trim()
                work {
                    if (Uri.parse(target).lastPathSegment?.endsWith(".json", true) == true) {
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
        val review = reviewing
        if (review != null) {
            RepositoryReviewDialog(prefs, entries, review)
            return@let
        }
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
                    checkNotice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    message?.let { Text(prefs.tr(it), color = MaterialTheme.colorScheme.error,
                        maxLines = 3, overflow = TextOverflow.Ellipsis) }
                }
                if (linked.isNotEmpty() && category == null && query.isBlank()) item {
                    Text(linked.joinToString(" · "), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    ParkButton(enabled = !busy, onClick = {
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
            TextButton(enabled = !busy, onClick = ::close) { Text(prefs.tr(if (changed) "完成" else "取消")) }
        }, confirmButton = {
            ParkButton(enabled = !busy && selected.isNotEmpty(), onClick = {
                work { installSelection(entries) }
            }) { Text(prefs.tr("安装并检测")) }
        })
    }
    offer?.let { candidate ->
        key(candidate) {
            PluginReview(prefs, candidate, busy, message, checkAfterInstall = true, cancel = {
                offer = null
                message = null
            }) {
                work {
                    val key = JSONObject(candidate.description()).getJSONObject("manifest").getString("key")
                    sourceCall(context) { s, r -> s.applyPluginChange(context, candidate, r) }
                    prefs.displayOrder.clear()
                    changed = true
                    offer = null
                    checkInstalled(listOf(key))
                    onInstalled(emptyList(), checkNotice)
                }
            }
        }
    }
}

private data class BatchProgress(val done: Int, val total: Int, val installing: Boolean, val checking: Boolean = false)

private class BatchReview(val sites: Map<Int, ReviewedSite>, val failure: String?) {
    val confirmed = CompletableDeferred<Boolean>()
}

@Composable
private fun RepositoryReviewDialog(prefs: ReaderPreferences, entries: List<JSONObject>, review: BatchReview) {
    val sites = remember(review) { review.sites.toList() }
    fun cancel() { review.confirmed.complete(false) }
    AlertDialog(onDismissRequest = ::cancel, title = {
        Text(prefs.tr("安装") + " (${sites.size})")
    }, text = {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(ParkGap.m)) {
            item {
                Text(prefs.tr("只安装你信任的站点：站点脚本可以访问网络，并读取它所属站点的登录信息。"))
                Text(prefs.tr("仅检测已启用站点的默认列表。检测不会更改站点的启用状态。"))
                review.failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            items(sites, key = { it.first }) { (id, site) ->
                Column(verticalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
                    HorizontalDivider()
                    Text(site.name, style = MaterialTheme.typography.titleSmall)
                    val versions = listOfNotNull(site.previous, site.version).joinToString(" → ")
                    Text("${site.key} · $versions")
                    if (site.domains.isNotEmpty()) Text(prefs.tr("所属站点") + "\n" + site.domains.joinToString(", "))
                    ReviewField(entries[id].getString("url"))
                    ReviewField("SHA-256 " + site.digest)
                }
            }
        }
    }, dismissButton = {
        TextButton(onClick = ::cancel) { Text(prefs.tr("取消")) }
    }, confirmButton = {
        ParkButton(onClick = { review.confirmed.complete(true) }) { Text(prefs.tr("信任并安装")) }
    })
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
