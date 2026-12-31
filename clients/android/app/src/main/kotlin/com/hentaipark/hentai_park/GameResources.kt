package com.hentaipark.hentai_park

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

private data class ResourceChoice(val edition: String, val channel: JSONObject)
private enum class LinkFieldKind { URL, CODE, PASSWORD }
private data class LinkField(val label: String, val value: String, val kind: LinkFieldKind)

// IO 调用可能在页面退出后才返回。明确交接所有权，避免晚到的临时文件或本机句柄泄漏。
internal suspend fun <T : AutoCloseable> receiveHandle(
    context: Context,
    create: (SourceService, Request) -> T,
    accept: (T) -> Unit,
) {
    var pending: T? = null
    try {
        sourceCall(context) { service, request -> pending = create(service, request) }
        accept(checkNotNull(pending))
        pending = null
    } finally {
        pending?.close()
    }
}

@Composable
private fun ResourceTag(text: String, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(ParkRadii.tiny),
        color = if (error) colors.errorContainer else colors.surfaceContainerHighest,
        contentColor = if (error) colors.onErrorContainer else colors.onSurfaceVariant,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = ParkGap.s, vertical = 4.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GameResources(
    store: ProgressStore,
    source: String,
    siteName: String,
    work: String,
    title: String,
    prefs: ReaderPreferences,
    site: JSONObject? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val copy = remember(site, prefs.copy.locale()) {
        CopyCatalog(prefs.copy.locale(), site?.optJSONObject("i18n")?.toString())
    }
    DisposableEffect(copy) { onDispose { copy.close() } }

    var offers by remember { mutableStateOf<GameOffers?>(null) }
    var rows by remember { mutableStateOf(emptyList<JSONObject>()) }
    var consent by remember { mutableStateOf<ResourceChoice?>(null) }
    var resolved by remember { mutableStateOf<Pair<ResourceChoice, GameLinks>?>(null) }
    var busyEdition by remember { mutableStateOf<String?>(null) }
    val editionErrors = remember(source, work) { mutableStateMapOf<String, Pair<ResourceChoice, String>>() }
    var loadError by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val queue by rememberGameQueue(store, reload, true)

    DisposableEffect(Unit) {
        onDispose {
            offers?.close()
            resolved?.second?.close()
        }
    }

    LaunchedEffect(source, work, reload) {
        loadError = null
        try {
            receiveHandle(context, { service, request -> service.gameOffers(source, work, request) }) {
                rows = JSONArray(it.entries()).objects()
                offers?.close()
                offers = it
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = sourceMessage(e)
        }
    }

    fun resolve(choice: ResourceChoice, reply: String?, rememberSite: Boolean = false) {
        val available = offers ?: return
        if (busyEdition != null) return
        consent = null
        editionErrors.remove(choice.edition)
        busyEdition = choice.edition
        scope.launch {
            try {
                if (rememberSite) prefs.rememberReplyPermission(source)
                receiveHandle(context, { _, request ->
                    available.resolve(choice.edition, choice.channel.getString("id"), reply, request)
                }) { resolved = choice to it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                editionErrors[choice.edition] = choice to sourceMessage(e)
            } finally {
                busyEdition = null
            }
        }
    }

    fun choose(choice: ResourceChoice) {
        val requiresReply = choice.channel.getBoolean("requiresReply")
        if (requiresReply && source !in prefs.replyWithoutAsking) consent = choice
        else resolve(choice, if (requiresReply) choice.channel.getString("replyText") else null)
    }

    fun refreshOffers() {
        editionErrors.clear()
        offers?.close()
        offers = null
        rows = emptyList()
        reload++
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ParkGap.m)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(prefs.tr("游戏资源"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            IconButton(enabled = busyEdition == null && (offers != null || loadError != null), onClick = ::refreshOffers) {
                Icon(painterResource(R.drawable.refresh_action), prefs.tr("刷新"))
            }
        }
        Text(
            prefs.tr("直链重试会从头下载；网盘账号与原站账号权限独立。"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (loadError != null) {
            SourceReadFailure(source, loadError!!, prefs, ::refreshOffers)
        } else if (offers == null) {
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (rows.isEmpty()) {
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(prefs.tr("暂无游戏资源"), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        if (queue?.isFailure == true) {
            Failure("下载记录恢复失败", prefs::tr) { reload++ }
        }

        for (edition in rows) key(edition.getString("id")) {
            val editionId = edition.getString("id")
            val editionBusy = busyEdition == editionId
            val editionError = editionErrors[editionId]
            val expired = edition.optBoolean("expired")

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(ParkRadii.medium),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(ParkGap.page),
                    verticalArrangement = Arrangement.spacedBy(ParkGap.s),
                ) {
                    val rawTitle = edition.optString("title")
                    val version = edition.optString("version")
                    val heading = listOf(rawTitle, version).filter(String::isNotBlank).joinToString(" · ").ifBlank {
                        prefs.copy.text("资源 {id}", mapOf("id" to editionId))
                    }
                    RemoteText(heading, prefs.autoTranslate, prefs, MaterialTheme.typography.titleMedium)

                    val platforms = edition.optJSONArray("platforms").strings()
                    val languages = edition.optJSONArray("languages").strings()
                    val size = edition.optString("size")
                    val testLabel = when (edition.optString("testStatus")) {
                        "tested" -> "原站标记已测试"
                        "untested" -> "未测试"
                        else -> "未提供测试状态"
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                        verticalArrangement = Arrangement.spacedBy(ParkGap.s),
                    ) {
                        for (tag in platforms + languages) {
                            if (tag.isNotBlank()) ResourceTag(tag)
                        }
                        if (size.isNotBlank()) ResourceTag(size)
                        ResourceTag(prefs.tr(testLabel))
                        if (expired) ResourceTag(prefs.tr("已失效"), error = true)
                    }

                    val notes = edition.optString("notes")
                    if (notes.isNotBlank()) {
                        Spacer(Modifier.height(ParkGap.xs))
                        RemoteText(notes, prefs.autoTranslate, prefs, MaterialTheme.typography.bodyMedium, selectable = true)
                    }

                    val channels = edition.optJSONArray("channels").objects()
                    for (channel in channels) {
                        if (channel.optBoolean("requiresReply")) {
                            val reply = channel.optString("replyText")
                            if (reply.isNotBlank()) {
                                Text(
                                    prefs.tr("点击后将发送回复：{text}", mapOf("text" to reply)),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    if (editionError != null) {
                        SourceReadFailure(source, editionError.second, prefs) { choose(editionError.first) }
                    }
                    if (editionBusy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }

                    for (channel in channels) {
                        val requiresReply = channel.optBoolean("requiresReply")
                        val actionLabel = prefs.tr(if (requiresReply) "回复解锁并获取链接" else "获取链接")
                        val rawLabel = channel.optString("label")
                        val localizedLabel = if (rawLabel.isNotBlank()) copy.text(rawLabel, emptyMap()) else ""
                        val channelSize = channel.optString("size")
                        val buttonText = listOf(actionLabel, localizedLabel, channelSize)
                            .filter(String::isNotBlank)
                            .joinToString(" · ")
                        ParkSecondaryButton(
                            enabled = !expired && busyEdition == null,
                            onClick = { choose(ResourceChoice(editionId, channel)) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(painterResource(R.drawable.open_external), null, Modifier.size(18.dp))
                            Spacer(Modifier.width(ParkGap.s))
                            Text(buttonText)
                        }
                        queue?.getOrNull()
                            ?.find { it.gameKey() == DownloadKey(source, work, editionId, channel.getString("id")) }
                            ?.let { GameDownloadEntry(it, store, prefs) }
                    }
                }
            }
        }
    }

    consent?.let { choice ->
        val reply = choice.channel.getString("replyText")
        var rememberSite by remember(choice) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { consent = null },
            title = { Text(prefs.tr("以你的账号发帖？")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                    Text(prefs.tr("{site}要求回复后才显示下载链接。继续会用你的账号在下面的帖子里公开回复。", mapOf("site" to siteName)))
                    Text(prefs.tr("帖子"), style = MaterialTheme.typography.labelLarge)
                    RemoteText(title, prefs.autoTranslate, prefs, MaterialTheme.typography.bodyMedium)
                    Text(prefs.tr("回复内容"), style = MaterialTheme.typography.labelLarge)
                    Text(reply, style = MaterialTheme.typography.bodyMedium)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(rememberSite, role = Role.Checkbox) { rememberSite = it },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(rememberSite, null)
                        Text(prefs.tr("这个站点不再询问"))
                    }
                }
            },
            confirmButton = {
                ParkButton(onClick = { resolve(choice, reply, rememberSite) }) { Text(prefs.tr("回复并获取链接")) }
            },
            dismissButton = {
                TextButton(onClick = { consent = null }) { Text(prefs.tr("取消")) }
            },
        )
    }

    resolved?.let { (choice, result) ->
        fun dismiss() {
            result.close()
            resolved = null
        }
        key(result) {
            GameLinkDialog(
                source = source,
                links = result,
                title = title,
                prefs = prefs,
                enqueue = {
                    // 写入成功即将已授权的临时句柄交给服务，Activity 退出不会取消已入队任务。
                    withContext(NonCancellable) {
                        val grant = withContext(Dispatchers.IO) {
                            result.enqueueDownload(store, downloadDirectory(context, prefs.downloadDirectory), title)
                        }
                        GameQueueGrants.handoff(DownloadKey(source, work, choice.edition, choice.channel.getString("id")), grant)
                        DownloadChanges.notifyQueued()
                    }
                },
                onConfirmed = {
                    dismiss()
                    choose(choice)
                },
                close = ::dismiss,
            )
        }
    }
}

@Composable
private fun GameLinkDialog(
    source: String,
    links: GameLinks,
    title: String,
    prefs: ReaderPreferences,
    enqueue: suspend () -> Unit,
    onConfirmed: () -> Unit,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val data = remember(links) { JSONObject(links.details()) }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf<Int?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var confirmationTicket by remember { mutableStateOf<PlaybackConfirmation?>(null) }

    DisposableEffect(confirmationTicket) {
        val ticket = confirmationTicket
        onDispose { ticket?.session?.close() }
    }

    LaunchedEffect(confirming) {
        if (!confirming) return@LaunchedEffect
        var acquired: PlaybackConfirmation? = null
        try {
            sourceCall(context) { service, request ->
                acquired = service.playbackConfirmation(source, request)
            }
            confirmationTicket = acquired
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorMsg = sourceMessage(e)
            confirming = false
        } finally {
            confirmationTicket = null
            acquired?.session?.close()
        }
    }

    fun open(address: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE))
            errorMsg = null
        } catch (_: Exception) {
            errorMsg = "无法打开链接，请复制后手动打开"
        }
    }

    fun copy(index: Int, value: String) {
        try {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            val clip = ClipData.newPlainText(prefs.tr("游戏资源"), value)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                clip.description.extras = android.os.PersistableBundle().apply {
                    putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            clipboard.setPrimaryClip(clip)
            copied = index
            errorMsg = null
        } catch (_: Exception) {
            errorMsg = "复制失败，请重试"
        }
    }

    val fields = remember(data, prefs) {
        buildList {
            val urls = data.optJSONArray("urls")
            for (i in 0 until (urls?.length() ?: 0)) {
                add(LinkField(prefs.copy.text("链接 {number}", mapOf("number" to (i + 1).toString())), urls!!.getString(i), LinkFieldKind.URL))
                val codes = data.optJSONArray("extractionCodes")
                val code = codes?.optString(i).orEmpty().ifEmpty { data.optString("extractionCode") }
                if (code.isNotEmpty()) add(LinkField(prefs.tr("提取码"), code, LinkFieldKind.CODE))
            }
            data.optString("archivePassword").takeIf(String::isNotEmpty)?.let { add(LinkField(prefs.tr("解压密码"), it, LinkFieldKind.PASSWORD)) }
        }
    }

    // 真实站点确认会话：完成后写回 Cookie 并自动重试解析链接
    if (confirming) {
        val ticket = confirmationTicket
        if (ticket != null) {
            val confirmUrl = data.optString("original").takeIf { it.isNotBlank() } ?: ticket.url
            ManualSitePage(
                address = confirmUrl,
                prefs = prefs,
                action = "完成",
                cancel = { confirming = false },
                finish = {
                    confirming = false
                    onConfirmed()
                },
                playback = ticket,
            )
            return
        }
    }

    AlertDialog(
        onDismissRequest = close,
        title = { Text(prefs.tr("游戏资源")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                RemoteText(title, prefs.autoTranslate, prefs, MaterialTheme.typography.titleMedium)
                Text(
                    prefs.tr("复制链接和密码后，可在电脑上下载。"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (data.optBoolean("confirmRequired")) {
                    Text(prefs.tr("请在站点页面中完成确认后继续"))
                    ParkSecondaryButton(enabled = !confirming, onClick = { confirming = true }) {
                        Text(prefs.tr("去确认"))
                    }
                }
                var urlIndex = 0
                fields.forEachIndexed { index, (label, value, kind) ->
                    if (kind == LinkFieldKind.URL) {
                        if (urlIndex > 0) HorizontalDivider(Modifier.padding(vertical = ParkGap.xs))
                        urlIndex++
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                        Column(Modifier.weight(1f)) {
                            Text(label, style = MaterialTheme.typography.labelLarge)
                            Spacer(Modifier.height(2.dp))
                            SelectionContainer { Text(value, style = MaterialTheme.typography.bodyMedium) }
                        }
                        IconButton(onClick = { copy(index, value) }) {
                            Icon(
                                painterResource(if (copied == index) R.drawable.check_action else R.drawable.copy_action),
                                prefs.tr(if (copied == index) "已复制" else "复制"),
                            )
                        }
                    }
                    if (!data.optBoolean("direct")) {
                        val next = fields.getOrNull(index + 1)
                        val openUrl = when {
                            kind == LinkFieldKind.URL && next?.kind != LinkFieldKind.CODE -> value
                            kind == LinkFieldKind.CODE -> fields[index - 1].value
                            else -> null
                        }
                        if (openUrl != null) {
                            TextButton(onClick = { open(openUrl) }) {
                                Icon(painterResource(R.drawable.open_external), null, Modifier.size(18.dp))
                                Spacer(Modifier.width(ParkGap.xs))
                                Text(prefs.tr("打开链接"))
                            }
                        }
                    }
                }
                errorMsg?.let {
                    Text(prefs.tr(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
                TextButton(onClick = close) { Text(prefs.tr("关闭")) }
                if (data.optBoolean("direct")) {
                    TextButton(enabled = !busy, onClick = {
                        busy = true
                        errorMsg = null
                        scope.launch {
                            try {
                                enqueue()
                                showParkToast(context, prefs.tr("已加入下载队列"))
                                close()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                errorMsg = "保存失败，请重试"
                            } finally {
                                busy = false
                            }
                        }
                    }) { Text(prefs.tr("直链下载")) }
                }
            }
        },
        confirmButton = {
            if (fields.isNotEmpty()) {
                ParkButton(onClick = {
                    copy(-1, buildString {
                        append(title)
                        for ((label, value, kind) in fields) {
                            if (kind != LinkFieldKind.CODE) append('\n')
                            append('\n').append(label).append(": ").append(value)
                        }
                    })
                }) {
                    Icon(
                        painterResource(if (copied == -1) R.drawable.check_action else R.drawable.copy_action),
                        null,
                        Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(ParkGap.xs))
                    Text(prefs.tr(if (copied == -1) "已复制" else "复制全部"))
                }
            }
        },
    )
}
