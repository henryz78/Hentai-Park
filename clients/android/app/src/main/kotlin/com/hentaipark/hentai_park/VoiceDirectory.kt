package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

internal fun voiceFormLabel(form: String?, prefs: ReaderPreferences): String? = when (form) {
    "audioOnly" -> prefs.tr("纯音频")
    "videoOnly" -> prefs.tr("带视频")
    "mixed" -> prefs.tr("音画混合")
    else -> null
}

internal fun voiceLanguageLabel(status: String?, prefs: ReaderPreferences): String? = when (status) {
    "chineseSpoken" -> prefs.tr("中文配音")
    "chineseSubtitled" -> prefs.tr("中文字幕")
    "foreignOriginal" -> prefs.tr("外语原版")
    else -> null
}

internal fun voiceFileIcon(kind: String): Int = when (kind) {
    "directory" -> R.drawable.folder_action
    "audio" -> R.drawable.audio_file
    "video" -> R.drawable.video_file
    "subtitle" -> R.drawable.video_captions
    "image" -> R.drawable.image_file
    "script" -> R.drawable.description_file
    else -> R.drawable.insert_file
}

private fun snapshotTracks(data: JSONObject): List<VoiceTrack> = data.optJSONArray("chapters").objects().map { row ->
    val id = row.getString("id")
    VoiceTrack(
        id = id,
        name = row.optString("title", id),
        kind = data.optJSONObject("voiceTrackKinds")?.optString(id, "audio") ?: "audio",
        captions = data.optJSONObject("voiceSubtitles")?.optJSONArray(id).strings(),
    )
}

private class FolderNodeState(expanded: Boolean = false) {
    var expanded by mutableStateOf(expanded)
    var loading by mutableStateOf(false)
    var complete by mutableStateOf(false)
    var page by mutableIntStateOf(1)
    var error by mutableStateOf<String?>(null)
    val items = mutableStateListOf<JSONObject>()
    val seen = mutableSetOf<String>()
    var job: Job? = null

    val tracks: List<VoiceTrack>
        get() = voiceTracks(
            items.map {
                VoiceSibling(it.getString("id"), it.getString("name"), it.getString("type"), it.optJSONArray("subtitleIds").strings())
            }
        )

    val hasAudio: Boolean get() = items.any { it.optString("type") == "audio" }
    val hasVideo: Boolean get() = items.any { it.optString("type") == "video" }
}

private data class VoiceTreeRow(
    val folderId: String,
    val folder: FolderNodeState,
    val depth: Int,
    val node: JSONObject? = null,
    val status: Boolean = false,
)

