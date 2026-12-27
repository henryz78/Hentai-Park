package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

internal class RankingBoard(val manifest: JSONObject, val definition: JSONObject, val label: String, val metric: String) {
    val source = manifest.getString("key")
    val key = definition.getString("key")
    val id = "$source:$key"
    val category = definition.optString("category", manifest.optString("category"))
    val section = definition.optString("section").ifBlank { if (manifest.optBoolean("rankingOnly")) "market" else "site" }
    val kind = definition.optString("kind").ifBlank { "work" }
    val opensWork = definition.optString("feed").isNotBlank() && kind == "work"
}

private fun JSONObject.group(name: String): JSONObject =
    optJSONObject(name) ?: JSONObject().also { put(name, it) }

private fun rememberBoard(state: JSONObject, board: RankingBoard) {
    state.put("category", board.category).put("section", board.section).put("kind", board.kind).put("selected", board.id)
    state.group("navigation").put("section-" + board.category, board.section)
        .put("kind-" + board.category + "-" + board.section, board.kind)
        .put("board-" + board.category + "-" + board.section + "-" + board.kind, board.id)
}

private fun chooseBoard(
    boards: List<RankingBoard>,
    saved: JSONObject,
    category: String,
    section: String? = null,
    kind: String? = null,
): RankingBoard {
    val nav = saved.optJSONObject("navigation") ?: JSONObject()
    val rows = boards.filter { it.category == category }
    val sections = listOf("market", "site").filter { s -> rows.any { it.section == s } }
    val active = (section ?: nav.optString("section-$category", saved.optString("section", "market")))
        .takeIf { it in sections } ?: sections.first()
    val sectionRows = rows.filter { it.section == active }
    val kinds = kindNames.keys.filter { k -> sectionRows.any { it.kind == k } }
    val type = (kind ?: nav.optString("kind-$category-$active", saved.optString("kind", "work")))
        .takeIf { it in kinds } ?: kinds.first()
    val selected = nav.optString("board-$category-$active-$type", saved.optString("selected"))
    val matching = sectionRows.filter { it.kind == type }
    return matching.find { it.id == selected } ?: matching.first()
}

private val kindNames = linkedMapOf("work" to "作品榜", "actress" to "女优榜", "genre" to "分类榜", "seller" to "卖家榜")
private val sectionNames = linkedMapOf("market" to "市场排行榜", "site" to "站点排行榜")

@Composable
internal fun rankingTonalFill(): Color {
    val colors = MaterialTheme.colorScheme
    return if (colors.surface.luminance() < colors.onSurface.luminance()) {
        colors.surfaceContainerHighest
    } else colors.surfaceContainerHigh
}

@Composable
private fun rankingElevatedFill(): Color {
    val colors = MaterialTheme.colorScheme
    return if (colors.surface.luminance() < colors.onSurface.luminance()) {
        colors.surfaceContainerHigh
    } else colors.surfaceContainerLowest
}

@Composable
private fun RankingDropdownField(
    label: String,
    value: String,
    choices: Map<String, String>,
    enabled: Boolean = true,
    translations: ChoiceLabels? = null,
    choose: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    val rawCurrent = choices[value].orEmpty()
    val current = translations?.display(rawCurrent) ?: rawCurrent
    Box(Modifier.fillMaxWidth()) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clip(RoundedCornerShape(ParkRadii.medium))
                .clickable(enabled = enabled, role = Role.DropdownList) { expanded = true }
                .semantics {
                    contentDescription = if (current.isBlank() || current == label) label else "$label · $current"
                    if (expanded) collapse { expanded = false; true }
                    else expand { expanded = true; true }
                },
            shape = RoundedCornerShape(ParkRadii.medium),
            color = rankingTonalFill(),
            contentColor = colors.onSurface,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = ParkGap.l, end = ParkGap.m, top = ParkGap.s, bottom = ParkGap.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val render: @Composable (String) -> Unit = { text -> Text(
                        text = text.ifBlank { label },
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    ) }
                    if (translations == null) render(current) else translations.Label(rawCurrent, render)
                }
                Spacer(Modifier.width(ParkGap.s))
                Icon(
                    painterResource(R.drawable.dropdown_arrow),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = colors.onSurfaceVariant,
                )
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = rankingElevatedFill(),
        ) {
            choices.forEach { (id, text) ->
                val isSelected = id == value
                DropdownMenuItem(
                    text = {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 44.dp)
                                .clip(RoundedCornerShape(ParkRadii.small))
                                .background(if (isSelected) colors.secondaryContainer else Color.Transparent)
                                .padding(horizontal = ParkGap.m, vertical = ParkGap.s),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            val render: @Composable (String) -> Unit = { name -> Text(
                                text = name,
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (isSelected) colors.onSecondaryContainer else colors.onSurface,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            ) }
                            if (translations == null) render(text) else translations.Label(text, render)
                        }
                    },
                    contentPadding = PaddingValues(horizontal = ParkGap.s, vertical = 2.dp),
                    onClick = { expanded = false; if (id != value) choose(id) },
                )
            }
        }
    }
}

