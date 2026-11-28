package com.seasonyuu.fnmusic.core.player

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import com.seasonyuu.fnmusic.core.model.EqualizerPreset
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

@androidx.annotation.OptIn(UnstableApi::class)
class EqualizerAudioProcessorTest {
    @Test fun emptyDrainsAndFlushPreserveNeutralSamples() {
        val processor = EqualizerAudioProcessor { EqualizerSettings() }
        processor.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT))
        repeat(2) {
            processor.flush()
            processor.queueInput(AudioProcessor.EMPTY_BUFFER)
            assertFalse(processor.output.hasRemaining())
            val input = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
            input.putShort(1400).putShort(-32000).flip()
            processor.queueInput(input)
            assertFalse(input.hasRemaining())
            val output = processor.output
            assertEquals(1400.toShort(), output.short)
            assertEquals((-32000).toShort(), output.short)
            processor.queueEndOfStream()
            assertTrue(processor.isEnded)
        }
        processor.reset()
    }

    @Test fun tenBandsKeepUpWithARealStereoAudioTrack() {
        assumeTrue(Build.HARDWARE in listOf("ranchu", "goldfish"))
        val rate = 48000
        val frames = 480
        val format = AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val minBytes = AudioTrack.getMinBufferSize(rate, format.channelMask, format.encoding)
        val track = AudioTrack.Builder().setAudioFormat(format)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setBufferSizeInBytes(max(minBytes * 2, frames * 4 * 8)).build()
        val settings = EqualizerSettings(true, EqualizerPreset.Custom, listOf(4, 2, -1, 3, -2, 1, 3, 4, -1, 2))
        val processor = EqualizerAudioProcessor { settings }
        val input = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        repeat(frames) { val sample = (1000 * sin(it * 2 * PI / 48)).toInt().toShort(); input.putShort(sample).putShort(sample) }
        val times = LongArray(300)
        var baseline = 0
        try {
            processor.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_16BIT))
            processor.flush()
            track.setVolume(0f)
            track.play()
            for (i in times.indices) {
                input.rewind()
                val start = System.nanoTime()
                processor.queueInput(input)
                times[i] = System.nanoTime() - start
                val output = processor.output
                while (output.hasRemaining()) assertTrue(track.write(output, output.remaining(), AudioTrack.WRITE_BLOCKING) > 0)
                if (i == 50) baseline = track.underrunCount
            }
            val p99 = times.drop(51).sorted().let { it[it.size * 99 / 100] }
            val underruns = track.underrunCount - baseline
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                putLong("eq_10ms_buffer_p99_us", p99 / 1000)
                putInt("eq_steady_state_underruns", underruns)
            })
            assertTrue("Processing a 10 ms buffer took ${p99 / 1000} us at p99", p99 < 10_000_000L)
            assertEquals(0, underruns)
        } finally {
            track.release()
            processor.reset()
        }
    }
}
