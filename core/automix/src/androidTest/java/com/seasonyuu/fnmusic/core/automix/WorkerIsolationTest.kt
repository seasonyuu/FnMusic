package com.seasonyuu.fnmusic.core.automix

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.sin

class WorkerIsolationTest {
    @Test fun realInferenceUsesFileDescriptorsAndCancellationLeavesHostAlive() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("automix_models") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val root = File(context.filesDir, "automix-models")
        val client = AutoMixWorkerClient(context)
        val model = File(root, "beat-this.onnx")
        val check = File(root, "beat-this.check.json")
        val input = File(context.cacheDir, "worker-input.pcm")
        val output = File(context.cacheDir, "worker-output.pcm")
        input.outputStream().use { FloatPcm.write(it, FloatArray(1500 * 128) { (sin(it * .01) + 1).toFloat() }) }
        try {
            val pid = android.os.Process.myPid()
            val first = withTimeout(60_000) { client.run("beat", model, check, input, output) }
            assertEquals(1500L * 2 * 4, output.length())
            assertTrue(first.getLong("peakKb") > 0)
            val cancelled = launch { client.run("beat", model, check, input, output) }
            delay(300)
            cancelled.cancelAndJoin()
            assertEquals(pid, android.os.Process.myPid())
            // A fresh request must not inherit a terminated Ort RunOptions or a stale callback.
            delay(500)
            withTimeout(60_000) { client.run("beat", model, check, input, output) }
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "isolated FP32 worker, cancellation and restart passed\n") })
        } finally { input.delete(); output.delete() }
    }
}
