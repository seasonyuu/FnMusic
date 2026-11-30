package com.seasonyuu.fnmusic.core.automix

import com.seasonyuu.fnmusic.core.model.*
import java.io.File
import kotlin.math.*

internal suspend fun prepareStems(source: AutoMixSource, profile: AutoMixProfile, candidate: AutoMixCandidate,
    tail: Boolean, directory: File, extractor: AutoMixWindowExtractor, checkContext: () -> Unit,
    infer: suspend (AutoMixComponent, File, File) -> Unit): Pair<PreparedStemWindow, VocalActivity> {
    val start = if (tail) candidate.outStartMs else min(candidate.inStartMs, max(profile.startMs, profile.firstAudibleMs - 100))
    val finish = if (tail) candidate.outStartMs + candidate.durationMs * candidate.outgoingRate else candidate.inStartMs + candidate.durationMs
    val from = floor(max(0.0, start - 1500)).toLong()
    val until = ceil(min(source.durationMs.toDouble(), finish + 1500)).toLong()
    if (until - from > 24_000 || until - from < 2000) throw AutoMixUnavailable(TransitionUnavailableReason.WindowTooLarge)
    val side = if (tail) "out" else "in"
    val original = File(directory, "$side-original.pcm")
    val stems = File(directory, "$side-stems.pcm")
    val window = extractor.extract(source, from, until - from, 44100, original)
    checkContext()
    if (window.startMs > start + 1 || window.startMs + window.frames * 1000.0 / 44100 < finish - 1)
        throw AutoMixUnavailable(TransitionUnavailableReason.InsufficientContext)
    infer(AutoMixComponent.Demucs, original, stems)
    val merged = File(directory, "$side-merged.pcm")
    val levels = DoubleArray((window.frames + 4409) / 4410)
    val counts = IntArray(levels.size)
    original.inputStream().buffered().use { raw -> stems.inputStream().buffered().use { separated ->
        merged.outputStream().buffered().use { destination ->
            var frame = 0
            while (frame < window.frames) {
                checkContext()
                val n = minOf(2048, window.frames - frame)
                val a = FloatPcm.read(raw, n * 2); val b = FloatPcm.read(separated, n * 6)
                val block = FloatArray(n * 8)
                for (i in 0 until n) {
                    a.copyInto(block, i * 8, i * 2, i * 2 + 2)
                    b.copyInto(block, i * 8 + 2, i * 6, i * 6 + 6)
                    val bin = (frame + i) / 4410
                    levels[bin] += b[i * 6 + 4].toDouble().pow(2) + b[i * 6 + 5].toDouble().pow(2)
                    counts[bin] += 2
                }
                FloatPcm.write(destination, block); frame += n
            }
        }
    } }
    for (i in levels.indices) levels[i] = sqrt(levels[i] / counts[i])
    val voice = VocalProtection.measure(profile, levels, window.startMs)
    original.delete(); stems.delete()
    val rate = if (tail) candidate.outgoingRate else 1.0
    val rendered = File(directory, "$side.pcm")
    val frames = if (abs(rate - 1) < 1e-8) {
        check(merged.renameTo(rendered)); window.frames
    } else {
        merged.inputStream().buffered().use { input -> rendered.outputStream().buffered().use { output ->
            NativeTimeStretch().render(input, output, window.frames, 8, 44100, rate, checkContext)
        } }.also { merged.delete() }
    }
    return PreparedStemWindow(rendered, window.startMs, frames, rate) to voice
}
