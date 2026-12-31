package com.hentaipark.hentai_park

import android.content.Context
import org.json.JSONObject
import uniffi.park_ffi.PluginOffer
import uniffi.park_ffi.Request
import uniffi.park_ffi.SourceService

internal fun SourceService.previewEntry(entry: JSONObject, version: String, request: Request,
                                       digest: String? = entry.optText("sha256")): PluginOffer =
    previewRepositoryPlugin(entry.getString("url"), digest, entry.getString("repositoryUrl"),
        entry.optText("key"), version, request)

// 只保留确认所需的字段，避免数百个脚本及完整清单长时间驻留内存。
internal data class ReviewedSite(
    val key: String, val name: String, val version: String, val domains: List<String>,
    val digest: String, val previous: String?, val generation: String?,
) {
    constructor(info: JSONObject, manifest: JSONObject = info.getJSONObject("manifest")) : this(
        manifest.getString("key"), manifest.getString("name"), manifest.getString("version"),
        manifest.optJSONArray("domains")?.let { list -> List(list.length()) { list.getString(it) } }.orEmpty(),
        info.getString("sha256"), info.optJSONObject("existing")?.optText("version"),
        info.optJSONObject("existing")?.optText("installGeneration"),
    )
}

internal class RepositoryBatch : AutoCloseable {
    private var remainingBytes = 16 * 1024 * 1024
    private val cached = mutableMapOf<String, PluginOffer>()
    private val keys = mutableSetOf<String>()
    val sites = linkedMapOf<Int, ReviewedSite>()

    // 每次只在一个 sourceCall 中读写。没有声明 key 的条目也按实际脚本去重，
    // 不能借新站点的默认勾选覆盖用户未明确选择的已有站点。
    fun inspect(id: Int, entry: JSONObject, replacing: Boolean, preview: () -> PluginOffer): String {
        entry.optText("key")?.let { if (it in keys) return it }
        val candidate = preview()
        var retained = false
        try {
            val description = candidate.description()
            val info = JSONObject(description)
            val site = ReviewedSite(info)
            require((info.optJSONObject("existing") != null) == replacing && !info.optBoolean("resetPrivateState"))
            entry.optText("version")?.let { require(it == site.version) }
            if (!keys.add(site.key)) return site.key
            sites[id] = site
            val size = info.getLong("scriptBytes") + description.length * 2L
            if (size <= remainingBytes) {
                cached[site.key] = candidate
                remainingBytes -= size.toInt()
                retained = true
            }
            return site.key
        } finally {
            if (!retained) candidate.close()
        }
    }

    fun install(context: Context, service: SourceService, request: Request, entry: JSONObject,
                version: String, site: ReviewedSite) {
        // 超出缓存预算时按已审阅的摘要重新获取，并复核实际声明与原安装状态。
        val candidate = cached.remove(site.key) ?: service.previewEntry(entry, version, request, site.digest)
        candidate.use {
            val info = JSONObject(it.description())
            require(!info.optBoolean("resetPrivateState") && ReviewedSite(info) == site)
            service.applyPluginChange(context, it, request)
        }
    }

    override fun close() {
        cached.values.forEach { it.close() }
        cached.clear()
    }
}

internal val availabilityLabels = linkedMapOf(
    "" to "全部状态", "available" to "可用", "unavailable" to "不可用", "attention" to "需处理",
    "uncertain" to "网络异常", "unsupported" to "不支持检测", "unchecked" to "未检测",
    "disabled" to "已停用", "enabled" to "已启用",
)

internal suspend fun checkSiteAvailability(
    context: Context, prefs: ReaderPreferences, keys: Collection<String>,
    onProgress: (Int, Int) -> Unit,
): String {
    val counts = sourceCall(context, onProgress) { service, request ->
        val applied = service.checkSiteAvailability(keys.toList(), request).toSet()
        JSONObject(service.pluginRegistry(request)).getJSONArray("sources").objects()
            .filter { it.getString("key") in applied }
            .groupingBy { it.optString("availability", "unchecked") }.eachCount()
    }
    return availabilityLabels.mapNotNull { (code, label) ->
        counts[code]?.let { prefs.tr(label) + " ($it)" }
    }.joinToString(" · ").ifEmpty { prefs.tr("未检测") }
}
