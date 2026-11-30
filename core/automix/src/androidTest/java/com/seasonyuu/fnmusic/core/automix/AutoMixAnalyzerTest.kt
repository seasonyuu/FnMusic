package com.seasonyuu.fnmusic.core.automix

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.seasonyuu.fnmusic.core.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.*

class AutoMixAnalyzerTest {
    @Test fun generatedMusicRunsThroughRealModelsPlannerVocalAuditAndDiskStream() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("automix_models") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixtures = File(context.filesDir, "automix-models")
        for ((component, prefix) in listOf("beat" to "beat-this", "demucs" to "htdemucs")) {
            val directory = File(context.noBackupFilesDir, "automix/models-v2/$component").apply { mkdirs() }
            for (suffix in listOf("onnx", "check.json")) {
                val file = File(directory, "$prefix.$suffix")
                if (!file.exists()) File(fixtures, "$prefix.$suffix").copyTo(file)
            }
            File(fixtures, "$component.manifest.json").copyTo(File(directory, "manifest.json"), overwrite = true)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val components = AutoMixComponentManager(context, scope)
        val analyzer = AutoMixAnalyzer(context, components)
        val extractor = AutoMixWindowExtractor { source, startMs, durationMs, rate, target ->
            val frames = (durationMs * rate / 1000).toInt()
            target.outputStream().buffered().use { output ->
                var frame = 0
                while (frame < frames) {
                    ensureActive()
                    val n = min(2048, frames - frame)
                    val data = FloatArray(n * 2)
                    for (i in 0 until n) {
                        val time = startMs / 1000.0 + (frame + i).toDouble() / rate
                        val beatPeriod = 60.0 / if (source.identity == "out") 120 else 123
                        val beat = time / beatPeriod
                        val phase = (beat - floor(beat)) * beatPeriod
                        val kick = .5 * exp(-phase * 25) * sin(2 * PI * (50 * phase + 70 * .02 * (1 - exp(-phase / .02))))
                        val noise = sin(time * 12413) * sin(time * 17831)
                        val snare = if (floor(beat).toInt() % 2 == 1) .25 * exp(-phase * 30) * noise else 0.0
                        val hatPhase = time % (beatPeriod / 2)
                        val hat = .1 * exp(-hatPhase * 100) * noise
                        val melody = .1 * sin(2 * PI * 220 * time) + .06 * sin(2 * PI * 330 * time)
                        val sample = (kick + snare + hat + melody).toFloat()
                        data[i * 2] = sample; data[i * 2 + 1] = sample
                    }
                    FloatPcm.write(output, data); frame += n
                }
            }
            AutoMixWindow(target, startMs.toDouble(), frames, rate)
        }
        val began = SystemClock.elapsedRealtime()
        try {
            val prepared = withTimeout(180_000) {
                analyzer.prepare(AutoMixSource("out", 80_000), AutoMixSource("in", 80_000), extractor, { true }) { phase ->
                    instrumentation.sendStatus(0, Bundle().apply { putString("stream", "$phase ${SystemClock.elapsedRealtime() - began} ms\n") })
                }
            }
            prepared.use { result -> result.openStream(48000).use { stream ->
                val frame = FloatArray(16)
                var count = 0
                withTimeout(30_000) {
                    while (count < stream.frames) {
                        stream.error?.let { throw it }
                        if (stream.read(frame)) { assertTrue(frame.all { it.isFinite() }); count++ } else delay(1)
                    }
                }
                assertTrue(result.arrangement.candidate.durationMs in 3500.0..18000.0)
                assertEquals(AutoMixComponentPhase.Ready, components.components.value[0].phase)
                assertEquals(AutoMixComponentPhase.Ready, components.components.value[1].phase)
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "AutoMix real model chain: ${result.arrangement.candidate}; $count frames; ${SystemClock.elapsedRealtime() - began} ms\n")
                })
            } }
        } finally { scope.cancel() }
    }
}
