package com.seasonyuu.fnmusic.core.automix

import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt

/** Used only by background preparation; zero padding and algorithm latency never reach the timeline. */
internal class NativeTimeStretch {
    private external fun create(channels: Int, sampleRate: Int): Long
    private external fun latency(handle: Long, output: Boolean): Int
    private external fun prime(handle: Long, data: FloatArray, frames: Int, rate: Double)
    private external fun process(handle: Long, data: FloatArray, inputFrames: Int, target: FloatArray, outputFrames: Int, flush: Boolean)
    private external fun destroy(handle: Long)

    fun render(input: InputStream, output: OutputStream, frames: Int, channels: Int, sampleRate: Int,
        rate: Double, checkCancelled: () -> Unit = {}): Int {
        require(frames >= sampleRate && frames <= sampleRate * 25)
        require(channels == 2 || channels == 8)
        require(rate in 0.92..1.08)
        val handle = create(channels, sampleRate)
        try {
            val lookahead = latency(handle, false)
            var discard = latency(handle, true)
            val wanted = (frames / rate).roundToInt()
            prime(handle, FloatPcm.read(input, lookahead * channels), lookahead, rate)
            var read = lookahead
            var processed = 0
            var produced = 0
            var written = 0
            fun consume(data: FloatArray, count: Int) {
                val skip = minOf(discard, count)
                discard -= skip
                val keep = minOf(count - skip, wanted - written)
                FloatPcm.write(output, data, skip * channels, keep * channels)
                written += keep
            }
            while (read < frames + lookahead) {
                checkCancelled()
                val n = minOf(2048, frames + lookahead - read)
                val actual = minOf(n, (frames - read).coerceAtLeast(0))
                val data = FloatPcm.read(input, actual * channels).copyOf(n * channels)
                processed += n
                val target = (processed / rate).roundToInt()
                val count = target - produced
                val result = FloatArray(count * channels)
                process(handle, data, n, result, count, false)
                consume(result, count)
                produced = target; read += n
            }
            val tail = latency(handle, true)
            val result = FloatArray(tail * channels)
            process(handle, FloatArray(0), 0, result, tail, true)
            consume(result, tail)
            check(written == wanted) { "变速尾音不完整" }
            return written
        } finally { destroy(handle) }
    }
    companion object { init { System.loadLibrary("fnmusic_automix") } }
}
