package com.hentaipark.hentai_park

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CompletableDeferred

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun createParkPlayer(context: Context, pool: Int = 1): ExoPlayer {
    val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
    val builder = ExoPlayer.Builder(context, renderers)
    // Set a buffering target per pool slot. Decoder and surface memory is separate.
    if (pool > 1) {
        val share = Runtime.getRuntime().maxMemory() / 3 / pool
        builder.setLoadControl(
            DefaultLoadControl.Builder()
                .setTargetBufferBytes(share.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                .build(),
        )
    }
    return builder.build()
}

// A PlayerView can be bound before its SurfaceView exists. Some hardware decoders
// cannot switch from the placeholder surface used during early preparation.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal suspend fun ExoPlayer.awaitVideoSurface() {
    while (surfaceSize.width <= 0 || surfaceSize.height <= 0) {
        val ready = CompletableDeferred<Unit>()
        val listener = object : Player.Listener {
            override fun onSurfaceSizeChanged(width: Int, height: Int) {
                if (width > 0 && height > 0) ready.complete(Unit)
            }
        }
        addListener(listener)
        try {
            ready.await()
        } finally {
            removeListener(listener)
        }
    }
}

internal tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}
