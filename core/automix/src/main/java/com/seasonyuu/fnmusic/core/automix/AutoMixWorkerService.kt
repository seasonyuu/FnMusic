package com.seasonyuu.fnmusic.core.automix

import android.app.Service
import android.content.Intent
import android.os.*
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** A private, bound process. Its death never owns playback, a queue, credentials or an AudioTrack. */
class AutoMixWorkerService : Service() {
    private val executor = Executors.newSingleThreadExecutor { work -> Thread(work, "AutoMix inference") }
    private val busy = AtomicBoolean()
    private val cancelled = AtomicBoolean()
    @Volatile private var session: ModelSession? = null
    private val handler = Handler(Looper.getMainLooper()) { message ->
        when (message.what) {
            RUN -> {
                val request = message.data.apply { classLoader = ParcelFileDescriptor::class.java.classLoader }
                val callback = message.replyTo
                if (busy.compareAndSet(false, true)) {
                    cancelled.set(false)
                    executor.execute { execute(request, callback) }
                } else {
                    closeDescriptors(request)
                    callback.send(Message.obtain(null, FAILED).apply { data = Bundle().apply { putString("error", "分析进程忙碌") } })
                }
            }
            CANCEL -> { cancelled.set(true); session?.cancel() }
        }
        true
    }
    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent) = messenger.binder

    @Suppress("DEPRECATION")
    private fun execute(request: Bundle, callback: Messenger) {
        val start = SystemClock.elapsedRealtime()
        val model = request.getParcelable<ParcelFileDescriptor>("model")
        val check = request.getParcelable<ParcelFileDescriptor>("check")
        val input = request.getParcelable<ParcelFileDescriptor>("input")
        val output = request.getParcelable<ParcelFileDescriptor>("output")
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val kind = request.getString("kind")
            require(kind == "beat" || kind == "demucs")
            requireNotNull(model); requireNotNull(check)
            require(model.statSize in 1..200_000_000 && check.statSize in 1..32_768)
            checkCancelled()
            ModelSession("/proc/self/fd/${model.fd}").use { current ->
                session = current
                try {
                    if (request.getBoolean("verify", true)) {
                        val json = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(check.fileDescriptor)).use { it.readBytes().toString(Charsets.UTF_8) }
                        current.verify(kind, json)
                    }
                    checkCancelled()
                    if (input != null && output != null) {
                        val samples = request.getInt("samples")
                        val limit = if (kind == "beat") 2002 * 128 else 1058444 * 2
                        require(samples in 1..limit && input.statSize == samples.toLong() * 4)
                        val data = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(input.fileDescriptor)).use { FloatPcm.read(it, samples) }
                        val result = if (kind == "beat") ModelInference.beats(current, data, ::checkCancelled) else
                            ModelInference.separate(current, data, ::checkCancelled).stems
                        checkCancelled()
                        ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(output.fileDescriptor)).buffered().use {
                            FloatPcm.write(it, result)
                        }
                    }
                } finally { session = null }
            }
            checkCancelled()
            val peakKb = File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("VmHWM:") }?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull() ?: 0
            }
            callback.send(Message.obtain(null, COMPLETE).apply { data = Bundle().apply {
                putLong("elapsedMs", SystemClock.elapsedRealtime() - start)
                putLong("peakKb", peakKb)
            } })
        } catch (error: Exception) {
            runCatching { callback.send(Message.obtain(null, FAILED).apply { data = Bundle().apply {
                // No source paths, model inputs or credentials leave the worker in diagnostics.
                putString("error", if (cancelled.get()) "分析已取消" else "模型推理失败（${error.javaClass.simpleName}）")
            } }) }
        } finally {
            closeDescriptors(request)
            busy.set(false)
        }
    }
    private fun checkCancelled() { if (cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedException() }
    @Suppress("DEPRECATION")
    private fun closeDescriptors(request: Bundle) {
        for (key in listOf("model", "check", "input", "output")) runCatching { request.getParcelable<ParcelFileDescriptor>(key)?.close() }
    }
    override fun onDestroy() {
        cancelled.set(true)
        executor.shutdownNow()
        // This process is dedicated to inference. Unbinding releases even native allocator arenas.
        if (ApplicationProcess.isAutoMixProcess()) Process.killProcess(Process.myPid())
        super.onDestroy()
    }
    companion object { internal const val RUN = 1; internal const val CANCEL = 2; internal const val COMPLETE = 3; internal const val FAILED = 4 }
}

object ApplicationProcess {
    fun isAutoMixProcess(): Boolean = if (Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName().endsWith(":automix") else
        runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000').endsWith(":automix") }.getOrDefault(false)
}
