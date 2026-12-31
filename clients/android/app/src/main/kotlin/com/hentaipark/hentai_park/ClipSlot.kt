package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.runtime.*
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import uniffi.park_ffi.*

internal class ClipSlot {
    var player by mutableStateOf<ExoPlayer?>(null)
    var ready by mutableStateOf(false)
    var playing by mutableStateOf(false)
    var buffering by mutableStateOf(false)
    var ended by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var durationMs by mutableLongStateOf(0L)
    var original by mutableStateOf<PlaybackConfirmation?>(null)
    var problem by mutableStateOf<SourceFailure?>(null)
    var retry: () -> Unit = {}
    var writer: PositionWriter? = null
    var visited = false
    var autoRetried = false
    fun save() {
        val p = player ?: return
        if (visited && ready) {
            writer?.save(
                p.currentPosition.coerceAtLeast(0L) / 1000L,
                p.duration.takeIf { it > 0L }?.div(1000L),
            )
        }
    }
}

internal suspend fun prepareClip(
    context: Context,
    source: String,
    clip: MovieClip,
    prefs: ReaderPreferences,
    slot: ClipSlot,
    preparing: Semaphore?,
    offline: ProgressStore?,
    pool: Int,
    initialSpeed: Float = 1f,
) = coroutineScope {
    val request = Request()
    val cancel = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            request.cancel()
        }
    }
    var route: PlaybackSession? = null
    var post: PostVideo? = null
    val writer = PositionWriter(context, ChapterKey(source, clip.work, clip.episode), clip.title, prefs.incognito)
    var player: ExoPlayer? = null

    suspend fun attachAndPrepare(address: String?, resume: Long, file: BundleFile? = null): Boolean {
        val p = createParkPlayer(context, pool)
        player = p
        if (initialSpeed != 1f) p.setPlaybackSpeed(initialSpeed)
        slot.writer = writer
        // 下面的 snapshotFlow 只能感知快照状态，普通变量改了它不会醒。
        var lineFailed by mutableStateOf(false)
        var lineReady by mutableStateOf(false)
        var adjustedResume = false
        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                slot.playing = isPlaying
            }
            override fun onPlaybackStateChanged(state: Int) {
                slot.buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) {
                    val dur = p.duration.coerceAtLeast(0L)
                    slot.durationMs = dur
                    if (!adjustedResume && resume > 0L && dur > 0L && resume >= dur - 1000L) {
                        adjustedResume = true
                        p.seekTo(0L)
                    }
                    lineReady = true
                    slot.ready = true
                }
                slot.ended = state == Player.STATE_ENDED
                if (state == Player.STATE_ENDED) slot.save()
            }
            override fun onPlayerError(error: PlaybackException) {
                lineFailed = true
                if (lineReady) {
                    slot.problem = streamFailure(route)
                    slot.failed = true
                }
            }
        })
        slot.player = p
        // 先绑定真实画面再启动解码。预加载的页面由 VerticalPager 提前组合，同样有 PlayerView。
        p.awaitVideoSurface()
        if (file != null) p.setMediaSource(offlineMediaSource(context, file), resume)
        else p.setMediaItem(MediaItem.fromUri(requireNotNull(address)), resume)
        p.prepare()
        snapshotFlow { lineReady || lineFailed }.first { it }
        if (!lineReady) {
            slot.player = null
            slot.buffering = false
            p.release()
            player = null
            return false
        }
        return true
    }

    try {
        suspend fun open() {
            val resume = writer.resume()
            if (offline != null) {
                val file = withContext(Dispatchers.IO) {
                    offline.videoFile(ChapterKey(source, clip.work, clip.episode))
                }
                if (!attachAndPrepare(null, resume, file)) slot.failed = true
                return
            }
            val service = withContext(Dispatchers.IO) { AndroidSources.get(context) }
            if (clip.attachment != null) {
                val address = withContext(Dispatchers.IO) {
                    service.openPostVideo(source, clip.work, clip.episode, clip.attachment.toString(), request)
                        .also { post = it }.location()
                }
                if (!attachAndPrepare(address, resume)) {
                    slot.problem = streamFailure(null)
                    slot.failed = true
                }
            } else {
                val lines = withContext(Dispatchers.IO) {
                    service.videoLines(source, clip.work, clip.episode, request)
                }
                lines.use { available ->
                    val choices = available.options()
                    require(choices.isNotEmpty())
                    val ordered = choices.indices.sortedByDescending { choices[it].preferred }
                    var firstError: SourceFailure? = null
                    var opened = false
                    for (idx in ordered) {
                        var candidateRoute: PlaybackSession? = null
                        try {
                            candidateRoute = withContext(Dispatchers.IO) { available.play(idx, request) }
                            route = candidateRoute
                            if (attachAndPrepare(candidateRoute.localUrl(), resume)) {
                                opened = true
                                break
                            }
                            if (firstError == null) firstError = streamFailure(candidateRoute)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (e is SourceFailure.ConfirmationRequired && slot.original == null) {
                                slot.original = request.takePlaybackConfirmation()
                            }
                            if (firstError == null) firstError = e as? SourceFailure
                        }
                        if (!opened) {
                            route = null
                            withContext(NonCancellable + Dispatchers.IO) {
                                candidateRoute?.revoke()
                                candidateRoute?.close()
                            }
                        }
                    }
                    if (!opened) {
                        slot.problem = firstError
                        slot.failed = true
                    }
                }
            }
        }
        if (preparing == null) open() else preparing.withPermit { open() }
        awaitCancellation()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e is SourceFailure.ConfirmationRequired) slot.original = request.takePlaybackConfirmation()
        slot.problem = e as? SourceFailure
        slot.failed = true
    } finally {
        request.cancel()
        slot.save()
        slot.writer = null
        slot.player = null
        player?.release()
        writer.close()
        withContext(NonCancellable + Dispatchers.IO) {
            cancel.cancelAndJoin()
            route?.revoke()
            route?.close()
            post?.close()
            request.close()
        }
    }
}
