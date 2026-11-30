package com.seasonyuu.fnmusic.core.player

import android.media.AudioDeviceInfo
import android.os.Handler
import android.os.HandlerThread
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sign

internal interface PcmFrameSource {
    fun read(frame: FloatArray): Boolean
    val ended: Boolean
}

/** Single owner of the final sink. Decoder sinks can never flush or release this output. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PcmOutputPipeline(
    val rate: Int,
    private val source: PcmFrameSource,
    private val remote: Boolean,
    private val equalizerSettings: () -> EqualizerSettings,
    createSink: () -> AudioSink,
    private val tick: (Snapshot) -> Unit = {},
) : AutoCloseable {
    data class Snapshot(val audibleFrames: Long = 0, val submittedFrames: Long = 0,
        val renderedFrames: Long = 0, val buffering: Boolean = true, val ended: Boolean = false,
        val error: Exception? = null)
    private val thread = HandlerThread("FnMusic-MixedOutput", android.os.Process.THREAD_PRIORITY_AUDIO).apply { start() }
    private val handler = Handler(thread.looper)
    private lateinit var sink: AudioSink
    private val replay = PcmReplayBuffer(minOf(rate * 3, 1024 * 1024))
    private val filter = PcmEqualizer(rate, 2)
    private val frame = FloatArray(2)
    private val block = ByteBuffer.allocateDirect(1024 * 4).order(ByteOrder.LITTLE_ENDIAN).apply { limit(0) }
    private var blockStart = 0L
    private var submitted = 0L
    private var audible = 0L
    private var playing = false
    private var draining = false
    private var gain = 1f
    private var failure: Exception? = null
    @Volatile private var closed = false
    @Volatile var snapshot = Snapshot()
        private set

    init {
        handler.post {
            try {
                sink = createSink()
                sink.configure(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
                    .setPcmEncoding(C.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelCount(2).build(), 0, null)
            } catch (error: Exception) { failure = error }
        }
        handler.post(object : Runnable {
            override fun run() {
                if (closed) return
                try { if (playing && failure == null) pump() }
                catch (error: Exception) { failure = error }
                publish()
                handler.postDelayed(this, 5)
            }
        })
    }

    /** Serializes mixer configuration with rendering; no network or main-thread waits here. */
    fun command(action: () -> Unit) {
        handler.post {
            if (!closed) {
                try { action() } catch (error: Exception) { failure = error; playing = false }
                publish()
            }
        }
    }
    fun play() = command { if (failure == null) { playing = true; sink.play() } }
    fun pause() = command {
        if (failure == null) {
            sink.pause()
            updatePosition()
            playing = false
            if (remote) {
                // Replay exactly the unacknowledged final PCM after FLUSH, including mixed frames.
                rewindOutput()
            }
        }
        publish()
    }
    fun setGain(value: Float) = command { gain = value.coerceIn(0f, 1f) }
    fun setPreferredDevice(device: AudioDeviceInfo?) = command { if (::sink.isInitialized) sink.setPreferredDevice(device) }

    private fun updatePosition() {
        val position = sink.getCurrentPositionUs(source.ended)
        if (position != AudioSink.CURRENT_POSITION_NOT_SET) {
            audible = (position * rate / 1_000_000).coerceIn(audible, submitted)
            replay.acknowledge(audible)
        }
    }
    private fun pump() {
        updatePosition()
        if (draining && !source.ended) {
            // A successor may arrive while the previous tail is still draining. EOS stops
            // AudioTrack, so start a fresh sink epoch and replay only its unheard final PCM.
            if (sink.isEnded) { audible = submitted; replay.acknowledge(audible) }
            sink.pause()
            rewindOutput()
            sink.play()
        }
        filter.configure(equalizerSettings())
        // AudioTrack may not consume anything until its start threshold is filled. A fixed
        // 250 ms lead deadlocks devices whose native buffer is larger (e.g. 321 ms).
        // Query again after the first write: Media3 returns TIME_UNSET before track creation.
        val bufferUs = if (remote) 0L else sink.audioTrackBufferSizeUs.coerceAtLeast(0)
        val bufferFrames = (bufferUs * rate + 999_999) / 1_000_000
        check(bufferFrames < replay.capacityFrames) { "AudioTrack buffer exceeds the PCM output budget" }
        val lead = if (remote) rate.toLong() * 2500 / 1000 else
            maxOf(rate.toLong() / 4, bufferFrames + rate / 10).coerceAtMost(replay.capacityFrames.toLong())
        val limit = minOf(replay.free.toLong(), (lead - (replay.endFrame - audible)).coerceAtLeast(0), 2048L).toInt()
        for (i in 0 until limit) {
            if (!source.read(frame)) break
            replay.append(quantize(filter.sample(frame[0]) * gain), quantize(filter.sample(frame[1]) * gain))
        }
        repeat(4) {
            if (!block.hasRemaining()) {
                block.clear()
                blockStart = submitted
                replay.copy(submitted, block)
                block.flip()
            }
            if (block.hasRemaining()) {
                val consumed = sink.handleBuffer(block, blockStart * 1_000_000 / rate, 1)
                submitted = blockStart + block.position() / 4
                if (!consumed) return
            } else return@repeat
        }
        if (source.ended && submitted == replay.endFrame) {
            draining = true
            sink.playToEndOfStream()
        }
    }
    private fun rewindOutput() {
        sink.flush()
        draining = false
        submitted = audible
        block.clear(); block.limit(0)
    }
    private fun publish() {
        val exhausted = failure == null && ::sink.isInitialized && source.ended &&
            submitted == replay.endFrame && sink.isEnded
        if (exhausted) { audible = submitted; replay.acknowledge(audible) }
        snapshot = Snapshot(audible, submitted, replay.endFrame,
            !exhausted && replay.endFrame == audible, exhausted, failure)
        tick(snapshot)
    }
    override fun close() {
        if (closed) return
        closed = true
        val done = CountDownLatch(1)
        handler.post {
            try {
                if (::sink.isInitialized) {
                    try { sink.pause(); sink.flush() } catch (_: Exception) { /* Release after output failure too. */ }
                    finally { sink.release() }
                }
            }
            finally { done.countDown(); thread.quitSafely() }
        }
        check(done.await(5, TimeUnit.SECONDS)) { "Mixed output worker did not release" }
    }
    companion object {
        internal fun quantize(sample: Float): Short {
            if (!sample.isFinite()) return 0
            val magnitude = abs(sample)
            val limited = if (magnitude <= .95f) sample else sign(sample) *
                (.95f + .05f * (1f - exp(-(magnitude - .95f) / .05f)))
            return (limited * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }
}
