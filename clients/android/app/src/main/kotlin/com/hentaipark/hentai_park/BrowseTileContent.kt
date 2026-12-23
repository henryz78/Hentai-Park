package com.hentaipark.hentai_park

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import uniffi.park_ffi.SourceImages

private val papers = intArrayOf(
    R.drawable.park_book_0, R.drawable.park_book_1, R.drawable.park_book_2,
    R.drawable.park_book_3, R.drawable.park_book_4, R.drawable.park_book_5,
)

// UTF-8 FNV-1a, shared with the other clients. Titles can change when translated.
private fun paperFor(source: String, id: String): Int {
    val hash = "$source/$id".encodeToByteArray().fold(2166136261u) { h, byte ->
        (h xor byte.toUByte().toUInt()) * 16777619u
    }
    return papers[(hash % papers.size.toUInt()).toInt()]
}

@Composable
internal fun BrowseTileContent(
    source: String, row: JSONObject, kind: String, category: String, images: SourceImages?,
    prefs: ReaderPreferences, aspect: Float, width: Dp, translated: Boolean, origin: CoverOrigin?,
    favorite: Boolean, compact: Boolean = false, badge: String = row.optString("badge"),
    tightCaption: Boolean = false,
) {
    val media = row.optString("mediaKind").ifBlank { kind }
    val live = category == "live"
    val title = row.optString("title").ifBlank { row.optString("name") }.ifBlank { row.optString("id") }
    val cover = row.optString("cover")
    val duration = row.optString("duration").ifBlank { row.optString("length") }
    val author = remember(row) {
        row.optJSONArray("authors").names().joinToString(" · ").ifBlank { row.opt("author") as? String ?: "" }
    }
    val marked = favorite && prefs.favoriteOptions["badgeFavorite"] == true
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(ParkRadii.small)
    val type = MaterialTheme.typography
    if (!live && media == "novel" && cover.isBlank() && !row.optBoolean("coverBlurred") && !prefs.blurCovers) {
        NovelJacket(source, row.optString("id"), title, author, width, prefs, translated, marked, badge)
        return
    }
    val meta = workCardMetadata(row, media, category, prefs)
    if (!live && compact && cover.isBlank()) {
        Row(Modifier.fillMaxWidth().clip(shape).background(colors.surfaceContainer).padding(ParkGap.m),
            horizontalArrangement = Arrangement.spacedBy(ParkGap.m), verticalAlignment = Alignment.CenterVertically) {
            Box {
                CoverPlaceholder("voice", null, Modifier.size(48.dp))
                if (marked) FavoriteMark(prefs)
            }
            Column(Modifier.weight(1f)) {
                RemoteText(title, translated, prefs, type.bodyMedium, maxLines = 2, cardTitle = true)
                val info = listOf(author.ifBlank { meta }, duration, badge).filter(String::isNotBlank).distinct()
                if (info.isNotEmpty()) Text(info.joinToString(" · "), style = type.labelMedium,
                    color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        return
    }
    WorkCoverBox(images, cover, title, media, prefs, aspect, row.optBoolean("coverBlurred"),
        live, duration, badge, origin, favorite)
    if (!live) {
        val tight = tightCaption && media == "game" && width < 136.dp
        val titleStyle = workTileTitleStyle(width)
        Spacer(Modifier.height(if (tight) ParkGap.xs else ParkGap.s))
        RemoteText(title, translated, prefs, style = if (tight) titleStyle.copy(lineHeight = 14.sp) else titleStyle,
            maxLines = if (media == "game") 3 else 2, minLines = 2, cardTitle = true)
        val extended = media == "game" || media == "voice" || media == "novel"
        val info = if (extended && author.isNotBlank()) author else meta
        if (info.isNotBlank()) Text(info, maxLines = if (extended) 2 else 1,
            overflow = TextOverflow.Ellipsis, style = if (tight) type.labelMedium.copy(lineHeight = 14.sp) else type.labelMedium,
            color = colors.onSurfaceVariant)
    }
}

@Composable
internal fun NovelJacket(
    source: String, id: String, title: String, author: String, width: Dp, prefs: ReaderPreferences,
    translated: Boolean, marked: Boolean = false, badge: String = "", reserveTop: Boolean = false,
) {
    val type = MaterialTheme.typography
    val shape = RoundedCornerShape(ParkRadii.small)
    val paper = remember(source, id) { paperFor(source, id) }
    val style = if (width >= 144.dp) type.titleMedium else type.bodySmall
    // Keep the original text as the translation cache key.
    val name = if (translated) title else title.replace("】（", "】\n（").replace("】(", "】\n(")
    Box(Modifier.fillMaxWidth().clip(shape).background(Color(0xffe1ded7))) {
        Image(painterResource(paper), null, Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
        Column(Modifier.fillMaxWidth().heightIn(min = width / PORTRAIT_COVER_ASPECT)
            .padding(start = width * .1f, end = ParkGap.s, top = if (reserveTop) 36.dp else ParkGap.m, bottom = ParkGap.m),
            verticalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
            if (marked || badge.isNotBlank()) Row(horizontalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
                if (marked) FavoriteMark(prefs)
                if (badge.isNotBlank()) CoverTagPill(badge)
            }
            RemoteText(name, translated, prefs, style.copy(fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold, color = Color(0xff262528)), maxLines = 4, cardTitle = true)
            if (author.isNotBlank()) {
                HorizontalDivider(Modifier.width(20.dp), color = Color(0x66403d43))
                Text(author, style = type.labelMedium, color = Color(0xff403d43),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
