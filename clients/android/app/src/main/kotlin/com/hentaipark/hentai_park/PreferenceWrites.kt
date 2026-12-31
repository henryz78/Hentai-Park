package com.hentaipark.hentai_park

import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// Serialize edits on the UI scope. Only navigation and explicit form submissions
// need to wait for disk I/O. The rest of the controls keep their normal state.
internal class PreferenceWrites(private val scope: CoroutineScope) {
    private val queue = ArrayDeque<suspend () -> Unit>()
    private var afterSave: (() -> Unit)? = null
    var failure by mutableStateOf<Exception?>(null)
        private set
    val failed get() = failure != null
    var busy by mutableStateOf(false)
        private set

    fun leave(action: () -> Unit) {
        if (busy) afterSave = action else action()
    }

    fun dismissFailure() {
        if (!busy) {
            queue.clear()
            failure = null
        }
    }

    fun save(action: suspend () -> Unit) {
        if (failed) dismissFailure()
        queue.addLast(action)
        if (!busy) drain()
    }

    fun retry() {
        if (!busy && failed) drain()
    }

    private fun drain() {
        busy = true
        failure = null
        scope.launch {
            try {
                while (queue.isNotEmpty()) {
                    queue.first().invoke()
                    queue.removeFirst()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep the failed edit and subsequent taps in order for an explicit retry.
                failure = e
            } finally {
                busy = false
                val leave = afterSave
                afterSave = null
                if (!failed && queue.isEmpty()) leave?.invoke()
            }
        }
    }
}

@Composable
internal fun rememberPreferenceWrites(): PreferenceWrites {
    val scope = rememberCoroutineScope()
    return remember(scope) { PreferenceWrites(scope) }
}
