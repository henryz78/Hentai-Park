package com.hentaipark.hentai_park

import android.content.Context
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import uniffi.park_ffi.*

// 离页后的最后一个写入与下一次读取在同一队列中执行。
private val positionDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
internal class PositionWriter(val context: Context, val key: ChapterKey, val title: String, val privateMode: Boolean, val offlineBundle: ChapterKey? = null) {
    private val scope = CoroutineScope(positionDispatcher + SupervisorJob())
    private var store: ProgressStore? = null
    private var saved: Pair<Long, Long?>? = null
    private var stamp = 0L
    suspend fun resume(): Long = withContext(positionDispatcher) {
        val db = store ?: openLibrary(context)
        store = db
        val row = db.read(key)
        stamp = row?.positionUpdatedMs ?: 0
        saved = row?.let { it.positionSeconds to it.durationSeconds.takeIf { seconds -> seconds > 0 } }
        if (row != null && row.durationSeconds > 0 && row.positionSeconds >= row.durationSeconds) 0L
        else (row?.positionSeconds ?: 0L) * 1000L
    }
    fun save(seconds: Long, duration: Long?): Deferred<Boolean> = scope.async {
        if (privateMode || saved == (seconds to duration)) return@async true
        val db = store ?: return@async false
        val next = maxOf(System.currentTimeMillis(), stamp + 1)
        try {
            val position = MediaPosition(key, title, seconds, duration, next)
            Request().use { request ->
                try {
                    db.savePosition(position, request)
                } catch (missing: StorageException.MissingWork) {
                    val parent = offlineBundle ?: throw missing
                    db.saveBundlePosition(parent, position, request)
                }
            }
            saved = seconds to duration
            stamp = next
            true
        } catch (_: StorageException) { false }
    }
    fun close() { scope.launch { store?.close(); store = null; scope.cancel() } }
}
