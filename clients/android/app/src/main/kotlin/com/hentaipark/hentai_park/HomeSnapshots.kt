package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.ProgressStore
import java.io.File
import java.security.MessageDigest

/** 只存推荐首屏。站点的授权、图片文件和翻页游标不属于这份快照。 */
internal object HomeSnapshots {
    private const val budget = 32L * 1024 * 1024
    private const val entryLimit = 1024 * 1024
    private const val maxRows = 40
    private val lock = Any()
    private var generation = 0L
    private var serial = 0L
    var revision by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    private val versions = mutableMapOf<String, Long>()
    private val fields = setOf(
        "id","title","subtitle","cover","coverAspect","coverBlurred","pages","rating","likes","views",
        "language","category","badge","duration","length","uploaded","workCode","uploader","author",
        "locked","previewOnly","commentsAvailable","presentation","mediaKind","tavernKind","voiceLanguageStatus",
        "voiceMediaForm","voiceNodeType","contentDomain","contentRating","coverRating","isNsfw","chapterCount",
    )

    private fun digest(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun root(context: Context) = File(SiteCache.directory(context), "park_cache/home_metadata")
    private fun file(context: Context, source: String) = File(root(context), "entry-" + digest(source) + ".json")

    data class Ticket(val source: String, val version: Long, val generation: Long, val identity: String)
    private fun current(ticket: Ticket) = ticket.generation == generation && versions[ticket.source] == ticket.version

    suspend fun ticket(context: Context, store: ProgressStore, source: String, args: String): Ticket? {
        val (epoch, version) = synchronized(lock) {
            generation to (++serial).also { versions[source] = it }
        }
        return try {
            sourceCall(context) { service, request ->
                service.homeFeedIdentity(store, source, request)?.let {
                    Ticket(source, version, epoch, digest(JSONArray(listOf(1, it, args)).toString()))
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }

    // 从后台的站点写操作调用，失效后旧请求不能回写。
    fun invalidate(context: Context, source: String) = synchronized(lock) {
        versions.remove(source)
        revision++
        runCatching { AtomicFile(file(context, source)).delete() }
        Unit
    }

    fun clear(store: ProgressStore, cache: String) = synchronized(lock) {
        generation++
        versions.clear()
        store.clearStorageCache(cache, true)
    }

    data class Snapshot(val items: List<JSONObject>, val savedAt: Long, val hasNext: Boolean?) {
        fun fresh() = System.currentTimeMillis() - savedAt in 0L until 30 * 60_000L
    }

    suspend fun read(context: Context, ticket: Ticket): Snapshot? = withContext(Dispatchers.IO) {
        val path = file(context, ticket.source)
        synchronized(lock) {
            if (!current(ticket)) return@synchronized null
            val file = AtomicFile(path)
            try {
                if (!path.isFile) return@synchronized null
                require(path.length() in 1..entryLimit.toLong())
                val doc = JSONObject(file.readFully().decodeToString())
                require(doc.getString("identity") == ticket.identity)
                val rows = doc.getJSONArray("items").objects()
                require(rows.size in 1..maxRows && rows.all { !it.isNull("id") && it.optString("id").isNotBlank() })
                require(rows.distinctBy { it.getString("id") }.size == rows.size)
                Snapshot(rows, path.lastModified(), doc.opt("hasNext") as? Boolean)
            } catch (_: Exception) {
                file.delete()
                null
            }
        }
    }

    private fun preview(row: JSONObject) = JSONObject().apply {
        for (key in fields) {
            val value = row.opt(key)
            if (value is String || value is Boolean || value is Number) put(key, value)
        }
        // 详情始终用站点键和作品 ID 经插件解析。只附带公开的永久链接，不保存临时播放地址。
        val link = row.optString("url")
        if (link.length in 1..4096 && runCatching {
            val uri = java.net.URI(link)
            uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null
        }.getOrDefault(false)) put("url", link)
        // 保留屏蔽规则依赖的完整标签、命名空间和作者，不写入任意插件字段。
        put("tags", JSONArray(row.filterTags()))
        put("authors", JSONArray(row.filterAuthors()))
        for (key in listOf("coverImages", "editions", "platforms")) {
            val list = row.optJSONArray(key) ?: continue
            put(key, JSONArray((0 until list.length()).mapNotNull { list.opt(it) as? String }))
        }
    }

    suspend fun save(
        context: Context, ticket: Ticket, rows: List<JSONObject>, hasNext: Boolean? = null,
    ) = withContext(Dispatchers.IO) {
        try {
            val path = file(context, ticket.source)
            val items = JSONArray(rows.filter { !it.isNull("id") && it.optString("id").isNotBlank() }
                .take(maxRows).map(::preview))
            val document = JSONObject().put("identity", ticket.identity).put("items", items)
            if (hasNext != null && rows.size == items.length()) document.put("hasNext", hasNext)
            val data = document.toString().toByteArray()
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                if (!current(ticket)) return@synchronized
                val file = AtomicFile(path)
                if (items.length() == 0 || data.size > entryLimit) {
                    file.delete()
                    return@synchronized
                }
                val stream = file.startWrite()
                try {
                    stream.write(data)
                    file.finishWrite(stream)
                } catch (e: Exception) {
                    file.failWrite(stream)
                    throw e
                }
                val entries = root(context).listFiles().orEmpty().filter { it.isFile && it.name.startsWith("entry-") }
                var bytes = entries.sumOf { it.length() }
                for (old in entries.sortedBy { it.lastModified() }) {
                    if (bytes <= budget) break
                    val length = old.length()
                    if (old.delete()) bytes -= length
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* 缓存不可写时仍交付实时内容。 */ }
    }
}
