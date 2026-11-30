package com.seasonyuu.fnmusic.core.automix

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class DemucsSpectrumTest {
    @Test fun transformInvertsAndLocatesSinusoid() {
        val fft = Fourier(1024)
        val real = DoubleArray(1024) { sin(2 * PI * 32 * it / 1024) }
        val input = real.copyOf()
        val imaginary = DoubleArray(1024)
        fft.transform(real, imaginary)
        assertEquals(-512.0, imaginary[32], 1e-8)
        fft.transform(real, imaginary, inverse = true)
        for (i in real.indices) assertEquals(input[i], real[i], 1e-10)
    }
    @Test fun demucsTensorLayoutAndInteriorReconstruction() {
        val n = DemucsSpectrum.FRAMES
        val input = FloatArray(n * 2) { if (it < n) sin(2 * PI * 32 * it / 4096).toFloat() else .25f }
        val spectral = DemucsSpectrum()
        val spectrum = spectral.forward(input)
        val cells = DemucsSpectrum.CELLS
        for (t in listOf(4, 60, cells - 4)) {
            assertEquals(-16f, spectrum[(2048 + 32) * cells + t], 1e-4f)
            assertEquals(8f, spectrum[4096 * cells + t], 1e-4f)
        }
        val predictions = FloatArray(spectrum.size * 4)
        for (stem in listOf(0, 1, 3)) spectrum.copyInto(predictions, stem * spectrum.size)
        val reconstructed = spectral.reconstruct(FloatArray(n * 8), predictions)
        for (f in 4096 until n - 4096 step 137) for (lane in 0..5) {
            assertEquals(input[(lane % 2) * n + f], reconstructed[f * 6 + lane], 2e-5f)
        }
        assertTrue(reconstructed.all { it.isFinite() })
    }
}
