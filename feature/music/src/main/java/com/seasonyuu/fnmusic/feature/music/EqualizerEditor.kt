package com.seasonyuu.fnmusic.feature.music

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.seasonyuu.fnmusic.core.designsystem.*
import com.seasonyuu.fnmusic.core.model.*
import kotlin.math.roundToInt

internal val LocalOpenEqualizer = compositionLocalOf<(() -> Unit)?> { null }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun EqualizerSheet(controller: EqualizerController, dismiss: () -> Unit) {
    val contentRipple = LocalRippleConfiguration.current
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        ModalBottomSheet(
            onDismissRequest = dismiss,
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
            sheetMaxWidth = 900.dp,
            containerColor = MaterialTheme.colorScheme.background,
        ) {
            CompositionLocalProvider(LocalRippleConfiguration provides contentRipple) {
                EqualizerEditor(controller, Modifier.fillMaxWidth().fillMaxHeight(.92f))
            }
        }
    }
}

@Composable
internal fun EqualizerEditor(controller: EqualizerController, modifier: Modifier = Modifier, back: (() -> Unit)? = null) {
    DisposableEffect(controller) { onDispose { controller.save() } }
    val settings by controller.settings.collectAsState()
    val ready by controller.ready.collectAsState()
    val encoded by controller.encodedOutput.collectAsState()
    val error by controller.storageError.collectAsState()
    var manual by rememberSaveable { mutableStateOf(false) }
    val fontScale = LocalDensity.current.fontScale
    val colors = MaterialTheme.colorScheme
    val controlsEnabled = ready && settings.enabled
    BoxWithConstraints(modifier.then(if (back == null) Modifier.background(colors.background) else Modifier)) {
        val wide = maxWidth >= 540.dp * fontScale.coerceAtLeast(1f)
        Column(Modifier.fillMaxSize()) {
            if (back != null) {
                Box(Modifier.padding(horizontal = 20.dp)) { PageTitle("均衡器", back) }
            }
            val contentPadding = if (back == null) {
                PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp)
            } else {
                edgeToEdgeContentPadding(horizontal = 20.dp, top = 20.dp, bottom = 28.dp, includeTopInset = false)
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(contentPadding),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (back == null) "均衡器" else "启用均衡器", Modifier.weight(1f),
                        style = if (back == null) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.titleMedium,
                        fontWeight = if (back == null) FontWeight.Bold else null, color = FnTextPrimary)
                    LiquidToggle(checked = settings.enabled, enabled = ready,
                        onCheckedChange = { controller.update(settings.copy(enabled = it)) },
                        modifier = Modifier.sizeIn(minHeight = 48.dp).semantics { contentDescription = "启用均衡器" })
                }
                if (settings.enabled && encoded) Text("当前输出使用编码直通，均衡器未生效", color = FnTextSecondary)
                error?.let { Text(it, color = colors.error) }

                val presets: @Composable () -> Unit = {
                    PresetGrid(settings, controlsEnabled) { controller.update(settings.copy(preset = it)) }
                }
                val bands: @Composable () -> Unit = {
                    BandControls(settings, controlsEnabled, controller) { manual = true }
                }
                Column(Modifier.alpha(if (controlsEnabled) 1f else 0.38f),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (wide) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            Column(Modifier.weight(.95f)) { presets() }
                            Column(Modifier.weight(1.25f)) {
                                SectionLabel("手动调节")
                                bands()
                            }
                        }
                    } else {
                        presets()
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                            .background(FnCard).clickable(enabled = controlsEnabled, role = Role.Button) { manual = !manual }
                            .heightIn(min = 52.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("手动调节", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = FnTextPrimary)
                            Icon(if (manual) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                if (manual) "收起" else "展开", tint = FnTextSecondary)
                        }
                        if (manual) bands()
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, Modifier.padding(start = 4.dp, bottom = 8.dp), color = FnTextSecondary,
        style = MaterialTheme.typography.labelLarge)
}

@Composable
private fun PresetGrid(settings: EqualizerSettings, enabled: Boolean, select: (EqualizerPreset) -> Unit) {
    Column {
        SectionLabel("音效预设")
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            EqualizerPreset.entries.chunked(2).forEach { pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEach { preset ->
                        val selected = settings.preset == preset
                        val ink = if (selected) FnAccent else FnTextSecondary
                        val gains = if (preset == EqualizerPreset.Custom) settings.custom else preset.curve
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                            .background(if (selected) FnAccent.copy(alpha = .13f) else FnCard)
                            .selectable(selected, enabled = enabled, role = Role.RadioButton) { select(preset) }
                            .heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(preset.label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                                    color = FnTextPrimary, fontWeight = FontWeight.SemiBold)
                                if (selected) Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tint = ink)
                            }
                            Spacer(Modifier.height(3.dp))
                            Canvas(Modifier.width(56.dp).height(12.dp)) {
                                fun point(i: Int) = Offset(size.width * i / 9, size.height * (.5f - gains[i] / 25f))
                                for (i in 1..9) drawLine(ink, point(i - 1), point(i), 1.5.dp.toPx(), StrokeCap.Round)
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BandControls(settings: EqualizerSettings, enabled: Boolean, controller: EqualizerController, onEdit: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
        .background(FnCard).padding(horizontal = 12.dp)) {
        equalizerFrequencies.forEachIndexed { index, frequency ->
            val label = if (frequency < 1000) "$frequency Hz" else "${frequency / 1000} kHz"
            val gain = settings.gains[index]
            val level = if (gain > 0) "+$gain dB" else "$gain dB"
            if (index > 0) HorizontalDivider(color = FnTextSecondary.copy(alpha = .12f))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(label, Modifier.widthIn(min = 54.dp), style = MaterialTheme.typography.labelMedium, color = FnTextPrimary)
                Slider(gain.toFloat(), { value ->
                    val db = value.roundToInt()
                    if (db != controller.settings.value.gains[index]) {
                        onEdit()
                        controller.update(controller.settings.value.editBand(index, db), persist = false)
                    }
                }, modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                    contentDescription = label
                    stateDescription = level
                }, enabled = enabled, valueRange = -12f..12f, steps = 23, onValueChangeFinished = controller::save,
                    thumb = {
                        Spacer(Modifier.size(20.dp).shadow(2.dp, CircleShape).background(Color.White, CircleShape))
                    },
                    track = { state ->
                        Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(FnTextSecondary.copy(alpha = .22f))) {
                            Spacer(Modifier.fillMaxHeight().fillMaxWidth((state.value + 12f) / 24f).background(FnAccent))
                        }
                    })
                Text(level, Modifier.widthIn(min = 44.dp), textAlign = TextAlign.End, style = MaterialTheme.typography.labelMedium, color = FnTextSecondary)
            }
        }
    }
}
