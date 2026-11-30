package com.seasonyuu.fnmusic.core.automix

import kotlin.math.*

enum class AutoMixStrategy { Phrase, Handoff, Bridge }
data class AutoMixCandidate(val outStartMs: Double, val inStartMs: Double, val durationMs: Double,
    val outgoingRate: Double, val strategy: AutoMixStrategy)
data class StemEnvelope(val startMs: Double, val endMs: Double) {
    init { require(startMs.isFinite() && endMs.isFinite() && endMs > startMs) }
    fun phase(timeMs: Double) = ((timeMs - startMs) / (endMs - startMs)).coerceIn(0.0, 1.0)
}
data class AutoMixArrangement(val candidate: AutoMixCandidate, val envelopes: List<StemEnvelope>, val levelRatio: Double = 1.0) {
    init { require(envelopes.size == 8); require(levelRatio in .5..2.0) }
}

/** Pure bounded planner. All times refer to source audio, except envelope times and duration. */
object AutoMixPlanner {
    const val MAX_MIX_MS = 18_000.0
    fun allowed(speed: Float, pitch: Float) = abs(speed - 1f) < .0001f && pitch == 1f

    fun plan(outgoing: AutoMixProfile, incoming: AutoMixProfile, currentEndMs: Double): AutoMixCandidate? {
        if (!valid(outgoing) || !valid(incoming) || !currentEndMs.isFinite()) return null
        return synchronizedCandidate(outgoing, incoming, currentEndMs) ?: bridge(outgoing, incoming, currentEndMs)
    }
    private fun valid(profile: AutoMixProfile) = profile.startMs.isFinite() && profile.endMs.isFinite() &&
        profile.endMs > profile.startMs && profile.levels.isNotEmpty() && profile.chroma.size == profile.levels.size * 12 &&
        profile.levels.all { it.isFinite() && it >= 0 } && profile.chroma.all { it.isFinite() } && profile.downbeats.all { it.isFinite() }

    private fun trusted(profile: AutoMixProfile): List<Double> {
        val grid = profile.grid
        val period = grid.periodMs ?: return emptyList()
        val begin = grid.startMs ?: return emptyList()
        val end = grid.endMs ?: return emptyList()
        val times = profile.downbeats.filter { it in begin..end }
        return times.filter { anchor ->
            times.mapNotNull { other ->
                val distance = other - anchor
                val bars = floor(distance / (period * 4) + .5).toInt()
                if (abs(bars) in 1..2 && abs(distance - bars * period * 4) <= max(40.0, period * .06)) bars else null
            }.distinct().size >= 2
        }
    }
    private fun synchronizedCandidate(out: AutoMixProfile, into: AutoMixProfile, end: Double): AutoMixCandidate? {
        val a = out.grid; val b = into.grid
        val p = a.periodMs ?: return null; val q = b.periodMs ?: return null
        if (p <= 0 || q <= 0 || a.stability < .85 || b.stability < .85 || a.startMs == null || a.endMs == null || b.startMs == null || b.endMs == null) return null
        val rate = listOf(.5, 1.0, 2.0).map { p / q * it }.minBy { abs(ln(it)) }
        if (abs(rate - 1) > .08 + 1e-9) return null
        val beat = max(p / rate, q)
        val bar = beat * 4
        val finishLimit = minOf(end, out.lastAudibleMs + 200, out.endMs)
        val entry = max(into.startMs, into.firstAudibleMs - 100)
        val body = min(finishLimit, out.bodyEndMs + 300)
        val firstDownbeat = trusted(into).firstOrNull { it >= max(entry, b.startMs) } ?: return null
        val preferredEntry = if (firstDownbeat > entry + bar) firstDownbeat else entry
        val outLevel = out.measure(out.startMs, body).level
        val inLevel = into.measure(entry, into.endMs).level
        for (cue in listOf(preferredEntry, firstDownbeat).distinct()) {
            var chosen: AutoMixCandidate? = null
            var best = Double.POSITIVE_INFINITY
            for (bars in listOf(8, 4, 2)) {
                val ideal = bars * bar
                if (ideal !in 3500.0..MAX_MIX_MS || cue + ideal > min(into.endMs - 300, b.endMs + beat)) continue
                for (anchor in trusted(out)) {
                    val start = anchor - (firstDownbeat - cue) * rate
                    val length = min(ideal, (finishLimit - start) / rate)
                    val finish = start + length * rate
                    if (start < out.startMs + 200 || anchor < a.startMs || ideal - length > 20 || length < 3500 ||
                        start + bar * rate > a.endMs + p || finish < body - p * 2 || finish < end - 16000) continue
                    val left = out.measure(start, finish)
                    val right = into.measure(cue, cue + length)
                    val affinity = if (left.chroma.any { it != 0.0 } && right.chroma.any { it != 0.0 })
                        left.chroma.indices.sumOf { left.chroma[it] * right.chroma[it] } else .75
                    val preferred = if (affinity >= .7) 16000.0 else 8000.0
                    val boundary = out.boundaries.minOfOrNull { abs(it - (start + finish) / 2) / bar } ?: 0.0
                    val score = abs(length - preferred) / preferred + .2 * abs(finish - body) / bar +
                        .4 * (max(0.0, ln(outLevel / left.level)) + max(0.0, ln(inLevel / right.level))) +
                        .1 * abs(ln(left.level / right.level)) + .1 * min(2.0, boundary) + (1 - affinity) * length / 8000
                    if (score < best) {
                        best = score
                        chosen = AutoMixCandidate(start, cue, length, rate, if (affinity >= .7) AutoMixStrategy.Phrase else AutoMixStrategy.Handoff)
                    }
                }
            }
            if (chosen != null) return chosen
        }
        return null
    }
    private fun bridge(out: AutoMixProfile, into: AutoMixProfile, end: Double): AutoMixCandidate? {
        val p = out.grid.periodMs ?: return null; val q = into.grid.periodMs ?: return null
        if (p <= 0 || q <= 0 || out.grid.stability < .85 || into.grid.stability < .85 ||
            listOf(.5, 1.0, 2.0).minOf { abs(p / q * it - 1) } > .25 + 1e-9) return null
        val finish = minOf(end, out.lastAudibleMs + 200, out.endMs)
        val entry = max(into.startMs, into.firstAudibleMs - 100)
        val body = min(finish, out.bodyEndMs + 300)
        val bar = q * 4
        val room = minOf(q * 20, MAX_MIX_MS, finish - out.startMs - 200, into.endMs - 300 - entry)
        val length = floor(room / bar) * bar
        if (length < max(3500.0, bar * 2)) return null
        return AutoMixCandidate(max(out.startMs + 200, min(finish, body + length / 2) - length), entry, length, 1.0, AutoMixStrategy.Bridge)
    }

