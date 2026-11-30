package com.seasonyuu.fnmusic.core.player

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A single decoder's bounded PCM mailbox. Never retains a codec-owned ByteBuffer. */
internal class PcmDecodeBuffer(val capacityBytes: Int = 4 * 1024 * 1024) {
    private val samples = FloatArray(capacityBytes / 4)
    private var head = 0
    private var size = 0
    @Volatile var sampleRate = 0
        private set
    @Volatile var channels = 0
        private set
    @Volatile var generation = 0L
        private set
    @Volatile var consumedFrames = 0L
        private set
    @Volatile var startTimeUs: Long? = null
        private set
    @Volatile var ended = false
        private set

    init { require(capacityBytes >= 8 && capacityBytes % 8 == 0) }

    @Synchronized fun configure(rate: Int, channelCount: Int) {
        require(rate > 0 && channelCount in 1..2)
        check(size == 0 || (sampleRate == rate && channels == channelCount))
        sampleRate = rate
        channels = channelCount
    }

    @Synchronized fun write(input: ByteBuffer, timeUs: Long, floating: Boolean): Boolean {
        check(sampleRate > 0 && channels > 0)
        val bytes = if (floating) 4 else 2
        require(input.remaining() % (bytes * channels) == 0)
        if (!input.hasRemaining()) return true
        if (startTimeUs == null) startTimeUs = timeUs
        input.order(ByteOrder.LITTLE_ENDIAN)
        val count = minOf(input.remaining() / bytes / channels, (samples.size - size) / channels) * channels
        repeat(count) {
            val value = if (floating) input.float else input.short / 32768f
            samples[(head + size) % samples.size] = if (value.isFinite()) value else 0f
            size++
        }
        return !input.hasRemaining()
    }

    /** Output is always stereo; a mono source is duplicated without changing its frame count. */
    @Synchronized fun readFrame(output: FloatArray): Boolean {
        if (channels == 0 || size < channels) return false
        output[0] = samples[head]
        output[1] = if (channels == 1) output[0] else samples[(head + 1) % samples.size]
        head = (head + channels) % samples.size
        size -= channels
        consumedFrames++
        return true
    }

    @Synchronized fun availableFrames(): Int = if (channels == 0) 0 else size / channels
    @Synchronized fun markEnded() { ended = true }
    @Synchronized fun isDrained() = ended && size == 0
    @Synchronized fun positionUs(): Long? = startTimeUs?.let { it + consumedFrames * 1_000_000 / sampleRate }
    @Synchronized fun flush() {
        head = 0; size = 0; consumedFrames = 0; startTimeUs = null; ended = false
        generation++
    }
}
