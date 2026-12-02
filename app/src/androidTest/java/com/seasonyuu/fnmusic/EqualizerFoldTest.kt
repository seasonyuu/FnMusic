package com.seasonyuu.fnmusic

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.seasonyuu.fnmusic.core.model.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Opt-in real-display acceptance using generated audio and the existing offline playback fixture. */
class EqualizerFoldTest {
    @get:Rule val ui = createAndroidComposeRule<SleepTimerVerificationActivity>()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val graph get() = (instrument.targetContext.applicationContext as FnMusicApplication).graph

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        instrument.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }

    private fun posture(open: Boolean) {
        shell("cmd device_state state " + if (open) "2" else "0")
        ui.waitUntil(12000) { (instrument.targetContext.resources.configuration.screenWidthDp >= 600) == open }
        awaitVisibleFixture()
    }

    private fun awaitVisibleFixture() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        val fixture = hasText("播放本地音频") or hasContentDescription("启用均衡器")
        ui.waitUntil(15000) {
            // A display handoff can lock the new screen after the size change arrives.
            present(fixture).also { visible ->
                if (!visible) {
                    shell("input keyevent KEYCODE_WAKEUP")
                    shell("wm dismiss-keyguard")
                }
            }
        }
    }

    // The playing progress indicator animates continuously. Advance Compose explicitly while
    // leaving the real MediaSession and foldable display on their own clocks.
    private fun advance() { ui.mainClock.advanceTimeBy(400); ui.waitForIdle() }
    private fun present(matcher: SemanticsMatcher): Boolean {
        advance()
        return ui.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }
    private fun click(matcher: SemanticsMatcher) {
        ui.waitUntil(8000) { present(matcher) }
        ui.onAllNodes(matcher)[0].performClick()
        advance()
    }

    private fun capture(name: String) {
        ui.waitForIdle()
        val bitmap = requireNotNull(instrument.uiAutomation.takeScreenshot())
        File(instrument.targetContext.cacheDir, "equalizer-$name.png").outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
    }

    private fun checkSheetGlassPreference() {
        val saved = kotlinx.coroutines.runBlocking { graph.settings.liquidGlass.first() }
        val toggle = ui.onNodeWithContentDescription("启用均衡器")
        fun pressedThumb(enabled: Boolean): Bitmap {
            kotlinx.coroutines.runBlocking {
                graph.settings.setLiquidGlass(LiquidGlassPreference(multiplier = LiquidGlassBlur.Maximum, enabled = enabled))
            }
            advance()
            toggle.performTouchInput { down(center) }
            return try {
                advance()
                toggle.captureToImage().asAndroidBitmap()
            } finally {
                toggle.performTouchInput { cancel() }
                advance()
            }
        }
        try {
            val glass = pressedThumb(true)
            assertFalse("Player sheet ignored the glass preference", glass.sameAs(pressedThumb(false)))
        } finally {
            kotlinx.coroutines.runBlocking { graph.settings.setLiquidGlass(saved) }
        }
    }

    private fun checkEditor() {
        val toggle = ui.onNodeWithContentDescription("启用均衡器")
        if (!graph.equalizer.settings.value.enabled) {
            toggle.performScrollTo().performClick()
            advance()
        }
        for (preset in EqualizerPreset.entries.filter { it != EqualizerPreset.Custom }) {
            val option = ui.onNode(hasText(preset.label) and hasClickAction())
            option.performScrollTo().performClick()
            advance()
            option.assertIsSelected()
            assertEquals(preset, graph.equalizer.settings.value.preset)
        }
        click(hasText("摇滚"))
        if (!present(hasContentDescription("1 kHz"))) click(hasText("手动调节") and hasClickAction())
        for (hz in equalizerFrequencies) {
            val label = if (hz < 1000) "$hz Hz" else "${hz / 1000} kHz"
            ui.onNodeWithContentDescription(label).performScrollTo()
            advance()
            ui.onNodeWithContentDescription(label).assertIsDisplayed()
        }
        ui.onNodeWithContentDescription("1 kHz").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(7f) }
        assertEquals(7, graph.equalizer.settings.value.custom[5])
        ui.onNodeWithText("爵士").performScrollTo().performClick()
        advance()
        click(hasText("自定义"))
        ui.onNodeWithText("自定义").assertIsSelected()
        assertEquals(7, graph.equalizer.settings.value.gains[5])
        toggle.performScrollTo().performClick()
        advance()
        toggle.assertIsOff()
        ui.onNodeWithText("自定义").assertIsSelected().assertIsNotEnabled()
        ui.onNodeWithContentDescription("1 kHz").assertIsNotEnabled()
        toggle.performClick()
        advance()
        toggle.assertIsOn()
    }

    @Test fun outsideToInside() = journey(false)
    @Test fun insideToOutside() = journey(true)
    @Test fun insideToOutsideWithLargeFont() = journey(true, initialLargeFont = true)

    @Test fun backgroundPlaybackKeepsEqualizer() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("equalizer_fold") == "true")
        assertEquals("Pixel_10_Pro_Fold", shell("getprop ro.boot.qemu.avd_name"))
        ui.waitUntil { graph.equalizer.ready.value }
        val saved = runBlocking { graph.settings.equalizer.first() }
        try {
            ui.mainClock.autoAdvance = false
            awaitVisibleFixture()
            click(hasText("播放本地音频"))
            ui.waitUntil(10000) { graph.player.state.value.isPlaying }
            val start = graph.player.state.value
            instrument.runOnMainSync {
                graph.equalizer.update(saved.copy(enabled = true, preset = EqualizerPreset.Jazz))
                graph.player.pause()
            }
            ui.waitUntil { !graph.player.state.value.isPlaying }
            instrument.runOnMainSync { graph.player.seekTo(30000); graph.player.resume() }
            ui.waitUntil(8000) { graph.player.state.value.let { it.isPlaying && it.positionMs >= 30000 } }
            shell("input keyevent KEYCODE_HOME")
            val before = graph.player.state.value.positionMs
            ui.waitUntil(8000) { graph.player.state.value.positionMs > before + 1000 }
            instrument.runOnMainSync { graph.player.skipNext() }
            ui.waitUntil(8000) {
                graph.player.state.value.let { it.isPlaying && it.current?.queueEntryId != start.current?.queueEntryId }
            }
            assertEquals(EqualizerPreset.Jazz, graph.equalizer.settings.value.preset)
        } finally {
            instrument.runOnMainSync {
                graph.player.pause()
                graph.equalizer.update(saved)
            }
            runBlocking { withTimeout(5000) { graph.settings.equalizer.first { it == saved } } }
        }
    }

    private fun journey(startOpen: Boolean, initialLargeFont: Boolean = false) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("equalizer_fold") == "true")
        assertEquals("Pixel_10_Pro_Fold", shell("getprop ro.boot.qemu.avd_name"))
        val foldLock = shell("settings get system fold_lock_behavior_setting")
        val oldScale = shell("settings get system font_scale")
        val original = shell("cmd device_state state")
        val override = Regex("Override state:.*?identifier=(\\d+)").find(original)?.groupValues?.get(1)
        ui.waitUntil { graph.equalizer.ready.value }
        val saved = runBlocking { graph.settings.equalizer.first() }
        val theme = if (initialLargeFont) "light-large" else if (startOpen) "light" else "dark"
        fun screenshot(open: Boolean) = capture((if (open) "inside" else "outside") + "-$theme")
        try {
            shell("settings put system fold_lock_behavior_setting stay_awake_on_fold_key")
            if (initialLargeFont) {
                shell("settings put system font_scale 1.6")
                ui.waitUntil(10000) { instrument.targetContext.resources.configuration.fontScale > 1.5f }
            }
            ui.mainClock.autoAdvance = false
            posture(startOpen)
            if (startOpen) click(hasText("切换浅色"))
            click(hasText("播放本地音频"))
            val menus = hasTestTag("player-more-action") or hasTestTag("player-lyrics-more-action")
            click(menus)
            click(hasText("均衡器") and hasClickAction())
            ui.waitUntil { present(hasContentDescription("启用均衡器")) }
            instrument.runOnMainSync { graph.player.pause() }
            ui.waitUntil { !graph.player.state.value.isPlaying }
            ui.mainClock.autoAdvance = true
            checkSheetGlassPreference()
            val handle = ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and hasClickAction())
            handle.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.Expand))
                .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.Collapse))
            val idleHandle = handle.captureToImage().asAndroidBitmap()
            handle.performTouchInput { down(center) }
            try {
                // Material draws press ripples on the real render clock.
                SystemClock.sleep(160)
                assertTrue("Pressing the handle changed its pixels",
                    idleHandle.sameAs(handle.captureToImage().asAndroidBitmap()))
            } finally {
                handle.performTouchInput { cancel() }
            }
            checkEditor()
            screenshot(startOpen)
            ui.mainClock.autoAdvance = false
            instrument.runOnMainSync { graph.player.resume() }
            ui.waitUntil(8000) { graph.player.state.value.isPlaying }
            val before = graph.player.state.value
            assertTrue("Playback status: ${before.playbackStatus}, ${before.error}", before.isPlaying)
            posture(!startOpen)
            ui.waitUntil(10000) { present(hasText("自定义")) }
            ui.onNodeWithText("自定义").assertIsSelected()
            ui.onNodeWithContentDescription("1 kHz").assert(hasStateDescription("+7 dB"))
            screenshot(!startOpen)
            posture(startOpen)
            ui.waitUntil(10000) { present(hasText("自定义")) }
            ui.onNodeWithText("自定义").assertIsSelected()
            ui.waitUntil { graph.player.state.value.positionMs > before.positionMs }
            assertEquals(before.current?.queueEntryId, graph.player.state.value.current?.queueEntryId)
            assertTrue(graph.player.state.value.isPlaying)

            instrument.runOnMainSync { graph.player.pause() }
            ui.waitUntil { !graph.player.state.value.isPlaying }
            ui.mainClock.autoAdvance = true
            if (startOpen) {
                shell("input keyevent 4")
            } else {
                val distance = instrument.targetContext.resources.displayMetrics.heightPixels * .75f
                handle.performTouchInput { swipe(center, center + Offset(0f, distance), 300) }
            }
            ui.waitUntil(5000) { !present(hasContentDescription("启用均衡器")) }
            val myTab = hasText("我的") or hasContentDescription("我的")
            repeat(5) {
                if (!present(myTab) && !present(hasTestTag("dynamic-primary-tab"))) {
                    shell("input keyevent 4")
                    SystemClock.sleep(400)
                }
            }
            if (!present(myTab) && present(hasTestTag("dynamic-primary-tab"))) click(hasTestTag("dynamic-primary-tab"))
            click(myTab)
            click(hasText("播放设置") and hasClickAction())
            click(hasText("均衡器") and hasClickAction())
            checkEditor()
            capture("settings-" + if (initialLargeFont) "inside-large" else if (startOpen) "inside" else "outside")
            shell("settings put system font_scale 1.6")
            ui.waitUntil(10000) { instrument.targetContext.resources.configuration.fontScale > 1.5f }
            if (!present(hasContentDescription("16 kHz"))) click(hasText("手动调节"))
            ui.onNodeWithContentDescription("16 kHz").performScrollTo().assertIsDisplayed()
            // Display configuration transitions are rendered on the system clock.
            SystemClock.sleep(600)
            capture("large-" + if (startOpen) "inside" else "outside")
        } catch (failure: Throwable) {
            runCatching { capture("failure") }
            throw failure
        } finally {
            try {
                instrument.runOnMainSync {
                    graph.player.pause()
                    graph.equalizer.update(saved)
                }
                runBlocking { withTimeout(5000) { graph.settings.equalizer.first { it == saved } } }
            } finally {
                if (foldLock == "null") shell("settings delete system fold_lock_behavior_setting")
                else shell("settings put system fold_lock_behavior_setting $foldLock")
                if (oldScale == "null") shell("settings delete system font_scale")
                else shell("settings put system font_scale $oldScale")
                shell("cmd device_state state " + (override ?: "reset"))
            }
        }
    }
}
