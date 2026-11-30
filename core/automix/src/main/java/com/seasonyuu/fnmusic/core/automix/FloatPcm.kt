package com.seasonyuu.fnmusic.core.automix

import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Little-endian interleaved FP32; caller bounds both counts and file sizes. */
internal object FloatPcm {
    fun read(input: InputStream, samples: Int): FloatArray {
        require(samples in 0..8_500_000)
        val result = FloatArray(samples)
        val bytes = ByteArray(16384)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 0
        while (offset < samples) {
            val count = minOf(bytes.size / 4, samples - offset)
            var received = 0
            while (received < count * 4) {
                val n = input.read(bytes, received, count * 4 - received)
                check(n > 0) { "音频窗口不完整" }
                received += n
            }
            buffer.clear()
            for (i in 0 until count) {
                val value = buffer.float
                check(value.isFinite()) { "音频窗口包含无效采样" }
                result[offset + i] = value
            }
            offset += count
        }
        return result
    }
    fun write(output: OutputStream, samples: FloatArray, start: Int = 0, count: Int = samples.size - start) {
        require(start >= 0 && count >= 0 && start + count <= samples.size)
        val bytes = ByteArray(16384)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = start
        while (offset < start + count) {
            val n = minOf(bytes.size / 4, start + count - offset)
            buffer.clear()
            for (i in 0 until n) {
                val value = samples[offset + i]
                check(value.isFinite()) { "音频处理产生无效采样" }
                buffer.putFloat(value)
            }
            output.write(bytes, 0, n * 4)
            offset += n
        }
    }
}
