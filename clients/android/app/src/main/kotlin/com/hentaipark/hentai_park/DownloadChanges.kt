package com.hentaipark.hentai_park

import androidx.compose.runtime.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import uniffi.park_ffi.*

internal data class QueueBatch(
    val revision: Int,
    val jobs: Map<DownloadKey, DownloadSummary>,
    val games: List<JSONObject>?,
)

internal object DownloadChanges {
    var revision by mutableIntStateOf(0)
        private set
    val updates = MutableStateFlow<QueueBatch?>(null)

    fun notifyQueued() {
        revision++
        updates.value = null
    }
}

internal fun DownloadSummary.taskKey() = DownloadKey(source, workId)

// Owned by a single collector. Keep unchanged LibraryWork instances (and their
// chapter arrays) across status changes. A missed notification reconciles the
// task directory, not the unrelated favorite and history collections.
internal class DownloadDirectory(private val store: ProgressStore) {
    private val known = store.downloadSummaries().associateByTo(mutableMapOf()) { it.taskKey() }
    private var rows = store.libraryWorks()

    fun current() = rows

    fun update(batch: QueueBatch?): List<LibraryWork> {
        val next = batch?.jobs ?: store.downloadSummaries().associateBy { it.taskKey() }
        val keys = if (batch == null) known.keys + next.keys else next.keys
        val changed = mutableSetOf<DownloadKey>()
        val status = mutableMapOf<DownloadKey, Int?>()
        for (key in keys) {
            val old = known[key]
            val item = next[key]
            if (item == null || old == null || item.revision != old.revision ||
                item.deleting != old.deleting || (item.status == null) != (old.status == null)) {
                changed.add(key)
            } else if (item.status != old.status) {
                status[key] = item.status
            }
        }
        val loaded = if (changed.isEmpty()) mutableMapOf() else
            store.librarySelection(changed.map { DownloadTarget(it.source, it.work) })
                .associateByTo(mutableMapOf()) { DownloadKey(it.source, it.workId) }
        if (batch == null) known.clear()
        known.putAll(next)
        if (changed.isEmpty() && status.isEmpty()) return rows
        rows = buildList {
            for (row in rows) {
                val key = DownloadKey(row.source, row.workId)
                when (key) {
                    in changed -> loaded.remove(key)?.let { add(it) }
                    in status -> add(row.copy(downloadStatus = status[key]))
                    else -> add(row)
                }
            }
            addAll(loaded.values)
        }
        return rows
    }
}
