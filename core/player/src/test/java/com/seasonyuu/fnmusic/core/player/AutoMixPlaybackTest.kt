package com.seasonyuu.fnmusic.core.player

import com.seasonyuu.fnmusic.core.automix.*
import com.seasonyuu.fnmusic.core.model.TransitionMode
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AutoMixPlaybackTest {
    private val rate = 44100
    private fun input(id: String, frames: Int, startUs: Long, left: Float, right: Float): PcmMixer.Input {
        val pcm = PcmDecodeBuffer(frames * 8).apply { configure(rate, 2) }
        val bytes = ByteBuffer.allocate(frames * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { bytes.putFloat(left); bytes.putFloat(right) }; bytes.flip()
        pcm.write(bytes, startUs, true); pcm.markEnded()
        return PcmMixer.Input(id, pcm, startUs + frames * 1_000_000L / rate, startUs)
    }
    private fun prepared(): PreparedAutoMix {
        fun window(left: Float, right: Float, speed: Double): PreparedStemWindow {
            val file = File.createTempFile("automix", ".pcm")
            file.outputStream().buffered().use { output ->
                val frame = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
                frame.putFloat(left); frame.putFloat(right)
                repeat(rate * 5) { output.write(frame.array()) }
            }
            return PreparedStemWindow(file, 0.0, rate * 5, speed)
        }
        val out = window(.25f, 0f, 1.08); val into = window(0f, .5f, 1.0)
        val plan = AutoMixCandidate(1000.0, 500.0, 2000.0, 1.08, AutoMixStrategy.Phrase)
        return PreparedAutoMix(AutoMixArrangement(plan, List(8) { StemEnvelope(0.0, 2000.0) }), out, into) {
            out.file.delete(); into.file.delete()
        }
    }
    private fun awaitData(stream: AutoMixStream) {
        val end = System.nanoTime() + 5_000_000_000
        while (stream.availableFrames() == 0) {
            stream.error?.let { throw it }
            check(System.nanoTime() < end) { "producer stalled" }
            Thread.sleep(1)
        }
    }
    @Test fun sourceClockChangesOnlyAtEntryAndContinuationDoesNotReplayMixedSamples() {
        prepared().use { plan -> plan.openStream(rate).use { stream ->
            awaitData(stream)
            val mixer = PcmMixer(rate, input("a", rate * 5, 0, .25f, 0f))
            assertTrue(mixer.setAutoMix(input("b", rate, 2_500_000, 0f, .5f), stream))
            val frame = FloatArray(2)
            repeat(rate) { assertTrue(mixer.read(frame)) }
            assertEquals(999_977, mixer.playback(rate - 1L).positionUs)
            repeat(rate) { if (!mixer.read(frame)) { awaitData(stream); assertTrue(mixer.read(frame)) } }
            val during = mixer.playback(rate * 2L)
            assertEquals("a", during.id); assertEquals(2_080_000, during.positionUs)
            assertEquals(TransitionMode.AutoMix, during.mode); assertEquals(.5f, during.progress, .0001f)
            assertTrue(frame[0] > .1f && frame[1] > .2f)
            repeat(rate) { if (!mixer.read(frame)) { awaitData(stream); assertTrue(mixer.read(frame)) } }
            // Rendering already promoted b, while audible position is still in a.
            assertEquals("a", mixer.playback(rate * 3L - 1).id)
            assertEquals("b", mixer.playback(rate * 3L).id)
            assertEquals(2_500_000, mixer.playback(rate * 3L).positionUs)
            repeat(rate) { assertTrue(mixer.read(frame)); assertArrayEquals(floatArrayOf(0f, .5f), frame, 1e-6f) }
            assertFalse(mixer.read(frame)); assertEquals(3_500_000, mixer.playback(rate * 4L).positionUs)
            mixer.close()
        } }
    }
    @Test fun cancellationBeforeEntryPreservesOriginalAndAfterEntryRequiresAudibleRestart() {
        prepared().use { plan -> plan.openStream(rate).use { stream ->
            awaitData(stream)
            val mixer = PcmMixer(rate, input("a", rate * 5, 0, .25f, 0f))
            assertTrue(mixer.setAutoMix(input("b", rate, 2_500_000, 0f, .5f), stream))
            assertTrue(mixer.cancelNext("b"))
            val frame = FloatArray(2)
            repeat(rate * 5) { assertTrue(mixer.read(frame)); assertArrayEquals(floatArrayOf(.25f, 0f), frame, 1e-6f) }
            assertFalse(mixer.read(frame))
        } }
        prepared().use { plan -> plan.openStream(rate).use { stream ->
            awaitData(stream)
            val mixer = PcmMixer(rate, input("a", rate * 5, 0, .25f, 0f))
            assertTrue(mixer.setAutoMix(input("b", rate, 2_500_000, 0f, .5f), stream))
            val frame = FloatArray(2)
            repeat(rate + 1) { assertTrue(mixer.read(frame)) }
            assertFalse(mixer.cancelNext("b")); mixer.close()
        } }
    }
    @Test fun planBehindRenderedPositionCannotInstall() {
        prepared().use { plan -> plan.openStream(rate).use { stream ->
            val mixer = PcmMixer(rate, input("a", rate * 5, 0, .25f, 0f))
            val frame = FloatArray(2); repeat(rate + 1) { assertTrue(mixer.read(frame)) }
            assertFalse(mixer.setAutoMix(input("b", rate, 2_500_000, 0f, .5f), stream))
        } }
    }
}
