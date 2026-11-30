package com.seasonyuu.fnmusic.core.automix

import java.io.File
import java.io.BufferedInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.math.*

data class PreparedStemWindow(val file: File, val sourceStartMs: Double, val frames: Int, val sourceRate: Double)

class PreparedAutoMix(
    val arrangement: AutoMixArrangement,
    val outgoing: PreparedStemWindow,
    val incoming: PreparedStemWindow,
    private val release: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    fun openStream(outputRate: Int): AutoMixStream {
        check(!closed.get())
        return AutoMixStream(this, outputRate)
    }
    override fun close() { if (closed.compareAndSet(false, true)) release() }
}

/** Two MiB mailbox. Disk reads/resampling happen only on its producer, never the output thread. */
class AutoMixStream internal constructor(prepared: PreparedAutoMix, val sampleRate: Int) : AutoCloseable {
    val arrangement = prepared.arrangement
    val frames = (arrangement.candidate.durationMs * sampleRate / 1000).roundToInt()
    private val storage = FloatArray(32768 * 16)
    private var head = 0
    private var count = 0
    @Volatile private var closed = false
    @Volatile var error: Exception? = null
        private set
    private val producer = Thread({
        try {
            val plan = arrangement.candidate
            StemReader(prepared.outgoing, plan.outStartMs, sampleRate).use { left ->
                StemReader(prepared.incoming, plan.inStartMs, sampleRate).use { right ->
                    val a = FloatArray(8); val b = FloatArray(8)
                    for (i in 0 until frames) {
                        if (closed) break
                        left.next(a); right.next(b)
                        while (!closed && !append(a, b)) LockSupport.parkNanos(1_000_000)
                    }
                }
            }
        } catch (e: Exception) { if (!closed) error = e }
    }, "AutoMix PCM reader").apply { isDaemon = true; start() }
    @Synchronized fun availableFrames() = count
    @Synchronized private fun append(a: FloatArray, b: FloatArray): Boolean {
        if (count == storage.size / 16) return false
        val index = ((head + count) % (storage.size / 16)) * 16
        a.copyInto(storage, index); b.copyInto(storage, index + 8)
        count++
        return true
    }
    @Synchronized fun read(target: FloatArray): Boolean {
        if (count == 0 || closed) return false
        storage.copyInto(target, 0, head * 16, head * 16 + 16)
        head = (head + 1) % (storage.size / 16)
        count--
        return true
    }
    override fun close() { closed = true; producer.interrupt() }
}

/** Chunked eight-channel read with a polyphase sinc table for the fixed output epoch's rate. */
private class StemReader(window: PreparedStemWindow, startMs: Double, private val outputRate: Int) : AutoCloseable {
    private val input = BufferedInputStream(window.file.inputStream(), 64 * 1024)
    private val first = ((startMs - window.sourceStartMs) * 44100 / (1000 * window.sourceRate)).coerceAtLeast(0.0)
    private val base = floor(first).toInt().minus(16).coerceAtLeast(0)
    private val length = window.frames
    private var consumed = base
    private var generated = 0L
    private val history = FloatArray(64 * 8)
    private var block = FloatArray(0)
    private var blockAt = 0
    private val weights = if (outputRate == 44100 && first == floor(first)) null else sincWeights(outputRate)
    init {
        var skip = base.toLong() * 8 * 4
        while (skip > 0) {
            val n = input.skip(skip)
            check(n > 0) { "声部窗口起点不可用" }
            skip -= n
        }
    }
    fun next(result: FloatArray) {
        val position = first + generated * 44100.0 / outputRate
        // Independently rounded stretch/output lengths can differ by one terminal source sample.
        // Extend only that endpoint; a genuinely short window must still fail.
        check(position >= 0 && position < length + 1.0) { "声部窗口不足：$position / $length" }
        val center = floor(position).toInt().coerceAtMost(length - 1)
        val target = min(length - 1, center + 16)
        while (consumed <= target) {
            if (blockAt >= block.size) {
                block = FloatPcm.read(input, minOf(1024, length - consumed) * 8)
                blockAt = 0
            }
            block.copyInto(history, consumed % 64 * 8, blockAt, blockAt + 8)
            blockAt += 8; consumed++
        }
        if (weights == null) history.copyInto(result, 0, center % 64 * 8, center % 64 * 8 + 8) else {
            result.fill(0f)
            val phase = ((position - center) * 1024).roundToInt().coerceIn(0, 1024)
            val kernel = weights[phase]
            for (tap in 0..31) {
                val at = center - 15 + tap
                if (at < base || at >= consumed || at < 0) continue
                for (channel in 0..7) result[channel] += history[at % 64 * 8 + channel] * kernel[tap]
            }
        }
        generated++
    }
    override fun close() = input.close()
    companion object {
        private fun sincWeights(rate: Int): Array<FloatArray> {
            val cutoff = min(1.0, rate / 44100.0) * .94
            return Array(1025) { phase ->
                val weights = DoubleArray(32) { tap ->
                    val distance = phase / 1024.0 + 15 - tap
                    val x = PI * distance * cutoff
                    val window = if (abs(distance) >= 16) 0.0 else (1 + cos(PI * distance / 16)) / 2
                    cutoff * (if (abs(x) < 1e-9) 1.0 else sin(x) / x) * window
                }
                val norm = weights.sum()
                FloatArray(32) { (weights[it] / norm).toFloat() }
            }
        }
    }
}
