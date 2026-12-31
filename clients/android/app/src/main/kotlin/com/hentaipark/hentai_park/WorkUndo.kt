package com.hentaipark.hentai_park

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.FavoriteUndo
import uniffi.park_ffi.ProgressStore

internal val LocalWorkUndo = staticCompositionLocalOf<WorkUndo> { error("Missing WorkUndoHost") }

@Composable
internal fun workUndoRevision(): Int = LocalWorkUndo.current.revision

@Composable
internal fun WorkUndoHost(store: ProgressStore, prefs: ReaderPreferences, locked: Boolean, content: @Composable () -> Unit) {
    val undo = key(store, prefs, prefs.incognito, locked) {
        // Remove queued actions as well as the visible one when leaving a privacy context.
        val scope = rememberCoroutineScope()
        remember { WorkUndo(store, prefs, scope) }
    }
    CompositionLocalProvider(LocalWorkUndo provides undo) {
        Box(Modifier.fillMaxSize()) {
            content()
            if (!locked) key(undo) { WorkNotices(undo) }
        }
    }
}

@Composable
private fun BoxScope.WorkNotices(undo: WorkUndo) {
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val current = undo.notices.currentSnackbarData
    val manager = LocalAccessibilityManager.current
    val paused = hovered || focused
    SideEffect { undo.held = if (paused) current?.visuals else null }
    // Stock SnackbarHost still times ordinary notices. For undo, count only
    // visible time and honour accessibility settings on every new group.
    LaunchedEffect(current, current?.visuals?.message, paused, manager) {
        if (current == null || paused || current.visuals.actionLabel == null) return@LaunchedEffect
        delay(manager?.calculateRecommendedTimeoutMillis(10_000L, containsIcons = true,
            containsText = true, containsControls = true) ?: 10_000L)
        current.dismiss()
    }
    SnackbarHost(undo.notices, Modifier.align(Alignment.BottomCenter).imePadding()
        .navigationBarsPadding().padding(bottom = undo.bottomClearance)
        .widthIn(max = 560.dp).padding(horizontal = 16.dp, vertical = 12.dp)
        .onFocusChanged { focused = it.hasFocus }.focusGroup().hoverable(interactions)) { data ->
        Snackbar(snackbarData = data, actionOnNewLine = data.visuals.actionLabel != null &&
            (LocalDensity.current.fontScale > 1.15f || data.visuals.actionLabel.orEmpty().length > 10))
    }
}

