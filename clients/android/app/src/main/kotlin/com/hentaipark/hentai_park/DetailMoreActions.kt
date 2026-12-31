package com.hentaipark.hentai_park

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import org.json.JSONObject

private val titleGroup = Regex("""[\[(【（{「『〔][^\[(【（{「『〔\])】）}」』〕]*[\])】）}」』〕]""")
private val wordSpace = Regex("""\s+""")

private fun titleQuery(title: String): String {
    var text = title
    repeat(4) { text = titleGroup.replace(text, " ") }
    return wordSpace.replace(text, " ").trim().ifEmpty { title.trim() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DetailMoreActions(source: String, id: String, item: JSONObject, prefs: ReaderPreferences,
    interactionLabel: String?, search: (String) -> Unit, migrate: (() -> Unit)? = null, article: Boolean = false) {
    val context = LocalContext.current
    val title = item.optString("title").ifBlank { id }
    val url = item.optString("url")
    val uri = webAddress(url)?.takeIf { !article || it.scheme == "https" }
    var menu by rememberSaveable(source,id) { mutableStateOf(false) }
    var interactions by rememberSaveable(source,id) { mutableStateOf(false) }
    fun notice(key: String) { Toast.makeText(context,prefs.tr(key),Toast.LENGTH_SHORT).show() }
    fun launch(intent: Intent) {
        try { context.startActivity(intent) }
        catch (_: ActivityNotFoundException) { notice("操作失败，请重试") }
        catch (_: SecurityException) { notice("操作失败，请重试") }
    }
    fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("",text))
        notice("已复制")
    }
    val icon: @Composable () -> Unit = { Icon(painterResource(R.drawable.more_action), prefs.tr("更多")) }
    if (article) IconButton(onClick = { menu = true }) { icon() }
    else DetailIconButton(onClick = { menu = true }, content = icon)
    if (interactions) SiteInteractionDialog(source,id,prefs,title) { interactions=false }
    if (menu) ModalBottomSheet(onDismissRequest={menu=false}, sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            @Composable fun action(label: String, description: String?=null, run: () -> Unit) {
                ListItem(headlineContent={ Text(label) },supportingContent=description?.let { { Text(it) } },
                    modifier=Modifier.clickable { menu=false;run() })
            }
            if (interactionLabel != null) action(interactionLabel) { interactions=true }
            if (uri!=null) action(prefs.tr(if (article) "打开原站" else "在浏览器中打开")) { launch(Intent(Intent.ACTION_VIEW,uri)) }
            if (uri != null) action(prefs.tr("分享链接")) {
                val send=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,"$title\n$url")
                launch(Intent.createChooser(send,null))
            }
            item.optString("workCode").takeIf { it.isNotBlank() && it != id }?.let { code ->
                action(prefs.tr("复制编号  {id}",mapOf("id" to code))) { copy(code) }
            }
            action(prefs.tr("复制标题")) { copy(title) }
            action(prefs.tr("复制编号  {id}",mapOf("id" to id))) { copy(id) }
            action(prefs.tr("在所有站点搜索标题")) { search(titleQuery(title)) }
            if (migrate != null) action(prefs.tr("迁移到其他站点"),prefs.tr("保留分类与已读进度"),migrate)
            DetailBlockActions(prefs, source, id, item) { menu = false }
        }
    }
}

@Composable
internal fun DetailIconButton(enabled: Boolean = true, onClick: () -> Unit, content: @Composable () -> Unit) {
    FilledTonalIconButton(
        onClick = onClick, modifier = Modifier.size(48.dp), enabled = enabled, shape = MaterialTheme.shapes.small,
        colors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = MaterialTheme.colorScheme.controlFill,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        content = content,
    )
}
