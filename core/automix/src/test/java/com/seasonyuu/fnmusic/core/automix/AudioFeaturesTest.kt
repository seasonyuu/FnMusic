package com.seasonyuu.fnmusic.core.automix

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class AudioFeaturesTest {
    @Test fun silenceAndToneUseTrainingScale() {
        val silence = FeatureExtractor.extract(FloatArray(22050 * 4), 1000.0)
        assertEquals(101 * 128, silence.mel.size)
        assertTrue(silence.mel.all { abs(it - 1e-7f) < 1e-10f })
        assertTrue(silence.chroma.all { it == 0.0 })
        val tone = FloatArray(22050 * 4) { sin(2 * PI * 440 * (it / 2) / 22050).toFloat() }
        val features = FeatureExtractor.extract(tone, 0.0)
        val peak = (0..127).maxBy { features.mel[50 * 128 + it] }
        assertTrue(peak in 14..21)
        assertEquals(9, (0..11).maxBy { features.chroma[10 * 12 + it] })
        assertEquals(1.0, sqrt((0..11).sumOf { features.chroma[10 * 12 + it].pow(2) }), 1e-6)
    }
    @Test fun octavePreservesChromaButSemitoneDoesNot() {
        fun chord(shift: Int): DoubleArray {
            val data = FloatArray(22050 * 4) { i ->
                listOf(48, 52, 55).sumOf { note -> sin(2 * PI * 440 * 2.0.pow((note + shift - 69) / 12.0) * (i / 2) / 22050) / 3 }.toFloat()
            }
            return FeatureExtractor.extract(data, 0.0).chroma.copyOfRange(120, 132)
        }
        val base = chord(0); val half = chord(1); val octave = chord(12)
        assertTrue(base.indices.sumOf { base[it] * half[it] } < .2)
        assertTrue(base.indices.sumOf { base[it] * octave[it] } > .98)
    }
}
