package com.hentaipark.hentai_park

import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.*
import uniffi.park_ffi.*

private const val MAX_BACKUP_BYTES = 128L * 1024 * 1024

private suspend fun stageBackup(context: Context, uri: Uri, file: File) {
    requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
        file.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            var remaining = MAX_BACKUP_BYTES
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining + 1).toInt())
                if (count < 0) break
                require(count <= remaining)
                output.write(buffer, 0, count)
                remaining -= count
            }
        }
    }
}

private data class PendingRestore(val name: String, val preview: BackupPreview)

@Composable
private fun RestoreSummary(prefs: ReaderPreferences, pending: PendingRestore) {
    val sections = remember(pending) { pending.preview.sections() }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SelectionContainer { Text(pending.name) }
        if (sections.credentials) {
            Text(prefs.tr("可能替换对应站点的登录与确认状态。"), color = MaterialTheme.colorScheme.error)
        }
        if (sections.settings || sections.sources) {
            Text(prefs.tr("可能覆盖本机设置"), style = MaterialTheme.typography.titleSmall)
            if (sections.settings) Text("• " + prefs.tr("应用设置"))
            if (sections.sources) Text("• " + prefs.tr("站点列表与站点设置"))
        }
        val merge = listOfNotNull(
            "书库".takeIf { sections.library },
            "书签与标注".takeIf { sections.notes },
            "订阅".takeIf { sections.subscriptions },
            "酒馆".takeIf { sections.tavern }
        )
        if (merge.isNotEmpty()) {
            Text(prefs.tr("将与本机数据合并"), style = MaterialTheme.typography.titleSmall)
            merge.forEach { Text("• " + prefs.tr(it)) }
        }
    }
}

private data class BackupRow(val file: File, val modified: Long, val bytes: Long, val protection: Int?)

// Only recognize known envelope modes. Unrecognized and legacy backups remain restorable.
private fun File.backupProtection(): Int? = runCatching {
    java.io.DataInputStream(inputStream()).use { input ->
        val header = ByteArray(10)
        input.readFully(header)
        if (String(header, 0, 8, Charsets.US_ASCII) == "HPENC001" && header[9].toInt() == 1)
            header[8].toInt() else null
    }
}.getOrNull()

internal fun backupDirectory(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, "backups")
internal fun backupTimestamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())

@Composable
internal fun StoragePathRow(prefs: ReaderPreferences, label: String, path: String) {
    val context = LocalContext.current
    ListItem(
        colors = ListItemDefaults.colors(containerColor = settingsGroupColor()),
        headlineContent = { Text(prefs.tr(label)) },
        supportingContent = {
            SelectionContainer {
                Text(path, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        },
        trailingContent = {
            TextButton(onClick = {
                context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("", path))
            }) { Text(prefs.tr("复制")) }
        }
    )
}

@Composable
private fun BackupOption(title: String, selected: Boolean, enabled: Boolean = true, subtitle: String? = null, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=if(subtitle==null) 56.dp else 64.dp)
        .toggleable(value=selected,enabled=enabled,role=Role.Checkbox,onValueChange=change)
        .padding(horizontal=16.dp,vertical=8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if(subtitle!=null) Text(subtitle,style=MaterialTheme.typography.bodyMedium,
                color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Checkbox(selected,null,enabled=enabled)
    }
}

@Composable
private fun BackupPassword(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, modifier = Modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
}

@Composable
private fun BackupScopeDialog(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit,
                              buttons: @Composable FlowRowScope.() -> Unit) {
    Dialog(onDismissRequest=dismiss,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        val insetScale = (1f - (LocalDensity.current.fontScale - 1f).coerceIn(0f, 0.8f) / 1.6f)
        BoxWithConstraints(Modifier.fillMaxWidth().imePadding().padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center) {
            val shortWindow = maxHeight < 300.dp || (maxHeight < 420.dp && LocalDensity.current.fontScale > 1.3f)
            Surface(Modifier.width(maxWidth.coerceAtMost(560.dp)),shape=MaterialTheme.shapes.extraLarge,
                color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                val frame = if (shortWindow) Modifier.verticalScroll(rememberScrollState()) else Modifier
                Column(frame.padding(vertical = 24.dp * insetScale)) {
                    Text(title, Modifier.padding(horizontal = 24.dp * insetScale), style = MaterialTheme.typography.titleLarge,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Serif)
                    Spacer(Modifier.height(16.dp))
                    val body = if (shortWindow) Modifier else Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                    Column(body.padding(horizontal = 8.dp * insetScale), content = content)
                    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp * insetScale, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), content = buttons)
                }
            }
        }
    }
}

