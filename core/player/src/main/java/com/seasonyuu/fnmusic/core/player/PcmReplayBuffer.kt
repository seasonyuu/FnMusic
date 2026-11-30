package com.seasonyuu.fnmusic.core.player

import java.nio.ByteBuffer

/** Final stereo PCM retained until the output clock acknowledges it, including remote latency. */
internal class PcmReplayBuffer(val capacityFrames: Int) {
    private val samples = ShortArray(capacityFrames * 2)
    var firstFrame = 0L
        private set
    var endFrame = 0L
        private set
    val available get() = (endFrame - firstFrame).toInt()
    val free get() = capacityFrames - available
    init { require(capacityFrames > 0) }
    fun append(left: Short, right: Short) {
        check(free > 0)
        val index = (endFrame % capacityFrames).toInt() * 2
        samples[index] = left; samples[index + 1] = right
        endFrame++
    }
    fun copy(fromFrame: Long, output: ByteBuffer): Int {
        require(fromFrame in firstFrame..endFrame)
        val count = minOf((endFrame - fromFrame).toInt(), output.remaining() / 4)
        repeat(count) { offset ->
            val index = ((fromFrame + offset) % capacityFrames).toInt() * 2
            output.putShort(samples[index]); output.putShort(samples[index + 1])
        }
        return count
    }
    fun acknowledge(frame: Long) { firstFrame = frame.coerceIn(firstFrame, endFrame) }
}
