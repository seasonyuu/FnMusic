package com.seasonyuu.fnmusic.core.automix

import kotlin.math.*

internal data class AudioFeatures(
    val startMs: Double,
    val endMs: Double,
    val firstAudibleMs: Double,
    val lastAudibleMs: Double,
    val mel: FloatArray,
    val levels: DoubleArray,
    val chroma: DoubleArray,
) {
    fun profile(scores: FloatArray, tail: Boolean): AutoMixProfile {
        require(scores.size == mel.size / 128 * 2)
        val beats = BeatEvidence.peaks(FloatArray(scores.size / 2) { scores[it * 2] }).map { it + startMs }
        val detected = BeatEvidence.peaks(FloatArray(scores.size / 2) { scores[it * 2 + 1] }).map { it + startMs }
        val grid = BeatEvidence.fit(beats, tail)
        val period = grid.periodMs
        val inGrid = if (period != null) beats.filter { it >= grid.startMs!! && it <= grid.endMs!! } else emptyList()
        val origin = if (period != null && inGrid.isNotEmpty()) inGrid.mapIndexed { i, t -> t - i * period }.average() else 0.0
        val downbeats = detected.mapNotNull { raw ->
            val near = beats.minByOrNull { abs(it - raw) } ?: return@mapNotNull null
            if (abs(near - raw) > 80) return@mapNotNull null
            if (period != null && near >= grid.startMs!! - 1 && near <= grid.endMs!! + 1)
                origin + floor((near - origin) / period + .5) * period else near
        }.distinct()
        val threshold = max(.001, levels.quantile(.8) * .25)
        var sustained = 0
        var bodyEnd = lastAudibleMs
        for (i in levels.indices) {
            sustained = if (levels[i] >= threshold) sustained + 1 else 0
            if (sustained >= 3) bodyEnd = min(endMs, startMs + (i + 1) * 100)
        }
        val novelty = DoubleArray(levels.size)
        for (i in 12 until levels.size - 12) {
            var distance = 0.0
            for (c in 0..11) {
                var delta = 0.0
                for (j in 0..11) delta += chroma[(i + j) * 12 + c] - chroma[(i - 12 + j) * 12 + c]
                distance += (delta / 12).pow(2)
            }
            val before = (i - 12 until i).sumOf { levels[it] }
            val after = (i until i + 12).sumOf { levels[it] }
            novelty[i] = sqrt(distance) + .3 * min(2.0, abs(ln((after + .01) / (before + .01))))
        }
        val boundaries = novelty.indices.filter { i -> novelty[i] > .35 &&
            (max(0, i - 15)..min(novelty.lastIndex, i + 15)).all { novelty[it] <= novelty[i] }
        }.map { startMs + it * 100 }
        return AutoMixProfile(startMs, endMs, firstAudibleMs, lastAudibleMs, bodyEnd, grid, downbeats, levels, chroma, boundaries)
    }
}

