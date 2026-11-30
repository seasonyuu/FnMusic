package com.seasonyuu.fnmusic.core.player

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** Streaming windowed-sinc converter, with 16 source frames of lookahead and bounded history. */
internal class PcmRateConverter(private val source: PcmDecodeBuffer, private val outputRate: Int) {
    private val rate = source.sampleRate
    private val generation = source.generation
    private val history = FloatArray(64 * 2)
    private val frame = FloatArray(2)
    private var read = 0L
    private var output = 0L
    private var inputLength: Long? = null
    private val cutoff = minOf(1.0, outputRate.toDouble() / rate) * 0.94
    val invalidated get() = generation != source.generation
    val ended get() = invalidated || inputLength?.let { output * rate >= it * outputRate } == true

    init { require(rate > 0 && outputRate > 0) }

    fun next(result: FloatArray): Boolean {
        if (invalidated || ended) return false
        if (rate == outputRate) {
            if (source.readFrame(result)) { output++; return true }
            if (source.isDrained()) inputLength = output
            return false
        }
        val position = output.toDouble() * rate / outputRate
        val center = floor(position).toLong()
        while (read <= center + 16 && inputLength == null) {
            if (!source.readFrame(frame)) {
                if (source.isDrained()) inputLength = read else return false
            } else {
                val index = (read % 64).toInt() * 2
                history[index] = frame[0]; history[index + 1] = frame[1]
                read++
            }
        }
        if (ended) return false
        var left = 0.0; var right = 0.0; var sum = 0.0
        for (sample in center - 15..center + 16) {
            val distance = position - sample
            val x = PI * distance * cutoff
            val sinc = if (abs(x) < 1e-9) 1.0 else sin(x) / x
            val window = if (abs(distance) >= 16) 0.0 else (1 + cos(PI * distance / 16)) / 2
            val weight = cutoff * sinc * window
            sum += weight
            if (sample >= 0 && sample < read && sample >= read - 64) {
                val index = (sample % 64).toInt() * 2
                left += history[index] * weight; right += history[index + 1] * weight
            }
        }
        result[0] = (left / sum).toFloat(); result[1] = (right / sum).toFloat()
        output++
        return true
    }
}
