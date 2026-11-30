package com.seasonyuu.fnmusic.core.automix

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import org.junit.Assert.*
import kotlin.math.sin

/** Opt-in real models, installed in this dedicated test APK's private files directory. */
class ModelInferenceTest {
    @Test fun beatModelMatchesPublishedFp32Vector() = verify("beat", "beat-this")
    @Test fun demucsModelMatchesPublishedFp32Vector() = verify("demucs", "htdemucs")

    @Test fun realModelsAnalyzeAndSeparateFiniteWindows() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("automix_models") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = File(instrumentation.targetContext.filesDir, "automix-models")
        val start = SystemClock.elapsedRealtime()
        ModelSession(File(directory, "beat-this.onnx").absolutePath).use { session ->
            val mel = FloatArray(2000 * 128) { (sin(it * .013) + 1).toFloat() }
            val result = ModelInference.beats(session, mel) {}
            assertEquals(4000, result.size)
            assertTrue(result.all { it.isFinite() && it != -1000f })
        }
        ModelSession(File(directory, "htdemucs.onnx").absolutePath).use { session ->
            val stereo = FloatArray(44100 * 2 * 2) { (sin((it / 2) * 2 * Math.PI * 440 / 44100) * .15).toFloat() }
            val separated = ModelInference.separate(session, stereo) {}
            assertEquals(stereo.size * 3, separated.stems.size)
            assertEquals(20, separated.vocalLevels.size)
            assertTrue(separated.stems.all { it.isFinite() })
            assertTrue(separated.stems.any { kotlin.math.abs(it) > .001f })
        }
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "real model analysis and separation passed; ${SystemClock.elapsedRealtime() - start} ms\n")
        })
    }

    private fun verify(kind: String, prefix: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("automix_models") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = File(instrumentation.targetContext.filesDir, "automix-models")
        val start = SystemClock.elapsedRealtime()
        ModelSession(File(directory, "$prefix.onnx").absolutePath).use {
            it.verify(kind, File(directory, "$prefix.check.json").readText())
        }
        val peak = File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmHWM:") }
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "$kind FP32 vector passed; ${SystemClock.elapsedRealtime() - start} ms; $peak\n")
        })
    }
}
