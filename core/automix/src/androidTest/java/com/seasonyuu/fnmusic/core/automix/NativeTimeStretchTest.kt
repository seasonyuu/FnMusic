package com.seasonyuu.fnmusic.core.automix

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.*

class NativeTimeStretchTest {
    @Test fun eightChannelsKeepResidualAlignmentAndExactSourceConsumption() {
        val rate = 44100
        val frames = rate * 3
        val raw = FloatArray(frames * 8) { sample ->
            val frame = sample / 8
            val channel = sample % 8
            val carrier = sin(frame * 2 * PI * 440 / rate).toFloat() * .1f
            carrier * if (channel < 2) 3 else 1
        }
        val encoded = ByteArrayOutputStream().also { FloatPcm.write(it, raw) }.toByteArray()
        for (speed in listOf(.92, 1.0, 1.08)) {
            val bytes = ByteArrayOutputStream()
            val count = NativeTimeStretch().render(ByteArrayInputStream(encoded), bytes, frames, 8, rate, speed)
            assertEquals((frames / speed).roundToInt(), count)
            assertEquals(count * 32, bytes.size())
            val result = FloatPcm.read(ByteArrayInputStream(bytes.toByteArray()), count * 8)
            var crossings = 0
            var energy = 0.0
            var stereoError = 0.0
            var residualError = 0.0
            for (frame in rate / 2 until count - rate / 2) {
                val at = frame * 8
                stereoError = max(stereoError, abs(result[at] - result[at + 1]).toDouble())
                // All stems use the same eight-channel transform, preserving linear reconstruction.
                residualError = max(residualError, abs(result[at] - result[at + 2] - result[at + 4] - result[at + 6]).toDouble())
                if (result[at] > 0 && result[at - 8] <= 0) crossings++
                energy += result[at] * result[at]
            }
            assertEquals(440.0, crossings * rate.toDouble() / (count - rate), 3.0)
            assertTrue(energy > 100)
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("stream", "stretch $speed: stereo peak error=$stereoError, reconstruction peak error=$residualError\n")
            })
            assertTrue("FP32 stereo error $stereoError", stereoError < .001)
            assertTrue("FP32 reconstruction error $residualError", residualError < .002)
        }
    }
}
