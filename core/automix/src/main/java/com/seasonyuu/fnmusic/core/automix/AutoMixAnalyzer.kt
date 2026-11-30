package com.seasonyuu.fnmusic.core.automix

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.seasonyuu.fnmusic.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import kotlin.math.*

data class AutoMixSource(val identity: String, val durationMs: Long)
data class AutoMixWindow(val file: File, val startMs: Double, val frames: Int, val sampleRate: Int)
fun interface AutoMixWindowExtractor {
    suspend fun extract(source: AutoMixSource, startMs: Long, durationMs: Long, sampleRate: Int, target: File): AutoMixWindow
}
class AutoMixUnavailable(val reason: TransitionUnavailableReason) : Exception(reason.name)
interface AutoMixPreparer {
    suspend fun prepare(outgoing: AutoMixSource, incoming: AutoMixSource, extractor: AutoMixWindowExtractor,
        valid: () -> Boolean, canEnter: (Double) -> Boolean = { true }, onPhase: (String) -> Unit = {}): PreparedAutoMix
}

/** Serial preparation; identities include account, quality, source and queue entry. */
class AutoMixAnalyzer(context: Context, private val components: AutoMixComponentManager) : AutoMixPreparer {
    private val app = context.applicationContext
    private val worker = AutoMixWorkerClient(app)
    private val serial = Mutex()
    private val cache = AutoMixWindowCache(File(app.cacheDir, "automix/windows"))
    private val profiles = object : LinkedHashMap<String, AutoMixProfile>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AutoMixProfile>?) = size > 8
    }
    override suspend fun prepare(outgoing: AutoMixSource, incoming: AutoMixSource, extractor: AutoMixWindowExtractor,
        valid: () -> Boolean, canEnter: (Double) -> Boolean, onPhase: (String) -> Unit): PreparedAutoMix = serial.withLock {
        var transferred: PreparedAutoMix? = null
        try { withContext(Dispatchers.Default) {
            val job = currentCoroutineContext().job
            components.awaitInitialized()
            val generation = components.generation()
            var entry: Double? = null
            fun checkContext() {
                job.ensureActive()
                if (!valid() || generation != components.generation()) throw AutoMixUnavailable(TransitionUnavailableReason.SourceChanged)
                if (entry?.let { !canEnter(it) } == true) throw AutoMixUnavailable(TransitionUnavailableReason.DeadlineMissed)
            }
            checkContext()
            if (!components.available()) throw AutoMixUnavailable(TransitionUnavailableReason.ModelsMissing)
            val key = "${outgoing.identity}|${outgoing.durationMs}|${incoming.identity}|${incoming.durationMs}|$generation"
            cache.acquire(key)?.let {
                if (!canEnter(it.arrangement.candidate.outStartMs)) { it.close(); throw AutoMixUnavailable(TransitionUnavailableReason.DeadlineMissed) }
                transferred = it
                return@withContext it
            }
            checkResources()
            val directory = cache.begin()
            try {
                suspend fun infer(component: AutoMixComponent, input: File, output: File) {
                    checkContext(); checkResources()
                    val folder = components.directory(component)
                    val prefix = if (component == AutoMixComponent.Beat) "beat-this" else "htdemucs"
                    val verify = components.components.value.first { it.component == component }.phase != AutoMixComponentPhase.Ready
                    try {
                        coroutineScope {
                            val monitor = launch {
                                while (isActive) { delay(500); checkContext(); checkResources(starting = false) }
                            }
                            try {
                                worker.run(if (component == AutoMixComponent.Beat) "beat" else "demucs",
                                    File(folder, "$prefix.onnx"), File(folder, "$prefix.check.json"), input, output, verify)
                            } finally { monitor.cancel() }
                        }
                        checkContext(); components.verified(component, generation)
                    } catch (e: CancellationException) { throw e }
                    catch (e: AutoMixUnavailable) { throw e }
                    catch (_: Exception) {
                        if (verify) components.invalid(component, generation)
                        throw AutoMixUnavailable(if (verify) TransitionUnavailableReason.ModelInvalid else TransitionUnavailableReason.WorkerFailed)
                    }
                }
                suspend fun profile(source: AutoMixSource, tail: Boolean): AutoMixProfile {
                    val id = "${source.identity}|${source.durationMs}|$tail|$generation"
                    profiles[id]?.let { return it }
                    val duration = minOf(40_000L, source.durationMs)
                    if (duration < 30_000) throw AutoMixUnavailable(TransitionUnavailableReason.InsufficientContext)
                    val start = if (tail) source.durationMs - duration else 0L
                    val pcm = File(directory, "features.pcm")
                    val window = extractor.extract(source, start, duration, 22050, pcm)
                    checkContext()
                    val features = pcm.inputStream().buffered().use {
                        FeatureExtractor.extract(FloatPcm.read(it, window.frames * 2), window.startMs, ::checkContext)
                    }
                    val input = File(directory, "mel.pcm"); val output = File(directory, "beats.pcm")
                    input.outputStream().buffered().use { FloatPcm.write(it, features.mel) }
                    infer(AutoMixComponent.Beat, input, output)
                    val scores = output.inputStream().buffered().use { FloatPcm.read(it, features.mel.size / 128 * 2) }
                    pcm.delete(); input.delete(); output.delete()
                    return features.profile(scores, tail).also { profiles[id] = it }
                }
                onPhase("分析节拍")
                val out = profile(outgoing, true); val into = profile(incoming, false)
                val candidate = AutoMixPlanner.plan(out, into, outgoing.durationMs.toDouble())
                    ?: throw AutoMixUnavailable(if (out.grid.stability < .85 || into.grid.stability < .85)
                        TransitionUnavailableReason.UnstableBeat else TransitionUnavailableReason.TempoMismatch)
                entry = candidate.outStartMs
                checkContext(); onPhase("分离声部")
                val a = prepareStems(outgoing, out, candidate, true, directory, extractor, ::checkContext, ::infer)
                val b = prepareStems(incoming, into, candidate, false, directory, extractor, ::checkContext, ::infer)
                checkContext(); onPhase("保护人声")
                val refined = VocalProtection.refine(candidate, out, into, a.second, b.second).arrangement
                    ?: throw AutoMixUnavailable(TransitionUnavailableReason.VocalLoss)
                val plan = refined.candidate
                val ratio = (into.measure(plan.inStartMs, plan.inStartMs + plan.durationMs).level /
                    out.measure(plan.outStartMs, plan.outStartMs + plan.durationMs * plan.outgoingRate).level).coerceIn(.5, 2.0)
                checkContext()
                cache.install(key, directory, refined.copy(levelRatio = ratio), a.first, b.first).also { transferred = it }
            } catch (e: Exception) {
                directory.deleteRecursively()
                if (e is CancellationException || e is AutoMixUnavailable) throw e
                throw AutoMixUnavailable(TransitionUnavailableReason.PreparationFailed)
            }
        } } catch (error: Exception) { transferred?.close(); throw error }
    }
    private fun checkResources(starting: Boolean = true) {
        val memory = ActivityManager.MemoryInfo()
        app.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        val hot = Build.VERSION.SDK_INT >= 29 && app.getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        val reserve = (if (starting) 1536L else 256L) * 1024 * 1024
        if (memory.lowMemory || memory.availMem < reserve || hot)
            throw AutoMixUnavailable(TransitionUnavailableReason.ResourcePressure)
    }
}
