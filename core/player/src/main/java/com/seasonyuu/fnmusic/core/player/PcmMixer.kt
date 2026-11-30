package com.seasonyuu.fnmusic.core.player

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import com.seasonyuu.fnmusic.core.automix.AutoMixStream
import com.seasonyuu.fnmusic.core.automix.AutoMixFrameMixer
import com.seasonyuu.fnmusic.core.model.TransitionMode

/** Two decode inputs, one output-frame clock. Access only from the output worker. */
internal class PcmMixer(private val rate: Int, first: Input) : PcmFrameSource {
    class Input(val id: String, val buffer: PcmDecodeBuffer, val durationUs: Long, val startUs: Long) {
        lateinit var converter: PcmRateConverter
        var frames = 0L
    }
    data class Playback(val id: String, val positionUs: Long, val mixing: Boolean, val recovering: Boolean,
        val activeId: String, val nextId: String?, val skippedReason: String?,
        val mode: TransitionMode = TransitionMode.None, val progress: Float = 0f, val autoMixFailed: Boolean = false,
        val autoMixCommitted: Boolean = false)
    private data class Span(val start: Long, var end: Long, var recovering: Boolean = false,
        val mode: TransitionMode = TransitionMode.Crossfade)
    private var autoStream: AutoMixStream? = null
    private var autoMixer: AutoMixFrameMixer? = null
    private var autoFrames = 0L
    private val stems = FloatArray(16)
    private var autoFailed = false
    private var active = first.also { it.converter = PcmRateConverter(it.buffer, rate) }
    private var next: Input? = null
    private var fadeLimit = 0L
    private var faded = 0L
    private var fadeLength = 0L
    private var cancellation = -1L
    private var cancellationOut = 1f
    private var cancellationIn = 0f
    private val cancelLength = (rate / 20).coerceAtLeast(1).toLong()
    private val a = FloatArray(2)
    private val b = FloatArray(2)
    private var gainOut = 1f
    private var gainIn = 0f
    private var rendered = 0L
    private var reason: String? = null
    private val timeline = PcmOutputTimeline(rate).apply { append(0, first.id, first.startUs) }
    private val spans = ArrayDeque<Span>()
    override val ended get() = active.converter.ended && next == null

    fun setAutoMix(input: Input, stream: AutoMixStream): Boolean {
        val startUs = (stream.arrangement.candidate.outStartMs * 1000).toLong()
        if (next != null || active.startUs + active.frames * 1_000_000 / rate > startUs) return false
        setNext(input, 0)
        autoStream = stream
        autoMixer = AutoMixFrameMixer(stream.arrangement, rate)
        autoFrames = 0; autoFailed = false
        return true
    }
    fun close() { autoStream?.close(); autoStream = null }

    fun setNext(input: Input, seconds: Int) {
        check(next == null)
        input.converter = PcmRateConverter(input.buffer, rate)
        next = input
        reason = null
        val activeDuration = active.durationUs.takeIf { it > 0 } ?: 0L
        val incomingDuration = input.durationUs.takeIf { it > 0 } ?: 0L
        val capacityUs = minOf(
            active.buffer.capacityBytes.toLong() / 4 / active.buffer.channels * 1_000_000 / active.buffer.sampleRate,
            input.buffer.capacityBytes.toLong() / 4 / input.buffer.channels * 1_000_000 / input.buffer.sampleRate - 250_000,
        ).coerceAtLeast(0)
        fadeLimit = minOf(seconds * 1_000_000L, activeDuration / 2, incomingDuration / 2, capacityUs) * rate / 1_000_000
        if (seconds > 0 && fadeLimit < rate) reason = "曲目过短或缓冲容量不足，本次正常切歌"
    }

    /** False means the requested entry has already taken over the rendering timeline. */
    fun cancelNext(id: String): Boolean {
        if (active.id == id) return false
        if (next?.id != id) return true
        if (autoStream != null) {
            if (autoFrames > 0) return false
            close(); next = null; return true
        }
        if (fadeLength > 0) {
            if (cancellation < 0) {
                cancellation = 0; cancellationOut = gainOut; cancellationIn = gainIn
                spans.last().apply { end = rendered + cancelLength; recovering = true }
            }
        } else next = null
        return true
    }
    fun disableUpcomingFade() { if (fadeLength == 0L) fadeLimit = 0 }

