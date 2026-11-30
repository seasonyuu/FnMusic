package com.seasonyuu.fnmusic.feature.music

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.seasonyuu.fnmusic.core.model.AppearancePreference
import com.seasonyuu.fnmusic.core.designsystem.LiquidToggle
import com.seasonyuu.fnmusic.core.designsystem.LocalFnBackdrop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AppearanceSettingsScreen(
    state: MusicUiState,
    onDisplayMode: suspend (AppearancePreference) -> Unit,
    onThemeColor: suspend (com.seasonyuu.fnmusic.core.model.ThemeColorPreference) -> Unit,
    onLiquidGlass: () -> Unit,
    onBack: () -> Unit,
    onMiniPlayerProgressChange: suspend (Boolean) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var savingProgress by remember { mutableStateOf(false) }
    var progressSaveError by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        Box(Modifier.padding(horizontal = 20.dp)) { PageTitle("外观", onBack) }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(
            edgeToEdgeContentPadding(horizontal = 20.dp, top = 20.dp, bottom = 20.dp, includeTopInset = false),
        )) {
            DisplayModePicker(state.appearance, onDisplayMode)
            Spacer(Modifier.height(20.dp))
            SettingsNavigationGroup(listOf(
                SettingsEntry("主题色", null, description = {
                    ThemeColorPicker(state.themeColor, onThemeColor)
                }),
                SettingsEntry("Liquid Glass", onLiquidGlass, when {
                    !state.liquidGlassEnabled -> "已关闭"
                    state.liquidGlassBlur < com.seasonyuu.fnmusic.core.model.LiquidGlassBlur.Default -> "更透明"
                    state.liquidGlassBlur > com.seasonyuu.fnmusic.core.model.LiquidGlassBlur.Default -> "色调更深"
                    else -> "默认"
                }),
            ))
            Spacer(Modifier.height(20.dp))
            Card(colors = settingsCardColors(), modifier = Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 18.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("迷你播放条进度", style = MaterialTheme.typography.titleMedium)
                        Text("在迷你播放条底部显示播放进度", style = MaterialTheme.typography.bodySmall,
                            color = com.seasonyuu.fnmusic.core.designsystem.FnTextSecondary)
                    }
                    CompositionLocalProvider(LocalFnBackdrop provides null) {
                        LiquidToggle(
                            checked = state.miniPlayerProgressEnabled,
                            enabled = !savingProgress,
                            onCheckedChange = { enabled ->
                                savingProgress = true
                                scope.launch {
                                    try { onMiniPlayerProgressChange(enabled); progressSaveError = false }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) { progressSaveError = true }
                                    finally { savingProgress = false }
                                }
                            },
                            modifier = Modifier.testTag("mini-player-progress-toggle").semantics {
                                contentDescription = "迷你播放条进度"
                            },
                        )
                    }
                }
            }
            if (progressSaveError) Text("进度条设置保存失败，请重试。", color = MaterialTheme.colorScheme.error)
        }
    }
}
