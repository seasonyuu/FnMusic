package com.seasonyuu.fnmusic.core.automix

import android.content.Context
import android.os.Build
import com.seasonyuu.fnmusic.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Models live outside media caches/backups. Readiness requires both integrity and actual inference. */
class AutoMixComponentManager internal constructor(
    private val root: File,
    private val scope: CoroutineScope,
    private val supported: Boolean,
    private val assets: List<ModelAsset>,
    private val client: OkHttpClient,
) : AutoMixComponentController {
    constructor(context: Context, scope: CoroutineScope) : this(
        File(context.noBackupFilesDir, "automix/models-v2"), scope,
        Build.SUPPORTED_ABIS.any { it == "arm64-v8a" || it == "x86_64" }, ModelAsset.all,
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS).callTimeout(15, TimeUnit.MINUTES).build(),
    )
    private val serial = Mutex()
    private val initialized = CompletableDeferred<Unit>()
    private val revision = AtomicLong()
    private val mutable = MutableStateFlow(assets.map { AutoMixComponentState(it.id,
        if (supported) AutoMixComponentPhase.Missing else AutoMixComponentPhase.Unsupported, totalBytes = it.bytes) })
    override val components = mutable.asStateFlow()
    private var downloadJob: Job? = null
    @Volatile private var activeCall: okhttp3.Call? = null
    private val mutableOperation = MutableStateFlow(AutoMixModelOperation.Idle)
    override val operation = mutableOperation.asStateFlow()
    init {
        scope.launch(Dispatchers.IO) {
            try { serial.withLock {
                root.mkdirs()
                for (asset in assets) {
                    val old = File(root, "staging-${asset.id.name}/old")
                    val destination = directory(asset.id)
                    // Recover an interrupted directory swap before removing abandoned staging.
                    if (!destination.exists() && old.exists()) check(old.renameTo(destination))
                }
                root.listFiles()?.filter { it.name.startsWith("staging-") }?.forEach { it.deleteRecursively() }
                if (supported) for (asset in assets) {
                    val directory = directory(asset.id)
                    if (directory.exists()) try {
                        validate(asset, directory)
                        state(asset.id) { copy(phase = AutoMixComponentPhase.Installed) }
                    } catch (_: Exception) { state(asset.id) { copy(phase = AutoMixComponentPhase.Error, error = "模型文件校验失败，请重新下载") } }
                }
            } } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (supported) assets.forEach { asset -> state(asset.id) {
                    copy(phase = AutoMixComponentPhase.Error, error = "无法读取模型目录，请重试")
                } }
            } finally { initialized.complete(Unit) }
        }
    }
    internal fun generation() = revision.get()
    internal suspend fun awaitInitialized() = initialized.await()
    internal fun directory(id: AutoMixComponent) = File(root, id.name.lowercase())
    internal fun available() = operation.value == AutoMixModelOperation.Idle && components.value.all { it.phase == AutoMixComponentPhase.Installed || it.phase == AutoMixComponentPhase.Ready }
    internal fun verified(id: AutoMixComponent, generation: Long) {
        if (revision.get() == generation) state(id) { copy(phase = AutoMixComponentPhase.Ready, error = null) }
    }
    internal fun invalid(id: AutoMixComponent, generation: Long) {
        if (revision.get() == generation) state(id) { copy(phase = AutoMixComponentPhase.Error, error = "模型推理校验失败，请重试或重新下载") }
    }

    override fun downloadAll() {
        if (!supported || !mutableOperation.compareAndSet(AutoMixModelOperation.Idle, AutoMixModelOperation.Downloading)) return
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            initialized.await()
            serial.withLock {
                for (asset in assets) {
                    ensureActive()
                    val phase = components.value.first { it.component == asset.id }.phase
                    if (phase == AutoMixComponentPhase.Installed || phase == AutoMixComponentPhase.Ready) continue
                    if (!install(asset)) break
                }
            }
        }
        downloadJob = job
        job.invokeOnCompletion { mutableOperation.value = AutoMixModelOperation.Idle }
        job.start()
    }

    private suspend fun install(asset: ModelAsset): Boolean {
        val component = asset.id
        revision.incrementAndGet()
        val staging = File(root, "staging-${component.name}")
        val previous = components.value.first { it.component == component }
        state(component) { copy(phase = AutoMixComponentPhase.Downloading, error = null, receivedBytes = 0) }
        try {
            staging.deleteRecursively(); check(staging.mkdirs())
            check(root.usableSpace >= asset.bytes * 4) { "可用空间不足，无法下载并安装模型" }
            val archive = File(staging, "model.zip")
            var failure: Exception? = null
            for (url in asset.urls) {
                currentCoroutineContext().ensureActive()
                try {
                    val call = client.newCall(Request.Builder().url(url).build())
                    activeCall = call
                    val job = currentCoroutineContext().job
                    val began = System.nanoTime()
                    var last = 0L
                    call.execute().use { response ->
                        if (!response.isSuccessful) throw IOException("模型服务器响应 ${response.code}")
                        val body = response.body ?: throw IOException("模型下载为空")
                        if (body.contentLength() > asset.bytes) throw IOException("模型下载超过固定包体大小")
                        ModelArchive.download(body.byteStream(), archive, asset.bytes, asset.sha256, { job.ensureActive() }) { received ->
                            val now = System.nanoTime()
                            if (now - last > 200_000_000 || received == asset.bytes) {
                                last = now
                                state(component) { copy(receivedBytes = received,
                                    bytesPerSecond = (received * 1_000_000_000.0 / (now - began).coerceAtLeast(1)).toLong()) }
                            }
                        }
                    }
                    failure = null; break
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    failure = e
                } finally { activeCall = null }
            }
            failure?.let { throw it }
            state(component) { copy(phase = AutoMixComponentPhase.Verifying, bytesPerSecond = 0) }
            val extracted = File(staging, "files")
            val job = currentCoroutineContext().job
            ModelArchive.extract(archive, extracted, asset.allowedFiles, 192L * 1024 * 1024) { job.ensureActive() }
            validate(asset, extracted)
            currentCoroutineContext().ensureActive()
            val destination = directory(component)
            val old = File(staging, "old")
            if (destination.exists()) check(destination.renameTo(old)) { "无法替换模型" }
            if (!extracted.renameTo(destination)) {
                old.renameTo(destination)
                throw IOException("无法安装模型")
            }
            state(component) { copy(phase = AutoMixComponentPhase.Installed, receivedBytes = asset.bytes, bytesPerSecond = 0, error = null) }
            return true
        } catch (cancelled: CancellationException) {
            state(component) { previous.copy(bytesPerSecond = 0) }
            throw cancelled
        } catch (e: Exception) {
            state(component) { copy(phase = AutoMixComponentPhase.Error, bytesPerSecond = 0,
                error = e.message?.take(160) ?: "模型安装失败") }
            return false
        } finally { staging.deleteRecursively(); revision.incrementAndGet() }
    }

    override fun cancelDownload() {
        downloadJob?.cancel()
        activeCall?.cancel()
    }

    override fun removeAll() {
        if (!mutableOperation.compareAndSet(AutoMixModelOperation.Idle, AutoMixModelOperation.Removing)) return
        // Invalidate in-flight plans immediately, before acquiring the model directory lock.
        revision.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            initialized.await()
            serial.withLock {
                for (asset in assets) {
                    try {
                        check(directory(asset.id).deleteRecursively()) { "无法移除模型，请重试" }
                        state(asset.id) { AutoMixComponentState(asset.id,
                            if (supported) AutoMixComponentPhase.Missing else AutoMixComponentPhase.Unsupported,
                            totalBytes = asset.bytes) }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (e: Exception) { state(asset.id) {
                        copy(phase = AutoMixComponentPhase.Error, error = e.message ?: "无法移除模型，请重试")
                    } }
                }
            }
        }.invokeOnCompletion { mutableOperation.value = AutoMixModelOperation.Idle }
    }
    private fun state(id: AutoMixComponent, transform: AutoMixComponentState.() -> AutoMixComponentState) {
        mutable.update { list -> list.map { if (it.component == id) it.transform() else it } }
    }
    private fun validate(asset: ModelAsset, directory: File) {
        val manifest = File(directory, "manifest.json")
        check(manifest.length() in 1..16384 && ModelArchive.digest(manifest) == asset.manifestSha256) { "模型清单校验失败" }
        val files = JSONObject(manifest.readText()).getJSONArray("files")
        check(files.length() == 2)
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            val name = item.getString("file")
            check(name in asset.allowedFiles)
            val file = File(directory, name)
            check(file.length() == item.getLong("bytes") && ModelArchive.digest(file) == item.getString("sha256")) { "模型文件校验失败" }
        }
    }
}
