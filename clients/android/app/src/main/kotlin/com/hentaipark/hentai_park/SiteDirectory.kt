package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.CopyCatalog

/** Only a feed declaration can promote a choice to navigation. Keep raw typed values for the plugin. */
internal class SiteDirectory(
    val field: JSONObject, val first: Boolean, val feedLabel: String, options: List<JSONObject>,
) {
    val key = field.getString("key")
    val keys = mutableSetOf(key).apply {
        do {
            val count = size
            options.filter { it.optString("key") in this }.forEach { addAll(it.optJSONArray("dependsOn").strings()) }
        } while (size != count)
    }
    val fields = orderedFilters(options.filter { it.optString("key") in keys })
    val parents = fields.filter { it.optString("key") != key }
    // Only the filter form's Apply action can save a static multi-select
    // shortcut. Browsing the directory never changes a preset.
    val rememberSelection = !first && parents.isEmpty() && field.optString("type") == "multi" &&
        !field.optBoolean("dynamic")
    val presetExclusions = if (rememberSelection) emptySet() else keys.toSet()
}

internal fun siteDirectory(feed: JSONObject?, options: List<JSONObject>): SiteDirectory? {
    val declaration = feed?.optJSONObject("directory") ?: return null
    val mode = declaration.optString("mode")
    if (mode != "page" && mode != "shortcut") return null
    val field = options.find { it.optString("key") == declaration.optString("option") } ?: return null
    if (field.optString("type", "select") !in setOf("select", "multi")) return null
    // Unsupported dependencies must remain accessible in the ordinary form.
    return SiteDirectory(field, mode == "page", feed.optString("label", feed.optString("key")), options).takeIf { directory ->
        directory.fields.size == directory.keys.size &&
            directory.fields.none { it.optBoolean("secret") } &&
            directory.parents.all { it.optString("type", "select") == "select" }
    }
}

