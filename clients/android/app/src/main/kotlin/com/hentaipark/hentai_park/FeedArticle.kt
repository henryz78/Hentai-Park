package com.hentaipark.hentai_park

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import org.json.JSONObject
import uniffi.park_ffi.DownloadBook
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.SourceImages

internal fun articleLinks(item: JSONObject, site: JSONObject): List<Pair<String, String>> {
    if (site.optJSONObject("capabilities")?.optBoolean("searchLink") != true) return emptyList()
    val urls = mutableSetOf<String>()
    val names = mutableSetOf<String>()
    return item.optJSONArray("tagLinks").objects().mapNotNull { tag ->
        val name = (tag.opt("name") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        val url = tag.opt("url") as? String ?: return@mapNotNull null
        val address = webAddress(url) ?: return@mapNotNull null
        if (address.scheme == "https" && site.includesLinkHost(address.host) &&
            urls.add(address.toString()) && names.add(name.lowercase())) name to url else null
    }
}

private const val ARTICLE_TAG_LIMIT = 8

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FeedArticle(
    store: ProgressStore,
    prefs: ReaderPreferences,
    source: String,
    id: String,
    site: JSONObject,
    catalog: List<JSONObject>,
    preview: JSONObject?,
    detail: JSONObject?,
    summary: JSONObject?,
    favorite: Boolean,
    setFavorite: (Boolean) -> Unit,
    images: SourceImages?,
    failure: String?,
    visibilityAction: (@Composable () -> Unit)? = null,
    retry: () -> Unit,
) {
    val context = LocalContext.current
    val dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val siteReader = rememberSiteReader(prefs)
    val list = rememberLazyListState()
    val title = detail?.optString("title") ?: preview?.optString("title").orEmpty()
    val blocks = remember(detail) { detail?.optJSONArray("blocks").objects() }
    val media = remember(blocks) { blocks.filter { it.optString("type") in setOf("image", "video") } }
    val links = remember(detail, site) { detail?.let { articleLinks(it, site) }.orEmpty() }
    val commentsAvailable = remember(detail, preview, site) {
        site.optJSONObject("capabilities")?.optBoolean("comments") == true &&
            (if (detail?.has("commentsAvailable") == true) detail.opt("commentsAvailable")
             else preview?.opt("commentsAvailable")) != false
    }
    var translation by rememberSaveable(source, id) { mutableStateOf(PageTranslation.Default) }
    var selected by rememberSaveable(source, id) { mutableStateOf<Int?>(null) }
    var destination by rememberSaveable(source, id) { mutableStateOf<String?>(null) }
    var commentsPage by rememberSaveable(source, id) { mutableStateOf(false) }
    var tagsExpanded by rememberSaveable(source, id) { mutableStateOf(false) }
    var tagMenu by remember(source, id) { mutableStateOf<DetailTag?>(null) }
    var tagTranslation by remember(source, id) { mutableStateOf<DetailTag?>(null) }
    val commentPages = remember(source, id) {
        mutableStateListOf(CommentPage(null, detail?.optJSONArray("comments").objects().orEmpty()))
    }
    val commentState = rememberSaveableStateHolder()
    val navigate: (JSONObject) -> Unit = { destination = it.toString() }
    destination?.let { target ->
        BackHandler { destination = null }
        key(target) { DetailDestination(store, prefs, source, site, catalog, JSONObject(target)) { destination = null } }
        return
    }
    if (commentsPage) {
        UseReaderToolbar()
        BackHandler { commentsPage = false }
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                ParkBackButton(prefs) { dispatcher?.onBackPressed() }
                ParkBarTitle(site.optString("name", source))
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                DetailComments(source, id, detail ?: JSONObject().put("id", id), site, siteReader,
                    commentPages, commentState, prefs, images) { url ->
                    navigate(JSONObject().put("type", "link").put("url", url))
                }
            }
        }
        return
    }
    selected?.takeIf { it in media.indices }?.let { index ->
        BackHandler { selected = null }
        DetailGallery(source, id, title, media, index, images, prefs, onClose = { selected = null }) { selected = it }
        return
    }
    UseReaderToolbar()
    val book = DownloadBook(
        source, id, title, "article", site.optString("category"),
        summary?.optString("cover")?.takeIf(String::isNotBlank), null,
    )
    val address = webAddress(detail?.optString("url").orEmpty())?.takeIf { it.scheme == "https" }
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ParkBackButton(prefs) { dispatcher?.onBackPressed() }
            ParkBarTitle(site.optString("name", source))
            visibilityAction?.invoke()
            if (address != null) {
                IconButton(onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, address))
                    } catch (_: ActivityNotFoundException) {
                        showParkToast(context, prefs.tr("无法打开原站，请稍后重试"))
                    } catch (_: SecurityException) {
                        showParkToast(context, prefs.tr("无法打开原站，请稍后重试"))
                    }
                }) { Icon(painterResource(R.drawable.open_external), prefs.tr("打开原站")) }
            }
            PageTranslationAction(prefs, translation, true) { translation = it }
            if (detail != null) BundleDownload(store, prefs, book)
            else IconButton(enabled = false, onClick = {}) { Icon(painterResource(R.drawable.nav_downloads), prefs.tr("下载")) }
            if (summary != null) {
                WorkFavoriteAction(store, prefs, source, id, summary, favorite, catalog, setFavorite, navigate) { enabled, toggle ->
                    IconButton(enabled = enabled, onClick = toggle) {
                        Icon(
                            painterResource(if (favorite) R.drawable.favorites_selected else R.drawable.nav_favorites),
                            prefs.tr(if (favorite) "取消应用内收藏" else "应用内收藏"),
                        )
                    }
                }
            } else {
                IconButton(enabled = false, onClick = {}) {
                    Icon(painterResource(R.drawable.nav_favorites), prefs.tr("应用内收藏"))
                }
            }
            Spacer(Modifier.width(8.dp))
        }

        if (failure != null) {
            Box(Modifier.fillMaxSize().padding(ParkGap.page), contentAlignment = Alignment.Center) {
                SourceReadFailure(source, failure, prefs, retry)
            }
            return@Column
        }
        if (detail == null) {
            PageLoading()
            return@Column
        }

        val translating = translation.enabled(prefs)
        val body = MaterialTheme.typography.bodyLarge
        val bodyStyle = with(LocalDensity.current) {
            // 系统大字对不同字号采用非线性缩放。正文行高跟随实际字级，字距使用布局单位。
            body.copy(lineHeight = 1.65.em, letterSpacing = body.letterSpacing.value.dp.toSp())
        }
        val mediaShape = RoundedCornerShape(ParkRadii.small)

        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                state = list,
                modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
                contentPadding = PaddingValues(ParkGap.page),
            ) {
                item(key = "title") {
                    SelectionContainer {
                        Column {
                            RemoteText(
                                title,
                                translating,
                                prefs,
                                MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Serif),
                            )
                            detail.optString("uploaded").takeIf(String::isNotBlank)?.let {
                                Spacer(Modifier.height(ParkGap.s))
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (links.isNotEmpty()) {
                                Spacer(Modifier.height(10.dp))
                                val shown = if (tagsExpanded || links.size <= ARTICLE_TAG_LIMIT) links else links.take(ARTICLE_TAG_LIMIT)
                                DisableSelection {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        for ((label, url) in shown) {
                                            Surface(modifier = Modifier.clip(CircleShape).combinedClickable(
                                                role = Role.Button,
                                                onClick = { navigate(JSONObject().put("type", "searchLink").put("source", source).put("url", url)) },
                                                onLongClick = {
                                                    tagMenu = DetailTag(label, label, JSONObject().put("tag", url), "", url)
                                                },
                                            ),
                                                shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                                contentColor = MaterialTheme.colorScheme.onSurface) {
                                                Box(Modifier.heightIn(min = 32.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                                                    Text(translatedTagName(source, label, "", true, translation.pageOverride, prefs),
                                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                }
                                            }
                                        }
                                    }
                                }
                                if (links.size > ARTICLE_TAG_LIMIT) {
                                    TextButton(onClick = { tagsExpanded = !tagsExpanded }, modifier = Modifier.fillMaxWidth()) {
                                        Text(prefs.tr(if (tagsExpanded) "收起标签" else "展开全部标签"))
                                    }
                                }
                            }
                            if (commentsAvailable) {
                                Spacer(Modifier.height(4.dp))
                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { commentsPage = true },
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(prefs.tr("评论"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                    Icon(painterResource(R.drawable.settings_next), null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(ParkGap.l))
                }
                itemsIndexed(blocks) { _, block ->
                    when (val type = block.optString("type")) {
                        "text" -> {
                            RemoteText(block.optString("text"), translating, prefs, bodyStyle, selectable = true)
                            Spacer(Modifier.height(ParkGap.m))
                        }
                        "image" -> {
                            val index = media.indexOf(block)
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 180.dp)
                                    .clip(mediaShape)
                                    .clickable { selected = index },
                                contentAlignment = Alignment.Center,
                            ) {
                                PostPicture(source, images, block, title, prefs, Modifier.fillMaxWidth())
                            }
                            Spacer(Modifier.height(ParkGap.m))
                        }
                        "video" -> {
                            val index = media.indexOf(block)
                            val videoLabel = prefs.tr("播放视频")
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(16f / 9f)
                                    .clip(mediaShape)
                                    .background(Color.Black)
                                    .clickable { selected = index }
                                    .semantics {
                                        role = Role.Button
                                        contentDescription = videoLabel
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                block.optString("preview").takeIf(String::isNotBlank)?.let {
                                    OnlinePicture(
                                        images = images,
                                        url = it,
                                        title = videoLabel,
                                        prefs = prefs,
                                        cover = true,
                                        sourceBlurred = block.optBoolean("blurred"),
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .background(ParkScrims.medium, CircleShape)
                                        .padding(ParkGap.m),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painterResource(R.drawable.play_action),
                                        contentDescription = null,
                                        tint = ParkScrims.onScrim,
                                        modifier = Modifier.size(40.dp),
                                    )
                                }
                            }
                            Spacer(Modifier.height(ParkGap.m))
                        }
                    }
                }
            }
        }
    }
    tagMenu?.let { tag ->
        TagActionMenu(store, source, site, prefs, tag,
            onDismiss = { tagMenu = null },
            onTranslate = { tagMenu = null; tagTranslation = tag })
    }
    tagTranslation?.let { tag ->
        TagTranslationDialog(source, prefs, tag) { tagTranslation = null }
    }
}
