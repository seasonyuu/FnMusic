package com.seasonyuu.fnmusic.core.player

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource

/** Commands are confined to the application's looper; only pcm crosses into the output worker. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PcmDecodeSlot(
    context: Context,
    sourceFactory: MediaSource.Factory,
    val pcm: PcmDecodeBuffer = PcmDecodeBuffer(),
) : AutoCloseable {
    private val sink = DecodeAudioSink(pcm)
    val player: ExoPlayer = ExoPlayer.Builder(context, object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean) = sink
    }).setMediaSourceFactory(sourceFactory).setHandleAudioBecomingNoisy(false).build()
    @Volatile var error: PlaybackException? = null
        private set
    init {
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { this@PcmDecodeSlot.error = error }
        })
    }
    fun prepare(item: MediaItem, positionMs: Long = 0) {
        error = null
        player.setMediaItem(item, positionMs)
        player.prepare()
        // Render into the bounded mailbox, even while this slot is not audible.
        player.play()
    }
    override fun close() = player.release()
}
