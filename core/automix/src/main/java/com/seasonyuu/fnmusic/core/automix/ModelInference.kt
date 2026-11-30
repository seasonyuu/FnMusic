package com.seasonyuu.fnmusic.core.automix

import kotlin.math.max
import kotlin.math.sqrt

/** Fixed model contexts and overlap-add, independent of playback and Android lifecycle. */
internal object ModelInference {
    fun beats(session: ModelSession, mel: FloatArray, checkCancelled: () -> Unit): FloatArray {
        require(mel.size % 128 == 0)
        val frames = mel.size / 128
        require(frames in 1488..2002)
        val predictions = FloatArray(frames * 2) { -1000f }
        val origins = if (frames == 1488) listOf(-6) else listOf(frames - 1494, -6)
        for (origin in origins) {
            checkCancelled()
            val input = FloatArray(1500 * 128)
            val left = max(0, origin)
            val right = minOf(frames, origin + 1500)
            mel.copyInto(input, (left - origin) * 128, left * 128, right * 128)
            val result = session.predict(mapOf("spectrogram" to (input to longArrayOf(1, 1500, 128))))
            check(result.size == 2 && result.all { it.size == 1500 }) { "节拍输出尺寸错误" }
            for (frame in 6 until 1494) {
                for (lane in 0..1) predictions[(origin + frame) * 2 + lane] = result[lane][frame]
            }
        }
        check(predictions.all { it.isFinite() })
        return predictions
    }

    data class Separation(val stems: FloatArray, val vocalLevels: FloatArray)

    fun separate(session: ModelSession, stereo: FloatArray, checkCancelled: () -> Unit): Separation {
        require(stereo.size % 2 == 0)
        val frames = stereo.size / 2
        require(frames in 88200..1058444)
        var sum = 0.0
        for (f in 0 until frames) sum += (stereo[f * 2] + stereo[f * 2 + 1]) * 0.5
        val mean = (sum / frames).toFloat()
        var variance = 0.0
        for (f in 0 until frames) {
            val delta = (stereo[f * 2] + stereo[f * 2 + 1]) * 0.5f - mean
            variance += delta.toDouble() * delta
        }
        val scale = sqrt(variance / (frames - 1)).toFloat().coerceAtLeast(1e-8f)
        val accumulated = FloatArray(frames * 6)
        val weights = FloatArray(frames)
        val spectral = DemucsSpectrum()
        val segment = DemucsSpectrum.FRAMES
        for (start in 0 until frames step segment * 3 / 4) {
            checkCancelled()
            val length = minOf(segment, frames - start)
            val padding = (segment - length) / 2
            val input = FloatArray(segment * 2)
            for (f in 0 until segment) {
                val at = start + f - padding
                if (at in 0 until frames) for (c in 0..1) input[c * segment + f] = (stereo[at * 2 + c] - mean) / scale
            }
            val result = session.predict(mapOf(
                "waveform" to (input to longArrayOf(1, 2, segment.toLong())),
                "spectrum" to (spectral.forward(input) to longArrayOf(1, 4, 2048, 168)),
            ))
            check(result.size == 2)
            val separated = spectral.reconstruct(result[0], result[1])
            for (f in 0 until length) {
                val w = minOf(f + 1, segment - f).toFloat() / (segment / 2)
                val at = start + f
                weights[at] += w
                for (lane in 0..5) accumulated[at * 6 + lane] += separated[(f + padding) * 6 + lane] * w
            }
        }
        for (f in 0 until frames) for (lane in 0..5) {
            val at = f * 6 + lane
            accumulated[at] = accumulated[at] / weights[f] * scale + mean
            check(accumulated[at].isFinite()) { "声部包含无效采样" }
        }
        val levels = FloatArray((frames + 4409) / 4410) { bin ->
            val end = minOf(frames, (bin + 1) * 4410)
            var energy = 0.0
            for (f in bin * 4410 until end) for (lane in 4..5) {
                val v = accumulated[f * 6 + lane].toDouble()
                energy += v * v
            }
            sqrt(energy / ((end - bin * 4410) * 2)).toFloat()
        }
        return Separation(accumulated, levels)
    }
}
