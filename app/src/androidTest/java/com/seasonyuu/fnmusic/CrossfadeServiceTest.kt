package com.seasonyuu.fnmusic

import androidx.test.platform.app.InstrumentationRegistry
import com.seasonyuu.fnmusic.core.model.*
import com.seasonyuu.fnmusic.core.player.PlayerDependencies
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

class CrossfadeServiceTest {
    @Test fun productionServiceReportsOnlyAudibleTracksAndKeepsHistoryOnHandoff() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val graph = (instrumentation.targetContext.applicationContext as FnMusicApplication).graph
        val controller = graph.player
        val pcm = ByteArray(48000 * 6 * 4)
        val wav = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(2).putInt(48000).putInt(48000 * 4)
            .putShort(4).putShort(16).put("data".toByteArray()).putInt(pcm.size).array() + pcm
        val reports = CopyOnWriteArrayList<String>()
        val priorReporter = PlayerDependencies.onTrackPlayed
        withTimeout(5000) { graph.crossfade.ready.first { it } }
        val priorSettings = graph.crossfade.settings.value
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val offset = request.getHeader("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                    return MockResponse().setHeader("Content-Type", "audio/wav")
                        .setBody(Buffer().write(wav, offset, wav.size - offset)).apply {
                            if (offset > 0) { setResponseCode(206); setHeader("Content-Range", "bytes $offset-${wav.lastIndex}/${wav.size}") }
                        }
                }
            }
            server.start()
            graph.network.activateBaseUrl(server.url("/"), true)
            try {
                PlayerDependencies.onTrackPlayed = { reports.add(it.value) }
                graph.crossfade.update(CrossfadeSettings(true, 2))
                val songs = listOf("crossfade-a", "crossfade-b").map {
                    PlayableTrack(Track(TrackId(it), it), server.url("/$it.wav").toString())
                }
                withContext(Dispatchers.Main) { controller.play(songs) }
                withTimeout(15000) { graph.crossfade.state.first { it.phase == CrossfadePhase.Mixing } }
                assertEquals("crossfade-a", controller.state.value.current?.track?.id?.value)
                assertEquals(listOf("crossfade-a"), reports.toList())
                val next = withTimeout(10000) { controller.state.first { it.current?.track?.id?.value == "crossfade-b" } }
                assertTrue("Incoming audio restarted: ${next.positionMs}", next.positionMs in 1900..2600)
                withTimeout(5000) { while (reports.size < 2) delay(25) }
                assertEquals(listOf("crossfade-a", "crossfade-b"), reports.toList())
                assertEquals(1, controller.state.value.playbackHistory.count { it.track.id.value == "crossfade-a" })
                withContext(Dispatchers.Main) { controller.pause() }
                // PlayerController samples the remote session every 500 ms.
                delay(600)
                val position = controller.state.value.positionMs
                delay(600)
                assertEquals(position, controller.state.value.positionMs)
            } finally {
                withContext(Dispatchers.Main) { controller.clear() }
                graph.crossfade.update(priorSettings)
                PlayerDependencies.onTrackPlayed = priorReporter
            }
        }
    }
}
