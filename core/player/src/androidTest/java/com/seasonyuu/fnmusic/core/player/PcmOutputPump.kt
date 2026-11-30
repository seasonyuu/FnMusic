package com.seasonyuu.fnmusic.core.player

import android.os.Handler
import android.os.HandlerThread
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** P0 output harness. Exactly one worker owns the final sink and all its lifecycle calls. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PcmOutputPump(private val rate: Int, createSink: () -> AudioSink) : AutoCloseable {
    private val thread = HandlerThread("FnMusic-PcmOutput").apply { start() }
    private val handler = Handler(thread.looper)
    private lateinit var sink: AudioSink
    private val sources = ArrayDeque<PcmDecodeBuffer>()
    private var converter: PcmRateConverter? = null
    private val frame = FloatArray(2)
    private val block = ByteBuffer.allocateDirect(1024 * 4).order(ByteOrder.LITTLE_ENDIAN).apply { limit(0) }
    private var blockFrames = 0
    private var playing = false
    private var finishing = false
    @Volatile var submittedFrames = 0L
        private set
    @Volatile var positionUs = 0L
        private set
    @Volatile var ended = false
        private set
    @Volatile var error: Throwable? = null
        private set
    @Volatile private var closed = false
    init {
        handler.post {
            try {
                sink = createSink()
                sink.configure(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
                    .setPcmEncoding(C.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelCount(2).build(), 0, null)
            } catch (failure: Exception) { error = failure }
        }
        handler.post(object : Runnable {
            override fun run() {
                if (closed) return
                try { if (playing && error == null) pump() } catch (failure: Exception) { error = failure }
                handler.postDelayed(this, 4)
            }
        })
    }
    fun enqueue(pcm: PcmDecodeBuffer) { handler.post { sources.addLast(pcm); ended = false } }
    fun finish() { handler.post { finishing = true } }
    fun play() { handler.post { if (error == null) { playing = true; sink.play() } } }
    fun pause() { handler.post { playing = false; if (::sink.isInitialized) sink.pause() } }

    private fun pump() {
        repeat(8) {
            if (!block.hasRemaining()) {
                block.clear()
                while (block.position() < block.capacity()) {
                    val source = sources.firstOrNull() ?: break
                    val current = converter ?: if (source.sampleRate > 0) PcmRateConverter(source, rate).also { converter = it } else break
                    if (!current.next(frame)) {
                        if (current.ended) { sources.removeFirst(); converter = null; continue }
                        break
                    }
                    block.putShort((frame[0] * 32768).toInt().coerceIn(-32768, 32767).toShort())
                    block.putShort((frame[1] * 32768).toInt().coerceIn(-32768, 32767).toShort())
                }
                block.flip()
                blockFrames = block.remaining() / 4
            }
            if (block.hasRemaining()) {
                if (!sink.handleBuffer(block, submittedFrames * 1_000_000 / rate, 1)) return@repeat
                submittedFrames += blockFrames
            } else if (finishing && sources.isEmpty()) {
                sink.playToEndOfStream()
                ended = sink.isEnded
            }
        }
        val position = sink.getCurrentPositionUs(finishing && sources.isEmpty())
        if (position != AudioSink.CURRENT_POSITION_NOT_SET) positionUs = position
    }

    /** Discard a complete output epoch; never called as a side effect of one decoder flushing. */
    fun flush() { handler.post {
        sources.clear(); converter = null; block.clear(); block.limit(0)
        submittedFrames = 0; positionUs = 0; ended = false; finishing = false
        if (::sink.isInitialized) sink.flush()
    } }

    override fun close() {
        closed = true
        val done = CountDownLatch(1)
        handler.post {
            try { if (::sink.isInitialized) sink.release() }
            finally { done.countDown(); thread.quitSafely() }
        }
        check(done.await(5, TimeUnit.SECONDS)) { "PCM output worker did not release" }
    }
}