/** Musical features use the fixed 22.05 kHz training rate; no inference or decoder ownership here. */
internal object FeatureExtractor {
    private const val RATE = 22050
    fun extract(stereo: FloatArray, startMs: Double, checkCancelled: () -> Unit = {}): AudioFeatures {
        require(stereo.size % 2 == 0 && stereo.size / 2 in RATE * 2..RATE * 40)
        val n = stereo.size / 2
        val mono = FloatArray(n) { (stereo[it * 2] + stereo[it * 2 + 1]) * .5f }
        val first = (0 until n).firstOrNull { max(abs(stereo[it * 2]), abs(stereo[it * 2 + 1])) > .001f } ?: 0
        val last = (n - 1 downTo 0).firstOrNull { max(abs(stereo[it * 2]), abs(stereo[it * 2 + 1])) > .001f }?.plus(1) ?: 0
        val levels = DoubleArray((n + 2204) / 2205) { i ->
            val from = i * 2205
            val to = min(n, from + 2205)
            sqrt((from until to).sumOf { f -> stereo[f * 2].toDouble().pow(2) + stereo[f * 2 + 1].toDouble().pow(2) } / (2 * (to - from)))
        }
        val mel = mel(mono, checkCancelled)
        val chroma = chroma(mono, checkCancelled)
        return AudioFeatures(startMs, startMs + n * 1000.0 / RATE, startMs + first * 1000.0 / RATE,
            startMs + last * 1000.0 / RATE, mel, levels, chroma)
    }
    private fun reflect(index: Int, size: Int): Int {
        val positive = abs(index)
        return if (positive < size) positive else 2 * (size - 1) - positive
    }
    private fun mel(mono: FloatArray, check: () -> Unit): FloatArray {
        fun scale(hz: Double) = if (hz < 1000) hz * 3 / 200 else 15 + ln(hz / 1000) * 27 / ln(6.4)
        fun hz(mel: Double) = if (mel < 15) mel * 200 / 3 else 1000 * exp((mel - 15) * ln(6.4) / 27)
        val edges = DoubleArray(130) { hz(scale(30.0) + (scale(11000.0) - scale(30.0)) * it / 129) }
        val weights = Array(128) { band -> DoubleArray(513) { bin ->
            val frequency = bin * RATE / 1024.0
            min((frequency - edges[band]) / (edges[band + 1] - edges[band]),
                (edges[band + 2] - frequency) / (edges[band + 2] - edges[band + 1])).coerceAtLeast(0.0)
        } }
        val window = FloatArray(1024) { (.5 - .5 * cos(2 * PI * it / 1024)).toFloat() }
        val fft = Fourier(1024)
        val real = DoubleArray(1024); val imaginary = DoubleArray(1024); val magnitude = DoubleArray(513)
        val frames = mono.size / 441 + 1
        val result = FloatArray(frames * 128)
        for (frame in 0 until frames) {
            check()
            for (i in 0..1023) real[i] = (mono[reflect(frame * 441 + i - 512, mono.size)] * window[i]).toDouble()
            imaginary.fill(0.0); fft.transform(real, imaginary)
            for (bin in magnitude.indices) magnitude[bin] = hypot(real[bin], imaginary[bin]) / 32
            for (band in 0..127) {
                var energy = 0.0
                for (bin in magnitude.indices) energy += weights[band][bin] * magnitude[bin]
                result[frame * 128 + band] = ln1p(1000 * energy.coerceAtLeast(1e-10)).toFloat()
            }
        }
        return result
    }
    private fun chroma(mono: FloatArray, check: () -> Unit): DoubleArray {
        val fft = Fourier(4096)
        val window = FloatArray(4096) { (.5 - .5 * cos(2 * PI * it / 4096)).toFloat() }
        val real = DoubleArray(4096); val imaginary = DoubleArray(4096); val magnitude = DoubleArray(2049)
        val cells = (mono.size + 2204) / 2205
        val result = DoubleArray(cells * 12)
        for (cell in 0 until cells) {
            check()
            val center = cell * 2205 + RATE / 20
            for (i in 0..4095) real[i] = (mono[reflect(center + i - 2048, mono.size)] * window[i]).toDouble()
            imaginary.fill(0.0); fft.transform(real, imaginary)
            for (bin in magnitude.indices) magnitude[bin] = hypot(real[bin], imaginary[bin])
            val floor = magnitude.average() * 3
            val pitch = DoubleArray(12)
            for (bin in 1 until magnitude.lastIndex) {
                val peak = magnitude[bin]
                if (peak <= max(floor, max(magnitude[bin - 1], magnitude[bin + 1]))) continue
                val left = ln(max(magnitude[bin - 1], 1e-12)); val mid = ln(max(peak, 1e-12)); val right = ln(max(magnitude[bin + 1], 1e-12))
                val delta = (.5 * (left - right) / (left - 2 * mid + right)).coerceIn(-.5, .5)
                val frequency = (bin + delta) * RATE / 4096
                if (frequency !in 80.0..5000.0) continue
                val note = 69 + 12 * log2(frequency / 440)
                val lower = floor(note).toInt()
                val fraction = note - lower
                pitch[lower % 12] += sqrt(peak) * (1 - fraction)
                pitch[(lower + 1) % 12] += sqrt(peak) * fraction
            }
            normalize(pitch); pitch.copyInto(result, cell * 12)
        }
        return result
    }
}
