package com.seasonyuu.fnmusic.core.model

import kotlinx.coroutines.flow.StateFlow

val equalizerFrequencies = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)

enum class EqualizerPreset(val label: String, val curve: List<Int>) {
    Flat("平直", List(10) { 0 }),
    Pop("流行", listOf(-1, 0, 1, 2, 3, 3, 2, 1, 0, -1)),
    Rock("摇滚", listOf(4, 3, 2, 0, -2, -1, 1, 3, 4, 3)),
    Jazz("爵士", listOf(2, 2, 1, 2, -1, -1, 0, 1, 2, 3)),
    Classical("古典", listOf(2, 1, 0, 0, -1, -1, 0, 1, 2, 2)),
    Vocal("人声增强", listOf(-3, -2, -1, 0, 1, 3, 4, 2, 0, -1)),
    Bass("低音增强", listOf(5, 5, 4, 2, 0, 0, 0, 0, 0, 0)),
    Custom("自定义", emptyList()),
}

data class EqualizerSettings(
    val enabled: Boolean = false,
    val preset: EqualizerPreset = EqualizerPreset.Flat,
    val custom: List<Int> = EqualizerPreset.Flat.curve,
) {
    init { require(custom.size == equalizerFrequencies.size && custom.all { it in -12..12 }) }
    val gains get() = if (preset == EqualizerPreset.Custom) custom else preset.curve
    fun editBand(index: Int, gain: Int) = copy(enabled = true, preset = EqualizerPreset.Custom,
        custom = gains.toMutableList().apply { set(index, gain) })
}

interface EqualizerController {
    val settings: StateFlow<EqualizerSettings>
    val ready: StateFlow<Boolean>
    val storageError: StateFlow<String?>
    val encodedOutput: StateFlow<Boolean>
    fun update(settings: EqualizerSettings, persist: Boolean = true)
    fun save()
}
