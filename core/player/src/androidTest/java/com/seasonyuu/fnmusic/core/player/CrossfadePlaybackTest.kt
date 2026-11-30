package com.seasonyuu.fnmusic.core.player

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.test.platform.app.InstrumentationRegistry
import com.seasonyuu.fnmusic.core.model.CrossfadePhase
import com.seasonyuu.fnmusic.core.model.CrossfadeSettings
import com.seasonyuu.fnmusic.core.model.CrossfadeState
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class CrossfadePlaybackTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun await(label: String, condition: () -> Boolean) {
        val end = android.os.SystemClock.elapsedRealtime() + 15000
        while (true) {
            var passed = false; main { passed = condition() }
            if (passed) return
            check(android.os.SystemClock.elapsedRealtime() < end) { label }
            Thread.sleep(20)
        }
    }
    private fun track(id: String, rate: Int = 48000, seconds: Int = 6): Pair<MediaItem, File> {
        val pcm = ByteBuffer.allocate(rate * seconds * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(rate * seconds) { index ->
            val sample = (sin(2 * PI * 440 * index / rate) * 500).toInt().toShort()
            pcm.putShort(sample); pcm.putShort(sample)
        }
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + pcm.capacity()).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 4)
            .putShort(4).putShort(16).put("data".toByteArray()).putInt(pcm.capacity())
        val file = File(context.cacheDir, "crossfade-$id.wav").apply { writeBytes(header.array() + pcm.array()) }
        return MediaItem.Builder().setMediaId(id).setUri(file.toURI().toString())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(id).setExtras(Bundle().apply { putString(QUEUE_ENTRY_ID, id) }).build())
            .build() to file
    }

    @Test fun realSessionPublishesOneAudibleHandoffAndRetainsIncomingProgress() = verifyHandoff(false)
    @Test fun remoteDelayAndFlushPreserveInFlightMixAndSingleHandoff() = verifyHandoff(true)

    private class Receiver : com.seasonyuu.fnmusic.core.airplay.AirPlayAudioOutput {
        private var playing = false
        private var started = 0L
        private var elapsed = 0L
        private var offered = 0L
        private var availableAt = 0L
        var flushes = 0
            private set
        override val ready get() = android.os.SystemClock.elapsedRealtime() >= availableAt
        @Synchronized override fun play(value: Boolean) {
            if (playing) elapsed += android.os.SystemClock.elapsedRealtime() - started
            started = android.os.SystemClock.elapsedRealtime()
            playing = value
        }
        @Synchronized override fun positionFrames(): Long {
            val ms = elapsed + if (playing) android.os.SystemClock.elapsedRealtime() - started else 0L
            return ((ms - 1500).coerceAtLeast(0) * 44100 / 1000).coerceAtMost(offered)
        }
        @Synchronized override fun offer(samples: ShortArray): Boolean {
            if (!ready || offered - positionFrames() > 44100 * 2) return false
            offered += samples.size / 2
            return true
        }
        @Synchronized override fun flush() {
            offered = 0; elapsed = 0; started = android.os.SystemClock.elapsedRealtime()
            availableAt = started + 100 // no writes until a fixture FLUSH acknowledgement
            flushes++
        }
        @Synchronized override fun pending() = positionFrames() < offered
    }

    private fun verifyHandoff(remote: Boolean) {
        val a = track("a"); val b = track("b", 44100)
        val receiver = Receiver()
        val tracks = AtomicInteger(); val transitions = mutableListOf<String>()
        var state = CrossfadeState()
        lateinit var player: PcmQueuePlayer
        lateinit var session: MediaSession
        lateinit var future: com.google.common.util.concurrent.ListenableFuture<MediaController>
        try {
            main {
                player = PcmQueuePlayer(context, { DefaultMediaSourceFactory(context) }, { remote }, {
                    val local = DefaultAudioSink.Builder(context).setAudioTrackProvider { config, attributes, id ->
                        tracks.incrementAndGet(); DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(config, attributes, id)
                    }.build()
                    if (remote) AirPlayAudioSink(local) { receiver } else local
                }, { CrossfadeSettings(true, 2) }, { EqualizerSettings() }, { state = it }, { error(it) })
                session = MediaSession.Builder(context, player).setId(UUID.randomUUID().toString())
                    .setCallback(QueueSessionCallback(player, context.packageName)).build()
                future = MediaController.Builder(context, session.token).buildAsync()
            }
            val controller = future.get(5, TimeUnit.SECONDS)
            main {
                controller.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { mediaItem?.mediaId?.let(transitions::add) }
                })
                controller.setMediaItems(listOf(a.first, b.first)); controller.prepare(); controller.play()
            }
            await("crossfade never became audible") {
                state.phase == CrossfadePhase.Mixing
            }
            main { assertEquals("a", controller.currentMediaItem?.mediaId) }
            if (remote) {
                main { controller.pause() }
                Thread.sleep(180)
                var frozen = 0L
                main { frozen = controller.currentPosition; assertEquals("a", controller.currentMediaItem?.mediaId) }
                Thread.sleep(180)
                main { assertEquals(frozen, controller.currentPosition); assertEquals(1, receiver.flushes); controller.play() }
            }
            await("incoming track never became current") { controller.currentMediaItem?.mediaId == "b" }
            main {
                assertTrue("incoming intro replayed: ${controller.currentPosition}", controller.currentPosition in 1950..2400)
                assertEquals(1, transitions.count { it == "b" })
                assertEquals(if (remote) 0 else 1, tracks.get())
                controller.pause()
            }
            Thread.sleep(150)
            var position = 0L
            main { position = controller.currentPosition }
            Thread.sleep(150)
            main { assertEquals(position, controller.currentPosition); controller.seekTo(1000); controller.play() }
            await("seek/resume did not recover") { controller.currentPosition > 1200 && controller.isPlaying }
            main { controller.release() }
        } finally {
            main { runCatching { session.release() }; runCatching { player.release() } }
            a.second.delete(); b.second.delete()
        }
    }
    @Test fun queueCancellationRapidSeeksAndRepeatOneDoNotCommitStaleCandidate() {
        val a = track("cancel-a"); val b = track("cancel-b"); val c = track("cancel-c")
        var config = CrossfadeSettings(true, 2)
        var state = CrossfadeState()
        lateinit var player: PcmQueuePlayer
        val visited = mutableListOf<String>()
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        val interruption = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener {}.build()
        try {
            main {
                player = PcmQueuePlayer(context, { DefaultMediaSourceFactory(context) }, { false }, {
                    DefaultAudioSink.Builder(context).build()
                }, { config }, { EqualizerSettings() }, { state = it }, { error(it) })
                player.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(item: MediaItem?, reason: Int) { item?.mediaId?.let(visited::add) }
                })
                player.setMediaItems(listOf(a.first, b.first, c.first)); player.prepare(); player.play()
                repeat(8) { player.seekTo(500L + it * 80) }
            }
            await("no mix after rapid cancellation") { state.phase == CrossfadePhase.Mixing }
            main {
                assertEquals("cancel-a", player.currentMediaItem?.mediaId)
                player.removeMediaItem(1)
                config = CrossfadeSettings(false, 2)
            }
            await("replacement successor was not played") { player.currentMediaItem?.mediaId == "cancel-c" }
            main {
                assertFalse("removed candidate was published", "cancel-b" in visited)
                assertTrue("disabled overlap still consumed the intro", player.currentPosition < 500)
                config = CrossfadeSettings(true, 2)
                player.repeatMode = Player.REPEAT_MODE_ONE
                player.seekTo(5500)
            }
            await("repeat-one did not restart") { player.currentPosition < 1000 && player.playbackState == Player.STATE_READY }
            main {
                assertEquals("cancel-c", player.currentMediaItem?.mediaId)
                assertNotEquals(CrossfadePhase.Mixing, state.phase)
            }
            main { assertEquals(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(interruption)) }
            await("focus loss did not suppress the whole engine") {
                !player.isPlaying && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            }
            main {
                assertTrue(player.playWhenReady)
                audio.abandonAudioFocusRequest(interruption)
            }
            await("temporary focus interruption did not resume") { player.isPlaying }
        } finally {
            main { audio.abandonAudioFocusRequest(interruption); runCatching { player.release() } }
            listOf(a, b, c).forEach { it.second.delete() }
        }
    }

    @Test fun userPauseAndPermanentFocusLossDoNotAutoResume() {
        val fixture = track("focus-intent", seconds = 20)
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        fun request(gain: Int) = android.media.AudioFocusRequest.Builder(gain)
            .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener {}.build()
        val transient = request(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        val permanent = request(android.media.AudioManager.AUDIOFOCUS_GAIN)
        lateinit var player: PcmQueuePlayer
        try {
            main {
                player = PcmQueuePlayer(context, { DefaultMediaSourceFactory(context) }, { false },
                    { DefaultAudioSink.Builder(context).build() }, { CrossfadeSettings(true, 2) },
                    { EqualizerSettings() }, {}, { error(it) })
                player.setMediaItem(fixture.first); player.prepare(); player.play()
            }
            await("playback did not start") { player.isPlaying && player.currentPosition > 100 }
            main { assertEquals(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(transient)) }
            await("duck interruption did not suppress playback") { !player.isPlaying && player.playWhenReady }
            // Rebuilding a decoder while focus is suppressed must not make the new output audible.
            main { player.seekTo(2000) }
            await("seek did not prepare while suppressed") { player.playbackState == Player.STATE_READY }
            Thread.sleep(150)
            main {
                assertFalse(player.isPlaying)
                assertEquals(2000L, player.currentPosition)
                player.pause()
                audio.abandonAudioFocusRequest(transient)
            }
            Thread.sleep(300)
            main { assertFalse(player.playWhenReady); assertFalse(player.isPlaying); player.play() }
            await("manual resume did not play") { player.isPlaying }
            main { assertEquals(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(permanent)) }
            await("permanent loss did not clear playback intent") { !player.playWhenReady }
            main { audio.abandonAudioFocusRequest(permanent) }
            Thread.sleep(300)
            main { assertFalse(player.playWhenReady); assertFalse(player.isPlaying) }
        } finally {
            main {
                audio.abandonAudioFocusRequest(transient); audio.abandonAudioFocusRequest(permanent)
                player.release()
            }
            fixture.second.delete()
        }
    }

    @Test fun enablingSixSecondsBeforeEndKeepsThreeTracksAudibleOnLargeAudioTrack() {
        val fixtures = listOf(track("late-a", 44100, 10), track("late-b", 48000, 10), track("late-c", 44100, 10))
        val tracks = AtomicInteger()
        val nonzeroSamples = java.util.concurrent.atomic.AtomicLong()
        var platformTrack: android.media.AudioTrack? = null
        lateinit var player: SessionPlayer
        var enabled = false
        val visits = mutableListOf<String>()
        try {
            main {
                player = SessionPlayer(androidx.media3.exoplayer.ExoPlayer.Builder(context).build())
                player.crossfadeEnabled = { enabled }
                player.createMixedPlayer = {
                    PcmQueuePlayer(context, { DefaultMediaSourceFactory(context) }, { false }, {
                        object : androidx.media3.exoplayer.audio.ForwardingAudioSink(
                            DefaultAudioSink.Builder(context).setAudioTrackProvider { config, attributes, id ->
                                tracks.incrementAndGet()
                                DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(config, attributes, id).also { track ->
                                    if (android.os.Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(track.bufferSizeInFrames)
                                    platformTrack = track
                                }
                            }.build(),
                        ) {
                            override fun configure(format: androidx.media3.common.Format, size: Int, channels: IntArray?) {
                                super.configure(format, format.sampleRate * 4 / 2, channels) // 500 ms, above the old cap
                            }
                            override fun handleBuffer(buffer: ByteBuffer, timeUs: Long, units: Int): Boolean {
                                val before = buffer.position()
                                val accepted = super.handleBuffer(buffer, timeUs, units)
                                val data = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).apply { position(before); limit(buffer.position()) }
                                var nonzero = 0L
                                while (data.remaining() >= 2) if (data.short.toInt() != 0) nonzero++
                                nonzeroSamples.addAndGet(nonzero)
                                return accepted
                            }
                        }
                    }, { CrossfadeSettings(enabled, 3) }, { EqualizerSettings() }, {}, { error(it) })
                }
                player.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(item: MediaItem?, reason: Int) { item?.mediaId?.let(visits::add) }
                })
                player.setMediaItems(fixtures.map { it.first }, 0, 4000)
                player.prepare(); player.play()
            }
            await("ordinary playback did not start") { player.isPlaying && player.currentPosition >= 4100 }
            main { enabled = true; player.enableMixedPlayback() }
            var previousId = "late-a"
            var previousPosition = 4000L
            var lastTrackEnergy = 0L
            await("first crossfade or next-track output stalled") {
                val id = player.currentMediaItem?.mediaId.orEmpty()
                val position = player.currentPosition
                if (id == previousId) assertTrue("position rewound: $id $previousPosition -> $position", position >= previousPosition - 60)
                else {
                    assertEquals("late-b", id)
                    assertTrue("incoming intro replayed: $position", position in 2900..3500)
                    lastTrackEnergy = nonzeroSamples.get()
                }
                previousId = id; previousPosition = position
                id == "late-b" && position > 5200
            }
            assertTrue("second track output is silent", nonzeroSamples.get() - lastTrackEnergy > 44100)
            await("third track stalled") {
                val id = player.currentMediaItem?.mediaId.orEmpty()
                val position = player.currentPosition
                if (id == previousId) assertTrue("position rewound: $id $previousPosition -> $position", position >= previousPosition - 60)
                else {
                    assertEquals("late-c", id)
                    assertTrue("incoming intro replayed: $position", position in 2900..3500)
                    lastTrackEnergy = nonzeroSamples.get()
                }
                previousId = id; previousPosition = position
                id == "late-c" && position > 5200
            }
            assertTrue("third track output is silent", nonzeroSamples.get() - lastTrackEnergy > 44100)
            main {
                assertEquals(1, tracks.get())
                assertEquals(1, visits.count { it == "late-b" }); assertEquals(1, visits.count { it == "late-c" })
                assertTrue("hardware playback head did not advance", checkNotNull(platformTrack).playbackHeadPosition > 44100 * 12)
            }
        } finally {
            main { runCatching { player.release() } }
            fixtures.forEach { it.second.delete() }
        }
    }

}
