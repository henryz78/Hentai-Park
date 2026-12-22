package com.hentaipark.hentai_park

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

internal data class AlbumPageData(val works: List<JSONObject>, val next: String?)
internal data class AlbumTile(val work: JSONObject, val media: JSONObject, val count: Int)

// The Material range picker uses UTC midnight to represent a local calendar date.
internal fun albumDay(value: String): Long? {
    if (value.isBlank()) return null
    val normalized = value.replace(' ', 'T').replace(Regex("""\.(\d+)""")) {
        "." + it.groupValues[1].take(3).padEnd(3, '0')
    }
    val base = when {
        '.' in normalized -> "yyyy-MM-dd'T'HH:mm:ss.SSS"
        normalized.count { it == ':' } >= 2 && normalized.take(19).count { it == ':' } == 2 -> "yyyy-MM-dd'T'HH:mm:ss"
        'T' in normalized -> "yyyy-MM-dd'T'HH:mm"
        else -> "yyyy-MM-dd"
    }
    val zone = Regex("""(Z|[+-]\d{2}:?\d{2})$""").find(normalized)
    val date = if (zone == null) normalized else normalized.substring(0, zone.range.first) +
        (if (zone.value == "Z") "+0000" else zone.value.replace(":", ""))
    val format = SimpleDateFormat(base + (if (zone == null) "" else "Z"), Locale.ROOT)
    format.isLenient = false
    val pos = ParsePosition(0)
    val time = requireNotNull(format.parse(date, pos))
    require(pos.index == date.length)
    val local = Calendar.getInstance().apply { this.time = time }
    return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        clear()
        set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH))
    }.timeInMillis
}

internal fun albumDateMillis(raw: Any?): Long? = when (raw) {
    null, JSONObject.NULL -> null
    is Number -> {
        val v = raw.toDouble()
        if (!v.isFinite()) null else {
            val ms = if (v > 10_000_000_000.0) v.toLong() else (v * 1000.0).toLong()
            val local = Calendar.getInstance().apply { time = Date(ms) }
            Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                clear()
                set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH))
            }.timeInMillis
        }
    }
    is String -> runCatching { albumDay(raw) }.getOrNull()
    else -> null
}

private fun validateResource(resource: JSONObject, max: Int) {
    val size = resource.get("size")
    require((size is Int || size is Long) && (size as Number).toLong() in 1..max.toLong())
    require((resource.get("cacheKey") as String).length in 1..512)
}

internal fun readAlbumPage(raw: JSONObject, scope: JSONObject): AlbumPageData {
    val next = raw.opt("cursor").takeUnless { it == null || it == JSONObject.NULL }?.let { it as String }
    require(next == null || next.isNotEmpty())
    val more = raw.get("hasNext") as Boolean
    require(!more || next != null)
    val items = raw.getJSONArray("items")
    val works = List(items.length()) { i ->
        val work = items.getJSONObject(i)
        require((work.get("id") as String).isNotBlank() && work.get("presentation") in setOf("work", "post"))
        if (!work.isNull("date")) {
            val d = work.opt("date")
            if (d is String) albumDay(d)
            else require(d is Number && d.toDouble().isFinite())
        }
        val media = work.getJSONArray("media")
        val ids = mutableSetOf<String>()
        val filtered = JSONArray()
        for (j in 0 until media.length()) {
            val item = media.getJSONObject(j)
            val id = item.opt("id") as? String ?: continue
            val kind = item.opt("type") as? String ?: continue
            // 跳过非图片/视频附件，避免含音频或文档的帖子导致整页相册报错
            if (kind !in setOf("image", "video")) continue
            require(id.isNotEmpty() && ids.add(id))
            require(!(item.opt("url") as? String).isNullOrBlank() || item.optJSONObject("resource") != null)
            if (!item.isNull("resource")) validateResource(item.getJSONObject("resource"), 512 * 1024 * 1024)
            if (!item.isNull("previewResource")) validateResource(item.getJSONObject("previewResource"), 2 * 1024 * 1024)
            require(item.isNull("preview") || item.get("preview") is String)
            require(item.isNull("order") || (item.get("order") as Number).toDouble().isFinite())
            filtered.put(item)
        }
        work.put("media", filtered).put("downloadScope", scope)
    }
    return AlbumPageData(works, next.takeIf { more })
}

internal fun mergeAlbumWorks(existing: List<JSONObject>, page: List<JSONObject>): List<JSONObject> {
    val works = existing.associateByTo(linkedMapOf()) { it.getString("id") }
    for (work in page) {
        val id = work.getString("id")
        val old = works[id]
        val merged = if (old == null) JSONObject() else JSONObject(old.toString())
        for (field in work.keys()) {
            if (!work.isNull(field) && (work.opt(field) != "" || !merged.has(field))) merged.put(field, work.get(field))
        }
        val media = (old?.optJSONArray("media").objects() + work.getJSONArray("media").objects())
            .associateBy { it.getString("id") }.values
        val ordered = if (media.all { it.opt("order") is Number }) media.sortedBy { it.getDouble("order") } else media
        works[id] = merged.put("media", JSONArray(ordered))
    }
    return works.values.toList()
}
