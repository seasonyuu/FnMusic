package com.seasonyuu.fnmusic.feature.music

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.seasonyuu.fnmusic.core.model.*
import java.util.Locale

@Composable
internal fun AutoMixModelControls(controller: AutoMixComponentController) {
    val components by controller.components.collectAsState()
    val operation by controller.operation.collectAsState()
    val busy = operation != AutoMixModelOperation.Idle
    val installed = components.size == AutoMixComponent.entries.size && components.all { it.isInstalled }
    val supported = components.none { it.phase == AutoMixComponentPhase.Unsupported }
    val removable = components.any { it.isInstalled || it.phase == AutoMixComponentPhase.Error }
    val downloading = operation == AutoMixModelOperation.Downloading
    val ready = installed && !busy
    val status = when {
        downloading -> "下载中"
        ready -> "已就绪"
        else -> "未就绪"
    }
    val statusColor = if (downloading || ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("两个模型需配套使用", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Surface(color = statusColor.copy(alpha = .1f), contentColor = statusColor, shape = RoundedCornerShape(50),
                modifier = Modifier.testTag("automix-model-status").semantics(mergeDescendants = true) {
                    liveRegion = LiveRegionMode.Polite
                }) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(when {
                        downloading -> Icons.Rounded.Download
                        ready -> Icons.Rounded.CheckCircle
                        else -> Icons.Rounded.Info
                    }, null, Modifier.size(14.dp))
                    Text(status, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AutoMixComponent.entries.forEach { id ->
                val component = components.firstOrNull { it.component == id } ?: AutoMixComponentState(id)
                AutoMixModelCard(component, operation, Modifier.weight(1f).fillMaxHeight())
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (operation == AutoMixModelOperation.Downloading) {
                FilledTonalButton(controller::cancelDownload, Modifier.weight(1f).testTag("automix-cancel-download")) {
                    Icon(Icons.Rounded.Close, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("取消下载")
                }
            } else {
                FilledTonalButton(controller::downloadAll, Modifier.weight(1f).testTag("automix-download-all"),
                    enabled = supported && !busy && !installed) {
                    Icon(Icons.Rounded.Download, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("全部下载")
                }
            }
            OutlinedButton(controller::removeAll, Modifier.weight(1f).testTag("automix-remove-all"),
                enabled = !busy && removable) {
                Icon(Icons.Rounded.DeleteOutline, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (operation == AutoMixModelOperation.Removing) "正在移除" else "全部移除")
            }
        }
        components.filter { it.phase == AutoMixComponentPhase.Error }.forEach { component ->
            Text("${component.component.displayName}：${component.error ?: "下载或校验失败，请重试"}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        if (!installed && removable && !busy) Text("模型尚未齐备，点击全部下载可补齐；已有模型会保留。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun AutoMixModelCard(component: AutoMixComponentState, operation: AutoMixModelOperation, modifier: Modifier) {
    val downloading = component.phase == AutoMixComponentPhase.Downloading
    val verifying = component.phase == AutoMixComponentPhase.Verifying
    val progress = when {
        verifying -> 1f
        downloading -> (component.receivedBytes.toFloat() / component.totalBytes.coerceAtLeast(1)).coerceIn(0f, 1f)
        else -> 0f
    }
    val fill by animateFloatAsState(progress, tween(180), label = "model-download-fill")
    val fillColor = MaterialTheme.colorScheme.primary.copy(alpha = .14f)
    val status = when {
        operation == AutoMixModelOperation.Removing -> "正在移除"
        component.phase == AutoMixComponentPhase.Missing && operation == AutoMixModelOperation.Downloading -> "等待下载"
        else -> when (component.phase) {
            AutoMixComponentPhase.Missing -> "未下载"
            AutoMixComponentPhase.Downloading -> "下载中 · ${(progress * 100).toInt()}%"
            AutoMixComponentPhase.Verifying -> "正在校验"
            AutoMixComponentPhase.Installed -> "已安装"
            AutoMixComponentPhase.Ready -> "已就绪"
            AutoMixComponentPhase.Error -> "未就绪"
            AutoMixComponentPhase.Unsupported -> "设备不支持"
        }
    }
    Surface(modifier.testTag("automix-model-${component.component.name}").semantics(mergeDescendants = true) {
        stateDescription = status
        if (downloading || verifying) progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
    }, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface.copy(alpha = .24f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.drawBehind {
            if (downloading || verifying) drawRect(fillColor, size = Size(size.width * fill, size.height))
        }.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(component.component.displayName, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Icon(when {
                    component.isInstalled -> Icons.Rounded.CheckCircle
                    component.phase == AutoMixComponentPhase.Error -> Icons.Rounded.ErrorOutline
                    downloading || verifying || operation != AutoMixModelOperation.Idle -> Icons.Rounded.HourglassEmpty
                    else -> Icons.Rounded.Download
                }, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(status, style = MaterialTheme.typography.bodySmall,
                color = if (component.phase == AutoMixComponentPhase.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if (downloading) "${megabytes(component.receivedBytes)} / ${megabytes(component.totalBytes)} MB"
                else "${megabytes(component.totalBytes)} MB",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (downloading) Text("${megabytes(component.bytesPerSecond)} MB/s",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val AutoMixComponentState.isInstalled: Boolean
    get() = phase == AutoMixComponentPhase.Installed || phase == AutoMixComponentPhase.Ready
private fun megabytes(bytes: Long) = String.format(Locale.ROOT, "%.1f", bytes / 1_000_000.0)