    private fun promote() {
        val incoming = checkNotNull(next)
        active = incoming; next = null
        timeline.append(rendered, incoming.id, incoming.startUs + incoming.frames * 1_000_000 / rate)
        fadeLength = 0; faded = 0; cancellation = -1; gainOut = 1f; gainIn = 0f
    }
    override fun read(frame: FloatArray): Boolean {
        autoStream?.let { stream ->
            val plan = stream.arrangement.candidate
            if (autoFrames > 0 || active.startUs + active.frames * 1_000_000 / rate >= plan.outStartMs * 1000) {
                if (!stream.read(stems)) { if (stream.error != null) autoFailed = true; return false }
                if (autoFrames == 0L) {
                    timeline.append(rendered, active.id, (plan.outStartMs * 1000).toLong(), plan.outgoingRate)
                    spans.addLast(Span(rendered, rendered + stream.frames, mode = TransitionMode.AutoMix))
                }
                autoMixer!!.mix(stems, autoFrames * 1000.0 / rate, frame)
                autoFrames++; rendered++
                if (autoFrames >= stream.frames) { close(); autoMixer = null; promote() }
                return true
            }
        }
        val candidate = next
        if (fadeLength == 0L && candidate != null && fadeLimit >= rate) {
            val remaining = (active.durationUs - active.startUs).coerceAtLeast(0) * rate / 1_000_000 - active.frames
            if (remaining in rate.toLong()..fadeLimit) {
                val outgoingReady = active.buffer.availableFrames().toLong() * rate / active.buffer.sampleRate >= remaining + 32
                    || (active.buffer.ended && active.buffer.availableFrames().toLong() * rate / active.buffer.sampleRate >= remaining - 32)
                val incomingReady = candidate.buffer.availableFrames().toLong() * rate / candidate.buffer.sampleRate >= remaining + rate / 4 + 32
                if (outgoingReady && incomingReady) {
                    fadeLength = remaining
                    spans.addLast(Span(rendered, rendered + fadeLength))
                }
            } else if (remaining < rate && remaining > 0) {
                reason = "下一首未及时准备好，本次正常切歌"
                fadeLimit = 0
            }
        }
        if (!active.converter.next(a)) {
            if (active.converter.ended && candidate != null) {
                if (fadeLength > 0) spans.last().end = rendered
                promote()
                return read(frame)
            }
            return false
        }
        active.frames++
        if (fadeLength > 0 && candidate != null) {
            if (candidate.converter.next(b)) candidate.frames++ else {
                b.fill(0f)
                cancelNext(candidate.id)
                reason = "下一首缓冲中断，已退出交叉过渡"
            }
            if (cancellation >= 0) {
                val progress = (cancellation.toDouble() / (cancelLength - 1).coerceAtLeast(1)).coerceIn(0.0, 1.0).toFloat()
                gainOut = cancellationOut + (1 - cancellationOut) * progress
                gainIn = cancellationIn * (1 - progress)
                cancellation++
            } else {
                val progress = faded.toDouble() / (fadeLength - 1).coerceAtLeast(1)
                gainOut = cos(progress * PI / 2).toFloat(); gainIn = sin(progress * PI / 2).toFloat()
            }
            frame[0] = a[0] * gainOut + b[0] * gainIn
            frame[1] = a[1] * gainOut + b[1] * gainIn
            rendered++; faded++
            if (cancellation >= cancelLength) {
                next = null; fadeLength = 0; faded = 0; cancellation = -1; gainOut = 1f; gainIn = 0f
            } else if (cancellation < 0 && faded >= fadeLength) promote()
        } else {
            frame[0] = a[0]; frame[1] = a[1]; rendered++
        }
        return true
    }
    fun playback(audibleFrames: Long): Playback {
        val position = checkNotNull(timeline.position(audibleFrames))
        while (spans.isNotEmpty() && spans.first().end <= audibleFrames) spans.removeFirst()
        val span = spans.firstOrNull()?.takeIf { audibleFrames >= it.start && audibleFrames < it.end }
        return Playback(position.id, position.positionUs, span != null, span?.recovering == true,
            active.id, next?.id, reason, span?.mode ?: TransitionMode.None,
            span?.let { ((audibleFrames - it.start).toDouble() / (it.end - it.start).coerceAtLeast(1)).toFloat().coerceIn(0f, 1f) } ?: 0f,
            autoFailed, spans.any { it.mode == TransitionMode.AutoMix })
    }
}
