package com.hentaipark.hentai_park

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import java.util.Locale

/**
 * Direct port of v0.15.6 `NovelSpeech.normalizeLanguage` (`lib/novel/novel_speech.dart`).
 * Normalizes arbitrary plugin/work language labels (e.g. "中文", "日本語", "zh-Hans", "English")
 * into ordered BCP-47 candidate Locales for Android TextToSpeech.
 */
internal fun normalizeSpeechLocales(raw: String): List<Locale> {
    val value = raw.trim()
    if (value.isEmpty()) return listOf(Locale.getDefault(), Locale.ENGLISH)
    val lower = value.lowercase(Locale.ROOT).replace('_', '-')
    val tag = when {
        lower == "zh-hans" || lower == "zh-cn" || lower == "zh-sg" ||
            lower.contains("简体") || lower.contains("简中") || lower == "sc" -> "zh-CN"
        lower == "zh-hant" || lower == "zh-tw" || lower == "zh-hk" || lower == "zh-mo" ||
            lower.contains("繁體") || lower.contains("繁体") || lower.contains("繁中") || lower == "tc" -> "zh-TW"
        lower == "zh" || lower.contains("中文") || lower.contains("汉语") || lower.contains("漢語") ||
            lower.contains("国语") || lower.contains("國語") || lower.contains("chinese") -> "zh-CN"
        lower == "ja" || lower == "jp" || lower.startsWith("ja-") ||
            lower.contains("日") || lower.contains("japanese") -> "ja-JP"
        lower == "ko" || lower == "kr" || lower.startsWith("ko-") ||
            lower.contains("韩") || lower.contains("韓") || lower.contains("korean") -> "ko-KR"
        lower == "en" || lower.startsWith("en-") || lower.contains("英") || lower.contains("english") -> "en-US"
        lower == "ru" || lower.startsWith("ru-") || lower.contains("俄") || lower.contains("russian") -> "ru-RU"
        lower == "es" || lower.startsWith("es-") || lower.contains("西") || lower.contains("spanish") -> "es-ES"
        lower == "ar" || lower.startsWith("ar-") || lower.contains("阿拉伯") || lower.contains("arabic") -> "ar-SA"
        else -> lower
    }
    val primary = Locale.forLanguageTag(tag)
    val base = if (primary.language.isNotEmpty()) Locale.forLanguageTag(primary.language) else Locale.ENGLISH
    return buildList {
        if (primary.language.isNotEmpty()) add(primary)
        if (base.language.isNotEmpty() && base != primary) add(base)
        if (primary.language == "zh") {
            add(Locale.SIMPLIFIED_CHINESE)
            add(Locale.TRADITIONAL_CHINESE)
        }
        add(Locale.getDefault())
    }.distinct()
}

/** 每个章节的朗读任务单独持有引擎和焦点，协程取消时停止旧音频。 */
@Suppress("DEPRECATION")
internal suspend fun readNovelAloud(
    context: Context,
    text: String,
    offset: Int,
    language: String,
    rate: Float,
    onPosition: suspend (Int) -> Unit,
) {
    if (offset >= text.length) return
    val ready = CompletableDeferred<Int>()
    val engine = TextToSpeech(context.applicationContext) { ready.complete(it) }
    val manager = context.getSystemService(AudioManager::class.java)
    val job = currentCoroutineContext().job
    val focus = AudioManager.OnAudioFocusChangeListener { change ->
        if (change < 0) job.cancel(CancellationException("audio focus"))
    }
    var focused = false
    try {
        check(ready.await() == TextToSpeech.SUCCESS)
        val voice = normalizeSpeechLocales(language).firstOrNull {
            it.language.isNotEmpty() && engine.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE
        }
        check(voice != null && engine.setLanguage(voice) >= TextToSpeech.LANG_AVAILABLE)
        check(engine.setSpeechRate(rate.coerceIn(0.2f, 0.8f) * 2f) == TextToSpeech.SUCCESS)
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        focused = manager.requestAudioFocus(
            focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        check(focused)
        var start = text.safeOffset(offset)
        while (start < text.length) {
            currentCoroutineContext().ensureActive()
            val paragraph = text.indexOf("\n\n", start).let { if (it < 0) text.length else it }
            val end = text.safeOffset(minOf(paragraph, start + 800))
            val chunk = text.substring(start, end).trim()
            if (chunk.isNotEmpty()) {
                val token = start.toString()
                val spoken = CompletableDeferred<Boolean>()
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { if (id == token) spoken.complete(true) }
                    override fun onError(id: String?) { if (id == token) spoken.complete(false) }
                    override fun onStop(id: String?, interrupted: Boolean) { if (id == token) spoken.complete(false) }
                })
                onPosition(start)
                currentCoroutineContext().ensureActive()
                check(engine.speak(chunk, TextToSpeech.QUEUE_FLUSH, null, token) == TextToSpeech.SUCCESS)
                check(spoken.await())
            }
            start = end
            while (start < text.length && text[start] == '\n') start++
        }
    } finally {
        engine.stop()
        engine.shutdown()
        if (focused) manager.abandonAudioFocus(focus)
    }
}
