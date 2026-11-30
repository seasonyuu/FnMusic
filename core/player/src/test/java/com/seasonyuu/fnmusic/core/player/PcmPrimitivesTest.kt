package com.seasonyuu.fnmusic.core.player

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

class PcmPrimitivesTest {
    @Test fun mailboxBackpressureWrapAndGeneration() {
        val queue = PcmDecodeBuffer(16).apply { configure(48000, 2) }
        val input = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        repeat(6) { input.putShort((it * 100).toShort()) }; input.flip()
        assertFalse(queue.write(input, 2_000_000, false))
        assertEquals(8, input.position())
        val frame = FloatArray(2)
        assertTrue(queue.readFrame(frame)); assertEquals(100 / 32768f, frame[1])
        assertTrue(queue.write(input, 2_000_000, false))
        queue.markEnded()
        assertFalse(queue.isDrained())
        assertTrue(queue.readFrame(frame)); assertEquals(200 / 32768f, frame[0])
        assertTrue(queue.readFrame(frame)); assertEquals(400 / 32768f, frame[0])
        assertTrue(queue.isDrained())
        assertEquals(2_000_062L, queue.positionUs())
        queue.flush(); assertEquals(1L, queue.generation); assertNull(queue.positionUs())
    }
    @Test fun replaySurvivesPauseAndWrapWithoutDuplicatingFrames() {
        val replay = PcmReplayBuffer(4)
        repeat(4) { replay.append(it.toShort(), (-it).toShort()) }
        replay.acknowledge(2)
        repeat(2) { replay.append((it + 4).toShort(), (-it - 4).toShort()) }
        val out = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(4, replay.copy(2, out)); out.flip()
        repeat(4) { assertEquals((it + 2).toShort(), out.short); assertEquals((-it - 2).toShort(), out.short) }
        assertEquals(0, replay.free)
    }
    @Test fun currentTrackChangesAtAudibleBoundaryNotSubmission() {
        val timeline = PcmOutputTimeline(48000)
        timeline.append(0, "a", 10_000_000)
        timeline.append(48000, "b", 3_000_000)
        assertEquals(PcmOutputTimeline.Position("a", 10_500_000), timeline.position(24000))
        assertEquals(PcmOutputTimeline.Position("b", 3_000_000), timeline.position(48000))
        assertEquals(PcmOutputTimeline.Position("b", 3_500_000), timeline.position(72000))
    }
    private fun convert(frequency: Double, inputRate: Int, outputRate: Int, count: Int): FloatArray {
        val source = PcmDecodeBuffer(count * 8).apply { configure(inputRate, 1) }
        val bytes = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(count) { bytes.putFloat(sin(2 * PI * frequency * it / inputRate).toFloat()) }; bytes.flip()
        assertTrue(source.write(bytes, 0, true)); source.markEnded()
        val converter = PcmRateConverter(source, outputRate)
        val output = ArrayList<Float>(); val frame = FloatArray(2)
        while (converter.next(frame)) { assertEquals(frame[0], frame[1]); output.add(frame[0]) }
        assertTrue(converter.ended)
        return output.toFloatArray()
    }
    @Test fun sincDownsamplingRejectsAboveNyquistAndPreservesDuration() {
        val audible = convert(1000.0, 96000, 48000, 9600)
        val rejected = convert(36000.0, 96000, 48000, 9600)
        assertEquals(4800, audible.size); assertEquals(4800, rejected.size)
        fun rms(data: FloatArray) = sqrt(data.drop(32).dropLast(32).map { it.toDouble().pow(2) }.average())
        assertEquals(sqrt(0.5), rms(audible), 0.01)
        assertTrue(rms(rejected) < 0.005)
    }
    @Test fun peakProtectionKeepsHeadroomAndRejectsNonFiniteSamples() {
        assertEquals(0.toShort(), PcmOutputPipeline.quantize(Float.NaN))
        assertEquals(0.toShort(), PcmOutputPipeline.quantize(Float.POSITIVE_INFINITY))
        assertEquals(0.toShort(), PcmOutputPipeline.quantize(0f))
        assertEquals(16384.toShort(), PcmOutputPipeline.quantize(.5f))
        assertTrue(PcmOutputPipeline.quantize(1.414f) in 32000..32767)
        assertTrue(PcmOutputPipeline.quantize(-1.414f) in -32768..-32000)
    }
    @Test fun flushedDecodeGenerationCannotProduceOldAudio() {
        val source = PcmDecodeBuffer(128).apply { configure(48000, 2) }
        val converter = PcmRateConverter(source, 44100)
        source.flush()
        assertTrue(converter.invalidated)
        assertFalse(converter.next(FloatArray(2)))
    }

}