@Composable
internal fun RankingEmptyState(
    title: String,
    message: String? = null,
    icon: Int = R.drawable.ranking_action,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ParkGap.xl, vertical = ParkGap.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(ParkGap.m),
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(colors.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(icon), null, Modifier.size(26.dp), tint = colors.primary)
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Serif),
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        if (!message.isNullOrBlank()) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            TextButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

private fun sameOptionValue(a: Any?, b: Any?): Boolean =
    if (a is Number && b is Number) a.toDouble() == b.toDouble() else a == b

private fun validOptions(definitions: List<JSONObject>, saved: JSONObject?): JSONObject {
    val values = JSONObject()
    for (definition in definitions) {
        val key = definition.getString("key")
        val choices = definition.optJSONArray("values").objects().map { it.get("value") }
        val prior = saved?.opt(key)
        val valid = if (definition.optString("type") == "multi") {
            prior is JSONArray && (0 until prior.length()).all { idx ->
                choices.isEmpty() || choices.any { sameOptionValue(it, prior.opt(idx)) }
            }
        } else {
            prior != null && prior != JSONObject.NULL &&
                (choices.isEmpty() || choices.any { sameOptionValue(it, prior) })
        }
        values.put(key, if (valid) prior else definition.opt("default"))
    }
    return values
}

private fun rankingDetailSitesFor(
    sites: List<JSONObject>,
    boards: List<RankingBoard>,
    category: String,
    origin: String?,
): List<JSONObject> = sites.filter { site ->
    val key = site.optString("key")
    (site.optString("category") == category || boards.any { it.source == key && it.category == category }) &&
        ((site.optBoolean("metadataDetail") && (site.optBoolean("metadataSearch") || key == origin)) ||
            (!site.optBoolean("rankingOnly") && site.optBoolean("search") && site.optBoolean("detail")))
}

private fun rankingSearchSitesFor(displaySites: List<JSONObject>, category: String): List<JSONObject> =
    displaySites.filter { it.optString("category") == category && it.optBoolean("search") && it.isOrdinarySite() }

