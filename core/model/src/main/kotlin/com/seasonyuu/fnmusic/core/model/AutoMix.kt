package com.seasonyuu.fnmusic.core.model

import kotlinx.coroutines.flow.StateFlow

enum class AutoMixComponent(val displayName: String) { Beat("节拍分析"), Demucs("声部分离") }
enum class AutoMixComponentPhase { Missing, Downloading, Verifying, Installed, Ready, Error, Unsupported }
enum class AutoMixModelOperation { Idle, Downloading, Removing }
data class AutoMixComponentState(
    val component: AutoMixComponent,
    val phase: AutoMixComponentPhase = AutoMixComponentPhase.Missing,
    val receivedBytes: Long = 0,
    val totalBytes: Long = 0,
    val bytesPerSecond: Long = 0,
    val error: String? = null,
)
interface AutoMixComponentController {
    val components: StateFlow<List<AutoMixComponentState>>
    val operation: StateFlow<AutoMixModelOperation>
    fun downloadAll()
    fun cancelDownload()
    fun removeAll()
}

enum class TransitionMode { None, Crossfade, AutoMix }
enum class TransitionUnavailableReason {
    ModelsMissing, ModelInvalid, UnsupportedSource, InsufficientContext, UnstableBeat,
    TempoMismatch, VocalLoss, WindowTooLarge, ResourcePressure, DeadlineMissed,
    WorkerFailed, PreparationFailed, PlaybackParameters, SourceChanged,
}
