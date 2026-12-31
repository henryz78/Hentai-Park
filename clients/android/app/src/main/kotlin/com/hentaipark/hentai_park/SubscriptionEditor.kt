package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import uniffi.park_ffi.SourceFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.json.JSONTokener
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.SubscriptionSite

private fun subscriptionKeyword(text: String): String? {
    if (text.length > 2048 || !text.startsWith("{")) return null
    return runCatching {
        val tokens = JSONTokener(text)
        val parsed = JSONObject(tokens)
        if (tokens.nextClean() != '\u0000' || parsed.optJSONObject("filters") == null) null
        else parsed.opt("keyword") as? String
    }.getOrNull()
}

@Composable
internal fun SubscriptionEditor(
    store: ProgressStore, prefs: ReaderPreferences, original: JSONObject?, close: () -> Unit, saved: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sites by remember { mutableStateOf<List<SubscriptionSite>?>(null) }
    var source by rememberSaveable { mutableStateOf(original?.getString("source").orEmpty()) }
    var dimension by rememberSaveable { mutableStateOf(original?.getString("dimension").orEmpty()) }
    var input by rememberSaveable { mutableStateOf(original?.getString("target").orEmpty()) }
    var label by rememberSaveable { mutableStateOf(original?.getString("label").orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(prefs, attempt) {
        if (original != null) return@LaunchedEffect
        error = null
        try {
            val found = sourceCall(context) { service, request ->
                service.subscriptionSites(prefs.copy.locale(), request)
            }
            sites = found
            val initial = found.firstOrNull { it.key == source }
                ?: found.firstOrNull { site -> site.dimensions.any { !it.tagOnly } }
                ?: found.firstOrNull()
            val previous = initial?.dimensions?.firstOrNull { initial.key == source && it.key == dimension }
            source = initial?.key.orEmpty()
            dimension = (previous ?: initial?.dimensions?.firstOrNull { !it.tagOnly }
                ?: initial?.dimensions?.firstOrNull())?.key.orEmpty()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "站点加载失败，请重试" }
    }
    val site = sites?.find { it.key == source }
    val selected = site?.dimensions?.find { it.key == dimension }
    val originalKeyword = remember(original, dimension) {
        if (dimension == "filter") original?.optString("target")?.let(::subscriptionKeyword) else null
    }
    var editingFilter by rememberSaveable { mutableStateOf(false) }
    val fromTag = selected?.tagOnly == true || (editingFilter && originalKeyword != null)
    val hint = if (fromTag) {
        prefs.tr("打开作品详情页，在标签菜单中选择“{action}”。", mapOf("action" to prefs.tr("订阅此标签更新")))
    } else selected?.hint ?: when (dimension) {
        "search" -> prefs.tr("输入作品、作者或话题关键词")
        "posts" -> prefs.tr("用户名、频道名或主页链接")
        else -> selected?.let { prefs.tr("输入所选站点的{type}，例如名称或原站 ID。", mapOf("type" to it.label)) }
    }
    val targetLength = input.trim().length
    val labelLength = label.trim().length
    val invalidFilter = remember(dimension, input, fromTag, original) {
        val text = input.trim()
        dimension == "filter" && text.length in 1..2048 && (fromTag || text.startsWith("{")) &&
            text != original?.optString("target") && subscriptionKeyword(text) == null
    }
    val invalid = targetLength > 2048 || invalidFilter || error == "订阅目标无效"
    val alreadyExists = error == "该订阅目标已存在"

    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(prefs.tr(if (original == null) "添加订阅" else "编辑订阅")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (original == null) {
                    if (sites == null && error == null) InlineLoading()
                    if (sites?.isEmpty() == true) {
                        Text(prefs.tr("在站点管理中启用或安装站点"))
                        TextButton(onClick = { sites = null; attempt++ }) { Text(prefs.tr("重试")) }
                    }
                    if (site != null) {
                        SubscriptionChoice(prefs.tr("订阅站点"), site.name, !busy, sites.orEmpty().map { it.key to it.name }) { key ->
                            source = key
                            val dimensions = sites.orEmpty().first { it.key == key }.dimensions
                            dimension = (dimensions.firstOrNull { !it.tagOnly } ?: dimensions.first()).key
                            error = null
                        }
                        SubscriptionChoice(prefs.tr("订阅维度"), site.dimensions.find { it.key == dimension }?.label.orEmpty(),
                            !busy, site.dimensions.map { it.key to it.label }) { dimension = it; error = null }
                    }
                }
                if (originalKeyword != null && !editingFilter) {
                    if (originalKeyword.isNotBlank()) Text(originalKeyword)
                    TextButton(onClick = { editingFilter = true }, enabled = !busy) { Text(prefs.tr("修改订阅目标")) }
                } else {
                    OutlinedTextField(
                        input, { input = it; if (sites != null || original != null) error = null },
                        enabled = !busy && (selected != null || original != null), singleLine = true,
                        modifier = Modifier.fillMaxWidth(), isError = invalid || alreadyExists,
                        label = { Text(prefs.tr("订阅目标")) },
                        supportingText = {
                            Column {
                                if (hint != null) Text(hint)
                                if (invalidFilter) Text(prefs.tr("订阅筛选无效"))
                                if (targetLength > 2048) Text("$targetLength / 2048")
                            }
                        },
                    )
                }
                OutlinedTextField(
                    label, { label = it }, enabled = !busy && (selected != null || original != null), singleLine = true, isError = labelLength > 512,
                    modifier = Modifier.fillMaxWidth(), label = { Text(prefs.tr("备注名称（可选）")) },
                    supportingText = if (labelLength > 512) { { Text("$labelLength / 512") } } else null,
                )
                error?.let { Text(prefs.tr(it), color = MaterialTheme.colorScheme.error) }
                if (original == null && sites == null && error != null) {
                    TextButton(onClick = { attempt++ }) { Text(prefs.tr("重试")) }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && targetLength in 1..2048 && labelLength <= 512 && !invalid && !alreadyExists &&
                source.isNotBlank() && dimension.isNotBlank() && (original != null || selected != null), onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        val accepted = sourceCall(context) { service, request ->
                            service.saveSubscription(store, original?.getString("id"), source, dimension, input, label, request)
                        }
                        if (accepted) saved() else error = "该订阅目标已存在"
                    } catch (e: CancellationException) { throw e }
                    catch (_: SourceFailure.Configuration) { error = "订阅目标无效" }
                    catch (_: SourceFailure.Unsupported) { error = "不支持此订阅维度" }
                    catch (_: Exception) { error = "订阅保存失败，请重试" }
                    finally { busy = false }
                }
            }) { Text(prefs.tr(if (busy) "正在保存…" else "保存")) }
        },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text(prefs.tr("取消")) } },
    )
}

@Composable
private fun SubscriptionChoice(
    label: String, value: String, enabled: Boolean, choices: List<Pair<String, String>>, choose: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Box {
            ParkSecondaryButton(
                modifier = Modifier.fillMaxWidth(), enabled = enabled,
                onClick = { expanded = true },
            ) {
                Text(value, Modifier.weight(1f))
                Icon(painterResource(R.drawable.dropdown_arrow), null, Modifier.size(20.dp))
            }
            DropdownMenu(expanded, { expanded = false }) {
                choices.forEach { (id, name) ->
                    DropdownMenuItem(text = { Text(name) }, onClick = { expanded = false; choose(id) })
                }
            }
        }
    }
}