@Composable
internal fun Backups(store: ProgressStore, prefs: ReaderPreferences, restored: () -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val dir = remember(context) { backupDirectory(context) }
    val scope = rememberCoroutineScope()
    var choose by rememberSaveable { mutableStateOf(false) }
    var library by rememberSaveable { mutableStateOf(true) }
    var settings by rememberSaveable { mutableStateOf(true) }
    var sources by rememberSaveable { mutableStateOf(true) }
    var credentials by rememberSaveable { mutableStateOf(false) }
    // 口令仅在当前对话框和活动请求中使用，不写入恢复状态。
    var encrypted by remember { mutableStateOf(true) }
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    fun closeExport() { choose=false; password=""; confirmation="" }
    var active by remember { mutableStateOf<Request?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val saver=rememberDocumentSaver { saved -> if(saved!=null) error=if(saved) "已保存" else "保存失败，请重试" }
    var restoreFile by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteFile by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var external by rememberSaveable { mutableStateOf<String?>(null) }
    val externalInfo by produceState<Pair<String,Long?>?>(null, external) {
        value = null
        val uri = external?.let(Uri::parse) ?: return@produceState
        value = withContext(Dispatchers.IO) {
            val columns = arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE)
            try {
                context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)?.let { it to if (cursor.isNull(1)) null else cursor.getLong(1) }
                    else null
                }
            } catch (_: Exception) { null }
        }
    }
    var pending by remember { mutableStateOf<PendingRestore?>(null) }
    var complete by remember { mutableStateOf(false) }
    var missing by remember { mutableStateOf(emptyList<RestoredSource>()) }
    var reviewing by remember { mutableStateOf(false) }
    val pick=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> external=uri?.toString() }
    var revision by remember { mutableIntStateOf(0) }
    var files by remember { mutableStateOf(emptyList<BackupRow>()) }
    LaunchedEffect(revision,dir,prefs.backupRevision) {
        files = withContext(Dispatchers.IO) {
            if (!dir.exists()) emptyList() else dir.listFiles { f -> f.isFile && f.extension == "parkbak" }
                ?.map { BackupRow(it, it.lastModified(), it.length(), it.backupProtection()) }
                ?.sortedByDescending { it.modified } ?: emptyList<BackupRow>().also { error = "加载失败" }
        }
    }
    val embedded = LocalEmbeddedSettingsPane.current
    DisposableEffect(Unit) { onDispose { active?.cancel(); pending?.preview?.close() } }
    BackHandler(enabled = !embedded) { back() }
    val messages = remember { SnackbarHostState() }
    LaunchedEffect(error) {
        error?.let { key ->
            messages.showSnackbar(prefs.tr(key), withDismissAction = true, duration = SnackbarDuration.Long)
            error = null
        }
    }
    SettingsLayout(prefs, prefs.tr("备份与恢复"), back, notices = messages) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = ParkGap.page, vertical = ParkGap.s),
            verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
            item { Column(verticalArrangement = Arrangement.spacedBy(ParkGap.m)) {
            FlowRow( horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ParkTool(prefs.tr("创建备份"), R.drawable.add_action, active == null) {
                    credentials = false
                    encrypted = true
                    choose = true
                }
                ParkTool(prefs.tr("选择备份文件"), R.drawable.folder_action, active == null) {
                    pick.launch(arrayOf("*/*"))
                }
            }
            Text(prefs.tr("换机时，请创建备份并在新设备上用备份密码恢复。"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (active!=null) LinearProgressIndicator(Modifier.fillMaxWidth())
            val intervals=mapOf(0 to "关",12 to "每 12 小时",24 to "每天",72 to "每 3 天",168 to "每周")
            SettingsGroup(footer = prefs.tr("新自动备份使用本机密钥加密，仅可在本机恢复。")) {
            SettingChoice(prefs.tr("自动备份"), prefs.backupHours, intervals.mapValues { prefs.tr(it.value) }, enabled = true) {
                scope.launch { if(runCatching { prefs.backupInterval(it) }.isFailure) error="保存失败，请重试" }
            }
            SettingsDivider()
            SettingChoice(prefs.tr("保留份数"), prefs.backupKeep, listOf(1,2,3,5,10).associateWith { it.toString() }, enabled = true) {
                scope.launch { if(runCatching { prefs.backupRetention(it) }.isFailure) error="保存失败，请重试" }
            }
            }
            if(prefs.backupFailed) Text(prefs.tr("导出失败，请重试"), Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.error)
            SettingsGroup { StoragePathRow(prefs,"备份目录",dir.absolutePath) }
            } }
            items(files, key = { it.file.name }) { (file, modified, bytes, protection) ->
                var menu by remember { mutableStateOf(false) }
                ListItem(modifier=Modifier.clickable(enabled=active==null && !deleting){restoreFile=file.name},headlineContent={
                    Text(java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
                        .format(Date(modified)) + " · " + android.text.format.Formatter.formatShortFileSize(context, bytes))
                }, supportingContent = {
                    Column {
                        Text(prefs.tr(when (protection) {
                            2 -> "仅限本机恢复"
                            1 -> "可换机恢复，需备份密码"
                            else -> "未识别备份类型"
                        }))
                        Text(file.name, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.MiddleEllipsis)
                    }
                }, trailingContent={
                    Box {
                        IconButton(enabled=active==null && !deleting,onClick={menu=true}) {
                            Icon(painterResource(R.drawable.more_action), prefs.tr("更多") + " · " + file.name)
                        }
                        DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                            DropdownMenuItem(text={Text(prefs.tr("复制"))},onClick={
                                menu=false
                                context.getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText("", file.name))
                            })
                            DropdownMenuItem(text={Text(prefs.tr("保存"))},onClick={
                                menu=false
                                scope.launch {
                                    try {
                                        val uri=withContext(Dispatchers.IO) { ExportFileProvider.grant(context,file) }
                                        saver(uri,file.name,"application/octet-stream")
                                    } catch(e:CancellationException) { throw e }
                                    catch (_:Exception) { error="操作失败，请重试" }
                                }
                            })
                            DropdownMenuItem(text={Text(prefs.tr("分享"))},onClick={
                                menu=false
                                scope.launch {
                                    try {
                                        val uri=withContext(Dispatchers.IO) { ExportFileProvider.grant(context,file) }
                                        val send=Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM,uri)
                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        context.startActivity(Intent.createChooser(send,prefs.tr("分享")))
                                    } catch(e:CancellationException) { throw e }
                                    catch (_:Exception) { error="操作失败，请重试" }
                                }
                            })
                            DropdownMenuItem(text={Text(prefs.tr("删除"))},onClick={menu=false;deleteFile=file.name})
                        }
                    }
                })
            }
        }
    }
    if (choose) BackupScopeDialog(prefs.tr("备份内容"),::closeExport,content={
            BackupOption(prefs.tr("书库"),library,subtitle=prefs.tr("收藏、分类、阅读进度、历史、书签与标注、订阅和酒馆")) { library=it }
            BackupOption(prefs.tr("应用设置"),settings) { settings=it }
            BackupOption(prefs.tr("站点列表与站点设置"),sources) { sources=it; if (!it) credentials=false }
            BackupOption(prefs.tr("站点登录与确认状态"),sources && credentials,sources) {
                credentials=it
                if (it) encrypted=true
            }
            if (sources && credentials) Text(prefs.tr("包括 Cookie、令牌、私有数据和敏感请求头。部分站点可能需要重新验证。"))
            BackupOption(prefs.tr("密码加密"),encrypted,!(sources && credentials)) { encrypted=it }
            if (encrypted) {
                Text(prefs.tr("请妥善保管密码，遗失后无法恢复备份。"))
                BackupPassword(prefs.tr("备份密码"),password) { password=it }
                BackupPassword(prefs.tr("确认备份密码"),confirmation) { confirmation=it }
                if (confirmation.isNotEmpty() && password!=confirmation)
                    Text(prefs.tr("两次输入的密码不一致"),color=MaterialTheme.colorScheme.error)
            } else Text(prefs.tr("未加密的备份可被他人直接读取。"),color=MaterialTheme.colorScheme.error)
    },buttons={
        TextButton(onClick=::closeExport,contentPadding=PaddingValues(horizontal=11.5.dp,vertical=4.dp)) {Text(prefs.tr("取消"))}
        val createLabel=prefs.tr("创建备份")
        ParkButton(modifier=Modifier.semantics { contentDescription=createLabel },contentPadding=PaddingValues(horizontal=16.dp,vertical=4.dp),enabled=(library || settings || sources) &&
            (!encrypted || (password.isNotEmpty() && password==confirmation)),onClick={
        val secret = password.takeIf { encrypted }
        closeExport()
        error=null
        val selected=if(sources && credentials) BackupScope.WITH_CREDENTIALS else BackupScope.MANUAL
        val call=Request()
        active=call
        scope.launch {
            try {
                val name=withContext(Dispatchers.IO) { store.createBackup(dir.path,backupTimestamp(),selected,library,settings,sources,secret,call) }
                // 备份默认只留在应用私有目录，Android 11 起用户无法通过文件管理器访问；
                // 创建后立即交给系统保存对话框，取消不影响应用内已有的这份。
                revision++
                try {
                    val uri=withContext(Dispatchers.IO) { ExportFileProvider.grant(context,File(dir,name)) }
                    saver(uri,name,"application/octet-stream")
                } catch(e:CancellationException) { throw e }
                catch(_:Exception) { error="操作失败，请重试" }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_:Exception) { error="导出失败，请重试" }
            finally { call.close();active=null }
        }
    }) {Text(prefs.tr("创建"))}})
    deleteFile?.let { name ->
        AlertDialog(
            onDismissRequest={ if (!deleting) deleteFile=null },
            title={ Text(prefs.tr("删除备份？")) },
            text={ Text(name) },
            dismissButton={TextButton(enabled=!deleting,onClick={deleteFile=null}){Text(prefs.tr("取消"))}},
            confirmButton={TextButton(enabled=!deleting,onClick={
                deleting=true
                error=null
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val file=File(dir,name)
                            require(file.canonicalFile==File(dir.canonicalFile,name) && file.name==name && file.extension=="parkbak")
                            check(file.isFile && file.delete())
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_:Exception) { error="删除失败，请重试" }
                    finally { deleting=false;deleteFile=null;revision++ }
                }
            }){Text(prefs.tr("删除"),color=MaterialTheme.colorScheme.error)}}
        )
    }
    if (restoreFile!=null || external!=null) {
        val local = files.firstOrNull { it.file.name == restoreFile }
        val mode = local?.protection
        val size = local?.bytes ?: externalInfo?.second
        val label = restoreFile ?: externalInfo?.first ?: external?.let { Uri.parse(it).lastPathSegment?.substringAfterLast('/') }
        var previewError by remember(restoreFile, external) { mutableStateOf<String?>(null) }
        val busy = active != null
        fun dismiss() { restoreFile = null; external = null; password = "" }
        fun cancelPreview() { active?.cancel(); dismiss() }
        AlertDialog(onDismissRequest = ::cancelPreview, title = { Text(prefs.tr("备份文件")) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                label?.let { SelectionContainer { Text(it) } }
                size?.takeIf { it >= 0 }?.let {
                    Text(android.text.format.Formatter.formatFileSize(context,it) + " / 128 MiB",
                        color=if(it>MAX_BACKUP_BYTES) MaterialTheme.colorScheme.error else LocalContentColor.current)
                }
                Text(prefs.tr("预览不会更改本机数据。"))
                when {
                    busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    (size ?: 0) > MAX_BACKUP_BYTES -> Text(prefs.tr("不是有效的备份文件"), color = MaterialTheme.colorScheme.error)
                    mode == 2 -> Text(prefs.tr("仅限本机恢复"))
                    else -> BackupPassword(prefs.tr(if (mode == 1) "需要备份密码" else "备份密码（本机或未加密备份留空）"), password) {
                        password = it
                        previewError = null
                    }
                }
                previewError?.let {
                    Text(prefs.tr(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
                }
            }
        }, confirmButton = { TextButton(enabled = !busy && (size ?: 0) <= MAX_BACKUP_BYTES && (mode != 1 || password.isNotEmpty()), onClick = {
            if (active != null) return@TextButton
            val secret = password.takeIf { mode != 2 && it.isNotEmpty() }
            val name = restoreFile
            val uri = external?.let(Uri::parse)
            val call = Request()
            active = call
            previewError = null
            password = ""
            scope.launch {
                var decoded: BackupPreview? = null
                try {
                    withContext(Dispatchers.IO) {
                        var temporary: File? = null
                        try {
                            val input = if (uri != null) {
                                File.createTempFile("restore-", ".parkbak", context.cacheDir).also { f ->
                                    temporary = f
                                    stageBackup(context, uri, f)
                                }
                            } else File(dir, requireNotNull(name)).canonicalFile.also { require(it.parentFile == dir.canonicalFile) }
                            decoded = store.previewBackup(input.path, secret, call)
                        } finally { temporary?.delete() }
                    }
                    if (restoreFile != null || external != null) {
                        pending = PendingRestore(label ?: prefs.tr("备份文件"), checkNotNull(decoded))
                        decoded = null
                        dismiss()
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: StorageException.InvalidBackup) { previewError = "密码或本机密钥不匹配，或备份文件无效。" }
                catch (_: Exception) { previewError = "无法预览备份，请重试" }
                finally { decoded?.close(); call.close(); active = null }
            }
        }) { Text(prefs.tr("预览")) } }, dismissButton = { TextButton(onClick = ::cancelPreview) { Text(prefs.tr("取消")) } })
    }
    pending?.let { selected ->
        fun decline() {
            if (pending === selected) {
                pending = null
                selected.preview.close()
            }
        }
        AlertDialog(onDismissRequest = ::decline, title = { Text(prefs.tr("恢复备份？")) },
            text = { RestoreSummary(prefs, selected) },
            dismissButton = { TextButton(onClick = ::decline) { Text(prefs.tr("取消")) } },
            confirmButton = { TextButton(onClick = {
                if (pending !== selected || active != null) return@TextButton
                pending = null
                error = null
                val call = Request()
                active = call
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        missing = withContext(Dispatchers.IO) {
                            val script = context.assets.open("park_polyfills.js").bufferedReader().use { it.readText() }
                            scheduleRecovery(context, 30_000)
                            store.restorePreview(selected.preview, script, AndroidRecoveryBrowser, call)
                        }
                        complete = true
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: StorageException.InvalidBackup) { error = "不是有效的备份文件" }
                    catch (_: Exception) { error = "恢复失败，请重试" }
                    finally { selected.preview.close(); call.close(); active = null }
                }
            }) { Text(prefs.tr("恢复")) } })
    }
    fun finishRestore() {
        complete=false
        if (missing.isEmpty()) restored() else reviewing=true
    }
    if (complete) AlertDialog(onDismissRequest=::finishRestore,title={Text(prefs.tr("恢复完成"))},
        confirmButton={TextButton(onClick=::finishRestore){Text(prefs.tr("确定"))}})
    if (reviewing && missing.isNotEmpty()) {
        val site=missing.first()
        key(site.key) {
            RestoredSourceReview(site,prefs) {
                missing=missing.drop(1)
                if(missing.isEmpty()) { reviewing=false;restored() }
            }
        }
    }
}

