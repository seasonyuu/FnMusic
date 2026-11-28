package com.seasonyuu.fnmusic.core.player

import com.seasonyuu.fnmusic.core.model.*
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class PcmEqualizerTest {
    @Test fun flatAndDisabledPreserveEverySample() {
        val filter = PcmEqualizer(48000, 2)
        for (enabled in listOf(false, true)) {
            filter.configure(EqualizerSettings(enabled))
            for (i in -32768..32767) assertEquals(i.toShort(), filter.sample(i.toShort()))
        }
    }

    private fun response(settings: EqualizerSettings, rate: Int, hz: Int): Double {
        val filter = PcmEqualizer(rate, 2)
        filter.configure(settings)
        var inputPower = 0.0
        var outputPower = 0.0
        repeat(rate) { frame ->
            val input = (12000 * sin(2 * PI * hz * frame / rate)).roundToInt().toShort()
            val out = filter.sample(input)
            assertEquals(0.toShort(), filter.sample(0))
            if (frame >= rate / 2) {
                inputPower += input.toDouble() * input
                outputPower += out.toDouble() * out
            }
        }
        return 10 * log10(outputPower / inputPower)
    }

    @Test fun eachBandBoostsItsCenterAndReservesHeadroom() {
        for (hz in equalizerFrequencies) {
            val setting = EqualizerSettings().editBand(equalizerFrequencies.indexOf(hz), 6)
            val center = response(setting, 48000, hz)
            val distant = response(setting, 48000, if (hz < 1000) 12000 else 80)
            assertEquals(0.0, center, .12)
            assertEquals(6.0, center - distant, .2)
        }
    }

    @Test fun presetsHaveDistinctResponsesAndStayBelowFullScale() {
        val curves = EqualizerPreset.entries.filter { it != EqualizerPreset.Custom }.map { preset ->
            listOf(62, 250, 1000, 4000, 8000).map { hz ->
                response(EqualizerSettings(true, preset), 44100, hz).also { assertTrue(it < .15) }.roundToInt()
            }
        }
        assertEquals(curves.size, curves.distinct().size)
        assertEquals(0.0, response(EqualizerSettings().editBand(9, 12), 16000, 1000), .01)
    }

    @Test fun aBandJustBelowNyquistStillProducesFinitePcm() {
        val setting = EqualizerSettings().editBand(9, 12)
        assertEquals(-12.0, response(setting, 32001, 1000), .05)
    }

    @Test fun switchesBeginAtOldOutputAndReturnToExactBypass() {
        val filter = PcmEqualizer(48000, 1)
        filter.configure(EqualizerSettings())
        filter.configure(EqualizerSettings(true, EqualizerPreset.Rock))
        assertEquals(16000.toShort(), filter.sample(16000))
        repeat(480) { filter.sample(16000) }
        filter.configure(EqualizerSettings())
        repeat(480) { filter.sample(16000) }
        assertTrue(filter.bypass)
        assertEquals((-32000).toShort(), filter.sample(-32000))
    }
}
