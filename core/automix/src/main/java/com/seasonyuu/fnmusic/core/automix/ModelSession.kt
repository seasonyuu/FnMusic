package com.seasonyuu.fnmusic.core.automix

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.nio.FloatBuffer
import kotlin.math.abs

/** A single CPU FP32 session. Only the worker process may create production instances. */
internal class ModelSession(modelPath: String) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(2)
        setInterOpNumThreads(1)
        setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
        setCPUArenaAllocator(false)
        setMemoryPatternOptimization(false)
        addConfigEntry("session.intra_op.allow_spinning", "0")
        addConfigEntry("session.inter_op.allow_spinning", "0")
        setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR)
    }
    private val session = try { environment.createSession(modelPath, options) } catch (e: Throwable) { options.close(); throw e }
    private val run = OrtSession.RunOptions()
    private val lock = Any()
    private var closed = false

    fun cancel() = synchronized(lock) { if (!closed) run.setTerminate(true) }

    fun predict(values: Map<String, Pair<FloatArray, LongArray>>): List<FloatArray> {
        val tensors = linkedMapOf<String, OnnxTensor>()
        try {
            for ((name, value) in values) tensors[name] = OnnxTensor.createTensor(environment, FloatBuffer.wrap(value.first), value.second)
            return session.run(tensors, run).use { result ->
                (0 until result.size()).map { index ->
                    val buffer = (result[index] as OnnxTensor).floatBuffer
                    FloatArray(buffer.remaining()).also { buffer.get(it) }
                }
            }
        } finally { tensors.values.forEach { it.close() } }
    }

    fun verify(kind: String, checkJson: String) {
        val beat = kind == "beat"
        val count = if (beat) 1500 * 128 else 2 * DemucsSpectrum.FRAMES
        val samples = FloatArray(count) { i ->
            (((i * 1664525 + 1013904223) and 65535).toFloat() / 65535f - 0.5f) * if (beat) 4f else 0.2f
        }
        val inputs = if (beat) mapOf("spectrogram" to (samples to longArrayOf(1, 1500, 128))) else mapOf(
            "waveform" to (samples to longArrayOf(1, 2, DemucsSpectrum.FRAMES.toLong())),
            "spectrum" to (DemucsSpectrum().forward(samples) to longArrayOf(1, 4, 2048, 168)),
        )
        val output = predict(inputs)
        val reference = JSONObject(checkJson).getJSONArray("outputs")
        check(reference.length() == output.size) { "模型输出数量不符" }
        for (lane in output.indices) {
            val expected = reference.getJSONArray(lane)
            check(expected.length() == 128) { "模型校验向量无效" }
            for (i in 0 until 128) {
                val value = output[lane][i * (output[lane].size - 1) / 127]
                val target = expected.getDouble(i)
                check(value.isFinite() && abs(value - target) <= 0.001 + abs(target) * 0.001) {
                    "模型数值校验失败 ($kind/$lane/$i)"
                }
            }
        }
    }
    override fun close() = synchronized(lock) {
        if (!closed) {
            closed = true
            run.close(); session.close(); options.close()
        }
    }
}
