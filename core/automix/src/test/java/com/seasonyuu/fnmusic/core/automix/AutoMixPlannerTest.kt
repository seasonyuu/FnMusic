package com.seasonyuu.fnmusic.core.automix

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class AutoMixPlannerTest {
    private fun profile(start: Double = 0.0, period: Double = 500.0, tone: Int = 0) = AutoMixProfile(
        start, start + 40000, start, start + 40000, start + 39000,
        BeatGrid(period, 1.0, start, start + 39500),
        generateSequence(start) { it + period * 4 }.takeWhile { it < start + 40000 }.toList(),
        DoubleArray(400) { .1 }, DoubleArray(4800) { if (it % 12 == tone) 1.0 else 0.0 }, emptyList(),
    )
    @Test fun stableEqualTempoGetsPhraseAndDissonanceGetsHandoff() {
        val out = profile(160000.0)
        val phrase = AutoMixPlanner.plan(out, profile(), 200000.0)!!
        assertEquals(AutoMixStrategy.Phrase, phrase.strategy)
        assertEquals(16000.0, phrase.durationMs, .001)
        assertEquals(1.0, phrase.outgoingRate, .0001)
        val handoff = AutoMixPlanner.plan(out, profile(tone = 1), 200000.0)!!
        assertEquals(AutoMixStrategy.Handoff, handoff.strategy)
        assertEquals(8000.0, handoff.durationMs, .001)
    }
    @Test fun foldsTempoAndUsesInclusiveSpeedLimits() {
        val out = profile(160000.0, 500.0)
        assertEquals(1.0, AutoMixPlanner.plan(out, profile(period = 1000.0), 200000.0)!!.outgoingRate, .00001)
        val within = AutoMixPlanner.plan(profile(160000.0, 540.0), profile(), 200000.0)!!
        assertNotEquals(AutoMixStrategy.Bridge, within.strategy)
        assertEquals(1.08, within.outgoingRate, .000001)
        val bridge = AutoMixPlanner.plan(profile(160000.0, 600.0), profile(), 200000.0)!!
        assertEquals(AutoMixStrategy.Bridge, bridge.strategy)
        assertEquals(1.0, bridge.outgoingRate, 0.0)
        assertNotNull(AutoMixPlanner.plan(profile(160000.0, 625.0), profile(), 200000.0))
        assertNull(AutoMixPlanner.plan(profile(160000.0, 626.0), profile(), 200000.0))
    }
    @Test fun slowBridgeIsRoundedDownToBarsBelow18Seconds() {
        val plan = AutoMixPlanner.plan(profile(160000.0, 1200.0), profile(period = 1000.0), 200000.0)!!
        assertEquals(AutoMixStrategy.Bridge, plan.strategy)
        assertEquals(16000.0, plan.durationMs, .001)
        assertTrue(plan.durationMs <= 18000)
    }
    @Test fun insufficientOrUnstableEvidenceDoesNotInventBeatGrid() {
        val out = profile(160000.0).copy(grid = BeatGrid(500.0, .849, 160000.0, 199500.0))
        assertNull(AutoMixPlanner.plan(out, profile(), 200000.0))
        assertNull(BeatEvidence.fit(listOf(0.0, 500.0, 1000.0), false).periodMs)
        val jitter = (0..70).map { it * 500.0 + if (it % 2 == 0) 10 else -10 }
        assertEquals(500.0, BeatEvidence.fit(jitter, false).periodMs!!, .1)
        val twoRuns = (0..30).map { it * 500.0 } + (0..10).map { 20000 + it * 500.0 }
        assertEquals(20000.0, BeatEvidence.fit(twoRuns, true).startMs!!, .01)
    }
    @Test fun plateauPeaksMergeAndPlaybackParametersGateMixing() {
        val values = FloatArray(100) { -1f }
        values[20] = 2f; values[21] = 2f; values[50] = 3f
        assertEquals(listOf(410.0, 1000.0), BeatEvidence.peaks(values))
        assertTrue(AutoMixPlanner.allowed(1f, 1f))
        assertFalse(AutoMixPlanner.allowed(1.1f, 1f))
        assertFalse(AutoMixPlanner.allowed(1f, 1.05f))
    }
    @Test fun fullSkippedVocalIntroductionRejectsLateEntry() {
        val out = profile(160000.0)
        val into = profile()
        val candidate = AutoMixCandidate(184000.0, 5000.0, 12000.0, 1.0, AutoMixStrategy.Phrase)
        val outgoing = VocalActivity(182500.0, DoubleArray(160))
        val incoming = VocalActivity(0.0, DoubleArray(190) { if (it < 30) 1.0 else 0.0 })
        val result = VocalProtection.refine(candidate, out, into, outgoing, incoming)
        assertNull(result.arrangement)
        assertTrue(result.lossMs[1] > 2900)
    }
    @Test fun silenceAllowsMixAndShortLeakageIsSuppressed() {
        val out = profile(160000.0); val into = profile()
        val candidate = AutoMixPlanner.plan(out, into, 200000.0)!!
        val result = VocalProtection.refine(candidate, out, into,
            VocalActivity(160000.0, DoubleArray(400)), VocalActivity(0.0, DoubleArray(400)))
        assertNotNull(result.arrangement)
        assertEquals(listOf(0.0, 0.0), result.lossMs)
        val levels = DoubleArray(400).apply { this[20] = .1; this[21] = .1 }
        assertEquals(0.0, VocalProtection.measure(into, levels, 0.0).weights.sum(), 0.0)
    }
}
