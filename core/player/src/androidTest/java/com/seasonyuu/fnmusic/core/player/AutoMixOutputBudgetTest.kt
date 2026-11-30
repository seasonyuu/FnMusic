package com.seasonyuu.fnmusic.core.player

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.seasonyuu.fnmusic.core.automix.*
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import org.junit.Assert.*
import org.junit.Test

class AutoMixOutputBudgetTest {
    @Test fun mixingEqualizationAndQuantizationFitTenMillisecondBlockBudget() {
        val arrangement = AutoMixArrangement(AutoMixCandidate(0.0, 0.0, 18000.0, 1.04, AutoMixStrategy.Phrase),
            List(8) { StemEnvelope(1000.0 + it * 100, 15000.0 + it * 100) })
        val mixer = AutoMixFrameMixer(arrangement, 48000)
        val equalizer = PcmEqualizer(48000, 2).apply { configure(EqualizerSettings(enabled = true,
            preset = com.seasonyuu.fnmusic.core.model.EqualizerPreset.Custom, custom = List(10) { if (it % 2 == 0) 3 else -3 })) }
        val stems = FloatArray(16) { (it + 1) * .005f }
        val frame = FloatArray(2)
        val samples = LongArray(1000)
        var checksum = 0L
        repeat(1200) { block ->
            val began = System.nanoTime()
            repeat(480) { i ->
                mixer.mix(stems, (block * 480 + i) / 48.0 % 18000, frame)
                checksum += PcmOutputPipeline.quantize(equalizer.sample(frame[0]))
                checksum += PcmOutputPipeline.quantize(equalizer.sample(frame[1]))
            }
            if (block >= 200) samples[block - 200] = System.nanoTime() - began
        }
        samples.sort()
        val p99Ms = samples[989] / 1_000_000.0
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("stream", "AutoMix DSP 10 ms / 480-frame blocks: p50=${samples[499] / 1_000_000.0} ms; p99=$p99Ms ms; checksum=$checksum\n")
        })
        assertTrue("DSP p99 exceeded block deadline: $p99Ms ms", p99Ms < 10)
        assertTrue(checksum != 0L)
    }
}