@Composable
private fun RestoredSourceReview(site: RestoredSource, prefs: ReaderPreferences, next: () -> Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var offer by remember { mutableStateOf<PluginOffer?>(null) }
    DisposableEffect(offer) { val snapshot=offer; onDispose { snapshot?.close() } }
    fun request(action: suspend () -> Unit) {
        if(busy) return
        busy=true;error=null
        scope.launch {
            try { action() }
            catch(e: CancellationException) { throw e }
            catch(_: Exception) { error="站点加载失败，请重试" }
            finally { busy=false }
        }
    }
    val proposal=offer
    if(proposal!=null) {
        PluginReview(prefs,proposal,busy,error,next) {
            request {
                sourceCall(context){s,r->s.applyPluginChange(context, proposal, r)}
                prefs.displayOrder.clear()
                next()
            }
        }
    } else {
        AlertDialog(onDismissRequest={if(!busy)next()},title={Text(site.key)},
            text={Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(prefs.tr("未安装站点的设置已保留，安装后自动恢复"))
                Text(site.url)
                if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(prefs.tr(it)) }
            }},
            dismissButton={TextButton(onClick=next,enabled=!busy){Text(prefs.tr("跳过"))}},
            confirmButton={ParkButton(enabled=!busy,onClick={
                request {
                    val version=context.packageManager.getPackageInfo(context.packageName,0).versionName.orEmpty()
                    val candidate=sourceCall(context){s,r->s.previewPluginUrl(site.url,null,version,r)}
                    try {
                        val info=org.json.JSONObject(candidate.description())
                        require(info.optJSONObject("manifest")?.optString("key")==site.key && info.optJSONObject("existing")==null)
                        offer=candidate
                    } finally { if(offer!==candidate) candidate.close() }
                }
            }){Text(prefs.tr("安装"))}})
    }
}
