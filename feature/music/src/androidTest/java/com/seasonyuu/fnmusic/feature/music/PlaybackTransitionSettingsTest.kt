package com.seasonyuu.fnmusic.feature.music

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.seasonyuu.fnmusic.core.designsystem.FnMusicTheme
import com.seasonyuu.fnmusic.core.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PlaybackTransitionSettingsTest {
    @get:Rule val compose = createComposeRule()
    private class Controller : PlaybackTransitionController {
        override val settings = MutableStateFlow(PlaybackTransitionSettings())
        override val ready = MutableStateFlow(true)
        override val storageError = MutableStateFlow<String?>(null)
        override val state = MutableStateFlow(PlaybackTransitionState())
        override fun update(settings: PlaybackTransitionSettings) { this.settings.value = settings }
    }
    private class Models : AutoMixComponentController {
        override val components = MutableStateFlow(AutoMixComponent.entries.map { AutoMixComponentState(it, totalBytes = 80_000_000) })
        override val operation = MutableStateFlow(AutoMixModelOperation.Idle)
        val downloads = mutableListOf<AutoMixComponent>()
        var removals = 0
        override fun downloadAll() { downloads += AutoMixComponent.entries }
        override fun cancelDownload() = Unit
        override fun removeAll() { removals++ }
    }
    @Test fun modelCardsShareWidthAndOfferOnlyBatchActions() {
        val models = Models()
        val dark = mutableStateOf(true)
        compose.setContent { FnMusicTheme(darkTheme = dark.value) {
            Box(Modifier.width(340.dp).background(androidx.compose.material3.MaterialTheme.colorScheme.background)) {
                AutoMixModelControls(models)
            }
        } }
        val beat = compose.onNodeWithTag("automix-model-Beat")
        val demucs = compose.onNodeWithTag("automix-model-Demucs")
        val left = beat.fetchSemanticsNode().boundsInRoot
        val right = demucs.fetchSemanticsNode().boundsInRoot
        assertEquals(left.width, right.width, 1f)
        assertEquals(left.top, right.top, 1f)
        assertTrue(left.right < right.left)
        compose.onNodeWithTag("automix-remove-all").assertIsNotEnabled()
        compose.onNodeWithTag("automix-download-all").performClick()
        compose.runOnIdle {
            assertEquals(AutoMixComponent.entries, models.downloads)
            models.operation.value = AutoMixModelOperation.Downloading
            models.components.value = models.components.value.map {
                if (it.component == AutoMixComponent.Beat) it.copy(phase = AutoMixComponentPhase.Downloading, receivedBytes = 40_000_000, bytesPerSecond = 2_000_000) else it
            }
        }
        compose.onNodeWithTag("automix-cancel-download").assertExists()
        compose.onNodeWithTag("automix-remove-all").assertIsNotEnabled()
        compose.onNodeWithTag("automix-download-Beat").assertDoesNotExist()
        beat.assertRangeInfoEquals(androidx.compose.ui.semantics.ProgressBarRangeInfo(.5f, 0f..1f))
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        for (isDark in listOf(true, false)) {
            compose.runOnIdle { dark.value = isDark }
            java.io.File(context.cacheDir, "automix-model-cards-${if (isDark) "dark" else "light"}.png").outputStream().use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        compose.runOnIdle {
            models.operation.value = AutoMixModelOperation.Idle
            models.components.value = models.components.value.map { it.copy(phase = AutoMixComponentPhase.Installed) }
        }
        compose.onNodeWithTag("automix-download-all").assertIsNotEnabled()
        compose.onNodeWithTag("automix-remove-all").performClick()
        compose.runOnIdle { assertEquals(1, models.removals) }
    }
    @Test fun fallbackToggleKeepsItsAnimationWhileDurationControlsCollapse() {
        val controller = Controller().apply {
            settings.value = PlaybackTransitionSettings(mode = TransitionMode.AutoMix, autoMixCrossfadeFallback = true)
        }
        val models = Models()
        compose.setContent { FnMusicTheme {
            CompositionLocalProvider(LocalAutoMixComponents provides models) {
                Box(Modifier.height(500.dp)) { PlaybackSettingsScreen(null, controller, {}, {}, {}) }
            }
        } }
        compose.onNodeWithTag("crossfade-duration").performScrollTo()
        compose.mainClock.autoAdvance = false
        val toggle = compose.onNodeWithTag("automix-fallback")
        fun thumbCenter(): Float {
            val bitmap = toggle.captureToImage().asAndroidBitmap()
            var totalX = 0L
            var pixels = 0
            for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
                val color = bitmap.getPixel(x, y)
                if (android.graphics.Color.red(color) > 240 && android.graphics.Color.green(color) > 240 && android.graphics.Color.blue(color) > 240) {
                    totalX += x
                    pixels++
                }
            }
            check(pixels > 0) { "Toggle thumb must be visible" }
            return totalX.toFloat() / pixels
        }
        val onCenter = thumbCenter()
        val before = toggle.fetchSemanticsNode().boundsInRoot.top
        toggle.performClick()
        compose.mainClock.advanceTimeBy(80)
        val during = toggle.fetchSemanticsNode().boundsInRoot.top
        val midCenter = thumbCenter()
        compose.mainClock.advanceTimeBy(1000)
        val after = toggle.fetchSemanticsNode().boundsInRoot.top
        val offCenter = thumbCenter()
        assertTrue("Fixture must exercise scroll correction", kotlin.math.abs(after - before) > 1f)
        assertTrue("Switch must not jump to its final position in the first frame: $before -> $during -> $after",
            kotlin.math.abs(during - before) < kotlin.math.abs(after - before) * .9f)
        toggle.assertIsOff()
        compose.onNodeWithTag("crossfade-duration").assertDoesNotExist()
        assertTrue("Thumb must travel through an intermediate position", midCenter > offCenter + 1 && midCenter < onCenter - 1)
        toggle.performClick()
        compose.mainClock.advanceTimeBy(80)
        val returningCenter = thumbCenter()
        assertTrue("Enabling must animate too", returningCenter > offCenter + 1 && returningCenter < onCenter - 1)
        compose.mainClock.advanceTimeBy(1000)
        toggle.assertIsOn()
        compose.onNodeWithTag("crossfade-duration").assertExists()
    }
    @Test fun selectingAutoMixDoesNotDownloadAndFallbackRetainsDuration() {
        val controller = Controller(); val models = Models()
        val dark = mutableStateOf(true)
        compose.setContent { FnMusicTheme(darkTheme = dark.value) {
            CompositionLocalProvider(LocalAutoMixComponents provides models) {
                Column(Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.background)
                    .verticalScroll(rememberScrollState())) { CrossfadeSettingsCard(controller) }
            }
        } }
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("transition-mode-AutoMix").performClick()
        compose.mainClock.advanceTimeBy(80)
        compose.onNodeWithTag("transition-mode-AutoMix").assertIsSelected()
        val details = compose.onNodeWithTag("automix-settings-details")
        val enteringHeight = details.fetchSemanticsNode().boundsInRoot.height
        compose.mainClock.advanceTimeBy(500)
        val expandedHeight = details.fetchSemanticsNode().boundsInRoot.height
        assertTrue("Details must expand gradually", enteringHeight > 0 && enteringHeight < expandedHeight)
        compose.onNodeWithTag("transition-mode-Crossfade").performClick()
        compose.mainClock.advanceTimeBy(80)
        val exitingHeight = details.fetchSemanticsNode().boundsInRoot.height
        assertTrue("Details must remain while collapsing", exitingHeight > 0 && exitingHeight < expandedHeight)
        // Reversing a mode selection midway must continue from the visible state.
        compose.onNodeWithTag("transition-mode-AutoMix").performClick()
        compose.mainClock.advanceTimeBy(500)
        assertEquals(expandedHeight, details.fetchSemanticsNode().boundsInRoot.height, 1f)
        compose.onNodeWithTag("transition-mode-None").performClick()
        compose.mainClock.advanceTimeBy(500)
        details.assertDoesNotExist()
        compose.mainClock.autoAdvance = true
        compose.onNodeWithTag("transition-mode-AutoMix").performClick()
        compose.onNodeWithText("Beta").assertExists()
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        for (isDark in listOf(true, false)) {
            compose.runOnIdle { dark.value = isDark }
            java.io.File(context.cacheDir, "automix-settings-${if (isDark) "dark" else "light"}.png").outputStream().use { image ->
                compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, image)
            }
        }
        compose.runOnIdle {
            assertEquals(TransitionMode.AutoMix, controller.settings.value.mode)
            assertTrue(models.downloads.isEmpty())
        }
        compose.onNodeWithTag("automix-download-all").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(AutoMixComponent.entries, models.downloads) }
        compose.onNodeWithTag("automix-fallback").performScrollTo().performClick()
        compose.onNodeWithTag("crossfade-duration").assertDoesNotExist()
        compose.onNodeWithTag("transition-mode-Crossfade").performScrollTo().performClick()
        compose.onNodeWithTag("crossfade-duration").assertExists()
        compose.runOnIdle { assertEquals(3, controller.settings.value.durationSeconds) }
    }
    @Test fun labelsFollowExecutedModeAndPreparationNeverClaimsToBeMixing() {
        val controller = Controller()
        compose.setContent { FnMusicTheme {
            CompositionLocalProvider(LocalCrossfadeController provides controller) { Text(crossfadeLabel() ?: "普通播放") }
        } }
        compose.runOnIdle {
            controller.settings.value = PlaybackTransitionSettings(TransitionMode.AutoMix)
            controller.state.value = PlaybackTransitionState(PlaybackTransitionPhase.Separating)
        }
        compose.onNodeWithText("普通播放").assertExists()
        compose.runOnIdle { controller.state.value = PlaybackTransitionState(PlaybackTransitionPhase.Mixing, actualMode = TransitionMode.Crossfade) }
        compose.onNodeWithText("交叉过渡中").assertExists()
        compose.runOnIdle { controller.state.value = PlaybackTransitionState(PlaybackTransitionPhase.Mixing, actualMode = TransitionMode.AutoMix) }
        compose.onNodeWithText("AutoMix 中").assertExists()
    }
}