internal fun directoryValues(values: JSONObject?, keys: Set<String>) = JSONObject().apply {
    keys.forEach { key -> values?.opt(key)?.let { put(key, it) } }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SiteDirectoryPage(
    source: String, feed: String, directory: SiteDirectory, tab: SiteBrowseTab, options: List<JSONObject>,
    initial: JSONObject, copy: CopyCatalog, prefs: ReaderPreferences, pageOverride: Boolean?,
    apply: (JSONObject, String) -> Unit,
) {
    val context = LocalContext.current
    val reader = rememberSiteReader(prefs)
    val prior = initial.optJSONObject("options")
    // Keep only the unsubmitted directory fields across configuration changes.
    var draftText by rememberSaveable(tab) {
        mutableStateOf(tab.directoryDraft ?: directoryValues(prior, directory.keys).toString())
    }
    val draft = remember(draftText) { JSONObject(draftText) }
    var directoryTerm by rememberSaveable(tab) { mutableStateOf(tab.directoryQuery) }
    val directoryList = rememberSaveable(tab, saver = LazyGridState.Saver) { tab.directoryList }
    // 长上级选项使用独立的查找词和滚动位置，离开站内搜索后回到同一层。
    var parentKey by rememberSaveable(tab) { mutableStateOf(tab.directoryParent) }
    val parent = directory.parents.find { it.getString("key") == parentKey }
    val field = parent ?: directory.field
    val fieldKey = field.getString("key")
    val multi = field.optString("type") == "multi"
    var parentTerm by rememberSaveable(tab, parentKey) {
        mutableStateOf(if (parent != null && parentKey == tab.directoryParent) tab.parentQuery else "")
    }
    val term = if (parent == null) directoryTerm else parentTerm
    val list = if (parent == null) directoryList else rememberSaveable(tab, parentKey, saver = LazyGridState.Saver) {
        if (parentKey == tab.directoryParent) tab.parentList else LazyGridState()
    }
    SideEffect {
        tab.directoryDraft = draftText
        tab.directoryQuery = directoryTerm
        tab.directoryList = directoryList
        tab.directoryParent = parentKey
        tab.parentQuery = parentTerm
        if (parent != null) tab.parentList = list
    }
    BackHandler(parent != null) { parentKey = null }
    fun change(key: String, value: Any?): JSONObject {
        val next = JSONObject(draftText)
        dependentFilters(options, setOf(key)).forEach { next.remove(it) }
        next.put(key, value)
        draftText = next.toString()
        if (key != directory.key) {
            directoryTerm = ""
            directoryList.requestScrollToItem(0)
        }
        return next
    }
    fun enter(selection: JSONObject, label: String) {
        val merged = prior?.let { JSONObject(it.toString()) } ?: JSONObject()
        val changed = directory.keys.filterTo(mutableSetOf()) { !sameChoice(merged.opt(it), selection.opt(it)) }
        dependentFilters(options, changed).forEach { merged.remove(it) }
        directory.keys.forEach { name -> merged.put(name, selection.opt(name)) }
        // 单选会在本帧直接离开目录，返回时应从已提交值恢复，不能重新套用上一帧的草稿。
        tab.directoryDraft = null
        apply(merged, label)
    }
    val groups = key(tab) {
        rememberFilterChoices(directory.fields, draft) { name, parents ->
            readFilterChoices(context, reader, source, feed, "", false, name, parents)
        }
    }
    val group = groups.getValue(fieldKey)
    val dynamic = field.optBoolean("dynamic")
    val choices = remember(group.choices, copy) {
        group.choices.map { item ->
            val name = item.optString("label", item.optString("value"))
            item.get("value") to if (dynamic) name else copy.text(name, emptyMap())
        }
    }
    val active = group.active
    val selected = when {
        active is JSONArray -> List(active.length()) { active.get(it) }
        multi && !present(active) -> emptyList()
        else -> listOfNotNull(active)
    }
    val missing = group.stale
    val translations = choiceLabels(source, field, group.choices, dynamic, pageOverride, prefs)
    val query = term.trim()
    val visible = if (query.isEmpty()) choices else choices.filter {
        it.second.contains(query, true) || translations.display(it.second).contains(query, true)
    }
    val title = copy.text(field.optString("label", fieldKey), emptyMap())
    val searchable = choices.size > 10 || term.isNotEmpty()
    val sameAsTab = title == copy.text(directory.feedLabel, emptyMap())
    val count = if (!group.resolved) null else if (query.isEmpty()) choices.size.toString() else "${visible.size}/${choices.size}"
    // Never measure the saved list against a single loading/error row.
    val placeholder = remember(tab) { LazyGridState() }
    val displayList = if (visible.isNotEmpty() && missing.isEmpty()) list else placeholder
    val editing = searchable && compactSearchIme()
    Column(Modifier.fillMaxSize().imePadding()) {
        if (parent != null && !editing) {
            Row(Modifier.fillMaxWidth().pageGutter().padding(top = ParkGap.xs),
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                ParkTool(prefs.tr("取消")) { parentKey = null }
            }
        } else if (!searchable && !sameAsTab) {
            ParkSectionHeader(if (count == null) title else "$title · $count",
                Modifier.padding(top = ParkGap.m, bottom = ParkGap.xs).semantics { heading() })
        }
        if (multi && !editing) {
            FlowRow(Modifier.fillMaxWidth().pageGutter().padding(top = ParkGap.s, bottom = ParkGap.xs),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
                ParkTool(prefs.tr("清除本组"), enabled = selected.isNotEmpty()) { change(fieldKey, JSONArray()) }
                ParkButton(
                    onClick = {
                        val text = choices.filter { choice -> selected.any { sameChoice(it, choice.first) } }
                            .joinToString(" · ") { translations.display(it.second) }
                        enter(draft, text.ifBlank { prefs.tr("全部") })
                    },
                    enabled = group.resolved && choices.isNotEmpty() && missing.isEmpty(),
                    modifier = Modifier.align(Alignment.CenterVertically),
                    contentPadding = PaddingValues(horizontal = ParkGap.l, vertical = ParkGap.s),
                ) {
                    val scope = selected.size.takeIf { it > 0 }?.toString() ?: prefs.tr("全部")
                    Text(prefs.tr("查看结果") + " · " + scope)
                }
            }
        }
        if (searchable) ParkSearchInput(term, {
            if (parent == null) directoryTerm = it else parentTerm = it
            list.requestScrollToItem(0)
        }, prefs.tr("在{category}中搜索", mapOf("category" to title)),
            Modifier.pageSearchPadding(top = when {
                editing -> ParkGap.s
                multi -> ParkGap.xs
                parent != null -> ParkGap.s
                else -> ParkGap.m
            }, bottom = if (editing) ParkGap.s else ParkGap.m),
            resultCount = count)
        LazyVerticalGrid(
            columns = GridCells.Adaptive(232.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)),
            state = displayList,
            horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
            verticalArrangement = Arrangement.spacedBy(ParkGap.s),
            contentPadding = PaddingValues(
                start = ParkGap.page,
                end = ParkGap.page,
                top = if (!searchable && !multi && sameAsTab && directory.parents.isEmpty()) ParkGap.s else ParkGap.xs,
                bottom = ParkGap.l,
            ),
            modifier = Modifier.widthIn(max = 1040.dp).align(Alignment.CenterHorizontally).fillMaxSize(),
        ) {
            if (!editing && parent == null && directory.parents.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.fillMaxWidth().pageGutter().padding(top = if (searchable) 0.dp else ParkGap.m),
                    verticalArrangement = Arrangement.spacedBy(ParkGap.m)) {
                    DirectoryParents(source, pageOverride, directory.parents, groups, copy, prefs,
                        openChoices = { parentKey = it }, select = { name, value -> change(name, value) })
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            when {
                !group.enabled -> if (!group.waiting && groups.values.none { it.stale.isNotEmpty() || it.orphan }) item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(prefs.tr("请先选择上级条件或输入关键词"), Modifier.padding(ParkGap.page))
                }
                group.loading -> item(span = { GridItemSpan(maxLineSpan) }) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                group.failure -> item(span = { GridItemSpan(maxLineSpan) }) { Failure("站点加载失败，请重试", prefs::tr, group.retry) }
                else -> {
                    if (missing.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        Column(Modifier.pageGutter()) {
                            Text(prefs.tr("已失效的选项") + " · " + missing.joinToString(), color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = {
                                change(fieldKey, when {
                                    multi -> JSONArray(selected - missing.toSet())
                                    present(field.opt("default")) -> ""
                                    else -> null
                                })
                            }) { Text(prefs.tr("移除")) }
                        }
                    }
                    if (visible.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(prefs.tr(if (term.isBlank()) "暂无内容" else "没有匹配的记录"), Modifier.padding(ParkGap.page))
                    }
                    items(visible, key = { it.first }) { (value, label) ->
                        val checked = selected.any { sameChoice(it, value) }
                        val action = if (multi) Modifier.toggleable(checked, role = Role.Checkbox) {
                            val next = if (checked) selected.filterNot { sameChoice(it, value) } else selected + value
                            change(fieldKey, JSONArray(next))
                        } else Modifier.semantics { this.selected = checked }.clickable(role = Role.Button) {
                            if (parent == null) enter(change(fieldKey, value), translations.display(label))
                            else {
                                if (!checked) change(fieldKey, value)
                                parentKey = null
                            }
                        }
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = if (checked && !multi) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            contentColor = if (checked && !multi) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            ListItem(
                                headlineContent = { translations.Label(label) { Text(it) } },
                                trailingContent = {
                                    if (multi) Checkbox(checked, null) else Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (checked) Icon(painterResource(R.drawable.check_action), null, Modifier.size(18.dp))
                                        Icon(painterResource(R.drawable.settings_next), null, Modifier.size(20.dp))
                                    }
                                },
                                colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                                modifier = action.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 与详情标签共用对齐方式。窄窗、长组名和说明行改为纵向，避免挤压候选。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DirectoryParents(
    source: String, pageOverride: Boolean?, fields: List<JSONObject>, groups: Map<String, FilterChoices>,
    copy: CopyCatalog, prefs: ReaderPreferences, openChoices: (String) -> Unit, select: (String, Any?) -> Unit,
) {
    val style = MaterialTheme.typography.titleSmall
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val labels = remember(fields, copy) {
        fields.associate { it.getString("key") to copy.text(it.optString("label", it.getString("key")), emptyMap()) }
    }
    val labelWidth = remember(labels, measurer, style, density) {
        val width = labels.values.maxOf { measurer.measure(it, style, maxLines = 1).size.width }
        with(density) { (width.toDp() + ParkGap.m).coerceAtLeast(48.dp) }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (fields.size > 1 && maxWidth >= 680.dp * density.fontScale.coerceAtLeast(1f)) 2 else 1
        val width = if (columns == 1) maxWidth else (maxWidth - ParkGap.l) / 2
        val inline = labelWidth <= width / 3 && fields.all {
            val group = groups.getValue(it.getString("key"))
            group.resolved && group.stale.isEmpty() && group.choices.size in 1..10
        }
        FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = columns,
            horizontalArrangement = Arrangement.spacedBy(ParkGap.l),
            verticalArrangement = Arrangement.spacedBy(if (inline) ParkGap.s else ParkGap.m)) {
            for (option in fields) {
                val name = option.getString("key")
                Column(Modifier.width(width)) {
                    FilterChoiceGroup(source, pageOverride, option, labels.getValue(name), groups.getValue(name),
                        copy, prefs, openChoices = { openChoices(name) }, labelWidth = labelWidth.takeIf { inline }) {
                        select(name, it)
                    }
                }
            }
        }
    }
}
