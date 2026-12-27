package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod
import uniffi.park_ffi.CopyCatalog

private val voiceForms = linkedMapOf("all" to "全部", "audioOnly" to "纯音频", "videoOnly" to "带视频", "mixed" to "音画混合", "unknown" to "未标注")
private val voiceLanguages = linkedMapOf("all" to "全部", "chineseSpoken" to "中文配音", "chineseSubtitled" to "中文字幕", "foreignOriginal" to "外语原版", "unknown" to "未标注")

internal fun JSONArray?.strings()=if(this==null) emptyList() else List(length()){optString(it)}
private fun JSONObject.cloneJson()=JSONObject(toString())
internal fun present(value:Any?)=value!=null && value!=JSONObject.NULL && value!="" && !(value is JSONArray && value.length()==0)
private fun permitted(declaration:JSONObject,key:String,choice:String)=
    declaration.opt(key)==true || choice in declaration.optJSONArray(key).strings()

internal fun dependentFilters(options:List<JSONObject>, roots:Set<String>): Set<String> {
    val keys = roots.toMutableSet()
    do {
        val size = keys.size
        for (option in options) {
            if (option.optJSONArray("dependsOn").strings().any { it in keys }) keys += option.getString("key")
        }
    } while (keys.size != size)
    return keys
}

private fun JSONObject.acceptsNumber(value: Double) =
    value.isFinite() && (optDouble("step",1.0)<1 || value%1.0==0.0) &&
        value>=optDouble("min",0.0) && value<=optDouble("max",Double.POSITIVE_INFINITY)

internal fun sameChoice(a:Any?,b:Any?):Boolean =
    if (a is Number && b is Number) a.toDouble()==b.toDouble() else a==b

internal fun activeFilterCount(options: List<JSONObject>, selection: JSONObject): Int {
    val values = selection.optJSONObject("options") ?: JSONObject()
    val nonDefault = values.keys().asSequence().count { key ->
        val value = values.opt(key)
        val default = options.find { it.optString("key") == key }?.opt("default")
        (present(value) || present(default)) && !sameChoice(value, default) &&
            !(value is JSONArray && default is JSONArray && value.toString() == default.toString())
    }
    val common = selection.optJSONObject("common")
    val bounds = common?.keys()?.asSequence()?.count { (common.optJSONObject(it)?.length() ?: 0) > 0 } ?: 0
    return nonDefault + bounds + if (selection.has("start") && selection.has("end")) 1 else 0
}

// The protocol permits a child to be declared before its parents.
internal fun orderedFilters(definitions: List<JSONObject>): List<JSONObject> {
    val pending = definitions.toMutableList()
    val resolved = mutableSetOf<String>()
    val ordered = mutableListOf<JSONObject>()
    while (pending.isNotEmpty()) {
        val index = pending.indexOfFirst { option -> option.optJSONArray("dependsOn").strings().all { it in resolved } }
        if (index < 0) break
        val option = pending.removeAt(index)
        resolved += option.getString("key")
        ordered += option
    }
    return ordered
}

internal data class RestoredFilters(val values: JSONObject, val invalidKey: String? = null, val failed: Boolean = false)

/** Resolve parents first. A failed lookup does not mean a choice was removed.
 * Preserve the complete draft when it needs review, without submitting it. */
