package com.seasonyuu.fnmusic.core.automix

import kotlin.math.PI
import kotlin.math.cos

/** HT Demucs v2 ONNX tensor ABI: orthonormal STFT, periodic Hann, reflected edges. */
internal class DemucsSpectrum {
    private val fft = Fourier(4096)
    private val hann = DoubleArray(4096) { (0.5 - 0.5 * cos(2 * PI * it / 4096)).toFloat().toDouble() }
    private val real = DoubleArray(4096)
    private val imaginary = DoubleArray(4096)
    private val normalization = DoubleArray(FRAMES).apply {
        for (frame in indices) {
            val padded = frame + 3584
            val first = ((padded - 4095).coerceAtLeast(0) + 1023) / 1024
            val last = (padded / 1024).coerceAtMost(CELLS + 3)
            for (cell in first..last) this[frame] += hann[padded - cell * 1024].let { it * it }
        }
    }
    fun forward(planar: FloatArray): FloatArray {
        require(planar.size == FRAMES * 2)
        val result = FloatArray(4 * BINS * CELLS)
        for (cell in 0 until CELLS) {
            for (channel in 0..1) {
                for (i in real.indices) {
                    val source = cell * 1024 + i - 1536
                    val reflected = when {
                        source < 0 -> -source
                        source >= FRAMES -> 2 * FRAMES - 2 - source
                        else -> source
                    }
                    real[i] = (planar[channel * FRAMES + reflected] * hann[i]).toFloat().toDouble()
                }
                imaginary.fill(0.0)
                fft.transform(real, imaginary)
                val base = channel * 2 * BINS * CELLS + cell
                for (bin in 0 until BINS) {
                    result[base + bin * CELLS] = (real[bin] / 64).toFloat()
                    result[base + (BINS + bin) * CELLS] = (imaginary[bin] / 64).toFloat()
                }
            }
        }
        return result
    }
    /** Returns interleaved drums, bass, vocals; other is reconstructed from the original mix. */
    fun reconstruct(time: FloatArray, frequency: FloatArray): FloatArray {
        require(time.size == 8 * FRAMES && frequency.size == 16 * BINS * CELLS)
        val output = FloatArray(FRAMES * 6)
        val sources = intArrayOf(0, 1, 3)
        for (lane in 0..5) {
            val sourceChannel = sources[lane / 2] * 2 + lane % 2
            val accumulated = DoubleArray(FRAMES)
            for (cell in 0 until CELLS) {
                real.fill(0.0); imaginary.fill(0.0)
                val start = sourceChannel * 2 * BINS * CELLS + cell
                for (bin in 0 until BINS) {
                    real[bin] = frequency[start + bin * CELLS].toDouble()
                    imaginary[bin] = frequency[start + (BINS + bin) * CELLS].toDouble()
                    if (bin != 0) { real[4096 - bin] = real[bin]; imaginary[4096 - bin] = -imaginary[bin] }
                }
                fft.transform(real, imaginary, inverse = true)
                for (i in real.indices) {
                    val frame = cell * 1024 + i - 1536
                    if (frame in 0 until FRAMES) accumulated[frame] += real[i] * 64 * hann[i]
                }
            }
            for (frame in 0 until FRAMES) {
                output[frame * 6 + lane] = (accumulated[frame] / normalization[frame] + time[sourceChannel * FRAMES + frame]).toFloat()
            }
        }
        return output
    }
    companion object {
        const val FRAMES = 172032
        const val BINS = 2048
        const val CELLS = 168
    }
}
