package com.hentaipark.hentai_park

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import uniffi.park_ffi.NovelDocument
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.SourceFailure
import uniffi.park_ffi.TranslatedPassage
import uniffi.park_ffi.novelTranslationRanges
import kotlin.math.abs

internal enum class ChapterTranslationMode(val label: String) {
    FULL("全文翻译并保存"), NEAR("随滚动翻译"), NEAR_SAVED("随滚动翻译并保存")
}

internal data class ChapterTranslation(
    val passages: List<TranslatedPassage>, val total: Int, val busy: Boolean,
    val error: String?, val retry: () -> Unit
) {
    val failed get() = error != null
}

@Composable
internal fun chapterTranslation(store: ProgressStore, prefs: ReaderPreferences, document: NovelDocument?,
                                position: Int, mode: ChapterTranslationMode?): ChapterTranslation {
    val context = LocalContext.current.applicationContext
    val text = document?.text
    val locale = prefs.copy.locale()
    val engine = prefs.translateEngine
    val cursor by rememberUpdatedState(position)
    val completed = remember(text,locale,engine) { mutableStateMapOf<Int,TranslatedPassage>() }
    var error by remember(text,mode,locale,engine) { mutableStateOf<String?>(null) }
    var busy by remember(text,mode) { mutableStateOf(false) }
    var total by remember(text) { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    var unsaved by remember(text,locale,engine) { mutableStateOf(false) }
    LaunchedEffect(document,locale,engine,mode,attempt) {
        if (document == null || text == null || mode == null) return@LaunchedEffect
        val persistent = mode != ChapterTranslationMode.NEAR
        error=null
        try {
            if (persistent) for (part in document.translation) completed.putIfAbsent(part.start.toInt(),part)
            val ranges=withContext(Dispatchers.Default) { novelTranslationRanges(text) }
            total=ranges.size
            suspend fun save() {
                if (!persistent || !unsaved) return
                val values=completed.values.toList()
                withContext(Dispatchers.IO) { store.saveNovelTranslation(text,locale,engine,values) }
                unsaved=false
            }
            suspend fun fill() {
                busy=true
                save()
                while (true) {
                    val anchor=cursor
                    val pending=ranges.asSequence().filter { it.start !in completed }
                    val part=if (mode==ChapterTranslationMode.FULL) pending.firstOrNull()
                        else pending.filter { it.end>anchor-800 && it.start<anchor.toLong()+2400 }
                            .minByOrNull { abs(it.start-anchor) }
                    if (part==null) break
                    val result=translate(context,text.substring(part.start,part.end),translationCode(locale))
                    currentCoroutineContext().ensureActive()
                    completed[part.start]=TranslatedPassage(part.start.toLong(),part.end.toLong(),result)
                    unsaved=true
                    save()
                }
                busy=false
            }
            if (mode==ChapterTranslationMode.FULL) fill() else snapshotFlow { cursor }.collect { fill() }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            error = when {
                persistent && unsaved -> "保存失败，请重试"
                e is SourceFailure.Limit -> "内容翻译请求过于频繁或额度已用尽，请稍后重试"
                else -> "翻译失败，请重试"
            }
        }
        finally { busy=false }
    }
    return ChapterTranslation(completed.values.sortedBy { it.start },total,busy,error) { attempt++ }
}
