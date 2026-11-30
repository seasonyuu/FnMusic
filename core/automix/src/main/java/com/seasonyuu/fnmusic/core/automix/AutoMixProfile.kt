package com.seasonyuu.fnmusic.core.automix

import kotlin.math.*

data class BeatGrid(val periodMs: Double? = null, val stability: Double = 0.0,
    val startMs: Double? = null, val endMs: Double? = null)

data class AutoMixProfile(
    val startMs: Double,
    val endMs: Double,
    val firstAudibleMs: Double,
    val lastAudibleMs: Double,
    val bodyEndMs: Double,
    val grid: BeatGrid,
    val downbeats: List<Double>,
    val levels: DoubleArray,
    val chroma: DoubleArray,
    val boundaries: List<Double>,
) {
    data class Window(val level: Double, val chroma: DoubleArray)
    fun measure(start: Double, end: Double): Window {
        val first = floor((start - startMs) / 100).toInt().coerceIn(0, levels.size)
        val last = ceil((end - startMs) / 100).toInt().coerceIn(first, levels.size)
        val level = levels.copyOfRange(first, last).quantile(.65).coerceAtLeast(.001)
        val pitch = DoubleArray(12)
        for (i in first until last) if (levels[i] >= level * .25) for (c in 0..11) pitch[c] += chroma[i * 12 + c]
        normalize(pitch)
        return Window(level, pitch)
    }
}

internal fun DoubleArray.quantile(fraction: Double): Double = if (isEmpty()) 0.0 else sortedArray()[(size * fraction).toInt().coerceAtMost(lastIndex)]
internal fun normalize(values: DoubleArray) {
    val norm = sqrt(values.sumOf { it * it })
    if (norm > 1e-8) for (i in values.indices) values[i] /= norm
}

internal object BeatEvidence {
    fun peaks(logits: FloatArray): List<Double> {
        val groups = mutableListOf<MutableList<Int>>()
        for (i in logits.indices) {
            val value = logits[i]
            if (!value.isFinite() || value <= 0 || (max(0, i - 3)..min(logits.lastIndex, i + 3)).any { logits[it] > value }) continue
            if (groups.lastOrNull()?.last()?.let { i - it == 1 } != true) groups += mutableListOf<Int>()
            groups.last().add(i)
        }
        return groups.map { it.average() * 20 }
    }
    fun fit(beats: List<Double>, tail: Boolean): BeatGrid {
        if (beats.size < 8) return BeatGrid()
        val distances = beats.zipWithNext { a, b -> b - a }.toDoubleArray()
        val median = distances.quantile(.5)
        if (median !in 250.0..1500.0) return BeatGrid()
        var begin = 0
        var best = 0..0
        for (end in 1 until beats.size) {
            if (abs(distances[end - 1] - median) > max(40.0, median * .06)) begin = end
            if (end - begin >= 7 && beats[end] - beats[begin] >= 3000 && (tail || end - begin > best.last - best.first)) best = begin..end
        }
        if (best.last - best.first < 7) return BeatGrid()
        val subset = beats.slice(best)
        val x = subset.lastIndex / 2.0
        val y = subset.average()
        val numerator = subset.indices.sumOf { (it - x) * (subset[it] - y) }
        val denominator = subset.indices.sumOf { (it - x).pow(2) }
        val period = numerator / denominator
        val stable = subset.indices.count { abs(subset[it] - y - (it - x) * period) <= max(40.0, period * .06) }.toDouble() / subset.size
        return BeatGrid(period, stable, subset.first(), subset.last())
    }
}
