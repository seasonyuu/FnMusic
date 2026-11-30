package com.seasonyuu.fnmusic.core.player

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import android.media.AudioDeviceInfo
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import com.google.common.util.concurrent.Futures

/** Stable MediaSession identity; a backend never becomes a separately published player. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SessionPlayer(private var backend: Player) : SimpleBasePlayer(backend.applicationLooper), QueueOrderEditor {
    private val legacy = backend
    var createMixedPlayer: (() -> PcmQueuePlayer)? = null
    var crossfadeEnabled: () -> Boolean = { false }
    var onUnsupportedPlaybackParameters: () -> Unit = {}
    private var preferredDevice: AudioDeviceInfo? = null
    val usesMixedOutput get() = backend is PcmQueuePlayer
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) { invalidateState() }
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            discontinuity = reason to newPosition.positionMs
        }
    }
    private var discontinuity: Pair<Int, Long>? = null
    init { backend.addListener(listener) }

    fun enableMixedPlayback() {
        verifyApplicationThread()
        if (usesMixedOutput) return
        if (backend.playbackParameters != PlaybackParameters.DEFAULT) { onUnsupportedPlaybackParameters(); return }
        createMixedPlayer?.let { changeBackend(it()) }
    }
    fun fallbackToLegacy() {
        verifyApplicationThread()
        if (usesMixedOutput) changeBackend(legacy)
    }
    fun setPreferredAudioDevice(device: AudioDeviceInfo?) {
        preferredDevice = device
        when (val player = backend) {
            is ExoPlayer -> player.setPreferredAudioDevice(device)
            is PcmQueuePlayer -> player.setPreferredDevice(device)
        }
    }
    fun activeTranscodes(): Map<String, Long> = (backend as? PcmQueuePlayer)?.activeTranscodes()
        ?: backend.currentMediaItem?.let { mapOf(it.mediaId to backend.currentPosition / 1000) }.orEmpty()

    private fun changeBackend(next: Player) {
        val previous = backend
        val queue = (0 until previous.mediaItemCount).map(previous::getMediaItemAt)
        val index = previous.currentMediaItemIndex
        val position = previous.currentPosition
        val order = previous.playbackOrderIndices()
        val shuffle = previous.shuffleModeEnabled
        val repeat = previous.repeatMode
        val volume = previous.volume
        val intent = previous.playWhenReady
        val parameters = previous.playbackParameters
        val prepare = previous.playbackState != Player.STATE_IDLE
        previous.removeListener(listener)
        previous.pause(); previous.stop()
        backend = next
        next.setMediaItems(queue, if (queue.isEmpty()) 0 else index, position)
        next.repeatMode = repeat; next.shuffleModeEnabled = shuffle
        if (order.isNotEmpty()) next.setPlaybackOrder(order.toIntArray())
        next.volume = volume
        if (next.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) next.playbackParameters = parameters
        if (prepare) next.prepare()
        next.playWhenReady = intent
        setPreferredAudioDevice(preferredDevice)
        next.addListener(listener)
        if (previous !== legacy) previous.release()
        discontinuity = null
        invalidateState()
    }

    override fun getState(): State {
        val result = State.Builder()
            .setAvailableCommands(backend.availableCommands.buildUpon().add(Player.COMMAND_SET_SPEED_AND_PITCH).build())
            .setPlayWhenReady(backend.playWhenReady, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(backend.playbackState)
            .setPlaybackSuppressionReason(backend.playbackSuppressionReason)
            .setPlayerError(backend.playerError)
            .setRepeatMode(backend.repeatMode)
            .setShuffleModeEnabled(backend.shuffleModeEnabled)
            .setIsLoading(backend.isLoading)
            .setPlaylist(backend.currentTimeline, backend.currentTracks, backend.mediaMetadata)
            .setPlaylistMetadata(backend.playlistMetadata)
            .setCurrentMediaItemIndex(if (backend.mediaItemCount == 0) C.INDEX_UNSET else backend.currentMediaItemIndex)
            .setContentPositionMs { backend.contentPosition }
            .setContentBufferedPositionMs { backend.contentBufferedPosition }
            .setTotalBufferedDurationMs { backend.totalBufferedDuration }
            .setPlaybackParameters(backend.playbackParameters)
            .setAudioAttributes(backend.audioAttributes)
            .setVolume(backend.volume)
            .setTrackSelectionParameters(backend.trackSelectionParameters)
            .setSeekBackIncrementMs(backend.seekBackIncrement)
            .setSeekForwardIncrementMs(backend.seekForwardIncrement)
            .setMaxSeekToPreviousPositionMs(backend.maxSeekToPreviousPosition)
        discontinuity?.let { (reason, position) -> result.setPositionDiscontinuity(reason, position) }
        discontinuity = null
        return result.build()
    }

    override fun setPlaybackOrder(order: IntArray) {
        verifyApplicationThread()
        backend.setPlaybackOrder(order)
        invalidateState()
    }
    override fun handleSetPlayWhenReady(playWhenReady: Boolean) = done { backend.playWhenReady = playWhenReady }
    override fun handlePrepare() = done { backend.prepare() }
    override fun handleStop() = done { backend.stop() }
    override fun handleRelease() = done {
        backend.removeListener(listener); backend.release()
        if (backend !== legacy) legacy.release()
    }
    override fun handleSetRepeatMode(repeatMode: Int) = done { backend.repeatMode = repeatMode }
    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean) = done { backend.shuffleModeEnabled = shuffleModeEnabled }
    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters) = done {
        if (usesMixedOutput && playbackParameters != PlaybackParameters.DEFAULT) fallbackToLegacy()
        backend.playbackParameters = playbackParameters
        if (playbackParameters != PlaybackParameters.DEFAULT && crossfadeEnabled()) onUnsupportedPlaybackParameters()
        if (playbackParameters == PlaybackParameters.DEFAULT && crossfadeEnabled()) enableMixedPlayback()
    }
    override fun handleSetTrackSelectionParameters(trackSelectionParameters: TrackSelectionParameters) = done { backend.trackSelectionParameters = trackSelectionParameters }
    override fun handleSetPlaylistMetadata(playlistMetadata: MediaMetadata) = done { backend.playlistMetadata = playlistMetadata }
    override fun handleSetVolume(volume: Float) = done { backend.volume = volume }
    override fun handleSetAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean) = done { backend.setAudioAttributes(audioAttributes, handleAudioFocus) }
    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) = done {
        if (usesMixedOutput && !crossfadeEnabled()) fallbackToLegacy()
        else if (!usesMixedOutput && crossfadeEnabled()) enableMixedPlayback()
        backend.setMediaItems(mediaItems, startIndex, startPositionMs)
    }
    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>) = done { backend.addMediaItems(index, mediaItems) }
    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) = done { backend.moveMediaItems(fromIndex, toIndex, newIndex) }
    override fun handleReplaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: List<MediaItem>) = done { backend.replaceMediaItems(fromIndex, toIndex, mediaItems) }
    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int) = done { backend.removeMediaItems(fromIndex, toIndex) }
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int) = done {
        if (mediaItemIndex != C.INDEX_UNSET) backend.seekTo(mediaItemIndex, positionMs)
    }
    private inline fun done(action: () -> Unit) = Futures.immediateVoidFuture().also { action() }
}

internal interface QueueOrderEditor { fun setPlaybackOrder(order: IntArray) }

@androidx.annotation.OptIn(UnstableApi::class)
internal fun Player.setPlaybackOrder(order: IntArray) {
    when (this) {
        is QueueOrderEditor -> setPlaybackOrder(order)
        is ExoPlayer -> setShuffleOrder(DefaultShuffleOrder(order, System.nanoTime()))
        else -> error("Player does not implement queue ordering")
    }
}
