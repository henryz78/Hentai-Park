package com.hentaipark.hentai_park

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import uniffi.park_ffi.discoveryDomains

@Composable
internal fun SiteBatchBar(
    prefs: ReaderPreferences,
    chosen: List<JSONObject>,
    batchBusy: Boolean,
    setBusy: (Boolean) -> Unit,
    complete: (failed: List<String>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    val domains = remember(prefs.domainOrder) { discoveryDomains(prefs.domainOrder, "all", "all") }
    val personal = chosen.filter { it.optString("origin", "builtin") !in listOf("builtin", "official") }
    var categoriesMenu by remember { mutableStateOf(false) }
    var batchConfirm by remember { mutableStateOf(false) }

    fun batchApply(action: String, category: String? = null) {
        if (batchBusy || chosen.isEmpty()) return
        setBusy(true)
        scope.launch {
            val failed = mutableListOf<String>()
            try {
                if (action == "remove") {
                    for (site in personal) {
                        try {
                            sourceCall(context) { service, request ->
                                service.previewInstalledPlugin(site.toString(), "uninstall", null, version, request).use {
                                    service.applyPluginChange(context, it, request)
                                }
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { failed.add(site.getString("key")) }
                    }
                } else {
                    val keys = chosen.map { it.getString("key") }
                    try {
                        sourceCall(context) { service, request ->
                            service.editPlugins(keys, action, category, request)
                            keys.forEach { HomeSnapshots.invalidate(context, it) }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failed.addAll(keys) }
                }
                complete(failed)
            } finally {
                prefs.displayOrder.clear()
                setBusy(false)
            }
        }
    }

    if (batchBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
    Surface(tonalElevation = 2.dp) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(prefs.copy.text("已选择 {value0} 项", mapOf("value0" to chosen.size.toString())),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val editable = !batchBusy && chosen.isNotEmpty()
                ParkTool(prefs.tr("启用"), enabled = editable) { batchApply("enable") }
                ParkTool(prefs.tr("停用"), enabled = editable) { batchApply("disable") }
                ParkTool(prefs.tr("置顶"), enabled = editable) { batchApply("first") }
                ParkTool(prefs.tr("置底"), enabled = editable) { batchApply("last") }
                Box {
                    ParkTool(prefs.tr("选择分类"), R.drawable.category_action, editable) { categoriesMenu = true }
                    DropdownMenu(expanded = categoriesMenu, onDismissRequest = { categoriesMenu = false }) {
                        DropdownMenuItem(text = { Text(prefs.tr("默认")) }, onClick = { categoriesMenu = false; batchApply("category") })
                        for (domain in domains) {
                            DropdownMenuItem(text = { Text(prefs.tr(domainNames[domain] ?: domain)) },
                                onClick = { categoriesMenu = false; batchApply("category", domain) })
                        }
                    }
                }
                TextButton(enabled = !batchBusy && personal.isNotEmpty(), onClick = { batchConfirm = true }) {
                    Text(prefs.tr("卸载"), color = if (personal.isEmpty()) LocalContentColor.current else MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    if (batchConfirm) AlertDialog(onDismissRequest = { batchConfirm = false },
        title = { Text(prefs.tr("卸载所选第三方站点？")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(prefs.tr("这个站点的设置、登录信息与 Cookie 都会被删除。书架中的收藏与下载不受影响。"))
                Text(personal.joinToString("\n") { it.getString("key") })
            }
        },
        dismissButton = { TextButton(onClick = { batchConfirm = false }) { Text(prefs.tr("取消")) } },
        confirmButton = { TextButton(onClick = { batchConfirm = false; batchApply("remove") }) { Text(prefs.tr("卸载")) } })
}