@Composable
internal fun VoiceDirectory(
    store: ProgressStore,
    prefs: ReaderPreferences,
    source: String,
    work: String,
    detail: JSONObject,
    initial: String?,
    leave: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val siteReader = rememberSiteReader(prefs)
    val title = detail.getString("title")
    val root = detail.optJSONObject("voiceRoot")
    val scope = rememberCoroutineScope()
    val rootId = remember(root) {
        when {
            root == null -> "/"
            root.optString("type") == "directory" -> root.getString("id")
            else -> root.optString("id").substringBeforeLast('/', "").ifBlank { "/" }
        }
    }
    val folders = remember(source, work, rootId) {
        mutableStateMapOf<String, FolderNodeState>().apply {
            put(rootId, FolderNodeState(expanded = true))
        }
    }
    var active by rememberSaveable(source, work) { mutableStateOf(initial) }
    var restoringInitial by remember(source, work) { mutableStateOf(initial != null) }
    var sequence by remember(source, work) { mutableStateOf(emptyList<VoiceTrack>()) }
    var openedSingleDirectly by rememberSaveable(source, work) { mutableStateOf(false) }
    var attachment by rememberSaveable(source, work) { mutableStateOf<String?>(null) }
    var attachmentKind by rememberSaveable(source, work) { mutableStateOf("subtitle") }
    var attachmentName by rememberSaveable(source, work) { mutableStateOf("") }
    var mediaFilter by rememberSaveable(source, work) { mutableStateOf("all") }
    var languageFilter by rememberSaveable(source, work) { mutableStateOf("all") }
    var translation by rememberSaveable(source, work) { mutableStateOf(PageTranslation.Default) }
    val translating = translation.enabled(prefs)

    // Restore track sequence for direct resume without flashing directory
    LaunchedEffect(source, work) {
        if (active != null) {
            try {
                val previous = withContext(Dispatchers.IO) { store.storedWork(source, work) }?.let(::JSONObject)
                sequence = previous?.let(::snapshotTracks).orEmpty()
                if (sequence.none { it.id == active }) active = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                active = null
            } finally {
                restoringInitial = false
            }
        } else {
            restoringInitial = false
        }
    }

    fun loadFolder(folderId: String, nodeSpec: JSONObject? = null) {
        val state = folders.getOrPut(folderId) { FolderNodeState() }
        if (state.loading || state.complete) return
        state.job?.cancel()
        state.loading = true
        state.error = null
        state.job = scope.launch {
            try {
                when {
                    folderId == rootId && root == null -> {
                        val refs = detail.optJSONObject("voiceSubtitles")
                        val chapters = detail.optJSONArray("chapters").objects().ifEmpty {
                            listOf(JSONObject().put("id", detail.optString("singleChapterId").ifBlank { "_" }).put("title", title))
                        }
                        val playable = chapters.map { c ->
                            val id = c.getString("id")
                            val kind = detail.optJSONObject("voiceTrackKinds")?.optString(id)?.takeIf { it == "video" || it == "audio" }
                                ?: if (detail.optString("voiceMediaForm") == "videoOnly") "video" else "audio"
                            JSONObject().put("id", id).put("name", c.optString("title", id))
                                .put("type", kind)
                                .put("subtitleIds", refs?.optJSONArray(id) ?: JSONArray())
                        }
                        val subs = playable.flatMap { it.optJSONArray("subtitleIds").strings() }.distinct().map {
                            JSONObject().put("id", it).put("name", it).put("type", "subtitle")
                        }
                        for (row in playable + subs) {
                            if (state.seen.add(row.getString("id"))) state.items.add(row)
                        }
                        state.complete = true
                    }
                    folderId == rootId && root != null && root.optString("type") != "directory" -> {
                        if (state.seen.add(root.getString("id"))) state.items.add(root)
                        state.complete = true
                    }
                    nodeSpec != null && nodeSpec.has("children") && nodeSpec.optBoolean("childrenComplete", true) -> {
                        for (row in nodeSpec.getJSONArray("children").objects()) {
                            if (state.seen.add(row.getString("id"))) state.items.add(row)
                        }
                        state.complete = true
                    }
                    folderId == rootId && root != null && root.has("children") && root.optBoolean("childrenComplete", true) -> {
                        for (row in root.getJSONArray("children").objects()) {
                            if (state.seen.add(row.getString("id"))) state.items.add(row)
                        }
                        state.complete = true
                    }
                    else -> {
                        // Auto-paginate folder completely with overlap deduplication (matches v0.15.6 VoiceDirectoryPage)
                        while (true) {
                            val args = JSONArray().put(work).put(folderId).put(JSONObject().put("page", state.page))
                            val value = JSONObject(siteReader.read(context) { s, r ->
                                s.browse(source, BrowseMethod.VOICE_DIRECTORY, args.toString(), r)
                            })
                            val rows = value.getJSONArray("items")
                            require(rows.length() <= 1000)
                            for (row in rows.objects()) {
                                require(row.getString("id").isNotEmpty() && row.getString("name").isNotEmpty())
                                if (state.seen.add(row.getString("id"))) state.items.add(row)
                            }
                            state.page++
                            val hasNext = value.optBoolean("hasNext")
                            if (!hasNext) {
                                state.complete = true
                                break
                            }
                            if (state.items.size >= 5000 || state.page > 100) {
                                throw IllegalStateException("媒体数据无效")
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.error = if (e is IllegalStateException && e.message == "媒体数据无效") "媒体数据无效" else sourceMessage(e)
            } finally {
                state.loading = false
            }
        }
    }

    LaunchedEffect(source, work, rootId) {
        loadFolder(rootId, root)
    }

    DisposableEffect(folders) {
        onDispose { folders.values.forEach { it.job?.cancel() } }
    }

    // Direct open for single playable file voiceRoot (skip redundant 1-row directory)
    val rootFolder = folders[rootId]
    LaunchedEffect(root, rootFolder?.complete, active, restoringInitial, openedSingleDirectly) {
        if (!restoringInitial && active == null && !openedSingleDirectly &&
            root != null && root.optString("type") in setOf("audio", "video") && rootFolder?.complete == true
        ) {
            val single = rootFolder.tracks
            if (single.size == 1) {
                openedSingleDirectly = true
                sequence = single
                active = single.first().id
            }
        }
    }

    fun back() {
        when {
            active != null -> {
                active = null
                sequence = emptyList()
                if (openedSingleDirectly) leave()
            }
            attachment != null -> attachment = null
            else -> leave()
        }
    }
    BackHandler(onBack = ::back)

    if (restoringInitial) {
        Box(Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    val selected = active
    if (selected != null && sequence.any { it.id == selected }) {
        VoicePlayer(store, prefs, source, work, title, sequence, selected, null, ::back, detail)
        return
    }

    val attachmentId = attachment
    if (attachmentId != null) {
        VoiceAttachment(prefs, source, work, attachmentId, attachmentKind, attachmentName, ::back)
        return
    }

    fun trackLanguage(row: JSONObject, folder: FolderNodeState): String {
        val id = row.getString("id")
        val track = folder.tracks.find { it.id == id }
        val chineseSubs = folder.items.filter { it.optString("type") == "subtitle" && it.optString("subtitleLanguage") == "zh" }
            .mapTo(mutableSetOf()) { it.getString("id") }
        if (track?.captions?.any { it in chineseSubs } == true) return "chineseSubtitled"
        return row.optString("voiceLanguageStatus").takeIf { it.isNotBlank() && it != "unknown" }
            ?: detail.optString("voiceLanguageStatus").takeIf { it.isNotBlank() } ?: "unknown"
    }

    fun included(row: JSONObject, folder: FolderNodeState): Boolean {
        val type = row.getString("type")
        if (type == "directory") return true
        val playable = type == "audio" || type == "video"
        val mediaMatches = when (mediaFilter) {
            "all" -> true
            "audio" -> type == "audio"
            "video" -> type == "video"
            "mixed" -> playable && folder.hasAudio && folder.hasVideo
            else -> true
        }
        if (!mediaMatches) return false
        if (languageFilter == "all") return true
        if (!playable) return false
        return trackLanguage(row, folder) == languageFilter
    }

    fun buildTreeRows(): List<VoiceTreeRow> {
        val out = mutableListOf<VoiceTreeRow>()
        fun walk(folderId: String, depth: Int) {
            val folder = folders[folderId] ?: return
            for (node in folder.items) {
                if (!included(node, folder)) continue
                out.add(VoiceTreeRow(folderId, folder, depth, node = node))
                if (node.optString("type") == "directory") {
                    val childId = node.getString("id")
                    if (folders[childId]?.expanded == true) walk(childId, depth + 1)
                }
            }
            if (folder.loading || folder.error != null) {
                out.add(VoiceTreeRow(folderId, folder, depth, status = true))
            }
        }
        walk(rootId, 0)
        return out
    }

    val treeRows = buildTreeRows()
    val downloadBook = remember(source, work, title) {
        DownloadBook(source, work, title, "voice", detail.optString("contentDomain", "voice"), null, null)
    }
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val maxIndentDp = (screenWidthDp - 288).coerceIn(0, 7 * 16)

    TranslationPage(source to "voice-dir:$work") {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            // Top bar with Back, translated title, Download, Translation
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = ParkGap.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ParkBackButton(prefs, onClick = ::back)
                Box(Modifier.weight(1f).padding(horizontal = ParkGap.xs)) {
                    if (translating) {
                        RemoteText(title, true, prefs, MaterialTheme.typography.titleMedium, maxLines = 1, cardTitle = true, silentFailure = true)
                    } else {
                        Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                BundleDownload(store, prefs, downloadBook)
                PageTranslationAction(prefs, translation, true) { translation = it }
            }

            // Pinned horizontal filter chips (matches v0.15.6 OptionBar)
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ParkGap.page, vertical = ParkGap.xs),
                verticalArrangement = Arrangement.spacedBy(ParkGap.xs),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(prefs.tr("类型"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    for ((value, label) in listOf("all" to "全部", "audio" to "音频", "video" to "视频", "mixed" to "音画混合")) {
                        ReaderSelectionChip(prefs.tr(label), mediaFilter == value, { mediaFilter = value })
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(prefs.tr("语言"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    for ((value, label) in listOf("all" to "全部", "chineseSpoken" to "中文配音", "chineseSubtitled" to "中文字幕", "foreignOriginal" to "外语原版")) {
                        ReaderSelectionChip(prefs.tr(label), languageFilter == value, { languageFilter = value })
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (treeRows.isEmpty() && rootFolder?.complete == true) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    ParkEmptyState(
                        icon = R.drawable.folder_action,
                        title = prefs.tr(if (mediaFilter == "all" && languageFilter == "all") "目录为空" else "没有符合条件的曲目"),
                        compact = true,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(bottom = ParkGap.xl),
                ) {
                    items(
                        items = treeRows,
                        key = { r -> if (r.status) "status:${r.folderId}" else "node:${r.folderId}:${r.node?.optString("id")}" },
                    ) { row ->
                        val indent = (row.depth * 16).coerceAtMost(maxIndentDp).dp
                        if (row.status) {
                            val err = row.folder.error
                            if (err != null) {
                                Box(Modifier.fillMaxWidth().padding(start = indent + ParkGap.page, end = ParkGap.page, top = ParkGap.s, bottom = ParkGap.s)) {
                                    SourceReadFailure(source, err, prefs) { loadFolder(row.folderId) }
                                }
                            } else {
                                Box(
                                    Modifier.fillMaxWidth().padding(start = indent, top = ParkGap.l, bottom = ParkGap.l),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator()
                                }
                            }
                            return@items
                        }
                        val node = row.node ?: return@items
                        val id = node.getString("id")
                        val name = node.getString("name")
                        val type = node.getString("type")
                        val isDirectory = type == "directory"
                        val playable = type == "audio" || type == "video"
                        val openAttachment = type == "image" || type == "subtitle" ||
                            (type == "script" && name.endsWith(".txt", ignoreCase = true))
                        val expanded = folders[id]?.expanded == true
                        val langLabel = if (playable) voiceLanguageLabel(trackLanguage(node, row.folder), prefs) else null
                        val linkedSubs = row.folder.tracks.find { it.id == id }?.captions.orEmpty()
                        val downloadNode = remember(id, name, type, linkedSubs) {
                            JSONObject().put("id", id).put("name", name).put("type", type).apply {
                                if (linkedSubs.isNotEmpty()) put("subtitleIds", JSONArray(linkedSubs))
                            }
                        }

                        ListItem(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = indent)
                                .then(
                                    if (isDirectory) Modifier.semantics {
                                        stateDescription = prefs.tr(if (expanded) "已展开" else "已收起")
                                    } else Modifier
                                )
                                .clickable(enabled = isDirectory || playable || openAttachment) {
                                    when {
                                        isDirectory -> {
                                            val child = folders.getOrPut(id) { FolderNodeState() }
                                            child.expanded = !child.expanded
                                            if (child.expanded) {
                                                loadFolder(id, node)
                                            } else {
                                                child.job?.cancel()
                                                child.job = null
                                                child.loading = false
                                            }
                                        }
                                        playable -> {
                                            val visiblePlayableIds = row.folder.items
                                                .filter { included(it, row.folder) && it.optString("type") in setOf("audio", "video") }
                                                .mapTo(mutableSetOf()) { it.getString("id") }
                                            val snapshot = row.folder.tracks.filter { it.id in visiblePlayableIds }
                                            scope.launch {
                                                try {
                                                    if (!prefs.incognito) withContext(Dispatchers.IO) {
                                                        val chapters = JSONArray()
                                                        val kinds = JSONObject()
                                                        val subs = JSONObject()
                                                        snapshot.forEach { t ->
                                                            chapters.put(JSONObject().put("id", t.id).put("title", t.name))
                                                            kinds.put(t.id, t.kind)
                                                            subs.put(t.id, JSONArray(t.captions))
                                                        }
                                                        val summary = JSONObject()
                                                            .put("id", work)
                                                            .put("title", title)
                                                            .put("mediaKind", "voice")
                                                            .put("chaptersComplete", false)
                                                            .put("chapters", chapters)
                                                            .put("voiceTrackKinds", kinds)
                                                            .put("voiceSubtitles", subs)
                                                        store.saveWorkSummary(source, summary.toString(), null)
                                                    }
                                                    sequence = snapshot
                                                    active = id
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (_: Exception) {
                                                    showParkToast(context, prefs.tr("保存失败，请重试"))
                                                }
                                            }
                                        }
                                        openAttachment -> {
                                            attachmentKind = type
                                            attachmentName = name
                                            attachment = id
                                        }
                                    }
                                },
                            leadingContent = {
                                Icon(painterResource(voiceFileIcon(type)), contentDescription = null)
                            },
                            headlineContent = {
                                if (isDirectory && translating) {
                                    RemoteText(name, true, prefs, MaterialTheme.typography.bodyLarge, cardTitle = true, silentFailure = true)
                                } else {
                                    Text(name)
                                }
                            },
                            supportingContent = langLabel?.let { { Text(it) } },
                            trailingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    BundleDownload(store, prefs, downloadBook, downloadNode)
                                    if (isDirectory) {
                                        Icon(
                                            painterResource(if (expanded) R.drawable.expand_less else R.drawable.expand_more),
                                            contentDescription = null,
                                        )
                                    } else if (playable) {
                                        Icon(painterResource(R.drawable.play_action), contentDescription = null)
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceAttachment(
    prefs: ReaderPreferences,
    source: String,
    work: String,
    id: String,
    kind: String,
    name: String,
    leave: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    var attempt by remember(id) { mutableIntStateOf(0) }
    var cues by remember(id) { mutableStateOf<List<VoiceCue>?>(null) }
    var textBody by remember(id) { mutableStateOf<String?>(null) }
    var bitmap by remember(id) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    var translation by rememberSaveable(source, work, id) { mutableStateOf(PageTranslation.Default) }
    val translating = translation.enabled(prefs)

    LaunchedEffect(source, work, id, attempt) {
        error = null
        cues = null
        textBody = null
        bitmap = null
        try {
            when (kind) {
                "subtitle" -> {
                    val parsed = sourceCall(context) { s, r -> s.voiceSubtitles(source, work, id, r) }
                    if (parsed.isEmpty()) throw IllegalStateException("媒体数据无效")
                    cues = parsed
                }
                "image" -> {
                    val data = sourceCall(context) { s, r -> s.voiceAttachment(source, work, id, r) }
                    bitmap = withContext(Dispatchers.Default) { sampledBitmap(data, 4096) }
                }
                else -> {
                    val data = sourceCall(context) { s, r -> s.voiceAttachment(source, work, id, r) }
                    textBody = withContext(Dispatchers.Default) { data.decodeToString(throwOnInvalidSequence = true) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = when {
                e is IllegalStateException && e.message != null -> e.message
                else -> sourceMessage(e)
            }
        }
    }

    val body = MaterialTheme.typography.bodyLarge
    val bodyStyle = with(LocalDensity.current) {
        body.copy(lineHeight = 1.65.em, letterSpacing = body.letterSpacing.value.dp.toSp())
    }

    TranslationPage(source to "voice-att:$work:$id") {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.xs), verticalAlignment = Alignment.CenterVertically) {
                ParkBackButton(prefs, onClick = leave)
                ParkBarTitle(name)
                if (kind != "image") {
                    PageTranslationAction(prefs, translation, true) { translation = it }
                }
            }
            val image = bitmap
            val loadedCues = cues
            val loadedText = textBody
            when {
                error != null -> Box(Modifier.fillMaxSize().padding(ParkGap.page), contentAlignment = Alignment.Center) {
                    if (kind == "image" && error == "图片加载失败") {
                        ParkEmptyState(
                            icon = R.drawable.broken_image,
                            title = prefs.tr("图片加载失败"),
                            action = { TextButton(onClick = { attempt++ }) { Text(prefs.tr("重试")) } },
                        )
                    } else {
                        SourceReadFailure(source, error!!, prefs) { attempt++ }
                    }
                }
                image != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    ArticleBitmap(image, name, true, maxScale = 4f)
                }
                loadedCues != null -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(ParkGap.page),
                    verticalArrangement = Arrangement.spacedBy(ParkGap.m),
                ) {
                    items(loadedCues) { cue ->
                        SubtitleCueRow(cue, translating, prefs, bodyStyle)
                    }
                }
                loadedText != null -> {
                    val paragraphs = remember(loadedText) {
                        loadedText.split(Regex("\\r?\\n\\s*\\r?\\n")).filter { it.isNotBlank() }.ifEmpty { listOf(loadedText) }
                    }
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(ParkGap.page),
                        verticalArrangement = Arrangement.spacedBy(ParkGap.m),
                    ) {
                        items(paragraphs) { paragraph ->
                            RemoteText(paragraph.trim(), translating, prefs, bodyStyle, selectable = true)
                        }
                    }
                }
                else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        }
    }
}

@Composable
internal fun SubtitleCueRow(
    cue: VoiceCue,
    translating: Boolean,
    prefs: ReaderPreferences,
    bodyStyle: androidx.compose.ui.text.TextStyle,
) {
    Column {
        Text(
            text = videoTime(cue.startMs),
            style = MaterialTheme.typography.labelSmall.copy(
                fontFeatureSettings = "tnum",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        )
        Spacer(Modifier.height(2.dp))
        RemoteText(cue.text, translating, prefs, bodyStyle, selectable = true)
    }
}
