package com.seasonyuu.fnmusic.core.player

import android.os.Bundle
import androidx.media3.common.*
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.test.platform.app.InstrumentationRegistry
import com.seasonyuu.fnmusic.core.automix.*
import com.seasonyuu.fnmusic.core.model.*
import kotlinx.coroutines.delay
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.sin
import kotlin.math.PI

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AutoMixQueuePlaybackTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun await(label: String, condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 20_000
        while (true) {
            var ready = false; main { ready = condition() }
            if (ready) return
            check(android.os.SystemClock.elapsedRealtime() < deadline) { label }
            Thread.sleep(20)
        }
    }
    private fun wav(id: String): Pair<MediaItem, File> {
        val rate = 44100
        val pcm = ByteBuffer.allocate(rate * 20 * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(rate * 20) { i -> val value = (sin(i * 2 * PI * 440 / rate) * 500).toInt().toShort(); pcm.putShort(value); pcm.putShort(value) }
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + pcm.capacity()).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 4)
            .putShort(4).putShort(16).put("data".toByteArray()).putInt(pcm.capacity())
        val file = File(context.cacheDir, "automix-queue-$id.wav").apply { writeBytes(header.array() + pcm.array()) }
        return MediaItem.Builder().setMediaId(id).setUri(file.toURI().toString()).setMediaMetadata(
            MediaMetadata.Builder().setTitle(id).setExtras(Bundle().apply { putString(QUEUE_ENTRY_ID, id) }).build()).build() to file
    }
    private fun window(id: String, speed: Double): PreparedStemWindow {
        val file = File(context.cacheDir, "automix-$id.stems")
        file.outputStream().buffered().use { output ->
            val bytes = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            repeat(44100 * 20) { frame ->
                bytes.clear()
                val v = (sin(frame * 2 * PI * 440 / 44100) * .015).toFloat()
                bytes.putFloat(v); bytes.putFloat(v); repeat(6) { bytes.putFloat(0f) }
                output.write(bytes.array())
            }
        }
        return PreparedStemWindow(file, 0.0, 44100 * 20, speed)
    }
    @Test fun sessionHandoffUsesAudibleClockAndContinuesAfterMixedIncomingIntro() {
        val a = wav("a"); val b = wav("b")
        val previous = PlayerDependencies.autoMix
        val out = window("out", 1.04); val into = window("in", 1.0)
        var state = CrossfadeState()
        var released = false
        var config = CrossfadeSettings(TransitionMode.AutoMix)
        PlayerDependencies.useAutoMix(object : AutoMixPreparer {
            override suspend fun prepare(outgoing: AutoMixSource, incoming: AutoMixSource, extractor: AutoMixWindowExtractor,
                valid: () -> Boolean, canEnter: (Double) -> Boolean, onPhase: (String) -> Unit): PreparedAutoMix {
                check(valid())
                return PreparedAutoMix(AutoMixArrangement(AutoMixCandidate(4000.0, 2000.0, 4000.0, 1.04, AutoMixStrategy.Phrase),
                    List(8) { StemEnvelope(0.0, 4000.0) }), out, into) { released = true }
            }
        })
        lateinit var player: PcmQueuePlayer
        lateinit var session: MediaSession
        lateinit var future: com.google.common.util.concurrent.ListenableFuture<MediaController>
        var controller: MediaController? = null
        val transitions = mutableListOf<String>()
        try {
            main {
                player = PcmQueuePlayer(context, { DefaultMediaSourceFactory(context) }, { false },
                    { DefaultAudioSink.Builder(context).build() }, { config }, { EqualizerSettings() }, { state = it }, { error(it) })
                session = MediaSession.Builder(context, player).build()
                future = MediaController.Builder(context, session.token).buildAsync()
            }
            controller = future.get(5, TimeUnit.SECONDS)
            main {
                controller.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { mediaItem?.let { transitions += it.mediaId } }
                })
                controller.setMediaItems(listOf(a.first, b.first)); controller.prepare(); controller.play()
            }
            await("AutoMix never entered: $state") { state.actualMode == TransitionMode.AutoMix }
            main {
                assertEquals("a", controller.currentMediaItem?.mediaId)
                assertTrue(controller.currentPosition in 3800..6000)
                // A setting change must not abort an already audible transition.
                config = CrossfadeSettings(TransitionMode.None)
                controller.pause()
            }
            var paused = 0L
            await("pause not acknowledged") { !controller.playWhenReady }
            Thread.sleep(120) // Let the session replace its extrapolated position with the audible clock.
            main { paused = controller.currentPosition }
            Thread.sleep(200)
            main { assertEquals(paused, controller.currentPosition); controller.play() }
            await("no audible handoff: $state") { controller.currentMediaItem?.mediaId == "b" }
            main {
                assertTrue("incoming position ${controller.currentPosition}", controller.currentPosition in 5900..6500)
                assertEquals(listOf("a", "b"), transitions)
                assertTrue(released)
            }
        } finally {
            main { controller?.release(); session.release(); player.release() }
            PlayerDependencies.useAutoMix(previous)
            a.second.delete(); b.second.delete(); out.file.delete(); into.file.delete()
        }
    }
}
