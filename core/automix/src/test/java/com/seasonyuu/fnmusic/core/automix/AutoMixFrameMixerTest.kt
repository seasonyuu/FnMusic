package com.seasonyuu.fnmusic.core.automix

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class AutoMixFrameMixerTest {
    @Test fun residualReconstructionPreservesOriginalAtEqualGains() {
        for (gain in listOf(0.0, .1, .8, 1.0)) {
            val gains = DoubleArray(8) { gain }
            assertEquals(.37 * gain, AutoMixFrameMixer.reconstruct(.37, -.6, .1, 1.4, gains, 0), 1e-12)
        }
    }
    @Test fun envelopesHaveBoundedPowerAndEndpointsRestoreOriginal() {
        val arrangement = AutoMixArrangement(AutoMixCandidate(10000.0, 0.0, 8000.0, 1.0, AutoMixStrategy.Bridge), List(8) { StemEnvelope(2000.0, 6000.0) }, 2.0)
        val gains = DoubleArray(8)
        for (time in 0..8000 step 31) {
            AutoMixFrameMixer.gains(arrangement.envelopes, time.toDouble(), gains)
            for (i in 0..3) assertTrue(gains[i].pow(2) + gains[i + 4].pow(2) <= 1 + 1e-12)
        }
        val frame = FloatArray(16) { .01f * it }.apply { this[0] = .2f; this[1] = -.3f; this[8] = -.1f; this[9] = .4f }
        val result = FloatArray(2)
        val mixer = AutoMixFrameMixer(arrangement, 44100)
        mixer.mix(frame, 0.0, result)
        assertEquals(frame[0], result[0], 1e-6f); assertEquals(frame[1], result[1], 1e-6f)
        mixer.mix(frame, 8000.0, result)
        assertEquals(frame[8], result[0], 1e-6f); assertEquals(frame[9], result[1], 1e-6f)
    }
    @Test fun kickResidualSeparatesBassFromHighFrequency() {
        fun energy(hz: Double): Double {
            val split = KickSplit(44100)
            var sum = 0.0
            for (i in 0 until 44100) {
                val x = sin(2 * PI * hz * i / 44100)
                val low = split.low(x, 0)
                if (i >= 4410) sum += low * low
            }
            return sum / 39690
        }
        assertTrue(energy(60.0) > .4)
        assertTrue(energy(5000.0) < .001)
    }
}
