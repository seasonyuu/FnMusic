package com.seasonyuu.fnmusic.core.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi

internal fun MediaItem.queueId(): String = checkNotNull(mediaMetadata.extras?.getString(QUEUE_ENTRY_ID))

@androidx.annotation.OptIn(UnstableApi::class)
internal class PcmQueueTimeline(
    private val items: List<MediaItem>,
    private val durations: Map<String, Long>,
    private val seekable: Set<String>,
    private val order: List<String>,
) : Timeline() {
    override fun getWindowCount() = items.size
    override fun getPeriodCount() = items.size
    override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
        val item = items[windowIndex]
        return window.set(item.queueId(), item, null, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET,
            item.queueId() in seekable, false, null, 0, durations[item.queueId()] ?: C.TIME_UNSET,
            windowIndex, windowIndex, 0)
    }
    override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
        val id = items[periodIndex].queueId()
        return period.set(if (setIds) id else null, if (setIds) id else null, periodIndex, durations[id] ?: C.TIME_UNSET, 0)
    }
    override fun getIndexOfPeriod(uid: Any) = items.indexOfFirst { it.queueId() == uid }
    override fun getUidOfPeriod(periodIndex: Int): Any = items[periodIndex].queueId()
    override fun getFirstWindowIndex(shuffleModeEnabled: Boolean): Int =
        if (items.isEmpty()) C.INDEX_UNSET else if (shuffleModeEnabled) index(order.first()) else 0
    override fun getLastWindowIndex(shuffleModeEnabled: Boolean): Int =
        if (items.isEmpty()) C.INDEX_UNSET else if (shuffleModeEnabled) index(order.last()) else items.lastIndex
    override fun getNextWindowIndex(windowIndex: Int, repeatMode: Int, shuffleModeEnabled: Boolean) =
        adjacent(windowIndex, repeatMode, shuffleModeEnabled, 1)
    override fun getPreviousWindowIndex(windowIndex: Int, repeatMode: Int, shuffleModeEnabled: Boolean) =
        adjacent(windowIndex, repeatMode, shuffleModeEnabled, -1)
    private fun index(id: String) = items.indexOfFirst { it.queueId() == id }
    private fun adjacent(current: Int, repeat: Int, shuffle: Boolean, step: Int): Int {
        if (items.isEmpty()) return C.INDEX_UNSET
        if (repeat == Player.REPEAT_MODE_ONE) return current
        val ordered = if (shuffle) order else items.map { it.queueId() }
        val next = ordered.indexOf(items[current].queueId()) + step
        return when {
            next in ordered.indices -> index(ordered[next])
            repeat == Player.REPEAT_MODE_ALL -> index(if (step > 0) ordered.first() else ordered.last())
            else -> C.INDEX_UNSET
        }
    }
}
