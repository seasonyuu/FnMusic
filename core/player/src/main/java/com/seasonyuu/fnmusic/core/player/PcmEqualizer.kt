package com.seasonyuu.fnmusic.core.player

import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import com.seasonyuu.fnmusic.core.model.equalizerFrequencies
import kotlin.math.*

/** One instance per stream. Change curves with a short crossfade between stable filters. */
internal class PcmEqualizer(private val rate: Int, private val channels: Int) {
    private val fadeFrames = (rate / 100).coerceAtLeast(1)
    private var remaining = 0
    private var channel = 0
    private var active: Bank? = null
    private var previous: Bank? = null
    private var applied: EqualizerSettings? = null

    fun configure(value: EqualizerSettings) {
        if (value == applied || remaining > 0) return
        val gains = value.gains
        previous = active
        active = if (value.enabled && gains.any { it != 0 }) Bank(rate, channels, gains) else null
        if (applied != null && (active != null || previous != null)) remaining = fadeFrames
        applied = value
    }

    val bypass get() = active == null && previous == null

    fun sample(input: Short): Short {
        if (bypass) return input
        return process(input.toDouble()).roundToInt().coerceIn(-32768, 32767).toShort()
    }

    /** Float mixing path keeps headroom until the shared output limiter and quantizer. */
    fun sample(input: Float): Float = if (bypass) input else process(input.toDouble()).toFloat()

    private fun process(dry: Double): Double {
        val filtered = active?.process(dry, channel) ?: dry
        val mixed = if (remaining == 0) filtered else {
            val old = previous?.process(dry, channel) ?: dry
            filtered + (old - filtered) * remaining / fadeFrames
        }
        if (++channel == channels) {
            channel = 0
            if (remaining > 0 && --remaining == 0) previous = null
        }
        return mixed
    }

    private class Bank(rate: Int, channels: Int, gains: List<Int>) {
        private val bands = equalizerFrequencies.mapIndexedNotNull { index, hz ->
            if (hz * 2 >= rate || gains[index] == 0) null else Band(rate, hz, gains[index], channels)
        }.toTypedArray()
        // Bound steady-state boost using the combined response, including overlapping bands.
        private val preamp: Double
        init {
            var peakSquared = 1.0
            fun measure(omega: Double) {
                val cos1 = cos(omega)
                val sinSquared = 1.0 - cos1 * cos1
                var power = 1.0
                for (band in bands) power *= band.power(cos1, sinSquared)
                peakSquared = max(peakSquared, power)
            }
            for (i in 0..256) measure(PI * (1.0 / 4096).pow(i / 256.0))
            for (hz in equalizerFrequencies) if (hz * 2 < rate) measure(2 * PI * hz / rate)
            preamp = 1 / sqrt(peakSquared)
        }
        fun process(input: Double, channel: Int): Double {
            var value = input * preamp
            for (band in bands) value = band.process(value, channel)
            return value
        }
    }

    /** RBJ peaking EQ with an octave-wide passband (Q approximately sqrt(2)). */
    private class Band(rate: Int, hz: Int, db: Int, channels: Int) {
        private val z1 = DoubleArray(channels)
        private val z2 = DoubleArray(channels)
        private val omega = 2 * PI * hz / rate
        private val a = 10.0.pow(db / 40.0)
        private val alpha = sin(omega) / (2 * sqrt(2.0))
        private val norm = 1 + alpha / a
        private val b0 = (1 + alpha * a) / norm
        private val b1 = -2 * cos(omega) / norm
        private val b2 = (1 - alpha * a) / norm
        private val a2 = (1 - alpha / a) / norm
        fun process(x: Double, channel: Int): Double {
            val y = x * b0 + z1[channel]
            z1[channel] = b1 * (x - y) + z2[channel]
            z2[channel] = b2 * x - a2 * y
            return y
        }
        fun power(cosine: Double, sinSquared: Double): Double {
            // Evaluate squared magnitudes directly to retain precision near DC and Nyquist.
            fun magnitude(first: Double, last: Double): Double {
                val real = (first + last) * cosine + b1
                val difference = first - last
                return real * real + difference * difference * sinSquared
            }
            return magnitude(b0, b2) / magnitude(1.0, a2)
        }
    }
}
