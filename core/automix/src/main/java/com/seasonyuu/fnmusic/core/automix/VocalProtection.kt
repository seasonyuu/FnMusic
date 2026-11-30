package com.seasonyuu.fnmusic.core.automix

import kotlin.math.*

data class VocalActivity(val startMs: Double, val weights: DoubleArray) {
    fun exposure(start: Double, end: Double): Double = weights.indices.sumOf { i ->
        val at = startMs + i * 100
        weights[i] * (min(end, at + 100) - max(start, at)).coerceAtLeast(0.0)
    }
}

object VocalProtection {
    fun measure(profile: AutoMixProfile, levels: DoubleArray, startMs: Double): VocalActivity {
        val reference = max(.01, levels.quantile(.9))
        val threshold = max(.003, reference * .06)
        val weights = DoubleArray(levels.size) { i ->
            val mix = profile.levels.getOrElse(floor((startMs + i * 100 - profile.startMs) / 100).toInt()) { 0.0 }
            if (levels[i] < threshold || mix < .003) 0.0 else min(1.0, (levels[i] / reference).pow(2)) * min(1.0, levels[i] / (mix * .45))
        }
        var cursor = 0
        while (cursor < weights.size) {
            if (weights[cursor] < .08) { cursor++; continue }
            val first = cursor
            while (cursor + 1 < weights.size && (cursor + 1..min(weights.lastIndex, cursor + 3)).any { weights[it] >= .08 }) cursor++
            if (cursor - first < 2) weights.fill(0.0, first, cursor + 1)
            cursor++
        }
        return VocalActivity(startMs, weights)
    }

    data class Result(val arrangement: AutoMixArrangement?, val lossMs: List<Double>)
    fun refine(candidate: AutoMixCandidate, out: AutoMixProfile, into: AutoMixProfile,
        outgoing: VocalActivity, incoming: VocalActivity): Result {
        val beat = if (candidate.strategy == AutoMixStrategy.Bridge) 500.0 else max(out.grid.periodMs!! / candidate.outgoingRate, into.grid.periodMs!!)
        var arrangement = handoff(AutoMixPlanner.arrange(candidate, out, into), outgoing, incoming, beat)
        if (candidate.strategy != AutoMixStrategy.Bridge) {
            val lostTail = outgoing.exposure(candidate.outStartMs + arrangement.envelopes[2].endMs * candidate.outgoingRate,
                candidate.outStartMs + candidate.durationMs * candidate.outgoingRate)
            val shorter = max(ceil(6000 / (beat * 4)) * beat * 4, floor(candidate.durationMs / (beat * 8) + .5) * beat * 4)
            val start = candidate.outStartMs + (candidate.durationMs - shorter) * candidate.outgoingRate
            if (lostTail > 1500 && shorter < candidate.durationMs && start + beat * 4 * candidate.outgoingRate <= out.grid.endMs!! + out.grid.periodMs!!) {
                arrangement = handoff(AutoMixPlanner.arrange(candidate.copy(outStartMs = start, durationMs = shorter), out, into), outgoing, incoming, beat)
            }
        }
        val loss = loss(arrangement, listOf(outgoing, incoming))
        return Result(arrangement.takeIf { loss.all { it <= 1000 } }, loss)
    }

    fun loss(arrangement: AutoMixArrangement, voices: List<VocalActivity>): List<Double> {
        val c = arrangement.candidate
        return voices.mapIndexed { side, voice ->
            val sourceStart = if (side == 0) c.outStartMs else c.inStartMs
            val speed = if (side == 0) c.outgoingRate else 1.0
            val envelope = arrangement.envelopes[side * 4 + 2]
            voice.weights.indices.sumOf { i ->
                val time = (voice.startMs + i * 100 + 50 - sourceStart) / speed
                if ((side == 0 && time < 0) || (side == 1 && time >= c.durationMs)) 0.0 else {
                    val phase = envelope.phase(time)
                    val gain = if (side == 0) cos(phase * PI / 2) else sin(phase * PI / 2)
                    voice.weights[i] * (1 - gain * gain) * 100
                }
            }
        }
    }

    private fun handoff(arrangement: AutoMixArrangement, outgoing: VocalActivity, incoming: VocalActivity, beat: Double): AutoMixArrangement {
        val plan = arrangement.candidate
        val width = min(plan.durationMs, (beat * 1.5).coerceIn(400.0, 900.0))
        val voices = listOf(outgoing, incoming).mapIndexed { side, voice ->
            val origin = if (side == 0) plan.outStartMs else plan.inStartMs
            val rate = if (side == 0) plan.outgoingRate else 1.0
            voice.weights.mapIndexed { i, weight -> ((voice.startMs + i * 100 + 50 - origin) / rate) to weight }
                .filter { it.first >= 0 && it.first < plan.durationMs }
        }
        var bestScore = Double.POSITIVE_INFINITY
        var chosen = StemEnvelope(0.0, width)
        var center = 0.0
        while (center <= plan.durationMs + 50) {
            val begin = (center - width / 2).coerceIn(0.0, plan.durationMs - width)
            val envelope = StemEnvelope(begin, begin + width)
            if (incoming.exposure(plan.inStartMs, plan.inStartMs + envelope.endMs) <= 1500) {
                var score = abs(center - plan.durationMs * .5) * .002
                for (side in 0..1) for ((time, weight) in voices[side]) {
                    val phase = envelope.phase(time)
                    val gain = if (side == 0) cos(phase * PI / 2) else sin(phase * PI / 2)
                    score += weight * (1 - gain * gain + sin(phase * PI).pow(2)) * 100
                }
                if (score < bestScore) { bestScore = score; chosen = envelope }
            }
            center += 100
        }
        return arrangement.copy(envelopes = arrangement.envelopes.mapIndexed { i, span -> if (i == 2 || i == 6) chosen else span })
    }
}
