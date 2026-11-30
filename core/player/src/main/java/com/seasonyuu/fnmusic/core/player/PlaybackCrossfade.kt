package com.seasonyuu.fnmusic.core.player

import com.seasonyuu.fnmusic.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

class PlaybackCrossfade(scope: CoroutineScope, read: suspend () -> CrossfadeSettings,
    write: suspend (CrossfadeSettings) -> Unit) : CrossfadeController {
    private val current = MutableStateFlow(CrossfadeSettings())
    private val loaded = MutableStateFlow(false)
    private val error = MutableStateFlow<String?>(null)
    private val runtime = MutableStateFlow(CrossfadeState())
    private val saves = Channel<CrossfadeSettings>(Channel.CONFLATED)
    override val settings = current.asStateFlow()
    override val ready = loaded.asStateFlow()
    override val storageError = error.asStateFlow()
    override val state = runtime.asStateFlow()
    init {
        scope.launch {
            try { current.value = read() }
            catch (_: IOException) { error.value = "读取播放过渡设置失败，已保持关闭" }
            loaded.value = true
            for (value in saves) {
                try { write(value); error.value = null }
                catch (_: IOException) { error.value = "保存失败，请重新设置播放过渡" }
            }
        }
    }
    override fun update(settings: CrossfadeSettings) {
        if (!loaded.value) return
        current.value = settings
        saves.trySend(settings)
    }
    internal fun publish(state: CrossfadeState) { runtime.value = state }
}
