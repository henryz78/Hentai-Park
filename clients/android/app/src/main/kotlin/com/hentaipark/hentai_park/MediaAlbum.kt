package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

private val albumPreviewPermits = Semaphore(3)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun MediaAlbum(
    store: ProgressStore,
    prefs: ReaderPreferences,
    source: String,
    title: String,
    scopeJson: String,
    back: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scopeData = remember(scopeJson) { JSONObject(scopeJson) }
    val reader = rememberSiteReader(prefs)
    var workId by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<JSONObject?>(null) }
    var works by remember { mutableStateOf(emptyList<JSONObject>()) }
    var page by remember { mutableIntStateOf(0) }
    var cursor by remember { mutableStateOf<String?>(null) }
    val cursors = remember { mutableSetOf<String>() }
    var more by remember { mutableStateOf(true) }
    var generation by remember { mutableIntStateOf(0) }
    var request by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(true) }
    var pulling by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var restart by remember { mutableStateOf(false) }
    var type by rememberSaveable { mutableStateOf("all") }
    var start by rememberSaveable { mutableStateOf<Long?>(null) }
    var end by rememberSaveable { mutableStateOf<Long?>(null) }
    var blocked by rememberSaveable { mutableStateOf(false) }
    var dates by rememberSaveable { mutableStateOf(false) }
    var columnsMenu by remember { mutableStateOf(false) }
    val position = rememberLazyGridState()
    var autoPages by remember(type, start, end, blocked, prefs.albumCollapsed, generation) { mutableIntStateOf(0) }

    fun applyFilter(update: () -> Unit) {
        update()
        autoPages = 0
        scope.launch { position.scrollToItem(0) }
    }

    fun refresh(fromPull: Boolean = false) {
        generation++
        more = true
        restart = false
        error = null
        busy = true
        pulling = fromPull
        autoPages = 0
        page = 0
        cursor = null
        cursors.clear()
        works = emptyList()
        scope.launch { position.scrollToItem(0) }
    }

    LaunchedEffect(generation, request) {
        busy = true
        error = null
        try {
            val args = JSONArray().put(scopeData).put(JSONObject().put("page", page + 1).put("cursor", cursor ?: JSONObject.NULL))
            val result = reader.read(context) { service, r ->
                service.browse(source, BrowseMethod.SUBSCRIPTION_MEDIA, args.toString(), r)
            }
            val batch = readAlbumPage(JSONObject(result), scopeData)
            works = mergeAlbumWorks(works, batch.works)
            if (batch.next != null && !cursors.add(batch.next)) {
                restart = true
                more = false
                error = "分页链接无效"
            } else {
                page++
                cursor = batch.next
                more = batch.next != null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalArgumentException) {
            error = "相册数据无效"
        } catch (_: org.json.JSONException) {
            error = "相册数据无效"
        } catch (_: ClassCastException) {
            error = "相册数据无效"
        } catch (e: Exception) {
            error = sourceMessage(e)
        } finally {
            busy = false
            pulling = false
        }
    }

    var images by remember { mutableStateOf<SourceImages?>(null) }
    LaunchedEffect(source) {
        try {
            receiveHandle(context, { service, r -> service.sourceImages(source, store, r) }) { images = it }
            awaitCancellation()
        } finally {
            images?.close()
            images = null
        }
    }

    val entries = remember(works, type, start, end, prefs.albumCollapsed, blocked, prefs.filterJson) {
        prefs.contentFilter().use { filter ->
            works.flatMap { work ->
                if (!blocked && prefs.hasBlockRules && filter.matchItem(source, work) != null) return@flatMap emptyList()
                if (start != null || end != null) {
                    val day = albumDateMillis(work.opt("date")) ?: albumDateMillis(work.opt("uploaded"))
                        ?: return@flatMap emptyList()
                    if (day < (start ?: Long.MIN_VALUE) || day > (end ?: Long.MAX_VALUE)) return@flatMap emptyList()
                }
                val media = work.getJSONArray("media").objects().filter { type == "all" || it.getString("type") == type }
                (if (prefs.albumCollapsed) media.take(1) else media).map { AlbumTile(work, it, media.size) }
            }
        }
    }

    val id = workId
    BackHandler {
        if (id != null) {
            workId = null
            selected = null
        } else {
            back()
        }
    }
    if (id != null) {
        val seed = selected ?: works.find { it.getString("id") == id }
        var hidePostBar by remember(id) { mutableStateOf(false) }
        CompositionLocalProvider(LocalReaderToolbar provides { hidePostBar = it }) {
            Column(Modifier.fillMaxSize()) {
                if (!hidePostBar) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = ParkGap.iconEdge),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ParkBackButton(prefs) { workId = null; selected = null }
                        ParkBarTitle(seed?.optString("title")?.takeIf { it.isNotBlank() } ?: title)
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    key(id) {
                        SiteBrowser(store, prefs, source, id, seed) {
                            selected = it
                            workId = it.getString("id")
                        }
                    }
                }
            }
        }
        return
    }

    val allColumns = GridItemSpan(prefs.albumColumns)
    LaunchedEffect(position.isScrollInProgress) { if (position.isScrollInProgress) autoPages = 0 }
    val nearEnd by remember {
        derivedStateOf {
            val layout = position.layoutInfo
            layout.totalItemsCount > 0 && (layout.visibleItemsInfo.lastOrNull()?.index ?: 0) >= layout.totalItemsCount - 2
        }
    }
    LaunchedEffect(nearEnd, more, busy, page, type, start, end, blocked, prefs.albumCollapsed) {
        if (nearEnd && more && !busy && error == null && autoPages < 3) {
            autoPages++
            busy = true
            request++
        }
    }

    fun persist(change: suspend () -> Unit) {
        scope.launch {
            try {
                change()
            } catch (_: StorageException) {
                showParkToast(context, prefs.tr("保存失败，请重试"))
            }
        }
    }

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ParkGap.iconEdge),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ParkBackButton(prefs, onClick = back)
            ParkBarTitle("$title · ${prefs.tr("相册")}")
            if (prefs.hasBlockRules) {
                IconButton(onClick = {
                    val next = !blocked
                    applyFilter { blocked = next }
                    showParkToast(context, prefs.tr(if (next) "已显示屏蔽内容" else "已隐藏屏蔽内容"))
                }) {
                    Icon(
                        painterResource(if (blocked) R.drawable.visibility else R.drawable.visibility_off),
                        prefs.tr(if (blocked) "隐藏已屏蔽内容" else "显示已屏蔽内容"),
                    )
                }
            }
            IconButton(onClick = { refresh(false) }) {
                Icon(painterResource(R.drawable.refresh_action), prefs.tr("刷新"))
            }
        }

        PullToRefreshBox(
            isRefreshing = pulling && busy,
            onRefresh = { refresh(true) },
            modifier = Modifier.fillMaxSize(),
        ) {
            val initialLoad = busy && entries.isEmpty() && error == null
            LazyVerticalGrid(
                columns = GridCells.Fixed(prefs.albumColumns),
                state = position,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = ParkGap.page, vertical = ParkGap.xs),
                horizontalArrangement = Arrangement.spacedBy(ParkGap.xs),
                verticalArrangement = Arrangement.spacedBy(ParkGap.xs),
            ) {
                item(span = { allColumns }) {
                    Column(Modifier.padding(bottom = ParkGap.xs)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                            verticalArrangement = Arrangement.spacedBy(ParkGap.s),
                        ) {
                            for ((value, label) in listOf("all" to "全部", "image" to "照片", "video" to "视频")) {
                                ReaderSelectionChip(prefs.tr(label), type == value, { applyFilter { type = value } })
                            }
                            val formatter = remember {
                                DateFormat.getDateInstance(DateFormat.SHORT).apply { timeZone = TimeZone.getTimeZone("UTC") }
                            }
                            ParkTool(
                                label = if (start != null && end != null) {
                                    "${formatter.format(Date(start!!))} – ${formatter.format(Date(end!!))}"
                                } else {
                                    prefs.tr("日期范围")
                                },
                                icon = R.drawable.calendar_action,
                            ) { dates = true }
                            if (start != null) {
                                IconButton(onClick = { applyFilter { start = null; end = null } }) {
                                    Icon(painterResource(R.drawable.close_action), prefs.tr("清除日期"))
                                }
                            }
                            Box {
                                fun count(n: Int) = prefs.tr("每行 {count} 个", mapOf("count" to n.toString()))
                                ParkMenuChip(count(prefs.albumColumns), false, { columnsMenu = true })
                                DropdownMenu(columnsMenu, { columnsMenu = false }) {
                                    for (n in 1..6) {
                                        DropdownMenuItem(
                                            text = { Text(count(n)) },
                                            onClick = { columnsMenu = false; persist { prefs.changeAlbumColumns(n) } },
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(ParkGap.s))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .toggleable(
                                    value = prefs.albumCollapsed,
                                    role = Role.Switch,
                                    onValueChange = { value ->
                                        persist { prefs.changeAlbumCollapsed(value) }
                                        autoPages = 0
                                        scope.launch { position.scrollToItem(0) }
                                    },
                                )
                                .padding(vertical = ParkGap.s),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(prefs.tr("收起同一作品的媒体"), style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    prefs.tr("仅显示首个匹配媒体，叠层标记表示已收起"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(prefs.albumCollapsed, null)
                        }
                    }
                }

                if (entries.isEmpty() && !busy && error == null) {
                    item(span = { allColumns }) {
                        ParkEmptyState(
                            icon = R.drawable.album_action,
                            title = prefs.tr("当前筛选下没有媒体"),
                            message = if (more) prefs.tr("本页没有匹配的内容，可继续加载") else null,
                            compact = true,
                        )
                    }
                }

                items(
                    items = entries,
                    key = { JSONArray().put(it.work.getString("id")).put(it.media.getString("id")).toString() },
                ) { entry ->
                    val media = entry.media
                    val kind = media.getString("type")
                    val label = entry.work.optString("title").ifBlank { entry.work.optString("text") }
                    val count = prefs.tr("已收起 {count} 项", mapOf("count" to entry.count.toString()))
                    val name = label + ", " + prefs.tr(if (kind == "video") "视频" else "照片") +
                        (if (prefs.albumCollapsed && entry.count > 1) ", $count" else "")
                    val preview = media.optString("preview").ifBlank { if (kind == "image") media.optString("url") else "" }
                    val blurred = media.optBoolean("blurred") || entry.work.optBoolean("coverBlurred")
                    val locked = media.optBoolean("previewOnly") || entry.work.optBoolean("locked")

                    Box(
                        modifier = Modifier
                            .aspectRatio(1f)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable {
                                selected = entry.work
                                workId = entry.work.getString("id")
                            }
                            .semantics { contentDescription = name },
                        contentAlignment = Alignment.Center,
                    ) {
                        when {
                            preview.startsWith("https://") -> OnlinePicture(
                                images = images,
                                url = preview,
                                title = name,
                                prefs = prefs,
                                cover = true,
                                sourceBlurred = blurred,
                                modifier = Modifier.fillMaxSize(),
                            )
                            media.optJSONObject("previewResource") != null -> AlbumResourcePreview(
                                store = store,
                                prefs = prefs,
                                source = source,
                                resource = media.getJSONObject("previewResource"),
                                title = name,
                                blurred = blurred,
                            )
                            kind != "video" -> Icon(
                                painterResource(R.drawable.image_file),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(28.dp),
                            )
                        }

                        if (locked) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(ParkGap.xs)
                                    .background(ParkScrims.strong, CircleShape)
                                    .padding(ParkGap.xs),
                            ) {
                                Icon(
                                    painterResource(R.drawable.locked_media),
                                    contentDescription = prefs.tr("公开预览，完整内容请到原站查看"),
                                    tint = ParkScrims.onScrim,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }

                        if (kind == "video") {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .background(ParkScrims.medium, CircleShape)
                                    .padding(ParkGap.xs),
                            ) {
                                Icon(
                                    painterResource(R.drawable.play_action),
                                    contentDescription = null,
                                    tint = ParkScrims.onScrim,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        }

                        if (prefs.albumCollapsed && entry.count > 1) {
                            Row(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(ParkGap.xs)
                                    .background(ParkScrims.strong, RoundedCornerShape(ParkRadii.small))
                                    .padding(horizontal = ParkGap.xs, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(ParkGap.xs),
                            ) {
                                Icon(
                                    painterResource(R.drawable.collections_action),
                                    contentDescription = null,
                                    tint = ParkScrims.onScrim,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = entry.count.toString(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ParkScrims.onScrim,
                                )
                            }
                        }
                    }
                }

                item(span = { allColumns }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = ParkGap.l),
                        contentAlignment = Alignment.Center,
                    ) {
                        when {
                            error != null -> SourceReadFailure(source, error!!, prefs) {
                                if (restart) refresh(false)
                                else {
                                    busy = true
                                    autoPages = 0
                                    request++
                                }
                            }
                            busy -> if (!initialLoad && !pulling) CircularProgressIndicator()
                            more -> OutlinedButton(onClick = {
                                busy = true
                                autoPages = 0
                                request++
                            }) { Text(prefs.tr("加载更多")) }
                        }
                    }
                }
            }
            if (initialLoad && !pulling) PageLoading()
        }
    }

    if (dates) {
        val datesAllowed = remember {
            object : SelectableDates {
                private val latest = java.time.LocalDate.of(2100, 1, 1).toEpochDay() * 86_400_000L
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis in 0L..latest
            }
        }
        val picker = rememberDateRangePickerState(start, end, yearRange = 1970..2100, selectableDates = datesAllowed)
        DatePickerDialog(
            onDismissRequest = { dates = false },
            confirmButton = {
                TextButton(
                    enabled = picker.selectedEndDateMillis != null,
                    onClick = {
                        applyFilter {
                            start = picker.selectedStartDateMillis
                            end = picker.selectedEndDateMillis
                        }
                        dates = false
                    },
                ) { Text(prefs.tr("确定")) }
            },
            dismissButton = { TextButton(onClick = { dates = false }) { Text(prefs.tr("取消")) } },
        ) { DateRangePicker(picker) }
    }
}

@Composable
private fun AlbumResourcePreview(
    store: ProgressStore,
    prefs: ReaderPreferences,
    source: String,
    resource: JSONObject,
    title: String,
    blurred: Boolean,
) {
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    var bitmap by remember(source, resource) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var failed by remember(source, resource) { mutableStateOf(false) }
    LaunchedEffect(source, resource, attempt) {
        failed = false
        try {
            bitmap = albumPreviewPermits.withPermit {
                sourceCall(context) { s, r ->
                    s.albumPreview(source, resource.toString(), store, r).use { asset ->
                        readPreviewBitmap(asset.path(), null) ?: run {
                            asset.invalidate()
                            throw java.io.IOException()
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val current = bitmap
    when {
        current != null -> CoverPicture(current, title, if (prefs.blurCovers) 14.dp else if (blurred) 6.dp else 0.dp)
        failed -> IconButton(onClick = { attempt++ }) {
            Icon(
                painterResource(R.drawable.refresh_action),
                prefs.tr("重试"),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        else -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
    }
}
