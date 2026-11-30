package com.seasonyuu.fnmusic.core.automix

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.floor

/** Numeric results from the pinned reference; no upstream implementation is shipped in tests. */
class AutoMixReferenceTest {
    private fun profile(start: Double, period: Double, entry: Double, tone: Int, weak: Boolean): AutoMixProfile {
        val downbeats = (0..floor(40000 / (period * 4)).toInt()).map { start + it * period * 4 }
        return AutoMixProfile(start, start + 40000, start + entry, start + 40000, start + 38000,
            BeatGrid(period, 1.0, start, start + 40000), if (weak) downbeats.take(1) else downbeats,
            DoubleArray(400) { .2 }, DoubleArray(4800) { if (it % 12 == tone) 1.0 else 0.0 }, listOf(start + 30000))
    }
    @Test fun fixedProfilesMatchReferenceStrategyVocalDecisionAndEveryEnvelope() {
        val lines = checkNotNull(javaClass.getResourceAsStream("/automix-reference.csv")).bufferedReader().use { it.readLines() }.drop(1)
        assertEquals(36, lines.size)
        for ((index, line) in lines.withIndex()) {
            val cells = line.split(';')
            val label = "case $index: $line"
            val outgoing = profile(80000.0, cells[0].toDouble(), 0.0, 0, false)
            val incoming = profile(0.0, cells[1].toDouble(), cells[2].toDouble(), cells[3].toInt(), cells[4] == "1")
            val candidate = AutoMixPlanner.plan(outgoing, incoming, 120000.0)
            if (cells[6] == "null") { assertNull(label, candidate); continue }
            assertNotNull(label, candidate)
            fun voice(side: Int) = VocalActivity(if (side == 0) 80000.0 else 0.0, DoubleArray(400) { i ->
                when (cells[5].toInt()) {
                    0 -> 0.0
                    1 -> 1.0
                    else -> if (if (side == 0) i > 320 && i < 350 else i < 60) 1.0 else 0.0
                }
            })
            val result = VocalProtection.refine(candidate!!, outgoing, incoming, voice(0), voice(1))
            assertEquals(label, cells[11].toBoolean(), result.arrangement != null)
            assertEquals(label, cells[12].toDouble(), result.lossMs[0], .0001)
            assertEquals(label, cells[13].toDouble(), result.lossMs[1], .0001)
            val arrangement = result.arrangement ?: continue
            val plan = arrangement.candidate
            assertEquals(label, cells[6].toDouble(), plan.outStartMs, .0001)
            assertEquals(label, cells[7].toDouble(), plan.inStartMs, .0001)
            assertEquals(label, cells[8].toDouble(), plan.durationMs, .0001)
            assertEquals(label, cells[9].toDouble(), plan.outgoingRate, .000001)
            assertEquals(label, cells[10], plan.strategy.name.lowercase())
            val envelopes = cells[14].split(',').map(String::toDouble)
            arrangement.envelopes.forEachIndexed { i, envelope ->
                assertEquals(label, envelopes[i * 2], envelope.startMs, .0001)
                assertEquals(label, envelopes[i * 2 + 1], envelope.endMs, .0001)
            }
        }
    }
}
