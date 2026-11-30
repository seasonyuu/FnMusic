package com.seasonyuu.fnmusic.core.model

import kotlinx.coroutines.flow.StateFlow

data class PlaybackTransitionSettings(
    val mode: TransitionMode = TransitionMode.None,
    val durationSeconds: Int = 3,
    val autoMixCrossfadeFallback: Boolean = true,
) {
    init { require(durationSeconds in 1..8) }
    val enabled get() = mode != TransitionMode.None
    constructor(enabled: Boolean, durationSeconds: Int = 3) : this(
        if (enabled) TransitionMode.Crossfade else TransitionMode.None, durationSeconds,
    )
    fun copy(enabled: Boolean, durationSeconds: Int = this.durationSeconds) = copy(
        mode = if (enabled) TransitionMode.Crossfade else TransitionMode.None, durationSeconds = durationSeconds,
    )
}

enum class PlaybackTransitionPhase { Idle, Preparing, Analyzing, Separating, Waiting, Mixing, Recovering }

data class PlaybackTransitionState(
    val phase: PlaybackTransitionPhase = PlaybackTransitionPhase.Idle,
    val unavailableReason: String? = null,
    val actualMode: TransitionMode = TransitionMode.None,
    val progress: Float = 0f,
    val reason: TransitionUnavailableReason? = null,
)

interface PlaybackTransitionController {
    val settings: StateFlow<PlaybackTransitionSettings>
    val ready: StateFlow<Boolean>
    val storageError: StateFlow<String?>
    val state: StateFlow<PlaybackTransitionState>
    fun update(settings: PlaybackTransitionSettings)
}

// Source compatibility for existing crossfade fixtures and controller wiring.
typealias CrossfadeSettings = PlaybackTransitionSettings
typealias CrossfadeState = PlaybackTransitionState
typealias CrossfadePhase = PlaybackTransitionPhase
typealias CrossfadeController = PlaybackTransitionController
