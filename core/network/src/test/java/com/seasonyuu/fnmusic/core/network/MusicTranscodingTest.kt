package com.seasonyuu.fnmusic.core.network

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class MusicTranscodingTest {
    @Test fun analysisAtTailCannotAdvancePlaybackHeartbeatOrRetireItsLease() = runBlocking {
        readyServer().use { server ->
            val transcoding = MusicTranscoding(NetworkRuntime().apply { activateBaseUrl(server.url("/"), true) })
            transcoding.acquire("play", "same")
            transcoding.acquire("analysis", "same", MusicTranscoding.Purpose.Analysis)
            server.takeRequest()
            transcoding.maintainLeases(mapOf("play" to 12))
            assertEquals("""{"guid":"same","timestamp":12}""", server.takeRequest().body.readUtf8())
            transcoding.maintainAnalysis("analysis", 240)
            assertEquals("""{"guid":"same","timestamp":12}""", server.takeRequest().body.readUtf8())
            transcoding.release("analysis")
            assertEquals(3, server.requestCount)
            transcoding.release("play")
            assertEquals("/api/v1/track/transcode/quit", server.takeRequest().path)
        }
    }
    @Test fun analysisMaintenancePreservesLegacyPlaybackOwner() = runBlocking {
        readyServer().use { server ->
            val transcoding = MusicTranscoding(NetworkRuntime().apply { activateBaseUrl(server.url("/"), true) })
            transcoding.prepare("same"); server.takeRequest()
            transcoding.maintain("same", 9); server.takeRequest()
            transcoding.acquire("analysis", "same", MusicTranscoding.Purpose.Analysis)
            transcoding.maintainAnalysis("analysis", 200)
            assertEquals("""{"guid":"same","timestamp":9}""", server.takeRequest().body.readUtf8())
            transcoding.release("analysis")
            assertEquals(3, server.requestCount)
        }
    }
    private fun readyServer() = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(
                if (request.path?.endsWith("/transcode") == true) """{"code":0,"data":{"status":"ready"}}""" else """{"code":0}""",
            )
        }
        start()
    }
    @Test fun twoSlotsKeepIndependentSessionsAndBothReceiveHeartbeats() = runBlocking {
        readyServer().use { server ->
            val transcoding = MusicTranscoding(NetworkRuntime().apply { activateBaseUrl(server.url("/"), true) })
            transcoding.acquire("outgoing", "a"); transcoding.acquire("incoming", "b")
            repeat(2) { assertEquals("/api/v1/track/transcode", server.takeRequest().path) }
            transcoding.maintainLeases(mapOf("outgoing" to 80, "incoming" to 0))
            val bodies = (0..1).map { server.takeRequest().let { request ->
                assertEquals("/api/v1/track/transcode/heartbeat", request.path); request.body.readUtf8()
            } }.toSet()
            assertEquals(setOf("""{"guid":"a","timestamp":80}""", """{"guid":"b","timestamp":0}"""), bodies)
            transcoding.release("outgoing")
            assertEquals("""{"guid":"a"}""", server.takeRequest().body.readUtf8())
            transcoding.maintainLeases(mapOf("incoming" to 3))
            assertEquals("""{"guid":"b","timestamp":3}""", server.takeRequest().body.readUtf8())
        }
    }
    @Test fun duplicateLeasesOnlyQuitAfterLastReference() = runBlocking {
        readyServer().use { server ->
            val transcoding = MusicTranscoding(NetworkRuntime().apply { activateBaseUrl(server.url("/"), true) })
            transcoding.acquire("one", "same"); transcoding.acquire("two", "same")
            assertEquals(1, server.requestCount)
            transcoding.release("one"); assertEquals(1, server.requestCount)
            transcoding.release("two"); assertEquals(2, server.requestCount)
            server.takeRequest(); assertEquals("/api/v1/track/transcode/quit", server.takeRequest().path)
            transcoding.release("two"); assertEquals(2, server.requestCount)
        }
    }
    @Test fun rejectedParallelPrepareDoesNotRetireCurrentLease() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val transcoding = MusicTranscoding(NetworkRuntime().apply { activateBaseUrl(server.url("/"), true) })
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"status":"ready"}}"""))
            transcoding.acquire("current", "a")
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"status":"failed","errno":8192}}"""))
            assertTrue(runCatching { transcoding.acquire("standby", "b") }.isFailure)
            transcoding.release("standby")
            server.enqueue(MockResponse().setBody("""{"code":0}"""))
            transcoding.maintainLeases(mapOf("current" to 42))
            server.takeRequest(); server.takeRequest()
            val heartbeat = server.takeRequest()
            assertEquals("/api/v1/track/transcode/heartbeat", heartbeat.path)
            assertEquals("""{"guid":"a","timestamp":42}""", heartbeat.body.readUtf8())
            assertEquals(3, server.requestCount)
        }
    }
    @Test fun accountResetForgetsOldLeasesWithoutSendingQuitToNewAccount() = runBlocking {
        readyServer().use { server ->
            val transcoding = MusicTranscoding(NetworkRuntime().apply { activateBaseUrl(server.url("/"), true) })
            transcoding.acquire("old-slot", "a"); transcoding.reset()
            transcoding.release("old-slot"); transcoding.maintainLeases(emptyMap())
            assertEquals(1, server.requestCount)
        }
    }
    @Test fun standardQualityStartsOnceHeartbeatsAndDisposes() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val network = NetworkRuntime().apply { activateBaseUrl(server.url("/music/"), true) }
            val transcoding = MusicTranscoding(network)
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"status":"ready"}}"""))
            transcoding.prepare("test-track")
            transcoding.prepare("test-track")
            val start = server.takeRequest()
            assertEquals("/music/api/v1/track/transcode", start.path)
            assertEquals("""{"guid":"test-track","output":{"codec":"opus","bitrate":128,"channel":2}}""", start.body.readUtf8())
            server.enqueue(MockResponse().setBody("""{"code":0}"""))
            transcoding.maintain("test-track", 12)
            assertEquals("""{"guid":"test-track","timestamp":12}""", server.takeRequest().body.readUtf8())
            server.enqueue(MockResponse().setBody("""{"code":0}"""))
            transcoding.maintain(null, 0)
            assertEquals("/music/api/v1/track/transcode/quit", server.takeRequest().path)
            assertEquals(3, server.requestCount)
        }
    }
    @Test fun unsupportedTranscodingDoesNotPretendToStartOrRetry() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val network = NetworkRuntime().apply { activateBaseUrl(server.url("/music/"), true) }
            val transcoding = MusicTranscoding(network)
            server.enqueue(MockResponse().setBody("""{"code":0,"data":{"status":"failed","errno":8192}}"""))
            val failure = runCatching { transcoding.prepare("test-track") }.exceptionOrNull()
            assertTrue(failure?.message?.contains("8192") == true)
            transcoding.maintain(null, 0)
            assertEquals(1, server.requestCount)
        }
    }
}
