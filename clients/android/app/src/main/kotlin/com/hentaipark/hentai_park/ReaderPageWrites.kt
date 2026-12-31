package com.hentaipark.hentai_park

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import uniffi.park_ffi.*
import java.util.IdentityHashMap

// Writes from a departing reader outlive its composition. A new chapter of the same
// book waits for them, but unrelated books and media players do not block each other.
internal object ReaderPageQueue {
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tails = mutableMapOf<Pair<String, String>, Job>()
    private class Owners(var readers: Int = 0, var retired: Boolean = false)
    private val owners = IdentityHashMap<ProgressStore, Owners>()

    @Synchronized fun acquire(store: ProgressStore) {
        owners.getOrPut(store) { Owners() }.readers++
    }

    @Synchronized fun release(store: ProgressStore) {
        val owner = owners.getValue(store)
        if (--owner.readers == 0) {
            owners.remove(store)
            if (owner.retired) store.close()
        }
    }

    @Synchronized fun retire(store: ProgressStore) {
        val owner = owners[store]
        if (owner == null) store.close() else owner.retired = true
    }

    fun finish(store: ProgressStore, pending: Deferred<Boolean>?, failed: () -> Unit) {
        if (pending == null) { release(store); return }
        io.launch {
            try {
                if (!pending.await()) failed()
            } finally {
                release(store)
            }
        }
    }

    @Synchronized fun pending(key: ChapterKey) = tails[key.source to key.workId]

    @Synchronized fun append(key: ChapterKey, write: () -> Boolean): Deferred<Boolean> {
        val book = key.source to key.workId
        val previous = tails[book]
        val result = io.async {
            previous?.join()
            try { write() } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { false }
        }
        tails[book] = result
        result.invokeOnCompletion {
            synchronized(this) { if (tails[book] === result) tails.remove(book) }
        }
        return result
    }
}

internal class ReaderPageWrites(
    private val store: ProgressStore,
    private val prefs: ReaderPreferences,
    private val key: ChapterKey,
    private val chapter: OfflineChapter,
    private val folder: FolderChapter?,
    private val scope: CoroutineScope,
    private val app: Context,
) {
    private data class Target(val position: Int, val count: Long, val cleanup: Boolean, val finished: Boolean)
    private val cleanupNotice = prefs.tr("进度已保存，清理失败，请在下载中重试")
    private val failureNotice = prefs.tr("阅读进度尚未保存")
    private var target: Target? = null
    private var debounce: Job? = null
    private var submitted: Pair<Target, Deferred<Boolean>>? = null
    private var navigating = false
    private var attempt = 0L
    private var disposed = false
    private var started = false
    private var saved = -1
    private var completed = false
    private var stamp = 0L
    var failed by mutableStateOf(false)
        private set
    var destination by mutableStateOf<(() -> Unit)?>(null)
        private set

    suspend fun awaitPrevious() { ReaderPageQueue.pending(key)?.join() }

    fun start(position: Int, updated: Long) {
        saved = position
        stamp = updated
        started = true
    }

    fun note(position: Int, count: Long, delayMs: Long, finished: Boolean = position.toLong() == count - 1) {
        if (disposed || !started || count <= 0) return
        debounce?.cancel()
        // Capture privacy and cleanup at the action, not when a delayed job runs.
        target = if (prefs.incognito) null else Target(position, count, prefs.deleteAfterRead, finished)
        if (target == null) return
        if (delayMs == 0L) flush() else debounce = scope.launch { delay(delayMs); flush() }
    }

    private fun submit(current: Target): Deferred<Boolean> {
        submitted?.let { (prior, pending) ->
            if (current == prior && !pending.isCompleted) return pending
        }
        val result = ReaderPageQueue.append(key) {
            if (saved != current.position || (current.finished && !completed && folder == null)) {
                val next = maxOf(stamp + 1, System.currentTimeMillis())
                if (folder != null) {
                    folder.savePosition(current.position)
                } else {
                    val turn = PageTurn(key, chapter.id, chapter.title, current.position.toLong(), current.count, next)
                    Request().use { request ->
                        val outcome = store.commitReaderPage(turn, current.finished, current.cleanup, request)
                        if (outcome.cleanupPending) notice(cleanupNotice)
                    }
                }
                saved = current.position
                completed = completed || current.finished
                stamp = next
            }
            true
        }
        submitted = current to result
        return result
    }

    private fun notice(text: String) {
        Handler(Looper.getMainLooper()).post { showParkToast(app, text) }
    }

    fun flush(after: (() -> Unit)? = null) {
        if (disposed || navigating) return
        debounce?.cancel()
        debounce = null
        val current = target ?: run { after?.invoke(); return }
        val pending = submit(current)
        navigating = after != null
        val request = ++attempt
        scope.launch {
            val ok = pending.await()
            if (disposed || request != attempt) return@launch
            navigating = false
            if (target !== current) {
                if (after != null) flush(after)
                return@launch
            }
            if (ok) {
                target = null
                failed = false
                destination = null
                after?.invoke()
            } else {
                destination = after
                failed = true
            }
        }
    }

    fun retry() {
        failed = false
        flush(destination)
    }

    fun stay() { failed = false; destination = null }

    fun discardAndContinue() {
        val next = destination ?: return
        target = null
        stay()
        next()
    }

    fun close() {
        disposed = true
        debounce?.cancel()
        val unsaved = target
        ReaderPageQueue.finish(store, unsaved?.let(::submit) ?: submitted?.second) {
            if (unsaved != null) notice(failureNotice)
        }
    }
}

@Composable
internal fun rememberPageWrites(
    store: ProgressStore, prefs: ReaderPreferences, key: ChapterKey,
    chapter: OfflineChapter, folder: FolderChapter? = null, pause: () -> Unit = {},
): ReaderPageWrites {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val writer = remember(store, key, folder) { ReaderPageWrites(store, prefs, key, chapter, folder, scope, app) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestPause by rememberUpdatedState(pause)
    val gate = LocalReaderExit.current
    DisposableEffect(writer) {
        ReaderPageQueue.acquire(store)
        onDispose { writer.close() }
    }
    DisposableEffect(writer, lifecycle, gate) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) { latestPause(); writer.flush() }
        }
        lifecycle.addObserver(observer)
        gate?.flush = writer::flush
        onDispose {
            lifecycle.removeObserver(observer)
            gate?.flush = null
        }
    }
    if (writer.failed) AlertDialog(
        onDismissRequest = writer::stay,
        title = { Text(prefs.tr("阅读进度尚未保存")) },
        confirmButton = { TextButton(onClick = writer::retry) { Text(prefs.tr("重试")) } },
        dismissButton = {
            if (writer.destination != null) {
                TextButton(onClick = writer::discardAndContinue) { Text(prefs.tr("不保存，继续")) }
            } else TextButton(onClick = writer::stay) { Text(prefs.tr("返回")) }
        },
    )
    return writer
}