/** 操作菜单关闭后依次展示可撤销的本地修改，不写入系统状态。 */
internal class WorkUndo(
    private val store: ProgressStore,
    private val prefs: ReaderPreferences,
    private val scope: CoroutineScope,
) {
    val notices = SnackbarHostState()
    var bottomClearance by mutableStateOf(0.dp)
    var revision by mutableIntStateOf(0)
        private set

    fun notice(message: String, translated: Boolean = false, duration: SnackbarDuration = SnackbarDuration.Short) {
        scope.launch {
            notices.showSnackbar(if (translated) message else prefs.tr(message), duration = duration)
        }
    }

    var held: SnackbarVisuals? = null
    private class Change(
        val key: Triple<String, String, String>,
        val name: String,
        val restore: suspend () -> Boolean,
        val added: Boolean?,
        val hadRule: Boolean,
    ) {
        var busy by mutableStateOf(false)
    }

    private inner class Offer(val kind: String, first: Change, var updated: Long) : SnackbarVisuals {
        var changes by mutableStateOf(listOf(first))
        lateinit var job: Job
        override val duration = SnackbarDuration.Indefinite
        override val withDismissAction = true
        override val message: String get() {
            val single = changes.singleOrNull()
            if (single != null) return prefs.tr(kind) + if (single.name.isBlank()) "" else " · " + single.name.take(90)
            val summary = when (kind) {
                "已屏蔽作品" -> "已屏蔽 {count} 部作品"
                "已屏蔽作者" -> "已屏蔽 {count} 位作者"
                "已收藏" -> "已收藏 {count} 项"
                else -> "已取消收藏 {count} 项"
            }
            return prefs.copy.text(summary, mapOf("count" to changes.size.toString()))
        }
        override val actionLabel: String get() = if (changes.size == 1) prefs.tr("撤销")
            else prefs.copy.text("撤销这 {count} 项", mapOf("count" to changes.size.toString()))
    }

    private val pending = mutableListOf<Offer>()

    private var recent by mutableStateOf(emptyList<Change>())
    val hasRecentChanges: Boolean get() = recent.isNotEmpty() && !prefs.incognito

    val recentTitle: String get() = if (recent.any { it.added == null }) "近期收藏与屏蔽操作" else "最近的收藏操作"

    fun forgetRule(field: String, identity: String) {
        fun matches(change: Change) = change.key.first == field && change.key.third == identity
        recent = recent.filterNot(::matches)
        pending.firstNotNullOfOrNull { it.changes.find(::matches) }?.let(::removePending)
    }

    private fun removePending(change: Change) {
        val group = pending.firstOrNull { change in it.changes } ?: return
        if (group.changes.size == 1) {
            pending.remove(group)
            group.job.cancel()
        } else group.changes = group.changes - change
    }

    // A conflict expires only this command. A failed write stays available for retry.
    private suspend fun restoreChange(change: Change): Boolean? {
        if (change.busy) return null
        change.busy = true
        try {
            val restored = change.restore()
            recent = recent - change
            removePending(change)
            return restored
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        } finally {
            change.busy = false
        }
    }

    @Composable
    fun RecentChangesSheet(dismiss: () -> Unit) {
        if (!hasRecentChanges) {
            LaunchedEffect(Unit) { dismiss() }
            return
        }
        var feedback by remember { mutableStateOf("") }
        AdaptiveSheet(dismiss, prefs) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                Text(prefs.tr(recentTitle), Modifier.semantics { heading() }.padding(vertical = 8.dp),
                    style = MaterialTheme.typography.titleLarge)
                if (feedback.isNotEmpty()) Text(feedback,
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(vertical = 8.dp))
                for (change in recent) key(change) {
                    val command = when (change.key.first) {
                        "blockedWorks" -> if (change.hadRule) "恢复作品「{title}」之前的屏蔽规则" else "撤销屏蔽作品「{title}」"
                        "blockedAuthors" -> if (change.hadRule) "恢复作者「{title}」之前的屏蔽规则" else "撤销屏蔽作者「{title}」"
                        else -> if (change.added == true) "撤销收藏「{title}」" else "将「{title}」恢复到收藏"
                    }
                    val label = prefs.copy.text(command, mapOf("title" to change.name.ifBlank { change.key.third }))
                    TextButton(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        enabled = !change.busy,
                        onClick = {
                            if (!hasRecentChanges || change !in recent || change.busy) return@TextButton
                            scope.launch {
                                val result = restoreChange(change)
                                revision++
                                val message = when (result) {
                                    true -> "已恢复"
                                    false -> "内容已更改，无法撤销"
                                    null -> "操作失败，请重试"
                                }
                                if (hasRecentChanges) feedback = prefs.tr(message) else notice(message)
                            }
                        },
                    ) { Text("$label · \u2068${change.key.second}\u2069", Modifier.fillMaxWidth()) }
                }
                TextButton(onClick = dismiss, modifier = Modifier.align(Alignment.End)) { Text(prefs.tr("关闭")) }
            }
        }
    }

    private fun offer(key: Triple<String, String, String>, message: String, name: String,
                      added: Boolean? = null, hadRule: Boolean = false, restore: suspend () -> Boolean) {
        val next = Change(key, name, restore, added, hadRule)
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = pending.firstNotNullOfOrNull { group -> group.changes.find { it.key == key } }
        if (previous != null) removePending(previous)
        if (!prefs.incognito) {
            var favorites = 0
            var blocks = 0
            val items = listOf(next) + recent.filterNot { it.key == key }
            recent = items.filter { if (it.added == null) ++blocks <= 8 else ++favorites <= 8 }
        }
        // Only group actions with the same operation and direction. Each rule
        // is checked against the latest settings while holding the edit lock.
        val last = pending.lastOrNull()
        if (previous == null && last != null && last !== held &&
            last.kind == message && last.changes.size < 8 && now - last.updated <= 3_500L) {
            last.changes = last.changes + next
            last.updated = now
            return
        }
        val group = Offer(message, next, now)
        group.job = scope.launch(start = CoroutineStart.LAZY) {
            val result = try { notices.showSnackbar(group) } finally { pending.remove(group) }
            if (result != SnackbarResult.ActionPerformed) return@launch
            var failures = 0
            var conflict = false
            for (change in group.changes) {
                ensureActive()
                val result = restoreChange(change)
                if (result != true) failures++
                if (result == false) conflict = true
            }
            if (failures < group.changes.size || conflict) revision++
            if (failures > 0) {
                notices.showSnackbar(if (group.changes.size == 1) prefs.tr(if (conflict) "内容已更改，无法撤销" else "保存失败，请重试")
                    else prefs.copy.text(if (added == null) "有 {count} 项未能撤销，请核对屏蔽规则。" else "有 {count} 项未能撤销，请核对收藏。",
                        mapOf("count" to failures.toString())))
            }
        }
        pending.add(group)
        group.job.start()
    }

    fun favorite(change: FavoriteUndo, title: String) {
        if (change.wasFavorite == change.favorite) return
        offer(Triple("favorite", change.source, change.work), if (change.favorite) "已收藏" else "已取消收藏", title, added = change.favorite) {
            withContext(Dispatchers.IO) { store.undoFavorite(change) }
        }
    }

    suspend fun block(source: String, id: String, key: String, name: String) {
        require(key == "blockedAuthors" || key == "blockedWorks")
        val author = key == "blockedAuthors"
        val uid = "$source:$id"
        val identity = if (author) "$source:${name.trim().lowercase()}" else uid
        var previous: Any? = null
        var written = ""
        val changed = prefs.editBlockRules { rules ->
            val entries = rules.optJSONObject(key) ?: JSONObject()
            previous = entries.opt(identity)
            if (author) {
                val rule = entries.optJSONObject(identity)?.let { JSONObject(it.toString()) } ?: JSONObject()
                val works = rule.optJSONArray("works").strings()
                if (uid in works) return@editBlockRules null
                rule.put("name", name).put("works", JSONArray(works + uid))
                entries.put(identity, rule)
            } else {
                if (previous == name) return@editBlockRules null
                entries.put(identity, name)
            }
            written = entries.get(identity).toString()
            JSONObject().put(key, entries)
        }
        if (!scope.isActive) return
        if (!changed) {
            notice("内容已屏蔽")
            return
        }
        offer(Triple(key, source, identity), if (author) "已屏蔽作者" else "已屏蔽作品", name, hadRule = previous != null) {
            prefs.editBlockRules { rules ->
                val entries = rules.optJSONObject(key) ?: return@editBlockRules null
                if (entries.opt(identity)?.toString() != written) return@editBlockRules null
                if (previous == null) entries.remove(identity) else entries.put(identity, previous)
                JSONObject().put(key, entries)
            }
        }
    }
}
