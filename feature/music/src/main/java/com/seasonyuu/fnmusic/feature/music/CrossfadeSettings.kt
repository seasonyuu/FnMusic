package com.seasonyuu.fnmusic.feature.music

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import com.seasonyuu.fnmusic.core.model.*
import com.seasonyuu.fnmusic.core.designsystem.LiquidToggle
import com.seasonyuu.fnmusic.core.designsystem.LocalFnBackdrop
import kotlin.math.roundToInt

internal val LocalCrossfadeController = compositionLocalOf<CrossfadeController?> { null }
internal val LocalAutoMixComponents = compositionLocalOf<AutoMixComponentController?> { null }

@Composable
internal fun CrossfadeSettingsCard(controller: CrossfadeController) {
    val settings by controller.settings.collectAsState()
    val ready by controller.ready.collectAsState()
    val error by controller.storageError.collectAsState()
    val state by controller.state.collectAsState()
    var seconds by remember(settings.durationSeconds) { mutableFloatStateOf(settings.durationSeconds.toFloat()) }
    SettingsCard(modifier = Modifier.testTag("crossfade-settings")) {
        Text("播放过渡", style = MaterialTheme.typography.titleMedium)
        Text("为自然切歌选择衔接方式", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            TransitionMode.entries.forEach { mode ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag("transition-mode-${mode.name}")
                    .selectable(selected = settings.mode == mode, enabled = ready, role = Role.RadioButton,
                        onClick = { controller.update(settings.copy(mode = mode)) }),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    RadioButton(settings.mode == mode, onClick = null, enabled = ready)
                    Text(when (mode) { TransitionMode.None -> "无过渡"; TransitionMode.Crossfade -> "交叉过渡"; TransitionMode.AutoMix -> "AutoMix" },
                        style = MaterialTheme.typography.bodyLarge)
                    if (mode == TransitionMode.AutoMix) Surface(color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.small) {
                        Text("Beta", Modifier.padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = settings.mode == TransitionMode.AutoMix,
            modifier = Modifier.testTag("automix-settings-details"),
            enter = expandVertically(tween(240), expandFrom = Alignment.Top) + fadeIn(tween(160)),
            exit = shrinkVertically(tween(240), shrinkTowards = Alignment.Top) + fadeOut(tween(120)),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("在本机分析节拍和人声，自动选择衔接点。需手动下载约 175 MB 模型；准备时会额外读取音频、使用内存与电量。资源不足时自动回退。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    buildAnnotatedString {
                        append("感谢 ")
                        withLink(LinkAnnotation.Url(
                            "https://github.com/SPlayer-Dev/SPlayer-Next",
                            TextLinkStyles(SpanStyle(color = MaterialTheme.colorScheme.primary,
                                textDecoration = TextDecoration.Underline)),
                        )) { append("SPlayer-Next") }
                        append(" 提供 AutoMix 的思路与灵感。")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LocalAutoMixComponents.current?.let { AutoMixModelControls(it) }
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("无法混音时交叉过渡", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    CompositionLocalProvider(LocalFnBackdrop provides null) {
                        LiquidToggle(settings.autoMixCrossfadeFallback, { controller.update(settings.copy(autoMixCrossfadeFallback = it)) },
                            enabled = ready, modifier = Modifier.testTag("automix-fallback").semantics { contentDescription = "无法混音时交叉过渡" })
                    }
                }
            }
        }
        // Keep scroll correction gradual so the toggle does not jump while its thumb animates.
        AnimatedVisibility(
            visible = settings.mode == TransitionMode.Crossfade || settings.mode == TransitionMode.AutoMix && settings.autoMixCrossfadeFallback,
            enter = expandVertically(tween(240), expandFrom = Alignment.Top) + fadeIn(tween(160)),
            exit = shrinkVertically(tween(240), shrinkTowards = Alignment.Top) + fadeOut(tween(120)),
        ) {
          Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(if (settings.mode == TransitionMode.AutoMix) "回退时长" else "过渡时长", style = MaterialTheme.typography.bodyMedium)
                Text("${seconds.roundToInt()} 秒", style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
            }
            Slider(seconds, { seconds = it }, enabled = ready,
                onValueChangeFinished = { controller.update(settings.copy(durationSeconds = seconds.roundToInt())) },
                valueRange = 1f..8f, steps = 6,
                modifier = Modifier.testTag("crossfade-duration").semantics {
                    contentDescription = "交叉过渡时长"; stateDescription = "${seconds.roundToInt()} 秒"
                })
          }
        }
        Text("支持本机和 AirPlay；单曲循环、手动切歌不使用过渡。关闭后，已经开始的过渡会完成。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (settings.enabled) state.unavailableReason?.let {
            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun transitionState(): PlaybackTransitionState {
    val controller = LocalCrossfadeController.current ?: return PlaybackTransitionState()
    val state by controller.state.collectAsState()
    return state
}
@Composable
internal fun crossfadeLabel(): String? {
    val state = transitionState()
    return if (state.phase != CrossfadePhase.Mixing) null else when (state.actualMode) {
        TransitionMode.AutoMix -> "AutoMix 中"
        TransitionMode.Crossfade -> "交叉过渡中"
        TransitionMode.None -> null
    }
}
