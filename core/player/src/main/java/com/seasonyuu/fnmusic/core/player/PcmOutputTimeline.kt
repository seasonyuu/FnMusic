package com.seasonyuu.fnmusic.core.player

/** Maps an output epoch's audible frames to one logical current item, never to decode position. */
internal class PcmOutputTimeline(private val rate: Int) {
    data class Entry(val atFrame: Long, val id: String, val positionUs: Long, val sourceRate: Double)
    data class Position(val id: String, val positionUs: Long)
    private val entries = ArrayDeque<Entry>()
    fun append(atFrame: Long, id: String, positionUs: Long, sourceRate: Double = 1.0) {
        require(sourceRate.isFinite() && sourceRate > 0)
        require(entries.lastOrNull()?.atFrame?.let { atFrame >= it } != false)
        entries.addLast(Entry(atFrame, id, positionUs, sourceRate))
    }
    fun position(frame: Long): Position? {
        while (entries.size > 1 && entries.elementAt(1).atFrame <= frame) entries.removeFirst()
        val entry = entries.firstOrNull() ?: return null
        return Position(entry.id, entry.positionUs + ((frame - entry.atFrame).coerceAtLeast(0) * 1_000_000.0 * entry.sourceRate / rate).toLong())
    }
}
