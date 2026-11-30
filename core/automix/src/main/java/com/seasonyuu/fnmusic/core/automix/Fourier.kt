package com.seasonyuu.fnmusic.core.automix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** In-place radix-2 DFT. Scratch storage belongs to one analysis task, never the audio thread. */
internal class Fourier(val size: Int) {
    private val reversal = IntArray(size)
    private val cosine = DoubleArray(size / 2) { cos(2 * PI * it / size) }
    private val sine = DoubleArray(size / 2) { sin(2 * PI * it / size) }
    init {
        require(size >= 2 && size.countOneBits() == 1)
        val shift = 32 - size.countTrailingZeroBits()
        for (i in reversal.indices) reversal[i] = Integer.reverse(i) ushr shift
    }
    fun transform(real: DoubleArray, imaginary: DoubleArray, inverse: Boolean = false) {
        require(real.size == size && imaginary.size == size)
        for (i in 0 until size) {
            val j = reversal[i]
            if (j > i) {
                val r = real[i]; real[i] = real[j]; real[j] = r
                val m = imaginary[i]; imaginary[i] = imaginary[j]; imaginary[j] = m
            }
        }
        var span = 2
        while (span <= size) {
            val half = span / 2
            val stride = size / span
            for (base in 0 until size step span) {
                for (offset in 0 until half) {
                    val root = offset * stride
                    val c = cosine[root]
                    val s = if (inverse) sine[root] else -sine[root]
                    val a = base + offset
                    val b = a + half
                    val r = real[b] * c - imaginary[b] * s
                    val m = real[b] * s + imaginary[b] * c
                    real[b] = real[a] - r; imaginary[b] = imaginary[a] - m
                    real[a] += r; imaginary[a] += m
                }
            }
            span *= 2
        }
        if (inverse) for (i in 0 until size) {
            real[i] /= size; imaginary[i] /= size
        }
    }
}
