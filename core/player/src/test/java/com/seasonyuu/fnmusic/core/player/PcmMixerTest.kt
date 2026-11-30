package com.seasonyuu.fnmusic.core.player

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

class PcmMixerTest {
    private val rate = 1000
    private fun input(id: String, seconds: Int, left: Float, right: Float = left): PcmMixer.Input {
        val buffer = PcmDecodeBuffer(seconds * rate * 8).apply { configure(rate, 2) }
        val data = ByteBuffer.allocate(seconds * rate * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(seconds * rate) { data.putFloat(left); data.putFloat(right) }; data.flip()
        buffer.write(data, 0, true); buffer.markEnded()
        return PcmMixer.Input(id, buffer, seconds * 1_000_000L, 0)
    }
    @Test fun equalPowerHandoffPreservesBothTimelinesAndDoesNotReplayIncomingIntro() {
        val mixer = PcmMixer(rate, input("a", 6, 1f, 0f))
        mixer.setNext(input("b", 6, 0f, 1f), 2)
        val frames = ArrayList<FloatArray>(); val frame = FloatArray(2)
        while (mixer.read(frame)) frames.add(frame.copyOf())
        assertEquals(10000, frames.size)
        assertArrayEquals(floatArrayOf(1f, 0f), frames[4000], 1e-6f)
        assertEquals(sqrt(.5f), frames[5000][0], .001f)
        assertEquals(sqrt(.5f), frames[5000][1], .001f)
        assertArrayEquals(floatArrayOf(0f, 1f), frames[5999], 1e-6f)
        assertEquals("a", mixer.playback(5999).id)
        assertTrue(mixer.playback(5999).mixing)
        assertEquals("b", mixer.playback(6000).id)
        assertEquals(2_000_000L, mixer.playback(6000).positionUs)
        assertFalse(mixer.playback(6000).mixing)
        assertEquals(6_000_000L, mixer.playback(10000).positionUs)
    }
    @Test fun cancellationReturnsSmoothlyToOutgoingAndReleasesCandidate() {
        val mixer = PcmMixer(rate, input("a", 6, 1f, 0f))
        mixer.setNext(input("b", 6, 0f, 1f), 2)
        val frame = FloatArray(2)
        repeat(5000) { assertTrue(mixer.read(frame)) }
        val before = frame.copyOf()
        assertTrue(mixer.cancelNext("b"))
        assertTrue(mixer.read(frame)); assertArrayEquals(before, frame, 1e-6f)
        repeat(49) { assertTrue(mixer.read(frame)) }
        assertArrayEquals(floatArrayOf(1f, 0f), frame, 1e-6f)
        assertNull(mixer.playback(5050).nextId)
    }
    @Test fun unknownDurationAndTooShortWindowsFallBackWithoutLostFrames() {
        val a = input("a", 1, .1f)
        val mixer = PcmMixer(rate, a)
        mixer.setNext(input("b", 1, .2f), 8)
        val frame = FloatArray(2); var frames = 0
        while (mixer.read(frame)) frames++
        assertEquals(2000, frames)
        assertEquals("b", mixer.playback(1000).id)
        assertEquals(0, mixer.playback(1000).positionUs)
    }
    @Test fun disablingSettingsLetsStartedMixFinish() {
        val mixer = PcmMixer(rate, input("a", 6, .1f))
        mixer.setNext(input("b", 6, .2f), 2)
        val frame = FloatArray(2)
        repeat(4500) { mixer.read(frame) }; mixer.disableUpcomingFade()
        var count = 4500
        while (mixer.read(frame)) count++
        assertEquals(10000, count)
    }
}
