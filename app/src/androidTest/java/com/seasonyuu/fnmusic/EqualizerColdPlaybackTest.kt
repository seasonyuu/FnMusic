package com.seasonyuu.fnmusic

import android.content.Context
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Process
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import com.seasonyuu.fnmusic.core.model.EqualizerPreset
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import com.seasonyuu.fnmusic.core.player.PlayerDependencies
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class EqualizerColdPlaybackTest {
    @get:Rule val ui = createAndroidComposeRule<SleepTimerVerificationActivity>()
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context = instrument.targetContext
    private val graph get() = (context.applicationContext as FnMusicApplication).graph
    private val backup get() = context.getSharedPreferences("eq-cold-test-backup", Context.MODE_PRIVATE)
    private val curve = EqualizerSettings().editBand(4, -12) // 500 Hz

    @Test fun coldPlayback() {
        val phase = InstrumentationRegistry.getArguments().getString("equalizer_cold")
        assumeTrue(phase != null)
        val avd = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            instrument.uiAutomation.executeShellCommand("getprop ro.boot.qemu.avd_name")
        ).bufferedReader().use { it.readText().trim() }
        assertEquals("Pixel_10_Pro_Fold", avd)
        ui.waitUntil { graph.equalizer.ready.value }
        when (phase) {
            "seed" -> {
                val saved = runBlocking { graph.settings.equalizer.first() }
                if (!backup.contains("pid")) {
                    assertTrue(backup.edit().putInt("pid", Process.myPid()).putBoolean("enabled", saved.enabled)
                        .putString("preset", saved.preset.name).putString("gains", saved.custom.joinToString(",")).commit())
                }
                persist(curve)
            }
            "verify" -> try {
                assertTrue("Run the seed phase first", backup.contains("pid"))
                assertNotEquals("Expected a new application process", backup.getInt("pid", 0), Process.myPid())
                assertEquals(curve, graph.equalizer.settings.value)
                verifyServicePcm()
            } finally {
                restorePreferences()
            }
            "restore" -> restorePreferences()
            else -> error("Unknown cold playback test phase: $phase")
        }
    }

    private fun persist(value: EqualizerSettings) {
        instrument.runOnMainSync { graph.equalizer.update(value) }
        runBlocking { withTimeout(5000) { graph.settings.equalizer.first { it == value } } }
    }

    private fun restorePreferences() {
        if (!backup.contains("pid")) return
        persist(EqualizerSettings(backup.getBoolean("enabled", false),
            EqualizerPreset.valueOf(requireNotNull(backup.getString("preset", null))),
            requireNotNull(backup.getString("gains", null)).split(',').map(String::toInt)))
        assertTrue(backup.edit().clear().commit())
    }

    private fun verifyServicePcm() {
        val peak = CompletableFuture<Int>()
        val original = PlayerDependencies.audioTrackProvider
        try {
            PlayerDependencies.audioTrackProvider = { config, attributes, sessionId ->
                val format = AudioFormat.Builder().setSampleRate(config.sampleRate)
                    .setChannelMask(config.channelConfig).setEncoding(config.encoding).build()
                object : AudioTrack(attributes.audioAttributesV21.audioAttributes, format, config.bufferSize,
                    MODE_STREAM, sessionId) {
                    private var samples = 0
                    private var maximum = 0

                    override fun write(buffer: ByteBuffer, size: Int, mode: Int): Int {
                        val pcm = buffer.duplicate().order(ByteOrder.nativeOrder())
                        val written = super.write(buffer, size, mode)
                        if (written > 0 && !peak.isDone) {
                            pcm.limit(pcm.position() + written)
                            while (pcm.remaining() >= 2) {
                                val amplitude = abs(pcm.short.toInt())
                                // Allow 100 ms for the filter to settle, then measure 100 ms.
                                if (++samples > 800) maximum = maxOf(maximum, amplitude)
                                if (samples == 1600) { peak.complete(maximum); break }
                            }
                        }
                        return written
                    }
                }
            }
            ui.waitUntil(8000) {
                ui.onAllNodes(hasText("播放本地音频") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("播放本地音频").performClick()
            val measured = peak.get(10, TimeUnit.SECONDS)
            instrument.sendStatus(0, Bundle().apply { putInt("restored_eq_pcm_peak", measured) })
            // The fixture's 440 Hz tone peaks at 300 dry. A -12 dB, Q=sqrt(2) bell
            // centered at 500 Hz yields a steady-state peak of 92 at 8 kHz.
            assertTrue("Expected filtered PCM peak near 92, got $measured", measured in 89..95)
        } finally {
            instrument.runOnMainSync { graph.player.pause() }
            PlayerDependencies.audioTrackProvider = original
        }
    }
}
