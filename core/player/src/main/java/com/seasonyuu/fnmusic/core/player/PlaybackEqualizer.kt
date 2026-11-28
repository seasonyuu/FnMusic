package com.seasonyuu.fnmusic.core.player

import com.seasonyuu.fnmusic.core.model.EqualizerController
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

class PlaybackEqualizer(scope: CoroutineScope, read: suspend () -> EqualizerSettings,
    write: suspend (EqualizerSettings) -> Unit) : EqualizerController {
    private val current = MutableStateFlow(EqualizerSettings())
    private val loaded = MutableStateFlow(false)
    private val error = MutableStateFlow<String?>(null)
    internal val encoded = MutableStateFlow(false)
    // UI edits and this collector use the application main scope. Only completed gestures
    // are written, with the latest snapshot retained while a previous write is in flight.
    private var unsavedPreview = false
    private val saves = Channel<EqualizerSettings>(Channel.CONFLATED)
    override val settings = current.asStateFlow()
    override val ready = loaded.asStateFlow()
    override val storageError = error.asStateFlow()
    override val encodedOutput = encoded.asStateFlow()

    init {
        scope.launch {
            var retryDelayMs = 1_000L
            while (true) {
                try {
                    current.value = read()
                    break
                } catch (_: IOException) {
                    error.value = "读取均衡器设置失败，正在重试"
                    delay(retryDelayMs)
                    retryDelayMs = (retryDelayMs * 2).coerceAtMost(30_000L)
                }
            }
            error.value = null
            loaded.value = true
            for (value in saves) {
                try { write(value); error.value = null }
                catch (_: IOException) { error.value = "保存失败，请重新选择或调节" }
            }
        }
    }

    override fun update(settings: EqualizerSettings, persist: Boolean) {
        if (!loaded.value) return
        current.value = settings
        unsavedPreview = true
        if (persist) save()
    }

    override fun save() {
        if (unsavedPreview) {
            saves.trySend(current.value)
            unsavedPreview = false
        }
    }
}
