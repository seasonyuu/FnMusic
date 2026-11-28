package com.seasonyuu.fnmusic.core.player

import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import com.seasonyuu.fnmusic.core.airplay.AirPlayAudioOutput
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder

@androidx.annotation.OptIn(UnstableApi::class)
class AirPlayAudioSinkTest {
    private class Receiver : AirPlayAudioOutput {
        override var ready = true
        var accepting = true
        var playing = false
        var position = 0L
        val samples = mutableListOf<Short>()
        override fun play(value: Boolean) { playing = value }
        override fun offer(samples: ShortArray): Boolean {
            if (!accepting) return false
            this.samples.addAll(samples.toList()); return true
        }
        override fun flush() { samples.clear(); position = 0 }
        override fun positionFrames() = position
        override fun pending() = samples.isNotEmpty()
    }
    private fun local(encodedSupport: Boolean = false, onBuffer: () -> Unit = {}): AudioSink = Proxy.newProxyInstance(
        AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, method, args ->
        when (method.name) {
            "supportsFormat" -> encodedSupport
            "getFormatSupport" -> if (encodedSupport) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY else AudioSink.SINK_FORMAT_UNSUPPORTED
            "handleBuffer" -> { onBuffer(); (args[0] as ByteBuffer).position((args[0] as ByteBuffer).limit()); true }
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        }
    } as AudioSink
    private fun format() = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(C.ENCODING_PCM_16BIT).setSampleRate(44100).setChannelCount(2).build()
    private fun buffer(vararg samples: Short) = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
        samples.forEach { putShort(it) }; flip()
    }
    @Test fun playBeforeConfigureAndBackpressureDoNotLosePcm() {
        val receiver = Receiver()
        val sink = AirPlayAudioSink(local()) { receiver }
        sink.play(); sink.configure(format(), 0, null)
        assertTrue(receiver.playing)
        val input = buffer(1, 2, 3, 4)
        receiver.accepting = false
        assertFalse(sink.handleBuffer(input, 1_000_000, 1))
        assertEquals(0, input.position())
        receiver.accepting = true
        assertTrue(sink.handleBuffer(input, 1_000_000, 1))
        assertEquals(listOf<Short>(1, 2, 3, 4), receiver.samples)
        receiver.position = 44100
        assertEquals(2_000_000, sink.getCurrentPositionUs(false))
    }
    @Test fun equalizedRemoteRetriesReuseTheSameProcessedPcm() = kotlinx.coroutines.runBlocking {
        val setting = com.seasonyuu.fnmusic.core.model.EqualizerSettings(true,
            com.seasonyuu.fnmusic.core.model.EqualizerPreset.Rock)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        try {
            val controller = PlaybackEqualizer(scope, { setting }, {})
            val receiver = Receiver()
            val sink = AirPlayAudioSink(local(), equalizer = controller) { receiver }
            sink.configure(format(), 0, null)
            val source = ShortArray(1024) { if (it % 2 == 0) (it * 23).toShort() else 0 }
            val reference = PcmEqualizer(44100, 2).apply { configure(setting) }
            val expected = source.map(reference::sample)
            val input = buffer(*source)
            receiver.accepting = false
            repeat(3) { assertFalse(sink.handleBuffer(input, 0, 1)) }
            receiver.accepting = true
            assertTrue(sink.handleBuffer(input, 0, 1))
            assertEquals(expected, receiver.samples)
            assertNotEquals(source.toList(), expected)
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }

    @Test fun remoteMatchesResampledLocalOutputForLowRateMono() {
        val rate = 16000
        val source = ShortArray(3200) { (12000 * kotlin.math.sin(2 * Math.PI * 1000 * it / rate)).toInt().toShort() }
        val highBand = EqualizerSettings().editBand(9, 12)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = PlaybackEqualizer(scope, { highBand }, {})
            val receiver = Receiver()
            val sink = AirPlayAudioSink(local(), equalizer = controller) { receiver }
            sink.configure(format().buildUpon().setSampleRate(rate).setChannelCount(1).build(), 0, null)
            for (settings in listOf(highBand, highBand.editBand(5, -6))) {
                controller.update(settings, persist = false)
                sink.flush()
                val local = EqualizerAudioProcessor { settings }
                local.configure(AudioProcessor.AudioFormat(rate, 1, C.ENCODING_PCM_16BIT))
                local.flush()
                local.queueInput(buffer(*source))
                val filtered = local.output
                val reference = ShortArray(source.size)
                filtered.asShortBuffer().get(reference)
                if (settings == highBand) assertArrayEquals(source, reference)
                else assertFalse(source.contentEquals(reference))
                val expected = StereoPcmConverter(rate, 1).convert(filtered, source.size)

                val input = buffer(*source)
                receiver.accepting = false
                assertFalse(sink.handleBuffer(input, 0, 1))
                receiver.accepting = true
                assertFalse(sink.handleBuffer(input, 0, 1))
                assertTrue(sink.handleBuffer(input, 0, 1))
                assertArrayEquals(expected, receiver.samples.toShortArray())
            }
        } finally { scope.cancel() }
    }

    @Test fun jocCanUseAnEac3OnlyDecoder() {
        val eac3 = MimeTypes.AUDIO_E_AC3
        val decoder = MediaCodecInfo.newInstance("test.eac3", eac3, eac3, null,
            false, true, false, false, false)
        val selector = MediaCodecSelector { mime, _, _ -> if (mime == eac3) listOf(decoder) else emptyList() }
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC).build()
        assertTrue(canDecodeToPcm(format, selector))
        assertFalse(canDecodeToPcm(format, MediaCodecSelector { _, _, _ -> emptyList() }))
    }

    @Test fun localEncodedOutputPrefersAvailableDecoderAndReportsFallback() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        val settings = com.seasonyuu.fnmusic.core.model.EqualizerSettings()
        try {
            val controller = PlaybackEqualizer(scope, { settings }, {})
            val sink = AirPlayAudioSink(local(encodedSupport = true), equalizer = controller) { null }
            val aac = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setSampleRate(48000).setChannelCount(2).build()
            assertTrue(sink.supportsFormat(aac))
            controller.update(settings.copy(enabled = true))
            assertFalse(sink.supportsFormat(aac))
            assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(aac))
            val opaque = aac.buildUpon().setSampleMimeType("audio/x-test-encoded").build()
            assertTrue(sink.supportsFormat(opaque))
            sink.configure(opaque, 0, null)
            assertTrue(controller.encodedOutput.value)
            sink.configure(format(), 0, null)
            assertFalse(controller.encodedOutput.value)
            controller.update(settings.copy(enabled = false))
            assertTrue(sink.supportsFormat(aac))
            assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(aac))
            sink.configure(aac, 0, null)
            assertTrue(controller.encodedOutput.value)
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }

    @Test fun seekDropsPendingOldPcmAndEndWaitsForDrain() {
        val receiver = Receiver()
        val sink = AirPlayAudioSink(local()) { receiver }
        sink.configure(format(), 0, null)
        receiver.accepting = false
        sink.handleBuffer(buffer(100, 200), 0, 1)
        sink.flush(); receiver.accepting = true
        sink.handleBuffer(buffer(7, 8), 60_000_000, 1)
        assertEquals(listOf<Short>(7, 8), receiver.samples)
        assertEquals(60_000_000, sink.getCurrentPositionUs(false))
        sink.playToEndOfStream(); assertFalse(sink.isEnded)
        receiver.samples.clear(); assertTrue(sink.isEnded)
    }
    @Test fun explicitLocalSwitchReturnsPcmToLocalSink() {
        val receiver = Receiver()
        var selected: AirPlayAudioOutput? = receiver
        var localBuffers = 0
        val sink = AirPlayAudioSink(local { localBuffers++ }) { selected }
        sink.configure(format(), 0, null)
        sink.handleBuffer(buffer(1, 2), 0, 1)
        selected = null; sink.flush(); sink.configure(format(), 0, null)
        sink.handleBuffer(buffer(3, 4), 0, 1)
        assertEquals(1, localBuffers)
        assertTrue(receiver.samples.isEmpty())
    }
}
