package com.seasonyuu.fnmusic.core.automix

import kotlin.math.*

/** One frame is original/drums/bass/vocals stereo for the outgoing, then incoming track. */
class AutoMixFrameMixer(private val arrangement: AutoMixArrangement, sampleRate: Int) {
    private val gain = DoubleArray(8)
    private val split = KickSplit(sampleRate)
    fun mix(frame: FloatArray, timeMs: Double, output: FloatArray) {
        require(frame.size >= 16 && output.size >= 2)
        val progress = (timeMs / arrangement.candidate.durationMs).coerceIn(0.0, 1.0)
        gains(arrangement.envelopes, timeMs, gain)
        val incomingKick = sin(arrangement.envelopes[0].phase(timeMs) * PI / 2)
        val outLevel = 1 + (min(arrangement.levelRatio, 1.0) - 1) * progress
        val inInitial = min(1 / arrangement.levelRatio, 1.0)
        val inLevel = inInitial + (1 - inInitial) * progress
        for (c in 0..1) {
            val out = reconstruct(frame[c].toDouble(), frame[2 + c].toDouble(), frame[4 + c].toDouble(), frame[6 + c].toDouble(), gain, 0)
            var into = reconstruct(frame[8 + c].toDouble(), frame[10 + c].toDouble(), frame[12 + c].toDouble(), frame[14 + c].toDouble(), gain, 4)
            into += (incomingKick - gain[4]) * split.low(frame[10 + c].toDouble(), c)
            output[c] = (out * outLevel + into * inLevel).toFloat()
        }
    }
    companion object {
        fun gains(envelopes: List<StemEnvelope>, timeMs: Double, target: DoubleArray) {
            for (stem in 0..3) {
                val outPhase = envelopes[stem].phase(timeMs)
                val inPhase = envelopes[stem + 4].phase(timeMs)
                val out = if (stem == 1) 1 - outPhase else cos(outPhase * PI / 2)
                val into = when (stem) { 0 -> sin(inPhase * PI / 2).pow(2); 1 -> inPhase; else -> sin(inPhase * PI / 2) }
                val norm = max(1.0, hypot(out, into))
                target[stem] = out / norm; target[stem + 4] = into / norm
            }
        }
        internal fun reconstruct(original: Double, drums: Double, bass: Double, vocals: Double, gains: DoubleArray, offset: Int) =
            gains[offset + 3] * original + (gains[offset] - gains[offset + 3]) * drums +
                (gains[offset + 1] - gains[offset + 3]) * bass + (gains[offset + 2] - gains[offset + 3]) * vocals
    }
}

internal class KickSplit(sampleRate: Int) {
    private val omega = 2 * PI * 150 / sampleRate
    private val alpha = sin(omega) / sqrt(2.0)
    private val b0 = (1 + cos(omega)) / (2 * (1 + alpha))
    private val a1 = -2 * cos(omega) / (1 + alpha)
    private val a2 = (1 - alpha) / (1 + alpha)
    private val history = Array(2) { DoubleArray(4) }
    fun low(sample: Double, channel: Int): Double {
        val h = history[channel]
        val high = b0 * (sample - 2 * h[0] + h[1]) - a1 * h[2] - a2 * h[3]
        h[1] = h[0]; h[0] = sample; h[3] = h[2]; h[2] = high
        return sample - high
    }
}
