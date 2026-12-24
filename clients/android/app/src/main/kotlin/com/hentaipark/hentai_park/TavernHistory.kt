package com.hentaipark.hentai_park

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import uniffi.park_ffi.TavernEntry
import java.text.DateFormat
import java.util.Date

@Composable
internal fun ConversationSummary(prefs: ReaderPreferences, row: TavernEntry) {
    val time = remember(row.updatedMs, prefs.copy.locale()) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, java.util.Locale.forLanguageTag(prefs.copy.locale()))
            .format(Date(row.updatedMs))
    }
    Text(buildList {
        if (row.parentId != null) add(prefs.tr("分支会话"))
        add(time)
        add(prefs.tr("{count} 条消息", mapOf("count" to row.messageCount.toString())))
    }.joinToString(" · "), style = MaterialTheme.typography.labelMedium)
    val preview = row.preview.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
    Text((if (row.hasDraft) prefs.tr("草稿") + " · " else "") + preview.ifBlank { prefs.tr("还没有消息") },
        maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun ConversationPicker(
    prefs: ReaderPreferences, rows: List<TavernEntry>, dismiss: () -> Unit,
    open: (String) -> Unit, create: (() -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(prefs.tr(if (create == null) "会话历史" else "继续对话")) },
        text = {
            LazyColumn {
                items(rows, key = { it.id }) { row ->
                    ListItem(
                        headlineContent = { Text(row.title) },
                        supportingContent = { Column { ConversationSummary(prefs, row) } },
                        modifier = Modifier.clickable { dismiss(); open(row.id) },
                    )
                }
            }
        },
        confirmButton = {
            if (create != null) TextButton(onClick = { dismiss(); create() }) { Text(prefs.tr("新建会话")) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(prefs.tr("取消")) } },
    )
}