    fun arrange(plan: AutoMixCandidate, out: AutoMixProfile, into: AutoMixProfile): AutoMixArrangement {
        val d = plan.durationMs
        val spans: List<StemEnvelope>
        if (plan.strategy == AutoMixStrategy.Bridge) {
            val swap = into.downbeats.map { it - plan.inStartMs }.filter { it in d * .3..d * .6 }.minByOrNull { abs(it - d * .45) } ?: d * .45
            val rhythm = StemEnvelope(swap - 125, swap + 125)
            val voice = StemEnvelope(swap, swap + 600)
            spans = listOf(rhythm, rhythm, voice, StemEnvelope(d * .35, d), rhythm, rhythm, voice, StemEnvelope(0.0, d * .6))
        } else {
            val beat = max(out.grid.periodMs!! / plan.outgoingRate, into.grid.periodMs!!)
            val bar = beat * 4
            val gridEnd = (out.grid.endMs!! - plan.outStartMs) / plan.outgoingRate
            val target = min(max(d * .4, d - bar * 2.5), gridEnd)
            val drums = into.downbeats.map { it - plan.inStartMs }.filter { it in beat..min(d * .65, gridEnd) }.minByOrNull { abs(it - target) } ?: target
            val bass = min(d * .8, drums + bar)
            val halfWidth = min(400.0, beat / 2) / 2
            val melody = StemEnvelope(max(0.0, bass - beat), min(d, bass + beat))
            spans = listOf(
                StemEnvelope(drums - halfWidth, drums + halfWidth), StemEnvelope(bass - halfWidth, bass + halfWidth),
                StemEnvelope(drums, min(d, drums + bar / 2)),
                if (plan.strategy == AutoMixStrategy.Handoff) melody else StemEnvelope(max(0.0, drums - bar), d),
                StemEnvelope(max(0.0, drums - bar * 2), drums + halfWidth), StemEnvelope(bass - halfWidth, bass + halfWidth),
                StemEnvelope(min(d - 200, drums + bar / 2), min(d, drums + bar / 2 + 300)),
                if (plan.strategy == AutoMixStrategy.Handoff) melody else StemEnvelope(0.0, min(d, drums + bar)),
            )
        }
        return AutoMixArrangement(plan, spans)
    }
}
