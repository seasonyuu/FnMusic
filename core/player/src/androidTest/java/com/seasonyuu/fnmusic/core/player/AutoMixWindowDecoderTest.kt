package com.seasonyuu.fnmusic.core.player

import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.seasonyuu.fnmusic.core.automix.AutoMixSource
import com.seasonyuu.fnmusic.core.model.StreamingQuality
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AutoMixWindowDecoderTest {
    @Test fun offlineHlsSeekProducesACompleteFiniteAnalysisWindow() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir, "automix-hls-test").apply { mkdirs() }
        val output = File(directory, "window.pcm")
        try {
            for (name in instrumentation.context.assets.list("automix-hls").orEmpty()) {
                instrumentation.context.assets.open("automix-hls/$name").use { input ->
                    File(directory, name).outputStream().use { input.copyTo(it) }
                }
            }
            val media = MediaItem.Builder().setUri(File(directory, "index.m3u8").toURI().toString())
                .setMimeType("application/x-mpegURL").build()
            val decoder = AutoMixWindowDecoder(context, mapOf("hls" to media), StreamingQuality.Standard,
                { true }, { DefaultMediaSourceFactory(context) })
            val window = decoder.extract(AutoMixSource("hls", 8000), 2100, 4000, 44100, output)
            assertEquals(176400, window.frames)
            assertEquals(2100.0, window.startMs, .03)
            val bytes = ByteBuffer.wrap(output.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            var energy = 0.0
            while (bytes.hasRemaining()) { val value = bytes.float; assertTrue(value.isFinite()); energy += value * value }
            assertTrue(energy / (window.frames * 2) > .001)
        } finally { directory.deleteRecursively() }
    }
    @Test fun finiteMedia3WindowIsAccurateAndCancellationReleasesItsSlot() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rate = 44100
        val frames = rate * 5
        val pcm = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { i -> val value = (i % 2000 - 1000).toShort(); pcm.putShort(value); pcm.putShort(value) }
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + pcm.capacity()).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 4)
            .putShort(4).putShort(16).put("data".toByteArray()).putInt(pcm.capacity())
        val file = File(context.cacheDir, "automix-window.wav").apply { writeBytes(header.array() + pcm.array()) }
        val result = File(context.cacheDir, "automix-window.pcm")
        val healthy = AtomicBoolean(true)
        var released = 0
        val previous = PlayerDependencies.releaseTranscodeLease
        PlayerDependencies.releaseTranscodeLease = { released++ }
        val decoder = AutoMixWindowDecoder(context, mapOf("fixture" to MediaItem.fromUri(file.toURI().toString())),
            StreamingQuality.Original, { healthy.get() }, { DefaultMediaSourceFactory(context) })
        try {
            val window = decoder.extract(AutoMixSource("fixture", 5000), 1234, 2000, rate, result)
            assertEquals(88200, window.frames); assertEquals(1234.0, window.startMs, .03)
            assertEquals(88200 * 8L, result.length())
            val bytes = ByteBuffer.wrap(result.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            val first = (1234L * rate / 1000.0).toInt()
            repeat(window.frames) { i ->
                val expected = ((first + i) % 2000 - 1000) / 32768f
                assertEquals(expected, bytes.float, .00004f)
                assertEquals(expected, bytes.float, .00004f)
            }
            assertEquals(1, released)
            healthy.set(false)
            val cancelled = launch { decoder.extract(AutoMixSource("fixture", 5000), 0, 2000, 22050, result) }
            delay(300); cancelled.cancelAndJoin()
            assertEquals(2, released)
            healthy.set(true)
            val retry = decoder.extract(AutoMixSource("fixture", 5000), 1000, 2000, 22050, result)
            assertEquals(44100, retry.frames); assertEquals(3, released)
        } finally {
            PlayerDependencies.releaseTranscodeLease = previous
            file.delete(); result.delete()
        }
    }
}
