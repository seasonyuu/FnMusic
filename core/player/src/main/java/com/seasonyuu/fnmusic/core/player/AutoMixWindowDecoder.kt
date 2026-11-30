package com.seasonyuu.fnmusic.core.player

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import com.seasonyuu.fnmusic.core.automix.*
import com.seasonyuu.fnmusic.core.model.StreamingQuality
import com.seasonyuu.fnmusic.core.model.TransitionUnavailableReason
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.roundToLong

/** One additional decode slot; finite extraction yields whenever the audible slot needs data. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class AutoMixWindowDecoder(private val context: Context, private val items: Map<String, MediaItem>,
    private val quality: StreamingQuality, private val playbackHealthy: () -> Boolean,
    private val sources: (String) -> MediaSource.Factory = { QualityMediaSourceFactory(context, it, quality, analysis = true) }) : AutoMixWindowExtractor {
    private val serial = Mutex()
    override suspend fun extract(source: AutoMixSource, startMs: Long, durationMs: Long, sampleRate: Int, target: File): AutoMixWindow = serial.withLock {
        require(sampleRate == 22050 || sampleRate == 44100)
        val item = items[source.identity] ?: throw AutoMixUnavailable(TransitionUnavailableReason.SourceChanged)
        val owner = "analysis-${UUID.randomUUID()}"
        var owned: PcmDecodeSlot? = null
        try {
            val slot = withContext(Dispatchers.Main.immediate) {
                PcmDecodeSlot(context, sources(owner)).also {
                    owned = it
                    // Register ownership before prepare or the dispatch back can be cancelled.
                    it.prepare(item, (startMs - 250).coerceAtLeast(0))
                }
            }
            withTimeout(30_000) {
                while (slot.pcm.startTimeUs == null || slot.pcm.sampleRate == 0) {
                    slot.error?.let { throw it }; delay(10)
                }
                val origin = checkNotNull(slot.pcm.startTimeUs)
                val wantedUs = startMs * 1000
                if (origin > wantedUs + 1000) throw AutoMixUnavailable(TransitionUnavailableReason.UnsupportedSource)
                val skip = ((wantedUs - origin).coerceAtLeast(0) * sampleRate / 1_000_000.0).roundToLong()
                val frames = durationMs * sampleRate / 1000
                val converter = PcmRateConverter(slot.pcm, sampleRate)
                withContext(Dispatchers.IO) {
                    val block = ByteBuffer.allocate(2048 * 8).order(ByteOrder.LITTLE_ENDIAN)
                    val frame = FloatArray(2)
                    var read = 0L; var written = 0L; var lastHeartbeat = 0L
                    target.outputStream().buffered().use { output ->
                        while (written < frames) {
                            ensureActive()
                            slot.error?.let { throw it }
                            if (!playbackHealthy()) { delay(50); continue }
                            if (!converter.next(frame)) {
                                if (converter.ended) throw AutoMixUnavailable(TransitionUnavailableReason.InsufficientContext)
                                delay(5); continue
                            }
                            if (read++ < skip) continue
                            block.putFloat(frame[0]); block.putFloat(frame[1]); written++
                            if (!block.hasRemaining()) { output.write(block.array()); block.clear() }
                            if (written - lastHeartbeat >= sampleRate * 3) {
                                lastHeartbeat = written
                                PlayerDependencies.maintainAnalysisLease(owner, startMs / 1000 + written / sampleRate)
                            }
                        }
                        output.write(block.array(), 0, block.position())
                    }
                    AutoMixWindow(target, (origin + skip * 1_000_000.0 / sampleRate) / 1000, written.toInt(), sampleRate)
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) { owned?.close(); PlayerDependencies.releaseTranscodeLease(owner) }
        }
    }
}
