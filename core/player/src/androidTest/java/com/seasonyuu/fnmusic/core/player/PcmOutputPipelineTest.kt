package com.seasonyuu.fnmusic.core.player

import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.test.platform.app.InstrumentationRegistry
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PcmOutputPipelineTest {
    private fun await(label: String, condition: () -> Boolean) {
        val end = android.os.SystemClock.elapsedRealtime() + 5000
        while (!condition()) { check(android.os.SystemClock.elapsedRealtime() < end) { label }; Thread.sleep(5) }
    }
    private class Source(var frames: Int) : PcmFrameSource {
        var read = 0
        override val ended get() = read == frames
        override fun read(frame: FloatArray): Boolean {
            if (ended) return false
            val sample = (read % 1024 - 512) / 32768f
            frame[0] = sample; frame[1] = -sample; read++
            return true
        }
    }
    private class Receiver(private val startThresholdFrames: Long = 0) {
        @Volatile var audible = 0L
        @Volatile var autoAdvance = false
        @Volatile var written = 0L
        @Volatile var flushes = 0
        var rejectFlush = false
        @Volatile var ended = false
        private val recording = ByteArrayOutputStream()
        @Synchronized fun data() = recording.toByteArray()
        @Synchronized private fun write(buffer: ByteBuffer, time: Long): Boolean {
            check(!ended) { "Writing after EOS requires a new output epoch" }
            if (recording.size() == 0) written = time * 48000 / 1_000_000
            val size = minOf(buffer.remaining(), 512)
            val bytes = ByteArray(size); buffer.get(bytes); recording.write(bytes)
            written += size / 4
            if (autoAdvance && written >= startThresholdFrames) audible = written
            return !buffer.hasRemaining()
        }
        val sink = Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, method, args ->
            when (method.name) {
                "configure", "play", "pause", "release" -> null
                "getCurrentPositionUs" -> audible * 1_000_000 / 48000
                "getAudioTrackBufferSizeUs" -> if (written == 0L) androidx.media3.common.C.TIME_UNSET
                    else startThresholdFrames * 1_000_000 / 48000
                "handleBuffer" -> write(args[0] as ByteBuffer, args[1] as Long)
                "playToEndOfStream" -> { ended = true; null }
                "isEnded" -> ended && audible >= written
                "flush" -> synchronized(this) { if (rejectFlush) error("FLUSH rejected"); flushes++; recording.reset(); ended = false }
                else -> error("Unexpected sink method ${method.name}")
            }
        } as AudioSink
    }

    @Test fun remotePauseReplaysOnlyUnheardPcmWithPartialWrites() {
        val receiver = Receiver(); val source = Source(48000)
        PcmOutputPipeline(48000, source, true, { EqualizerSettings() }, { receiver.sink }).use { output ->
            output.play()
            await("remote did not buffer") { output.snapshot.error?.let { throw it }; receiver.written >= 9600 }
            receiver.audible = 4800
            await("audible clock did not advance") { output.snapshot.audibleFrames == 4800L }
            output.pause()
            val paused = CountDownLatch(1); output.command { paused.countDown() }
            assertTrue(paused.await(2, TimeUnit.SECONDS))
            assertEquals(1, receiver.flushes)
            assertEquals(4800L, output.snapshot.submittedFrames)
            val generated = source.read
            Thread.sleep(100); assertEquals(generated, source.read)
            receiver.autoAdvance = true; output.play()
            await("replayed output did not finish") { output.snapshot.error?.let { throw it }; output.snapshot.ended }
            assertEquals(48000L, output.snapshot.audibleFrames)
            val expected = ByteBuffer.allocate((48000 - 4800) * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (frame in 4800 until 48000) { val sample = (frame % 1024 - 512).toShort(); expected.putShort(sample); expected.putShort((-sample).toShort()) }
            assertArrayEquals(expected.array(), receiver.data())
        }
    }
    @Test fun flushFailureStopsOutputAndIsReportedWithoutKillingWorker() {
        val receiver = Receiver()
        PcmOutputPipeline(48000, Source(48000), true, { EqualizerSettings() }, { receiver.sink }).use { output ->
            output.play()
            await("receiver did not start") { receiver.written > 0 }
            receiver.rejectFlush = true
            output.pause()
            await("FLUSH failure was not reported") { output.snapshot.error != null }
            val written = receiver.written
            output.play()
            Thread.sleep(100)
            assertEquals(written, receiver.written)
        }
    }

    @Test fun localTrackLargerThanQuarterSecondPrimesBeforeWaitingForAudibleClock() {
        // Media3 cannot report AudioTrack size until the first handleBuffer creates it.
        // vivo's 44.1 kHz track needs 14,144 frames (~321 ms); exercise a 400 ms device.
        val receiver = Receiver(startThresholdFrames = 19200).apply { autoAdvance = true }
        PcmOutputPipeline(48000, Source(48000), false, { EqualizerSettings() }, { receiver.sink }).use { output ->
            output.play()
            await("local output starved below its 400 ms start threshold") {
                output.snapshot.error?.let { throw it }
                output.snapshot.ended
            }
            assertEquals(48000L, output.snapshot.audibleFrames)
            assertEquals(48000 * 4, receiver.data().size)
        }
    }

    @Test fun lateSuccessorRestartsRealAudioTrackWhilePreviousTailDrains() {
        val rate = 44100
        fun input(id: String, seconds: Int): PcmMixer.Input {
            val pcm = PcmDecodeBuffer(rate * seconds * 8).apply { configure(rate, 2) }
            val bytes = ByteBuffer.allocate(rate * seconds * 8).order(ByteOrder.LITTLE_ENDIAN)
            repeat(rate * seconds) { bytes.putFloat(.01f); bytes.putFloat(.01f) }; bytes.flip()
            pcm.write(bytes, 0, true); pcm.markEnded()
            return PcmMixer.Input(id, pcm, seconds * 1_000_000L, 0)
        }
        val mixer = PcmMixer(rate, input("outgoing", 1))
        val incoming = input("incoming", 5)
        val draining = CountDownLatch(1)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PcmOutputPipeline(rate, mixer, false, { EqualizerSettings() }, {
            object : ForwardingAudioSink(DefaultAudioSink.Builder(context).build()) {
                override fun playToEndOfStream() { super.playToEndOfStream(); draining.countDown() }
            }
        }).use { output ->
            output.play()
            assertTrue(draining.await(5, TimeUnit.SECONDS))
            assertFalse("fixture must install before the audible tail ends", output.snapshot.ended)
            output.command { mixer.setNext(incoming, 0) }
            await("late successor stalled after EOS: ${output.snapshot}") {
                output.snapshot.error?.let { throw it }
                output.snapshot.audibleFrames > rate * 2
            }
        }
    }

    @Test fun lateRemoteAudioReplaysUnheardTailExactlyOnceAfterEos() {
        val receiver = Receiver()
        val source = Source(48000)
        PcmOutputPipeline(48000, source, true, { EqualizerSettings() }, { receiver.sink }).use { output ->
            output.play()
            await("first source did not drain") { receiver.ended }
            receiver.audible = 12000
            await("tail position was not acknowledged") { output.snapshot.audibleFrames == 12000L }
            output.command { source.frames = 96000; receiver.autoAdvance = true }
            await("late remote audio did not finish") {
                output.snapshot.error?.let { throw it }; output.snapshot.ended
            }
            assertEquals(1, receiver.flushes)
            assertEquals(96000L, output.snapshot.audibleFrames)
            val expected = ByteBuffer.allocate((96000 - 12000) * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (frame in 12000 until 96000) {
                val sample = (frame % 1024 - 512).toShort()
                expected.putShort(sample); expected.putShort((-sample).toShort())
            }
            assertArrayEquals(expected.array(), receiver.data())
        }
    }

}
