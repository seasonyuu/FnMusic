package com.seasonyuu.fnmusic.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import androidx.datastore.preferences.core.*
import com.seasonyuu.fnmusic.core.model.*

class CrossfadeSettingsTest {
    @get:Rule val folder = TemporaryFolder()
    @Test fun remembersDurationAcrossStoreRecreation() = runBlocking {
        val file = folder.newFolder().resolve("settings.preferences_pb")
        suspend fun open(block: suspend (SettingsStore) -> Unit) {
            val job = SupervisorJob()
            val data = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }
            try { block(SettingsStore(data)) } finally { job.cancelAndJoin() }
        }
        open {
            assertEquals(com.seasonyuu.fnmusic.core.model.CrossfadeSettings(), it.crossfade.first())
            it.setCrossfade(com.seasonyuu.fnmusic.core.model.CrossfadeSettings(true, 8))
        }
        open { assertEquals(com.seasonyuu.fnmusic.core.model.CrossfadeSettings(true, 8), it.crossfade.first()) }
    }
    @Test fun migratesLegacyOnceAndPreservesAutoMixFallbackChoice() = runBlocking {
        val job = SupervisorJob()
        val data = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) {
            folder.newFolder().resolve("transition.preferences_pb")
        }
        try {
            data.edit { it[booleanPreferencesKey("crossfade_enabled")] = true; it[intPreferencesKey("crossfade_seconds")] = 7 }
            val store = SettingsStore(data)
            assertEquals(PlaybackTransitionSettings(TransitionMode.Crossfade, 7), store.playbackTransition.first())
            assertNull(data.data.first()[booleanPreferencesKey("crossfade_enabled")])
            val selected = PlaybackTransitionSettings(TransitionMode.AutoMix, 7, false)
            store.setPlaybackTransition(selected)
            assertEquals(selected, SettingsStore(data).playbackTransition.first())
            data.edit { it[stringPreferencesKey("transition_mode")] = "future"; it[intPreferencesKey("crossfade_seconds")] = 99 }
            assertEquals(PlaybackTransitionSettings(TransitionMode.None, 3, false), store.playbackTransition.first())
        } finally { job.cancelAndJoin() }
    }
}