internal suspend fun restoreFilterValues(
    definitions: List<JSONObject>, saved: JSONObject,
    load: suspend (String, JSONObject) -> List<JSONObject>,
): RestoredFilters {
    val result = JSONObject()
    val restored = JSONObject()
    val ordered = orderedFilters(definitions)
    // A saved child can rely on a dynamic default that has itself gone stale.
    val verify = saved.keys().asSequence().filter { present(saved.opt(it)) }.toMutableSet()
    for (option in ordered.asReversed()) {
        if (option.getString("key") in verify) verify += option.optJSONArray("dependsOn").strings()
    }
    for (option in ordered) {
        val key = option.getString("key")
        val parents = option.optJSONArray("dependsOn").strings()
        if (!parents.all { present(result.opt(it)) && result.opt(it) !is JSONArray }) {
            if (present(saved.opt(key))) return RestoredFilters(saved, key)
            continue
        }
        val fallback = option.opt("default")
        if (present(fallback)) result.put(key, fallback)
        if (!saved.has(key) && (key !in verify || !present(fallback))) continue
        val raw = saved.opt(key) ?: fallback
        // Older presets used one scalar for multi-select. Keep the original value type.
        val value = if (option.optString("type") == "multi" && (raw is String || raw is Number)) {
            if (present(raw)) JSONArray().put(raw) else JSONArray()
        } else raw
        if (value == JSONObject.NULL) {
            result.remove(key)
            continue
        }
        val valid = when (option.optString("type", "select")) {
            "number" -> value?.toString()?.toDoubleOrNull()?.let(option::acceptsNumber) == true
            "switch" -> value is Boolean
            "text" -> value is String
            "password" -> false
            else -> {
                val choices = if (option.optBoolean("dynamic") && present(value)) {
                    val dependencies = JSONObject().apply { parents.forEach { put(it, result.opt(it)) } }
                    try {
                        load(key, dependencies)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { return RestoredFilters(saved, key, failed = true) }
                } else option.optJSONArray("values").objects()
                fun offered(v: Any?) = !present(v) || choices.any { sameChoice(it.opt("value"), v) }
                val multi = option.optString("type") == "multi"
                if (multi != (value is JSONArray)) return RestoredFilters(saved, key)
                if (value is JSONArray) {
                    if ((0 until value.length()).any { !offered(value.opt(it)) }) return RestoredFilters(saved, key)
                } else if (!offered(value)) return RestoredFilters(saved, key)
                true
            }
        }
        if (valid) {
            result.put(key, value)
            // A default can resolve a child without becoming a saved override.
            if (saved.has(key)) restored.put(key, value)
        }
    }
    return RestoredFilters(restored)
}

internal suspend fun readFilterChoices(context:android.content.Context,reader:ManualSiteReader,
                                       source:String,feed:String,keyword:String,search:Boolean,key:String,parents:JSONObject,
                                       interactive:Boolean = true):List<JSONObject> {
    val req=JSONObject().put("scope",if(search) "search" else "feed").put("filter",key).put("values",parents)
    if(search) req.put("keyword",keyword) else req.put("feed",feed)
    return JSONArray(reader.read(context, interactive){s,r->s.browse(source,BrowseMethod.FILTER_OPTIONS,JSONArray().put(req).toString(),r)}).objects()
}

private fun filterDate(day: Long): String =
    SimpleDateFormat("yyyy-MM-dd",Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(day))

internal fun JSONObject.filterDateRange(): LongRange? {
    val first = runCatching { albumDay(optString("start")) }.getOrNull()
    val last = runCatching { albumDay(optString("end")) }.getOrNull()
    return if (first != null && last != null && first <= last) first..last else null
}

internal fun JSONObject.workDay(): Long? {
    val value = opt("date")
    val raw = if (value is Number) {
        val timestamp = value.toLong()
        val millis = if (timestamp in -99999999999L..99999999999L) timestamp * 1000 else timestamp
        if (millis !in -8640000000000000L..8640000000000000L) return null
        SimpleDateFormat("yyyy-MM-dd",Locale.ROOT).format(Date(millis))
    } else (value as? String)?.takeIf { it.isNotBlank() } ?: optString("uploaded")
    return runCatching { albumDay(raw.trim()) }.getOrNull()
}

internal fun parseFilterBound(key: String, text: String): Number? =
    if (key == "duration") text.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
    else text.toLongOrNull()?.takeIf { it in -9007199254740991L..9007199254740991L && (key == "score" || it >= 0) }

internal fun rememberedOptions(options: List<JSONObject>, directoryKeys: Set<String>, saved: JSONObject?): JSONObject {
    val allowed = options.filterNot { it.optString("type") == "password" || it.optBoolean("secret") }
        .map { it.getString("key") }.toSet() - directoryKeys
    return directoryValues(saved, allowed)
}

internal fun rememberedBounds(declared: JSONObject?, saved: JSONObject?) = JSONObject().apply {
    if (declared == null || saved == null) return@apply
    for (key in declared.keys()) {
        val spec = declared.optJSONObject(key) ?: continue
        val rules = saved.optJSONObject(key) ?: continue
        val valid = JSONObject()
        for (field in listOf("min","max")) {
            if (permitted(spec, "range", field)) parseFilterBound(key, rules.optString(field))?.let { valid.put(field, it) }
        }
        val order = rules.optString("order")
        if (order in setOf("asc","desc") && permitted(spec, "sort", order)) valid.put("order", order)
        if (valid.length() > 0 && valid.orderedBounds()) put(key, valid)
    }
}

private fun JSONObject.orderedBounds(): Boolean =
    optDouble("min", Double.NEGATIVE_INFINITY) <= optDouble("max", Double.POSITIVE_INFINITY)

// A dropdown may compose hundreds of off-screen choices. Resolve the pack once
// for the list, then request missing remote labels only as they become visible.
internal class ChoiceLabels(
    private val local: Map<String, String>?,
    private val machine: Boolean,
    private val prefs: ReaderPreferences,
) {
    fun display(name: String) = local?.get(name) ?: name

    @Composable
    fun Label(name: String, content: @Composable (String) -> Unit) {
        if (!machine || local == null || name in local || name.none(Char::isLetter)) {
            content(display(name))
            return
        }
        val context = LocalContext.current
        val target = translationCode(prefs.copy.locale())
        var visible by remember(name) { mutableStateOf(false) }
        var result by remember(name, target) { mutableStateOf<String?>(null) }
        LaunchedEffect(visible, name, target, translationRetry()) {
            if (visible && result == null) try {
                result = translate(context, name, target)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Keep the original label. */ }
        }
        Box(Modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }) { content(result ?: name) }
    }
}

