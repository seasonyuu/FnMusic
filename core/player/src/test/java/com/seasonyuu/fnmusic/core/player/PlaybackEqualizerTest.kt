package com.seasonyuu.fnmusic.core.player

import com.seasonyuu.fnmusic.core.model.EqualizerPreset
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackEqualizerTest {
    @Test fun editsWaitForStoredCurveAfterReadFailure() = runTest {
        val stored = EqualizerSettings().editBand(5, 7).copy(preset = EqualizerPreset.Rock)
        val writes = mutableListOf<EqualizerSettings>()
        var readable = false
        val controller = PlaybackEqualizer(backgroundScope, read = {
            if (!readable) throw IOException()
            stored
        }, write = { writes.add(it) })

        runCurrent()
        advanceTimeBy(60_000)
        assertFalse(controller.ready.value)
        assertNotNull(controller.storageError.value)
        controller.update(EqualizerSettings(enabled = true))
        controller.save()
        runCurrent()
        assertTrue(writes.isEmpty())

        readable = true
        advanceTimeBy(31_000)
        assertTrue(controller.ready.value)
        assertNull(controller.storageError.value)
        assertEquals(stored, controller.settings.value)
        assertTrue(writes.isEmpty())

        controller.update(controller.settings.value.copy(enabled = false))
        runCurrent()
        assertEquals(listOf(stored.copy(enabled = false)), writes)
    }
}
