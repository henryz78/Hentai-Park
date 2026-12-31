package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.SourceFailure
import org.json.JSONArray
import org.json.JSONObject

internal class HomeFeed(
    val defaults: String, private val store: ProgressStore?, private val refreshAfter: Long,
    private val feed: JSONObject, val preset: String?,
) {
    private var resolved: String? = null

    // Validate the default channel's saved choices before reading its snapshot.
    // Background previews must never open a verification dialog.
    internal suspend fun resolveArguments(context: Context, source: String, reader: ManualSiteReader, retry: Boolean): String? {
        if (preset == null) return defaults
        val saved = JSONObject(preset)
        val options = feed.optJSONArray("options").objects()
        val fields = rememberedOptions(options, siteDirectory(feed, options)?.presetExclusions.orEmpty(), saved.optJSONObject("filters"))
        val args = JSONArray(defaults)
        val selection = restoreFilterValues(options, fields) { key, parents ->
            readFilterChoices(context, reader, source, args.getString(0), "", false, key, parents, interactive = retry)
        }
        if (selection.invalidKey != null) {
            error = if (selection.failed) "站点加载失败，请重试" else "已失效的选项"
            return null
        }
        val params = args.getJSONObject(1)
        val values = params.getJSONObject("options")
        for (key in selection.values.keys()) values.put(key, selection.values.get(key))
        params.put("common", rememberedBounds(feed.optJSONObject("commonFilters"), saved.optJSONObject("common")))
        return args.toString()
    }
    private var snapshot: HomeSnapshots.Ticket? = null
    var restoring by mutableStateOf(store != null)
        private set
    val needsRefresh get() = (page == 1 || previewing) && !deferredRefresh
    var deferredRefresh by mutableStateOf(false)
        private set
    private var previewing = false

    private fun discardPreview() {
        if (!previewing) return
        resetItems()
        previewing = false
        deferredRefresh = false
    }
    val items = mutableStateListOf<JSONObject>()
    var generation by mutableIntStateOf(0)
        private set

    private fun resetItems() {
        generation++
        items.clear()
        firstBatchSize = 0
    }

    var firstBatchSize by mutableIntStateOf(0)
        private set
    private val seen = mutableSetOf<String>()
    private val cursors = mutableSetOf<String>()
    private var page = 1
    private var offset = 0
    private var cursor: String? = null
    private var restartRequired = false
    var more by mutableStateOf(true)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var automaticPaused by mutableStateOf(false)
        private set

    fun pauseAutomaticLoading() {
        automaticPaused = true
    }

    suspend fun load(
        context: Context, source: String, retry: Boolean, reader: ManualSiteReader,
        interactive: Boolean = retry,
        replacingPreview: () -> Unit,
    ) {
        if (loading || (!retry && (error != null || automaticPaused || !more))) return
        if (retry && (restartRequired || !more)) {
            page = 1
            offset = 0
            cursor = null
            seen.clear()
            cursors.clear()
            resetItems()
            more = true
            restartRequired = false
        }
        loading = true
        error = null
        automaticPaused = false
        try {
            val arguments = resolved ?: resolveArguments(context, source, reader, interactive)?.also { resolved = it } ?: return
            if (page == 1 && store != null) {
                val ticket = HomeSnapshots.ticket(context, store, source, arguments)
                if (previewing && snapshot?.identity != ticket?.identity) discardPreview()
                snapshot = ticket
                if (!previewing && ticket != null) {
                    val cached = HomeSnapshots.read(context, ticket)
                    if (cached != null) {
                        // 旧快照和游标型站点只恢复展示数据，不复用临时凭据。
                        items.addAll(cached.items)
                        firstBatchSize = cached.items.size
                        previewing = true
                        if (!retry && cached.savedAt >= refreshAfter && cached.fresh()) {
                            // 仅完整、未截断、无游标的第一页可以直接续载。
                            cached.hasNext?.let { next ->
                                more = next
                                page = 2
                                offset = cached.items.size
                                cached.items.mapTo(seen) { it.getString("id") }
                                previewing = false
                            }
                            restoring = false
                            deferredRefresh = true
                            return
                        }
                    }
                }
                restoring = false
            }
            // 快速滚过不启动站点浏览器。已显示的快照在刷新取消后仍可点击。
            if (!retry && page == 1) kotlinx.coroutines.delay(if (previewing) 750L else 250L)
            val continueAtTail = deferredRefresh && previewing
            deferredRefresh = false
            repeat(3) {
                val args = JSONArray(arguments)
                args.getJSONObject(1).put("page", page).put("offset", offset).put("cursor", cursor)
                val body = reader.homePage(context, source, args.toString(), interactive = interactive)
                // 页面不可见时允许取消解析结果，去重和游标只在回到主线程后一起推进。
                val (result, raw) = withContext(Dispatchers.Default) {
                    val doc = JSONObject(body)
                    val rows = buildList {
                        for (section in doc.optJSONArray("sections").objects()) {
                            addAll(section.optJSONArray("items").objects())
                        }
                        addAll(doc.optJSONArray("items").objects())
                    }
                    doc to rows
                }
                val fresh = raw.filter { !it.isNull("id") && it.optString("id").let { id -> id.isNotBlank() && seen.add(id) } }
                val firstBatch = firstBatchSize == 0 || previewing
                if (previewing && (fresh.isNotEmpty() || !result.optBoolean("hasNext"))) {
                    replacingPreview()
                    discardPreview()
                }
                items.addAll(fresh)
                if (firstBatchSize == 0) firstBatchSize = fresh.size
                more = result.optBoolean("hasNext")
                cursor = result.optString("cursor").takeUnless { result.isNull("cursor") }
                val next = cursor
                if (more && next != null && !cursors.add(next)) {
                    restartRequired = true
                    error = "分页链接无效"
                    return
                }
                offset += raw.size
                page++
                if (firstBatch && (!more || fresh.isNotEmpty())) {
                    val canResume = page == 2 && cursor == null && raw.size == fresh.size && result.has("hasNext")
                    snapshot?.let { ticket ->
                        withContext(kotlinx.coroutines.NonCancellable) {
                            HomeSnapshots.save(context, ticket, fresh, if (canResume) more else null)
                        }
                    }
                }
                // 到达快照尾部时，重取首屏游标后直接接着取下一页。
                if (!more || (fresh.isNotEmpty() && !(continueAtTail && firstBatch))) return
            }
            automaticPaused = true
        } catch (e: CancellationException) {
            if (previewing) deferredRefresh = true
            throw e
        } catch (_: ManualReadDismissed) {
            error = "需要确认访问"
        } catch (e: Exception) {
            RuntimeJournal.sourceFailure(RuntimeJournal.Event.SourceFeed, e)
            if (e is SourceFailure.LoginRequired || e is SourceFailure.AccessDenied ||
                e is SourceFailure.Configuration || e is SourceFailure.Unsupported) {
                resetItems()
                previewing = false
                restartRequired = true
                snapshot?.let { HomeSnapshots.save(context, it, emptyList()) }
                snapshot = null
            }
            error = sourceMessage(e)
        } finally {
            loading = false
        }
    }
}