@Composable
internal fun choiceLabels(source: String, option: JSONObject, choices: List<JSONObject>, remote: Boolean,
                          pageOverride: Boolean?, prefs: ReaderPreferences): ChoiceLabels {
    val context = LocalContext.current
    val locale = prefs.copy.locale()
    val namespace = option.getString("key")
    val revision = DictionaryRepository.revision
    val enabled = pageOverride != false && namespace in setOf("genre", "category", "categories", "tag", "tags")
    val local = key(source, locale, namespace, choices, revision, enabled) {
        produceState<Map<String, String>?>(null) {
            if (enabled) value = withContext(Dispatchers.IO) {
                val names = choices.map { it.optString("label") }.filter(String::isNotBlank).distinct()
                Dictionaries.choiceTranslations(context, source, locale, names, namespace)
            }
        }.value
    }
    return ChoiceLabels(local, enabled && remote && (pageOverride ?: prefs.autoTranslate), prefs)
}

@Composable
private fun FilterChoiceChip(name: String, checked: Boolean, multi: Boolean, enabled: Boolean,
                             translations: ChoiceLabels? = null, select: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = if (multi) Modifier.toggleable(checked, enabled, Role.Checkbox) { select() }
        else Modifier.selectable(checked, enabled, Role.RadioButton, onClick = select)
    Box(Modifier.heightIn(min = 48.dp).clip(CircleShape).then(interaction),
        contentAlignment = Alignment.Center) {
        Surface(shape = CircleShape, color = if (checked) colors.secondaryContainer else colors.surfaceContainerHighest,
            contentColor = if (checked) colors.onSecondaryContainer else colors.onSurface) {
            val render: @Composable (String) -> Unit = { text ->
                Text(text, Modifier.padding(horizontal = ParkGap.m, vertical = ParkGap.s),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (translations == null) render(name) else translations.Label(name, render)
        }
    }
}

internal class FilterChoices(
    val active: Any?, val enabled: Boolean, val waiting: Boolean, explicit: Boolean,
    result: Result<List<JSONObject>>?, val retry: () -> Unit,
) {
    val choices = result?.getOrNull().orEmpty()
    val resolved = result?.isSuccess == true
    val loading = enabled && result == null
    val failure = result?.isFailure == true
    val stale = if (!resolved) emptyList() else {
        val items = if (active is JSONArray) List(active.length()) { active.get(it) } else listOfNotNull(active)
        items.filter { item -> present(item) && choices.none { sameChoice(it.opt("value"), item) } }
    }
    val orphan = !enabled && !waiting && explicit && present(active)
    val valid = stale.isEmpty() && (resolved || !explicit || !present(active))
}

/** Keep the requests in the page, outside lazy rows. Only verified scalar parents
 * may enable a child. A changed request drops the old result before it can be used. */
@Composable
internal fun rememberFilterChoices(
    options: List<JSONObject>, values: JSONObject, excluded: Set<String> = emptySet(),
    invalid: Set<String> = emptySet(), keyword: String? = null,
    load: suspend (String, JSONObject) -> List<JSONObject>,
): Map<String, FilterChoices> {
    val ordered = remember(options) { orderedFilters(options) }
    val groups = mutableMapOf<String, FilterChoices>()
    fun effective(name: String) = values.opt(name) ?: options.find { it.optString("key") == name }?.opt("default")
    for (option in ordered) {
        val name = option.getString("key")
        if (name in excluded || option.optString("type", "select") !in setOf("select", "multi")) continue
        val parents = option.optJSONArray("dependsOn").strings()
        val deps = JSONObject().apply { parents.forEach { put(it, effective(it)) } }
        val waiting = parents.any { parent ->
            groups[parent]?.let { it.waiting || it.loading || it.failure } == true
        }
        val enabled = (!option.optBoolean("keywordDependent") || !keyword.isNullOrBlank()) && parents.all { parent ->
            val group = groups[parent]
            parent !in invalid && present(deps.opt(parent)) && deps.opt(parent) !is JSONArray &&
                (group == null || group.resolved && group.stale.isEmpty())
        }
        groups[name] = key(name, deps.toString(), enabled) {
            var attempt by remember { mutableIntStateOf(0) }
            val result = when {
                !enabled -> null
                !option.optBoolean("dynamic") -> remember(option) { Result.success(option.optJSONArray("values").objects()) }
                else -> key(attempt) {
                    produceState<Result<List<JSONObject>>?>(null) {
                        value = try { Result.success(load(name, deps)) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { Result.failure(e) }
                    }.value
                }
            }
            val active = effective(name)
            remember(result, active, waiting, values.has(name)) {
                FilterChoices(active, enabled, waiting, values.has(name), result) { attempt++ }
            }
        }
    }
    return groups
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FilterChoiceGroup(
    source: String, pageOverride: Boolean?, option: JSONObject, label: String,
    group: FilterChoices, copy: CopyCatalog, prefs: ReaderPreferences, openChoices: () -> Unit,
    expanded: Boolean = false, labelWidth: Dp? = null, put: (Any?) -> Unit,
) {
    val dynamic = option.optBoolean("dynamic")
    val multi = option.optString("type") == "multi"
    val active = group.active
    val enabled = group.enabled
    val choices = group.choices
    val stale = group.stale
    var search by remember(choices, expanded) { mutableStateOf("") }
    val longList = choices.size > 10
    if (labelWidth == null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
            color = if (enabled) LocalContentColor.current else MaterialTheme.colorScheme.onSurfaceVariant)
        if (enabled && longList) ParkTool(prefs.tr(if (expanded) "收起" else "展开"), onClick = openChoices)
    }
    if (!enabled) {
        if (group.orphan) {
            Text(prefs.tr("请先选择上级条件或输入关键词"), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { put(null) }) { Text(prefs.tr("移除") + " · " + active) }
        }
        return
    }
    if (group.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (group.failure) Failure("站点加载失败，请重试", prefs::tr, group.retry)
    if (stale.isNotEmpty()) {
        Text(prefs.tr("已失效的选项") + " · " + stale.joinToString(), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = {
            if (active is JSONArray) put(JSONArray(List(active.length()) { active.get(it) }.filterNot { it in stale }))
            else put(if (present(option.opt("default"))) "" else null)
        }) { Text(prefs.tr("移除")) }
    }
    val labels = remember(choices, copy) {
        choices.map { choice ->
            val name = choice.optString("label", choice.optString("value"))
            choice.get("value") to if (dynamic) name else copy.text(name, emptyMap())
        }
    }
    fun selected(value: Any) = if (active is JSONArray) {
        (0 until active.length()).any { sameChoice(value, active.opt(it)) }
    } else sameChoice(value, active)
    val translations = choiceLabels(source, option, choices, dynamic, pageOverride, prefs)
    val shown = when {
        search.isNotBlank() -> labels.filter { it.second.contains(search.trim(), true) || translations.display(it.second).contains(search.trim(), true) }
        longList && !expanded -> labels.filterIndexed { index, (value, _) -> index < 8 || selected(value) }
        else -> labels
    }
    if (expanded && longList) ParkSearchInput(search, { search = it },
        prefs.tr("在{category}中搜索", mapOf("category" to label)), Modifier.padding(vertical = ParkGap.s),
        resultCount = if (search.isBlank()) labels.size.toString() else "${shown.size}/${labels.size}")
    if (shown.isEmpty() && group.resolved) Text(prefs.tr(if (search.isBlank()) "暂时没有内容" else "没有匹配的记录"),
        style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth().padding(top = if (labelWidth == null && !longList) ParkGap.xs else 0.dp)) {
        if (labelWidth != null) Box(Modifier.width(labelWidth).heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
            Text(label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
            for ((value, name) in shown) {
                val checked = selected(value)
                FilterChoiceChip(name, checked, multi, group.resolved, translations) {
                    if (multi) {
                        val old = active as? JSONArray ?: JSONArray()
                        val chosen = JSONArray()
                        for (i in 0 until old.length()) if (!sameChoice(old.opt(i), value)) chosen.put(old.get(i))
                        if (!checked) chosen.put(value)
                        put(chosen)
                    } else if (!checked) put(value)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun DiscoveryFilters(source:String,feed:String,keyword:String,options:List<JSONObject>,common:JSONObject,
                              initial:String,copy:CopyCatalog,prefs:ReaderPreferences,close:()->Unit,
                              presetKey:String?=null,searchScope:Boolean=false,
                              directory: SiteDirectory? = null, voice: Pair<String, String>? = null, applyVoice: (String, String) -> Unit = { _, _ -> },
                              pageOverride: Boolean? = null, apply:(String)->Unit) {
    val directoryKeys = directory?.keys.orEmpty()
    val context=LocalContext.current
    val siteReader = rememberSiteReader(prefs)
    val prior=remember(initial){JSONObject(initial)}
    val scope=rememberCoroutineScope()
    var rememberChoice by remember(presetKey) { mutableStateOf(presetKey?.let(prefs::filterPreset) != null) }
    val savedChoice = remember(presetKey) { rememberChoice }
    var form by remember { mutableStateOf(voice?.first ?: "all") }
    var language by remember { mutableStateOf(voice?.second ?: "all") }
    fun resetVoice() { form = "all"; language = "all" }
    fun finish(value: String) {
        if (voice != null) applyVoice(form, language)
        apply(value)
    }
    var saving by remember { mutableStateOf(false) }
    var failedSave by remember { mutableStateOf(false) }
    var start by remember { mutableStateOf(runCatching { albumDay(prior.optString("start")) }.getOrNull()) }
    var end by remember { mutableStateOf(runCatching { albumDay(prior.optString("end")) }.getOrNull()) }
    var dates by remember { mutableStateOf(false) }
    var values by remember {mutableStateOf(prior.optJSONObject("options") ?: JSONObject())}
    var limits by remember {mutableStateOf(prior.optJSONObject("common") ?: JSONObject())}
    var invalid by remember {mutableStateOf(emptySet<String>())}
    var reset by remember{mutableIntStateOf(0)}
    fun valid(key:String,ok:Boolean){invalid=if(ok)invalid-key else invalid+key}
    fun put(key:String,value:Any?){
        val next=values.cloneJson()
        // Empty is a real "all" choice when the plugin's default is non-empty.
        val fallback = options.firstOrNull { it.optString("key") == key }?.opt("default")
        if (present(value) || (value != null && present(fallback))) next.put(key, value) else next.remove(key)
        for(child in dependentFilters(options,setOf(key)) - key) { next.remove(child);valid(child,true) }
        values=next
    }
    fun bound(key:String,field:String,value:Any?){
        val next=limits.cloneJson()
        if(field=="order" && value!=null)next.keys().forEach{next.optJSONObject(it)?.remove("order")}
        val dimension=next.optJSONObject(key) ?: JSONObject()
        if(value!=null)dimension.put(field,value) else dimension.remove(field)
        next.put(key,dimension)
        for(k in next.keys().asSequence().toList())if(next.getJSONObject(k).length()==0)next.remove(k)
        limits=next
    }
    fun resetSite() {
        values = directoryValues(values, directoryKeys)
        limits = JSONObject()
        start = null
        end = null
        invalid = emptySet()
        reset++
    }
    ModalBottomSheet(
        onDismissRequest = { if (!saving) close() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page), verticalAlignment = Alignment.CenterVertically) {
            Text(prefs.tr("筛选"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(enabled = !saving, onClick = {
                resetSite()
                resetVoice()
            }) { Text(prefs.tr("重置")) }
        }
        HorizontalDivider()
        val groups = key(source, feed, keyword, searchScope, reset) {
            rememberFilterChoices(options, values, directoryKeys, invalid, keyword) { name, parents ->
                readFilterChoices(context, siteReader, source, feed, keyword, searchScope, name, parents)
            }
        }
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
            .padding(horizontal = ParkGap.page, vertical = ParkGap.m), verticalArrangement = Arrangement.spacedBy(ParkGap.m)) {
            if (voice != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(prefs.tr("当前结果"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = ::resetVoice, enabled = form != "all" || language != "all") { Text(prefs.tr("清除本组")) }
                }
                SettingChoice(prefs.tr("类型"), form, voiceForms.mapValues { prefs.tr(it.value) }, !saving) { form = it }
                SettingChoice(prefs.tr("语言"), language, voiceLanguages.mapValues { prefs.tr(it.value) }, !saving) { language = it }
                if (options.isNotEmpty() || common.length() > 0 || presetKey != null) {
                    HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(prefs.tr("站点条件"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = ::resetSite, enabled = !saving) { Text(prefs.tr("清除本组")) }
                    }
                }
            }
            key(reset) {
                // 同一面板只查找一组候选，切组时保留各组已勾选的值。
                var expandedKey by remember { mutableStateOf<String?>(null) }
                options.filterNot { it.optString("key") in directoryKeys }.forEach{option->key(option.getString("key")){
                    val k=option.getString("key");val label=copy.text(option.optString("label",k),emptyMap())
                    val parents=option.optJSONArray("dependsOn").strings()
                    val effective={name:String->values.opt(name) ?: options.find{it.optString("key")==name}?.opt("default")}
                    val dependencies=JSONObject()
                    parents.forEach{p->effective(p)?.let{dependencies.put(p,it)}}
                    val enabled = parents.all { it !in invalid && present(dependencies.opt(it)) && dependencies.opt(it) !is JSONArray }
                    val active=effective(k)
                    when(option.optString("type","select")){
                        "number","text","password"->{
                            var text by remember(dependencies.toString()){mutableStateOf(active?.toString().orEmpty())}
                            val number=option.optString("type")=="number"
                            Text(label, style = MaterialTheme.typography.titleSmall)
                            OutlinedTextField(text,{input->
                                text=input
                                val n=input.toDoubleOrNull()
                                val ok=!number || input.isBlank() || n!=null && option.acceptsNumber(n)
                                valid(k,ok)
                                if(ok)put(k,if(number) input.toLongOrNull() ?: n else input)
                            },singleLine=true,enabled=enabled,isError=k in invalid,modifier=Modifier.fillMaxWidth(),
                                placeholder={ Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)) },
                                visualTransformation=if(option.optString("type")=="password") androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                                keyboardOptions=KeyboardOptions(keyboardType=if(number) KeyboardType.Decimal else KeyboardType.Text))
                        }
                        "switch" -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f))
                            Switch(checked = active == true, onCheckedChange = { put(k, it) }, enabled = enabled)
                        }
                        else -> groups[k]?.let { group ->
                            Column(Modifier.fillMaxWidth()) {
                                FilterChoiceGroup(source, pageOverride, option, label, group, copy, prefs,
                                    openChoices = { expandedKey = if (expandedKey == k) null else k },
                                    expanded = expandedKey == k) { put(k, it) }
                            }
                        }
                    }
                }}
                val titles=mapOf("pages" to "页数","likes" to "点赞数","duration" to "时长（秒）","score" to "分数","favorites" to "收藏数")
                titles.forEach{(k,title)->common.optJSONObject(k)?.let{spec->
                    Text(prefs.tr(title),style=MaterialTheme.typography.titleMedium)
                    val rules=limits.optJSONObject(k) ?: JSONObject()
                    for(field in listOf("min","max"))if(permitted(spec,"range",field)){
                        var input by remember{mutableStateOf(rules.optString(field))}
                        val key="$k.$field"
                        OutlinedTextField(input,{raw->
                            input=raw
                            val num = parseFilterBound(k, raw)
                            valid(key,raw.isBlank() || num!=null)
                            if(raw.isBlank() || num!=null)bound(k,field,num)
                        },singleLine=true,isError=key in invalid,label={Text(prefs.tr(if(field=="min")"最小值" else "最大值"))},
                            modifier = Modifier.fillMaxWidth(),
                            keyboardOptions=KeyboardOptions(keyboardType=if(k=="duration") KeyboardType.Decimal else KeyboardType.Number))
                    }
                    if (!rules.orderedBounds()) Text(prefs.tr("最小值不能大于最大值"), color = MaterialTheme.colorScheme.error)
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)){for(order in listOf("asc","desc"))if(permitted(spec,"sort",order)){
                        val chosen=rules.optString("order")==order
                        FilterChoiceChip(prefs.tr(if (order == "asc") "升序" else "降序"), chosen, false, true) {
                            bound(k, "order", if (chosen) null else order)
                        }
                    }}
                }}
            }
            if (presetKey != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.s), verticalArrangement = Arrangement.Center) {
                OutlinedButton(onClick = { dates = true }, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)) {
                    Icon(androidx.compose.ui.res.painterResource(R.drawable.calendar_action), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(ParkGap.xs))
                    Text(prefs.tr("日期范围"))
                    start?.let { from -> end?.let { to -> Text(" · ${filterDate(from)} – ${filterDate(to)}") } }
                }
                if (start != null) TextButton(onClick = { start = null; end = null }) { Text(prefs.tr("清除日期")) }
            }
            if (presetKey != null) Row(verticalAlignment=Alignment.CenterVertically) {
                Checkbox(rememberChoice,{rememberChoice=it},enabled=!saving)
                Text(prefs.tr("记住筛选项"))
                if (rememberChoice && directory?.rememberSelection == true) {
                    val count = values.optJSONArray(directory.key)?.length() ?: 0
                    val label = copy.text(directory.field.optString("label", directory.key), emptyMap())
                    Text(" · $label · " + (if (count == 0) prefs.tr("全部") else count.toString()))
                }
            }
            if (failedSave) Text(prefs.tr("保存失败，请重试"))
        }
        HorizontalDivider()
        val ordered = limits.keys().asSequence().all { limits.getJSONObject(it).orderedBounds() }
        Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page, vertical = ParkGap.s),
            horizontalArrangement = Arrangement.spacedBy(ParkGap.m)) {
            OutlinedButton(modifier = Modifier.weight(1f), enabled = !saving, onClick = close) { Text(prefs.tr("取消")) }
            Button(modifier = Modifier.weight(1f), enabled = !saving && invalid.isEmpty() && ordered && groups.values.all { it.valid }, onClick = {
                val next = JSONObject().put("options", values).put("common", limits)
                start?.let { next.put("start", filterDate(it) + "T00:00:00.000") }
                end?.let { next.put("end", filterDate(it) + "T00:00:00.000") }
                // Local-only changes must not invalidate loaded pages, even for the empty "{}" scope.
                val changed = values.toString() != (prior.optJSONObject("options") ?: JSONObject()).toString() ||
                    limits.toString() != (prior.optJSONObject("common") ?: JSONObject()).toString() ||
                    start != runCatching { albumDay(prior.optString("start")) }.getOrNull() ||
                    end != runCatching { albumDay(prior.optString("end")) }.getOrNull()
                val applied = if (changed) next.toString() else initial
                val saveShortcut = rememberChoice && directory?.rememberSelection == true
                if (presetKey == null || rememberChoice == savedChoice && !saveShortcut && (!rememberChoice || !changed)) finish(applied) else {
                    saving = true
                    scope.launch {
                        try {
                            val preset = JSONObject(next.toString())
                            val remembered = rememberedOptions(options, directory?.presetExclusions.orEmpty(), preset.getJSONObject("options"))
                            preset.remove("options")
                            preset.put("filters", remembered)
                            prefs.rememberFilter(presetKey, preset.takeIf { rememberChoice })
                            finish(applied)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { failedSave = true }
                        finally { saving = false }
                    }
                }
            }) { Text(prefs.tr("应用")) }
        }
    }
    if (dates) {
        val narrow = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp /
            androidx.compose.ui.platform.LocalDensity.current.fontScale < 340
        val picker=rememberDateRangePickerState(start,end,yearRange=1900..2100,
            initialDisplayMode=if(narrow) DisplayMode.Input else DisplayMode.Picker)
        DatePickerDialog(onDismissRequest={dates=false},confirmButton={
            TextButton(enabled=picker.selectedEndDateMillis!=null,onClick={
                start=picker.selectedStartDateMillis;end=picker.selectedEndDateMillis;dates=false
            }) { Text(prefs.tr("确定")) }
        },dismissButton={TextButton(onClick={dates=false}) { Text(prefs.tr("取消")) }}) { DateRangePicker(picker) }
    }
}
