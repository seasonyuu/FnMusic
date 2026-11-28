package com.seasonyuu.fnmusic.core.player

import android.util.SparseArray
import androidx.media3.common.FlagSet
import androidx.media3.common.Timeline
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class EqualizerPlaybackRestartTest {
    private class Playback(var seekable: Boolean, initiallyEnabled: Boolean) : AutoCloseable {
        private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val controller = PlaybackEqualizer(scope, { EqualizerSettings(enabled = initiallyEnabled) }, {})
        val calls = mutableListOf<String>()
        var item = MediaItem.fromUri("file:///first")
        var format: Format? = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setSampleRate(44100).setChannelCount(2).build()
        var position = 27_500L
        var local = true
        var direct = true

        var state = Player.STATE_READY
        private val listeners = mutableSetOf<AnalyticsListener>()
        private val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) {
            _, method, args ->
            when (method.name) {
                "addAnalyticsListener" -> listeners.add(args.single() as AnalyticsListener)
                "removeAnalyticsListener" -> listeners.remove(args.single() as AnalyticsListener)
                "getPlaybackState" -> state
                "isCurrentMediaItemSeekable" -> seekable
                "getCurrentMediaItem" -> item
                "getAudioFormat" -> format
                "getCurrentPosition" -> position
                "seekTo" -> calls.add("seekTo(${args.single()})")
                "stop", "prepare" -> calls.add(method.name)
                else -> error("Unexpected player call: ${method.name}")
            }
        } as ExoPlayer

        init {
            scope.launch { player.observeEqualizerOutput(controller, { local }, { direct }) }
        }

        fun notifyEvent(event: Int) {
            val time = AnalyticsListener.EventTime(0, Timeline.EMPTY, 0, null, position,
                Timeline.EMPTY, 0, null, position, 0)
            val events = AnalyticsListener.Events(FlagSet.Builder().add(event).build(),
                SparseArray<AnalyticsListener.EventTime>().apply { put(event, time) })
            listeners.toList().forEach { it.onEvents(player, events) }
        }

        fun enable(value: Boolean) = controller.update(controller.settings.value.copy(enabled = value))
        override fun close() = scope.cancel()
    }

    @Test fun bufferingPassthroughRestartsOnceWhenItBecomesSeekable() {
        Playback(false, false).use { playback ->
            playback.state = Player.STATE_BUFFERING
            playback.controller.encoded.value = true
            playback.enable(true)
            playback.notifyEvent(AnalyticsListener.EVENT_PLAYBACK_STATE_CHANGED)
            assertEquals(emptyList<String>(), playback.calls)

            playback.position = 31_000L
            playback.seekable = true
            repeat(2) { playback.notifyEvent(AnalyticsListener.EVENT_TIMELINE_CHANGED) }
            assertEquals(listOf("stop", "seekTo(31000)", "prepare"), playback.calls)
        }
    }

    @Test fun delayedInputFormatAllowsPendingSwitch() {
        Playback(true, false).use { playback ->
            val format = playback.format
            playback.format = null
            playback.enable(true)
            playback.controller.encoded.value = true
            assertEquals(emptyList<String>(), playback.calls)
            playback.format = format
            playback.notifyEvent(AnalyticsListener.EVENT_AUDIO_INPUT_FORMAT_CHANGED)
            assertEquals(listOf("stop", "seekTo(27500)", "prepare"), playback.calls)
        }
    }

    @Test fun pendingSwitchIsDiscardedWhenItsContextChanges() {
        val changes = listOf<(Playback) -> Unit>(
            { it.enable(false) },
            { it.item = MediaItem.fromUri("file:///second") },
            { it.local = false },
            { it.controller.encoded.value = false },
        )
        for (change in changes) Playback(false, false).use { playback ->
            playback.controller.encoded.value = true
            playback.enable(true)
            change(playback)
            playback.seekable = true
            playback.notifyEvent(AnalyticsListener.EVENT_TIMELINE_CHANGED)
            assertEquals(emptyList<String>(), playback.calls)
        }
    }

    @Test fun seekablePassthroughIsRenegotiatedInBothDirections() {
        Playback(true, false).use { playback ->
            playback.controller.encoded.value = true
            playback.enable(true)
            playback.controller.encoded.value = false
            playback.position = 33_000L
            playback.enable(false)
            assertEquals(listOf("stop", "seekTo(27500)", "prepare", "stop", "seekTo(33000)", "prepare"), playback.calls)
        }
    }

    @Test fun disablingDuringReconfigurationRestoresOnlyTheSameItem() {
        for (changeItem in listOf(false, true)) Playback(true, false).use { playback ->
            playback.controller.encoded.value = true
            playback.enable(true)
            if (changeItem) playback.item = MediaItem.fromUri("file:///second")
            playback.format = null
            playback.calls.clear()
            playback.enable(false)
            assertEquals(if (changeItem) emptyList() else listOf("stop", "seekTo(27500)", "prepare"), playback.calls)
        }
    }

    @Test fun trackStartedWithEqRestoresOnlySupportedLocalPassthrough() {
        for (local in listOf(false, true)) for (direct in listOf(false, true)) {
            Playback(true, true).use { playback ->
                playback.local = local
                playback.direct = direct
                playback.enable(false)
                assertEquals(if (local && direct) listOf("stop", "seekTo(27500)", "prepare") else emptyList(), playback.calls)
            }
        }
    }

    @Test fun unseekableAndRawPcmTracksKeepPlaying() {
        Playback(false, false).use { playback ->
            playback.controller.encoded.value = true
            playback.enable(true)
            playback.enable(false)
            assertEquals(emptyList<String>(), playback.calls)
        }
        Playback(true, true).use { playback ->
            playback.format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).build()
            playback.enable(false)
            assertEquals(emptyList<String>(), playback.calls)
        }
    }
}
