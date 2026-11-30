package com.seasonyuu.fnmusic.core.player

import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

/** Runs only generated audio; never loads account settings or a production queue. */
@androidx.annotation.OptIn(UnstableApi::class)
class PcmDecodePipelineTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun await(label: String, timeout: Long = 15_000, condition: () -> Boolean) {
        val end = android.os.SystemClock.elapsedRealtime() + timeout
        while (!condition()) {
            check(android.os.SystemClock.elapsedRealtime() < end) { label }
            Thread.sleep(10)
        }
    }

    private class Capture {
        val tracks = AtomicInteger()
        val bytes = ByteArrayOutputStream()
        @Synchronized fun append(buffer: ByteBuffer, from: Int, to: Int) {
            val copy = buffer.duplicate().apply { position(from); limit(to) }
            val data = ByteArray(copy.remaining()); copy.get(data); bytes.write(data)
        }
        @Synchronized fun data() = bytes.toByteArray()
    }
    private fun pump(capture: Capture) = PcmOutputPump(48000) {
        object : ForwardingAudioSink(DefaultAudioSink.Builder(context)
            .setAudioTrackProvider { config, attributes, id ->
                capture.tracks.incrementAndGet()
                DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(config, attributes, id)
            }.build()) {
            override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
                val from = buffer.position()
                val result = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
                capture.append(buffer, from, buffer.position())
                return result
            }
        }
    }
    private fun slot(capacity: Int = 65536): PcmDecodeSlot {
        lateinit var result: PcmDecodeSlot
        main { result = PcmDecodeSlot(context, DefaultMediaSourceFactory(context), PcmDecodeBuffer(capacity)) }
        return result
    }
    private fun wav(name: String, rate: Int, channels: Int, frames: Int, frequency: Int): Pair<File, ByteArray> {
        val pcm = ByteBuffer.allocate(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { i -> repeat(channels) { pcm.putShort((sin(2 * PI * frequency * i / rate) * 700).toInt().toShort()) } }
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + pcm.capacity()).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * 2)
            .putShort((channels * 2).toShort()).putShort(16).put("data".toByteArray()).putInt(pcm.capacity())
        val file = File(context.cacheDir, name).apply { writeBytes(header.array() + pcm.array()) }
        return file to pcm.array()
    }

    @Test fun twoRealDecodersShareOneOutputWithoutLostOrRepeatedFrames() {
        val first = wav("p0-a.wav", 48000, 2, 48000, 440)
        val second = wav("p0-b.wav", 48000, 2, 48000, 660)
        val a = slot(); val b = slot(); val capture = Capture()
        try {
            main { a.prepare(MediaItem.fromUri(first.first.toURI().toString())); b.prepare(MediaItem.fromUri(second.first.toURI().toString())) }
            await("decoders did not fill mailboxes") { a.pcm.availableFrames() == 8192 && b.pcm.availableFrames() == 8192 }
            assertEquals(0, capture.tracks.get())
            assertEquals(0L, b.pcm.consumedFrames)
            assertEquals(0L, a.pcm.startTimeUs)
            assertEquals(0L, b.pcm.startTimeUs)
            Thread.sleep(150)
            assertEquals(8192, b.pcm.availableFrames())
            pump(capture).use { output ->
                output.enqueue(a.pcm); output.enqueue(b.pcm); output.finish(); output.play()
                await("output did not drain: ${a.error}, ${b.error}") { output.error?.let { throw AssertionError(it) }; output.ended }
                assertEquals(96000L, output.submittedFrames)
                assertTrue(output.positionUs in 1_980_000..2_020_000)
                assertEquals(1, capture.tracks.get())
                assertArrayEquals(first.second + second.second, capture.data())
            }
            assertNull(a.error); assertNull(b.error)
        } finally {
            main { a.close(); b.close() }; first.first.delete(); second.first.delete()
        }
    }

    @Test fun monoRateConversionAndPauseKeepOneOutputAndExactDuration() {
        val fixture = wav("p0-mono.wav", 44100, 1, 88200, 440)
        val a = slot(); val capture = Capture()
        try {
            main { a.prepare(MediaItem.fromUri(fixture.first.toURI().toString())) }
            await("decoder not ready") { a.pcm.availableFrames() > 0 }
            pump(capture).use { output ->
                output.enqueue(a.pcm); output.finish(); output.play()
                await("no position") { output.error?.let { throw AssertionError(it) }; output.positionUs > 150_000 }
                output.pause(); Thread.sleep(100)
                val paused = output.positionUs
                Thread.sleep(150)
                assertEquals(paused, output.positionUs)
                output.play()
                await("resampled output did not drain") { output.error?.let { throw AssertionError(it) }; output.ended }
                assertEquals(96000L, output.submittedFrames)
                assertEquals(1, capture.tracks.get())
                val data = ByteBuffer.wrap(capture.data()).order(ByteOrder.LITTLE_ENDIAN)
                var energy = 0.0
                while (data.hasRemaining()) { val l = data.short; val r = data.short; assertEquals(l, r); energy += l.toDouble() * l }
                assertTrue(energy / 96000 in 230000.0..260000.0)
            }
        } finally { main { a.close() }; fixture.first.delete() }
    }

    @Test fun repeatedlyCancelledStandbySlotsNeverTouchOutput() {
        val fixture = wav("p0-cancel.wav", 48000, 2, 48000, 440)
        repeat(5) {
            val a = slot()
            try {
                main { a.prepare(MediaItem.fromUri(fixture.first.toURI().toString())) }
                await("standby not ready") { a.pcm.availableFrames() > 0 }
                assertEquals(0L, a.pcm.consumedFrames)
            } finally { main { a.close() } }
            assertEquals(0, a.pcm.availableFrames())
        }
        fixture.first.delete()
    }
}
