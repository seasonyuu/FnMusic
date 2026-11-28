package com.seasonyuu.fnmusic.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.seasonyuu.fnmusic.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EqualizerSettingsTest {
    @get:Rule val folder = TemporaryFolder()
    @Test fun customCurveSurvivesPresetSwitchDisableAndStoreRecreation() = runBlocking {
        val file = folder.newFolder().resolve("settings.preferences_pb")
        suspend fun open(block: suspend (SettingsStore) -> Unit) {
            val job = SupervisorJob()
            val data = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }
            try { block(SettingsStore(data)) } finally { job.cancelAndJoin() }
        }
        val rock = EqualizerSettings(true, EqualizerPreset.Rock)
        val custom = rock.editBand(5, 8)
        assertEquals(rock.gains.toMutableList().apply { set(5, 8) }, custom.gains)
        val disabled = custom.copy(preset = EqualizerPreset.Jazz, enabled = false)
        open {
            assertEquals(EqualizerSettings(), it.equalizer.first())
            it.setEqualizer(disabled)
        }
        open {
            val restored = it.equalizer.first()
            assertEquals(disabled, restored)
            assertEquals(custom.gains, restored.copy(preset = EqualizerPreset.Custom).gains)
        }
    }
}
