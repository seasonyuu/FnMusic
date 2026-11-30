package com.seasonyuu.fnmusic.core.automix

import com.seasonyuu.fnmusic.core.model.TransitionUnavailableReason
import java.io.File
import java.util.UUID

/** Active streams pin their files; preparation reserves space before writing temporary windows. */
internal class AutoMixWindowCache(private val root: File) {
    private data class Entry(val directory: File, val arrangement: AutoMixArrangement,
        val outgoing: PreparedStemWindow, val incoming: PreparedStemWindow, var pins: Int = 0)
    private val entries = LinkedHashMap<String, Entry>(4, .75f, true)
    private var initialized = false
    @Synchronized fun begin(): File {
        if (!initialized) { root.deleteRecursively(); check(root.mkdirs()); initialized = true }
        trim(128L * 1024 * 1024)
        if (size() > LIMIT - 128L * 1024 * 1024 || root.usableSpace < 128L * 1024 * 1024)
            throw AutoMixUnavailable(TransitionUnavailableReason.ResourcePressure)
        return File(root, UUID.randomUUID().toString()).also { check(it.mkdir()) }
    }
    @Synchronized fun acquire(key: String): PreparedAutoMix? = entries[key]?.let { lease(it) }
    @Synchronized fun install(key: String, directory: File, arrangement: AutoMixArrangement,
        outgoing: PreparedStemWindow, incoming: PreparedStemWindow): PreparedAutoMix {
        val entry = Entry(directory, arrangement, outgoing, incoming)
        entries[key] = entry
        return lease(entry).also { trim(0) }
    }
    private fun lease(entry: Entry): PreparedAutoMix {
        entry.pins++
        return PreparedAutoMix(entry.arrangement, entry.outgoing, entry.incoming) {
            synchronized(this) { entry.pins--; trim(0) }
        }
    }
    private fun size() = entries.values.sumOf { it.outgoing.file.length() + it.incoming.file.length() }
    private fun trim(reserve: Long) {
        val iterator = entries.entries.iterator()
        while ((entries.size > 4 || size() + reserve > LIMIT) && iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.pins == 0) { entry.directory.deleteRecursively(); iterator.remove() }
        }
    }
    companion object { private const val LIMIT = 256L * 1024 * 1024 }
}
