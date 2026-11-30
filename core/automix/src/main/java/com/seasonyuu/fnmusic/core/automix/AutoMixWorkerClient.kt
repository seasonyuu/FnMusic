package com.seasonyuu.fnmusic.core.automix

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Serial binding; cancellation closes IPC and tears down only the disposable inference process. */
internal class AutoMixWorkerClient(private val context: Context) {
    private val serial = Mutex()
    suspend fun run(kind: String, model: File, check: File, input: File? = null, output: File? = null,
        verify: Boolean = true): Bundle = serial.withLock {
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                val descriptors = mutableListOf<ParcelFileDescriptor>()
                var bound = false
                var binder: IBinder? = null
                var death: IBinder.DeathRecipient? = null
                lateinit var connection: ServiceConnection
                val main = Handler(Looper.getMainLooper())
                fun cleanup() {
                    death?.let { recipient -> runCatching { binder?.unlinkToDeath(recipient, 0) } }
                    if (bound) { bound = false; runCatching { context.unbindService(connection) } }
                    descriptors.forEach { runCatching { it.close() } }; descriptors.clear()
                }
                fun fail(error: Exception) {
                    cleanup()
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
                val response = Messenger(Handler(Looper.getMainLooper()) { message ->
                    if (message.what == AutoMixWorkerService.COMPLETE) {
                        cleanup()
                        if (continuation.isActive) continuation.resume(message.data)
                    } else fail(IOException(message.data.getString("error") ?: "分析进程失败"))
                    true
                })
                connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, service: IBinder) {
                        if (!continuation.isActive) { cleanup(); return }
                        binder = service
                        try {
                            death = IBinder.DeathRecipient { main.post { fail(IOException("分析进程已退出")) } }.also { service.linkToDeath(it, 0) }
                            fun open(file: File, mode: Int) = ParcelFileDescriptor.open(file, mode).also { descriptors += it }
                            val request = Bundle().apply {
                                putString("kind", kind); putBoolean("verify", verify)
                                putParcelable("model", open(model, ParcelFileDescriptor.MODE_READ_ONLY))
                                putParcelable("check", open(check, ParcelFileDescriptor.MODE_READ_ONLY))
                                if (input != null && output != null) {
                                    putInt("samples", (input.length() / 4).toInt())
                                    putParcelable("input", open(input, ParcelFileDescriptor.MODE_READ_ONLY))
                                    putParcelable("output", open(output, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY))
                                }
                            }
                            Messenger(service).send(Message.obtain(null, AutoMixWorkerService.RUN).apply { data = request; replyTo = response })
                            descriptors.forEach { it.close() }; descriptors.clear()
                        } catch (error: Exception) { fail(error) }
                    }
                    override fun onServiceDisconnected(name: ComponentName) = fail(IOException("分析进程连接中断"))
                    override fun onNullBinding(name: ComponentName) = fail(IOException("分析进程不可用"))
                    override fun onBindingDied(name: ComponentName) = fail(IOException("分析进程已退出"))
                }
                continuation.invokeOnCancellation {
                    main.post {
                        runCatching { binder?.let { Messenger(it).send(Message.obtain(null, AutoMixWorkerService.CANCEL)) } }
                        cleanup()
                    }
                }
                try {
                    bound = context.bindService(Intent(context, AutoMixWorkerService::class.java), connection, Context.BIND_AUTO_CREATE or Context.BIND_NOT_FOREGROUND)
                    if (!bound) fail(IOException("无法启动分析进程"))
                } catch (error: Exception) { fail(error) }
            }
        }
    }
}
