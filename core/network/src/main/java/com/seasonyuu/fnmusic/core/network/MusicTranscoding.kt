package com.seasonyuu.fnmusic.core.network

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.IOException
import kotlinx.coroutines.CancellationException

class MusicTranscoding(private val network: NetworkRuntime) {
    private val mutex = Mutex()
    private val sessions = mutableSetOf<String>()
    enum class Purpose { Playback, Analysis }
    private data class Lease(val guid: String, val purpose: Purpose, var position: Long = 0)
    private val leases = mutableMapOf<String, Lease>()
    private var legacyGuid: String? = null
    private var legacyPosition = 0L
    @Volatile private var generation = 0L
    suspend fun reset() {
        generation++
        mutex.withLock { sessions.clear(); leases.clear(); legacyGuid = null }
    }

    suspend fun prepare(guid: String) = mutex.withLock {
        start(guid)
        legacyGuid = guid
    }
    suspend fun acquire(owner: String, guid: String, purpose: Purpose = Purpose.Playback) = mutex.withLock {
        check(leases[owner]?.guid.let { it == null || it == guid })
        start(guid)
        leases[owner] = Lease(guid, purpose, leases[owner]?.position ?: 0)
    }
    private suspend fun start(guid: String) {
        if (guid in sessions) return
        val token = generation
        val result = network.accountMutationApi.startTranscode(buildJsonObject {
            put("guid", guid)
            putJsonObject("output") { put("codec", "opus"); put("bitrate", 128); put("channel", 2) }
        }).requireData()
        if (result.string("status") !in setOf("success", "ready")) {
            throw IOException("服务器无法提供标准音质（${result.string("errno").ifBlank { result.string("status") }}），请在音质偏好中选择原始音质。")
        }
        delay(50)
        if (token != generation) throw CancellationException("Transcoding account changed")
        sessions += guid
    }
    suspend fun maintain(currentGuid: String?, seconds: Long) = mutex.withLock {
        legacyGuid = currentGuid
        legacyPosition = seconds
        disposeUnused()
        heartbeat(positions())
    }
    suspend fun maintainLeases(positions: Map<String, Long>) = mutex.withLock {
        legacyGuid = null
        positions.forEach { (owner, position) -> leases[owner]?.position = position.coerceAtLeast(0) }
        disposeUnused()
        heartbeat(positions())
    }
    suspend fun maintainAnalysis(owner: String, seconds: Long) = mutex.withLock {
        leases[owner]?.takeIf { it.purpose == Purpose.Analysis }?.position = seconds.coerceAtLeast(0)
        heartbeat(positions())
    }
    private fun positions(): Map<String, Long> = leases.values.groupBy { it.guid }.mapValues { (_, owners) ->
        val playback = owners.filter { it.purpose == Purpose.Playback }
        (playback.ifEmpty { owners }).maxOf { it.position }
    } + (legacyGuid?.let { mapOf(it to legacyPosition) } ?: emptyMap())
    suspend fun release(owner: String) = mutex.withLock {
        leases.remove(owner)
        disposeUnused()
    }
    private suspend fun disposeUnused() {
        val active = leases.values.map { it.guid }.toSet() + listOfNotNull(legacyGuid)
        for (guid in sessions.filterNot { it in active }) {
            // Keep failed quits for retry, without retiring another slot's live session.
            network.api.quitTranscode(buildJsonObject { put("guid", guid) }).requireSuccess()
            sessions -= guid
        }
    }
    private suspend fun heartbeat(positions: Map<String, Long>) {
        for ((guid, seconds) in positions) if (guid in sessions) {
            network.api.heartbeatTranscode(buildJsonObject {
                put("guid", guid); put("timestamp", seconds)
            }).requireSuccess()
        }
    }
}