@Composable
internal fun Rankings(
    store: ProgressStore,
    prefs: ReaderPreferences,
    sites: List<JSONObject>,
    displaySites: List<JSONObject>,
    initialDomain: String,
    openAllSites: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var boards by remember { mutableStateOf<List<RankingBoard>?>(null) }
    var loadFailure by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(sites, reload) {
        loadFailure = false
        val locale = prefs.copy.locale()
        try {
            val loaded = sourceCall(context) { service, request ->
                sites.filter { it.optBoolean("rankings") }.flatMap { site ->
                    val manifest = JSONObject(service.sourceManifest(site.getString("key"), request))
                    CopyCatalog(locale, manifest.optJSONObject("i18n")?.toString()).use { copy ->
                        manifest.optJSONArray("rankings").objects().map { def ->
                            RankingBoard(
                                manifest,
                                def,
                                copy.text(def.optString("label", def.getString("key")), emptyMap()),
                                copy.text(def.optString("metric"), emptyMap()),
                            )
                        }.filter { it.kind in kindNames && it.section in sectionNames }
                    }
                }
            }
            // 商业榜优先；同一组维持官方插件清单顺序。
            val commercial = loaded.filter { it.section == "market" }
            val community = loaded.filter { it.section != "market" }
            boards = commercial + community
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            loadFailure = true
        }
    }
    if (loadFailure) {
        Failure("站点加载失败，请重试", prefs::tr) { reload++ }
        return
    }
    val all = boards ?: run { PageLoading(); return }
    if (all.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            RankingEmptyState(
                title = prefs.tr("暂无可用排行榜"),
                message = prefs.tr("在站点管理中启用或安装站点"),
                actionLabel = prefs.tr("查看全部"),
                onAction = openAllSites,
            )
        }
        return
    }
    val categories = remember(all, prefs.domainOrder) {
        (discoveryDomains(prefs.domainOrder, "all", "all") + all.map { it.category })
            .distinct()
            .filter { category -> all.any { it.category == category } }
    }
    val saved = prefs.rankingSelection
    var domain by rememberSaveable { mutableStateOf(initialDomain.ifBlank { saved.optString("category", "jav") }) }
    val active = chooseBoard(all, saved, domain.takeIf { it in categories } ?: categories.first())
    var saveFailed by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf(false) }
    fun edit(change: (JSONObject) -> Unit, done: () -> Unit = {}) {
        if (pending) return
        pending = true
        saveFailed = false
        scope.launch {
            try {
                prefs.editRanking(change)
                done()
            } catch (e: CancellationException) {
                throw e
            } catch (_: StorageException) {
                saveFailed = true
            } finally {
                pending = false
            }
        }
    }
    fun select(board: RankingBoard) = edit({ rememberBoard(it, board) }) { domain = board.category }

    var work by rememberSaveable { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<JSONObject?>(null) }
    var keyword by rememberSaveable { mutableStateOf<String?>(null) }
    var searchSite by rememberSaveable { mutableStateOf<String?>(null) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var detailRow by rememberSaveable { mutableStateOf<String?>(null) }
    var showBlocked by rememberSaveable { mutableStateOf(false) }
    var translation by rememberSaveable { mutableStateOf(PageTranslation.Default) }

    BackHandler(work != null || keyword != null || settings || detailRow != null) {
        when {
            work != null -> { work = null; preview = null }
            keyword != null -> { keyword = null; searchSite = null }
            detailRow != null -> detailRow = null
            else -> settings = false
        }
    }

    val searches = remember(displaySites, active.category) { rankingSearchSitesFor(displaySites, active.category) }
    val searchPreference = saved.optJSONObject("searchSources")?.optString(active.category).orEmpty()
    val detailSites = remember(sites, all, active.category, active.source) {
        rankingDetailSitesFor(sites, all, active.category, active.source)
    }
    val detailPreference = saved.optJSONObject("detailSources")?.optString(active.category).orEmpty()

    detailRow?.let { encoded ->
        val row = remember(encoded) { JSONObject(encoded) }
        RankingWorkInfo(store, prefs, active, row, detailSites, detailPreference)
        return
    }
    keyword?.let { query ->
        val site = searchSite
        if (site == null) AggregateSearch(store, prefs, searches, query)
        else SiteBrowser(store, prefs, site, work, preview, initialSearch = query) { preview = it; work = it.getString("id") }
        return
    }
    if (settings) {
        DetailBarActions(title = prefs.tr("排行榜配置")) {}
        RankingSettingsBody(
            prefs = prefs,
            categories = categories,
            allBoards = all,
            sites = sites,
            displaySites = displaySites,
            originSource = active.source,
            saved = saved,
            enabled = !pending,
            saveFailed = saveFailed,
            onDetailChanged = { category, choice ->
                edit({ state ->
                    val values = state.group("detailSources")
                    if (choice.isBlank()) values.remove(category) else values.put(category, choice)
                })
            },
            onSearchChanged = { category, choice ->
                edit({ state ->
                    state.group("searchSources").put(category, choice)
                })
            },
        )
        return
    }

    TranslationPage(active.id) {
        if (work == null) {
            DetailBarActions(title = prefs.tr("排行榜")) {
                IconButton(onClick = {
                    val next = !showBlocked
                    showBlocked = next
                    android.widget.Toast.makeText(
                        context,
                        prefs.tr(if (next) "已显示屏蔽内容" else "已隐藏屏蔽内容"),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }) {
                    Icon(
                        painterResource(if (showBlocked) R.drawable.visibility else R.drawable.visibility_off),
                        contentDescription = prefs.tr(if (showBlocked) "隐藏已屏蔽内容" else "显示已屏蔽内容"),
                        tint = if (showBlocked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                PageTranslationAction(prefs, translation, icon = true) { translation = it }
                IconButton(onClick = { settings = true }) {
                    Icon(
                        painterResource(R.drawable.tune),
                        contentDescription = prefs.tr("排行榜配置"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        key(active.id) {
            val boardHeader: @Composable () -> Unit = {
                val rows = all.filter { it.category == active.category }
                val inSection = rows.filter { it.section == active.section }
                val available = inSection.filter { it.kind == active.kind }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ParkGap.page)
                        .padding(top = ParkGap.s),
                    verticalArrangement = Arrangement.spacedBy(ParkGap.s),
                ) {
                    if (saveFailed) {
                        Text(
                            prefs.tr("保存失败，请重试"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    RankingDropdownField(
                        label = prefs.tr("分类"),
                        value = active.category,
                        choices = categories.associateWith { prefs.tr(domainNames[it] ?: it) },
                        enabled = !pending,
                    ) { select(chooseBoard(all, saved, it)) }
                    RankingDropdownField(
                        label = prefs.tr("来源"),
                        value = active.section,
                        choices = sectionNames.filterKeys { s -> rows.any { it.section == s } }
                            .mapValues { prefs.tr(it.value) },
                        enabled = !pending,
                    ) { select(chooseBoard(all, saved, active.category, section = it)) }
                    RankingDropdownField(
                        label = prefs.tr("类型"),
                        value = active.kind,
                        choices = kindNames.filterKeys { k -> inSection.any { it.kind == k } }
                            .mapValues { prefs.tr(it.value) },
                        enabled = !pending,
                    ) { select(chooseBoard(all, saved, active.category, active.section, it)) }
                    RankingDropdownField(
                        label = prefs.tr("榜单"),
                        value = active.id,
                        choices = available.associate { it.id to (it.manifest.getString("name") + " · " + it.label) },
                        enabled = !pending,
                    ) { id -> select(available.first { it.id == id }) }
                }
            }
            RankingResults(
                store = store,
                prefs = prefs,
                board = active,
                id = work,
                preview = preview,
                sites = displaySites,
                showBlocked = showBlocked,
                translation = translation,
                boardHeader = boardHeader,
                onOptions = { values ->
                    edit({ state ->
                        rememberBoard(state, active)
                        state.group("options").put(active.id, values)
                    })
                },
                openSearch = { query ->
                    searchSite = if (searchPreference == "preferred") searches.firstOrNull()?.getString("key")
                    else searches.find { it.getString("key") == searchPreference }?.getString("key")
                    keyword = query
                },
                openInfo = { item ->
                    val row = JSONObject()
                    for (field in listOf("id", "workId", "keyword", "title", "url", "kind")) {
                        if (!item.isNull(field)) row.put(field, item.get(field))
                    }
                    detailRow = row.toString()
                },
                open = { preview = it; work = it.getString("id") },
            )
        }
    }
}

@Composable
private fun RankingSettingsBody(
    prefs: ReaderPreferences,
    categories: List<String>,
    allBoards: List<RankingBoard>,
    sites: List<JSONObject>,
    displaySites: List<JSONObject>,
    originSource: String?,
    saved: JSONObject,
    enabled: Boolean,
    saveFailed: Boolean,
    onDetailChanged: (String, String) -> Unit,
    onSearchChanged: (String, String) -> Unit,
) {
    val savedDetails = saved.optJSONObject("detailSources")
    val savedSearches = saved.optJSONObject("searchSources")
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = 760.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ParkGap.page)
                .padding(top = ParkGap.s, bottom = ParkGap.xl),
            verticalArrangement = Arrangement.spacedBy(ParkGap.l),
        ) {
            if (saveFailed) {
                Text(
                    prefs.tr("保存失败，请重试"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            for (category in categories) key(category) {
                val originForCategory = originSource?.takeIf { src ->
                    allBoards.any { it.source == src && it.category == category }
                }
                val detailOptions = linkedMapOf("" to prefs.tr("源站优先"))
                for (site in rankingDetailSitesFor(sites, allBoards, category, originForCategory)) {
                    detailOptions[site.getString("key")] = site.optString("name", site.getString("key"))
                }
                val searchOptions = linkedMapOf("" to prefs.tr("全部"), "preferred" to prefs.tr("域首选项"))
                for (site in rankingSearchSitesFor(displaySites, category)) {
                    searchOptions[site.getString("key")] = site.optString("name", site.getString("key"))
                }
                val detailValue = savedDetails?.optString(category).orEmpty().takeIf { it in detailOptions }.orEmpty()
                val searchValue = savedSearches?.optString(category).orEmpty().takeIf { it in searchOptions }.orEmpty()
                SettingsGroup(title = prefs.tr(domainNames[category] ?: category)) {
                    SettingChoice(
                        title = prefs.tr("详情站点"),
                        value = detailValue,
                        options = detailOptions,
                        enabled = enabled,
                    ) { onDetailChanged(category, it) }
                    SettingsDivider()
                    SettingChoice(
                        title = prefs.tr("搜索站点"),
                        value = searchValue,
                        options = searchOptions,
                        enabled = enabled,
                    ) { onSearchChanged(category, it) }
                }
            }
        }
    }
}

@Composable
private fun RankingOptionBar(
    board: RankingBoard,
    translation: PageTranslation,
    options: List<JSONObject>,
    selected: JSONObject,
    copy: CopyCatalog,
    prefs: ReaderPreferences,
    onSelect: (JSONObject) -> Unit,
    onOpenAdvanced: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val tonal = rankingTonalFill()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ParkGap.page)
            .padding(top = ParkGap.s),
        verticalArrangement = Arrangement.spacedBy(ParkGap.s),
    ) {
        var hasExtra = false
        for (definition in options) {
            val key = definition.getString("key")
            val label = copy.text(definition.optString("label", key), emptyMap())
            val type = definition.optString("type", "select")
            val choices = definition.optJSONArray("values").objects()
            val remote = board.definition.optJSONArray("options").objects().any { it.optString("key") == key && it.optBoolean("dynamic") }
            val translations = choiceLabels(board.source, definition, choices, remote, translation.pageOverride, prefs)
            when {
                type == "select" && choices.isNotEmpty() -> {
                    val choiceMap = LinkedHashMap<String, String>(choices.size)
                    val rawValues = LinkedHashMap<String, Any>(choices.size)
                    var activeIndex = "0"
                    val current = selected.opt(key)
                    choices.forEachIndexed { index, choice ->
                        val slot = index.toString()
                        val raw = choice.get("value")
                        val name = choice.optString("label", raw.toString())
                        val text = if (remote) name else copy.text(name, emptyMap())
                        choiceMap[slot] = text
                        rawValues[slot] = raw
                        if (sameOptionValue(raw, current)) activeIndex = slot
                    }
                    RankingDropdownField(label = label, value = activeIndex, choices = choiceMap, translations = translations) { slot ->
                        rawValues[slot]?.let { chosen ->
                            val next = JSONObject(selected.toString()).put(key, chosen)
                            onSelect(next)
                        }
                    }
                }
                type == "multi" && choices.isNotEmpty() -> {
                    val current = selected.optJSONArray(key) ?: JSONArray()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (options.size > 1) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.padding(end = 4.dp),
                            )
                        }
                        for (choice in choices) {
                            val raw = choice.get("value")
                            val name = choice.optString("label", raw.toString())
                            val text = if (remote) name else copy.text(name, emptyMap())
                            val checked = (0 until current.length()).any { sameOptionValue(current.opt(it), raw) }
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .clip(CircleShape)
                                    .selectable(checked, role = Role.Checkbox) {
                                        val nextList = JSONArray()
                                        for (i in 0 until current.length()) {
                                            if (!sameOptionValue(current.opt(i), raw)) nextList.put(current.get(i))
                                        }
                                        if (!checked) nextList.put(raw)
                                        onSelect(JSONObject(selected.toString()).put(key, nextList))
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = if (checked) colors.secondaryContainer else tonal,
                                    contentColor = if (checked) colors.onSecondaryContainer else colors.onSurface,
                                ) {
                                    translations.Label(text) { name -> Text(
                                        text = name,
                                        modifier = Modifier.padding(horizontal = ParkGap.m, vertical = ParkGap.s),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    ) }
                                }
                            }
                        }
                    }
                }
                else -> hasExtra = true
            }
        }
        if (hasExtra && onOpenAdvanced != null) {
            ParkTool(prefs.tr("筛选"), R.drawable.tune, onClick = onOpenAdvanced)
        }
    }
}

@Composable
private fun RankingResults(
    store: ProgressStore,
    prefs: ReaderPreferences,
    board: RankingBoard,
    id: String?,
    preview: JSONObject?,
    sites: List<JSONObject>,
    showBlocked: Boolean,
    translation: PageTranslation,
    boardHeader: @Composable () -> Unit,
    onOptions: (JSONObject) -> Unit,
    openSearch: (String) -> Unit,
    openInfo: (JSONObject) -> Unit,
    open: (JSONObject) -> Unit,
) {
    val context = LocalContext.current
    val reader = rememberSiteReader(prefs)
    val copy = remember(board, prefs.copy) {
        CopyCatalog(prefs.copy.locale(), board.manifest.optJSONObject("i18n")?.toString())
    }
    DisposableEffect(copy) { onDispose { copy.close() } }
    var definitions by remember { mutableStateOf<List<JSONObject>?>(null) }
    var failure by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(board, attempt) {
        failure = false
        val declared = board.definition.optJSONArray("options").objects()
        try {
            definitions = if (declared.none { it.optBoolean("dynamic") }) declared else {
                JSONArray(reader.read(context) { s, r ->
                    s.browse(board.source, BrowseMethod.RANKING_OPTIONS, JSONArray().put(board.key).toString(), r)
                }).objects()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failure = true
        }
    }
    if (failure || definitions == null) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            boardHeader()
            if (board.metric.isNotBlank()) {
                Text(
                    board.metric,
                    modifier = Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.s),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (failure) {
                Failure("站点加载失败，请重试", prefs::tr) { attempt++ }
            } else {
                Box(Modifier.fillMaxWidth().padding(ParkGap.xl), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
                }
            }
        }
        return
    }
    val options = definitions!!
    val saved = prefs.rankingSelection
    val selected = validOptions(options, saved.optJSONObject("options")?.optJSONObject(board.id))
    var saveAttempt by remember { mutableIntStateOf(0) }
    var saveFailed by remember { mutableStateOf(false) }
    LaunchedEffect(board, options, saved, saveAttempt) {
        saveFailed = false
        try {
            prefs.editRanking { current ->
                if (prefs.rankingSelection === saved) {
                    rememberBoard(current, board)
                    current.group("options").put(board.id, selected)
                }
            }
        } catch (_: StorageException) {
            saveFailed = true
        }
    }
    val filters = JSONObject().put("options", selected).toString()
    var filtering by rememberSaveable { mutableStateOf(false) }
    if (filtering) {
        val resolved = remember(options) { options.map { JSONObject(it.toString()).apply { remove("dynamic") } } }
        DiscoveryFilters(board.source, board.key, "", resolved, JSONObject(), filters, copy, prefs, { filtering = false }, pageOverride = translation.pageOverride) {
            onOptions(validOptions(options, JSONObject(it).optJSONObject("options")))
            filtering = false
        }
    }
    val header: (@Composable () -> Unit)? = if (id == null) {
        {
            Column(Modifier.fillMaxWidth()) {
                boardHeader()
                if (options.isNotEmpty()) {
                    RankingOptionBar(
                        board = board,
                        translation = translation,
                        options = options,
                        selected = selected,
                        copy = copy,
                        prefs = prefs,
                        onSelect = { onOptions(validOptions(options, it)) },
                        onOpenAdvanced = { filtering = true },
                    )
                }
                if (board.metric.isNotBlank()) {
                    Text(
                        board.metric,
                        modifier = Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.s),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (saveFailed) {
                    Failure("保存失败，请重试", prefs::tr) { saveAttempt++ }
                }
            }
        }
    } else null
    SiteBrowser(
        store = store,
        prefs = prefs,
        source = board.source,
        id = id,
        preview = preview,
        catalog = sites,
        chart = board,
        chartOptions = filters,
        chartShowBlocked = showBlocked,
        chartHeader = header,
        chartTranslation = translation,
        openChartSearch = openSearch,
        chartDetails = openInfo,
        select = open,
    )
}

private data class RankingAction(val label: String, val onClick: () -> Unit)

@Composable
private fun RankingActionBar(actions: List<RankingAction>, widths: List<Dp>, maxWidth: Dp) {
    val colors = MaterialTheme.colorScheme
    val tonal = rankingTonalFill()
    val rows = remember(actions, widths, maxWidth) {
        val grouped = mutableListOf<List<RankingAction>>()
        var current = mutableListOf<RankingAction>()
        var widest = 0.dp
        actions.forEachIndexed { index, action ->
            val needed = widths.getOrElse(index) { 48.dp }
            val nextWidest = maxOf(widest, needed)
            if (current.isNotEmpty() &&
                nextWidest * (current.size + 1) + ParkGap.s * current.size > maxWidth
            ) {
                grouped += current
                current = mutableListOf()
                widest = 0.dp
            }
            current += action
            widest = maxOf(widest, needed)
        }
        if (current.isNotEmpty()) grouped += current
        grouped
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
        for (row in rows) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                for (action in row) {
                    Button(
                        onClick = action.onClick,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = CircleShape,
                        elevation = null,
                        contentPadding = PaddingValues(horizontal = ParkGap.m, vertical = ParkGap.s),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = tonal,
                            contentColor = colors.onSurface,
                        ),
                    ) {
                        Text(
                            text = action.label,
                            style = MaterialTheme.typography.labelLarge,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun RankingResultRow(
    row: JSONObject,
    site: JSONObject,
    prefs: ReaderPreferences,
    images: uniffi.park_ffi.SourceImages?,
    category: String,
    boardKind: String,
    translation: PageTranslation,
    onDetail: (() -> Unit)?,
    onSearch: (() -> Unit)?,
    origin: CoverOrigin,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val title = row.optString("title")
    val subtitle = row.optString("subtitle").ifBlank { row.optString("description") }
    val rank = row.optString("rank")
    val workCount = row.opt("workCount")?.takeIf { it is Number || (it is String && it.isNotBlank()) }?.toString().orEmpty()
    val cover = row.optString("cover").takeIf { it.startsWith("https://") }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var browser by rememberSaveable { mutableStateOf(false) }
    val rawUrl = row.optString("url")
    val url = remember(rawUrl) {
        runCatching { java.net.URI(rawUrl) }.getOrNull()
            ?.takeIf { it.scheme == "https" && it.host != null && it.rawUserInfo == null }
    }
    if (browser && url != null) {
        SiteDocumentPage(site.getString("key"), site, rawUrl, false, prefs, { browser = false })
    }
    val openOriginal: (() -> Unit)? = url?.let { target ->
        {
            if (allowedSiteDocument(target, site)) {
                browser = true
            } else {
                try {
                    context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(rawUrl)))
                } catch (_: android.content.ActivityNotFoundException) {
                    android.widget.Toast.makeText(context, prefs.tr("无法打开原站"), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    val actions = buildList {
        if (onDetail != null) add(RankingAction(prefs.tr("详情"), onDetail))
        if (onSearch != null) add(RankingAction(prefs.tr("搜索"), onSearch))
    }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val buttonStyle = MaterialTheme.typography.labelLarge
    val actionWidths = remember(actions, buttonStyle, density) {
        actions.map { action ->
            val measuredPx = measurer.measure(action.label, style = buttonStyle).size.width
            with(density) { (measuredPx.toDp() + ParkGap.m * 2).coerceAtLeast(48.dp) }
        }
    }
    val translated = translation.enabled(prefs)

    Column(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = ParkGap.m),
            verticalAlignment = Alignment.Top,
        ) {
            Box(
                modifier = Modifier
                    .width(40.dp)
                    .semantics {
                        if (rank.isNotBlank()) contentDescription = prefs.tr("第 {rank} 名", mapOf("rank" to rank))
                    },
            ) {
                Text(
                    text = rank,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurface,
                )
            }
            BoxWithConstraints(Modifier.weight(1f)) {
                val contentWidth = maxWidth
                val compactCover = 76.dp
                val preferredCover = if (category == "jav") 120.dp else compactCover
                var coverWidth = preferredCover
                var actionsBelow = false
                if (cover != null && actions.isNotEmpty()) {
                    val widestButton = actionWidths.fold(48.dp) { acc, w -> maxOf(acc, w) }
                    val neededRow = widestButton * actions.size + ParkGap.s * (actions.size - 1)
                    val availableCover = contentWidth - ParkGap.m - neededRow
                    if (availableCover >= compactCover) {
                        coverWidth = availableCover.coerceIn(compactCover, preferredCover)
                    } else {
                        actionsBelow = true
                    }
                }
                val inlineActionsWidth = if (cover != null) (contentWidth - coverWidth - ParkGap.m).coerceAtLeast(0.dp) else contentWidth
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                        if (cover != null) {
                            val coverShape = RoundedCornerShape(ParkRadii.small)
                            Box(
                                modifier = Modifier
                                    .size(coverWidth, 104.dp)
                                    .clip(coverShape)
                                    .background(colors.surfaceContainer)
                                    .border(coverBorderStroke(colors), coverShape)
                                    .then(
                                        if (onDetail != null) Modifier.clickable(role = Role.Button, onClick = onDetail)
                                        else Modifier
                                    ),
                            ) {
                                OnlinePicture(
                                    images = images,
                                    url = cover,
                                    title = title,
                                    prefs = prefs,
                                    cover = true,
                                    sourceBlurred = row.optBoolean("coverBlurred"),
                                    origin = origin,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            Spacer(Modifier.width(ParkGap.m))
                        }
                        Column(Modifier.weight(1f)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable { expanded = !expanded },
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    RemoteText(
                                        original = title,
                                        active = translated && boardKind in setOf("work", "genre"),
                                        prefs = prefs,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = if (expanded) Int.MAX_VALUE else 3,
                                        cardTitle = true,
                                        silentFailure = true,
                                    )
                                    if (subtitle.isNotBlank()) {
                                        RemoteText(
                                            original = subtitle,
                                            // Ranking subtitles may contain only performer names or codes.
                                            active = translated && row.optString("subtitle").isBlank(),
                                            prefs = prefs,
                                            style = MaterialTheme.typography.bodySmall.copy(color = colors.onSurfaceVariant),
                                            maxLines = if (expanded) Int.MAX_VALUE else 2,
                                            cardTitle = true,
                                            silentFailure = true,
                                        )
                                    }
                                    if (workCount.isNotBlank()) {
                                        Text(
                                            text = prefs.tr("作品数：{count}", mapOf("count" to workCount)),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (openOriginal != null) {
                                    Spacer(Modifier.width(ParkGap.s))
                                    IconButton(onClick = openOriginal) {
                                        Icon(
                                            painterResource(R.drawable.open_external),
                                            contentDescription = prefs.tr("打开原站"),
                                            tint = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                            if (!actionsBelow && actions.isNotEmpty()) {
                                Spacer(Modifier.height(ParkGap.m))
                                RankingActionBar(actions, actionWidths, inlineActionsWidth)
                            }
                        }
                    }
                    if (actionsBelow && actions.isNotEmpty()) {
                        Spacer(Modifier.height(ParkGap.m))
                        RankingActionBar(actions, actionWidths, contentWidth)
                    }
                }
            }
        }
        HorizontalDivider(thickness = 0.8.dp, color = colors.outlineVariant)
    }
}
