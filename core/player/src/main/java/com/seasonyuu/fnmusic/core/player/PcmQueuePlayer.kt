package com.seasonyuu.fnmusic.core.player

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import com.google.common.util.concurrent.Futures
import com.seasonyuu.fnmusic.core.model.CrossfadePhase
import com.seasonyuu.fnmusic.core.model.CrossfadeSettings
import com.seasonyuu.fnmusic.core.model.CrossfadeState
import com.seasonyuu.fnmusic.core.model.EqualizerSettings
import java.util.UUID
import com.seasonyuu.fnmusic.core.automix.*
import com.seasonyuu.fnmusic.core.model.TransitionMode
import com.seasonyuu.fnmusic.core.model.TransitionUnavailableReason
import kotlinx.coroutines.*

/** Logical playlist and two decode slots. All commands and queue mutation run on main. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PcmQueuePlayer(
    private val context: Context,
    private val mediaSources: (String) -> MediaSource.Factory,
    private val remote: () -> Boolean,
    private val createOutput: (Int) -> AudioSink,
    private val settings: () -> CrossfadeSettings,
    private val equalizer: () -> EqualizerSettings,
    private val publishTransition: (CrossfadeState) -> Unit,
    private val fallback: (String) -> Unit,
) : SimpleBasePlayer(Looper.getMainLooper()), QueueOrderEditor {
    private data class Slot(val item: MediaItem, val decoder: PcmDecodeSlot,
        val identity: String = UUID.randomUUID().toString(), val startedAt: Long = android.os.SystemClock.elapsedRealtime(),
        val quality: com.seasonyuu.fnmusic.core.model.StreamingQuality = PlayerDependencies.quality()) {
        var installed = false
        var cancelling = false
        var autoAttempted = false
        var suppressAutoMix = false
    }
    private data class OutputState(val output: PcmOutputPipeline.Snapshot, val playback: PcmMixer.Playback)
    private val handler = Handler(applicationLooper)
    private val items = mutableListOf<MediaItem>()
    private var order = mutableListOf<String>()
    private val durations = mutableMapOf<String, Long>()
    private val seekable = mutableSetOf<String>()
    private var timeline: Timeline = Timeline.EMPTY
    private var selected = C.INDEX_UNSET
    @Volatile private var position = 0L
    private var intent = false
    private var prepared = false
    private var status = Player.STATE_IDLE
    private var repeat = Player.REPEAT_MODE_OFF
    private var shuffle = false
    private var volumeValue = 1f
    private var attributes = AudioAttributes.DEFAULT
    private var playlist = MediaMetadata.EMPTY
    private var preferredDevice: AudioDeviceInfo? = null
    private var active: Slot? = null
    private var candidate: Slot? = null
    private var output: PcmOutputPipeline? = null
    private var mixer: PcmMixer? = null
    @Volatile private var outputState: OutputState? = null
    @Volatile private var generation = 0L
    private var released = false
    private var failure: PlaybackException? = null
    private var discontinuity: Pair<Int, Long>? = null
    private var rejectedCandidate: String? = null
    private var lastPreparationMs = 1000L
    private var trackInfo = Tracks.EMPTY
    private var unavailableReason: String? = null
    private var unavailableCode: TransitionUnavailableReason? = null
    private val preparationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var analysisJob: Job? = null
    private var preparedMix: PreparedAutoMix? = null
    private var stemStream: AutoMixStream? = null
    private var continuationReady = false
    private var analysisPhase: CrossfadePhase? = null
    private var analysisSettings: CrossfadeSettings? = null
    private var analysisQuality: com.seasonyuu.fnmusic.core.model.StreamingQuality? = null
    private var outputRate = 44100
    private val focus = PlaybackFocus(context, pause = { if (!released) pause() }, onSuppressionChanged = { suppressed ->
        if (!released) {
            if (suppressed) output?.pause() else if (intent) output?.play()
            invalidateState()
        }
    })
    private val poll = object : Runnable {
        override fun run() {
            if (released) return
            tick()
            handler.postDelayed(this, 40)
        }
    }
    init { handler.post(poll) }

    override fun getState(): State {
        val commands = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM, Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_SET_SHUFFLE_MODE,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_METADATA, Player.COMMAND_SET_PLAYLIST_METADATA,
            Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS,
            Player.COMMAND_GET_AUDIO_ATTRIBUTES, Player.COMMAND_SET_AUDIO_ATTRIBUTES,
            Player.COMMAND_GET_VOLUME, Player.COMMAND_SET_VOLUME, Player.COMMAND_GET_TRACKS,
        ).build()
        val result = State.Builder().setAvailableCommands(commands)
            .setPlaylist(timeline, trackInfo, items.getOrNull(selected)?.mediaMetadata)
            .setCurrentMediaItemIndex(selected).setPlaylistMetadata(playlist)
            .setContentPositionMs(PositionSupplier { position })
            .setContentBufferedPositionMs { position + (active?.decoder?.pcm?.availableFrames() ?: 0).toLong() * 1000 / (active?.decoder?.pcm?.sampleRate ?: 1).coerceAtLeast(1) }
            .setTotalBufferedDurationMs { (active?.decoder?.pcm?.availableFrames() ?: 0).toLong() * 1000 / (active?.decoder?.pcm?.sampleRate ?: 1).coerceAtLeast(1) }
            .setPlayWhenReady(intent, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(if (intent && focus.suppressed)
                Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS else Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            .setPlaybackState(status).setPlayerError(failure)
            .setRepeatMode(repeat).setShuffleModeEnabled(shuffle)
            .setVolume(volumeValue).setAudioAttributes(attributes)
            .setIsLoading(status == Player.STATE_BUFFERING)
        discontinuity?.let { result.setPositionDiscontinuity(it.first, it.second) }; discontinuity = null
        return result.build()
    }

    private fun rebuildTimeline() {
        timeline = if (items.isEmpty()) Timeline.EMPTY else PcmQueueTimeline(items.toList(), durations.toMap(), seekable.toSet(), order.toList())
    }
    private fun tick() {
        if (!prepared || items.isEmpty()) return
        active?.let { slot ->
            slot.decoder.error?.let {
                unavailableReason = "当前音源无法使用交叉过渡，已恢复普通播放"
                fallback(checkNotNull(unavailableReason)); return
            }
            updateFormat(slot)
            if (output == null && slot.decoder.pcm.availableFrames() > 0) startOutput(slot)
        }
        candidate?.let { slot ->
            if (slot.decoder.error != null) {
                rejectedCandidate = slot.item.queueId()
                unavailableReason = "下一首预加载失败，本次正常切歌"
                cancelCandidate()
            } else updateFormat(slot)
        }
        outputState?.let { state ->
            if (state.playback.autoMixFailed) {
                restart(position)
                unavailableCode = TransitionUnavailableReason.PreparationFailed
                unavailableReason = "声部读取中断，已恢复普通播放"
                active?.suppressAutoMix = true
                return
            }
            if (state.output.error != null) {
                failure = PlaybackException("PCM 输出失败", state.output.error, PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)
                intent = false; output?.pause(); focus.abandon(); status = Player.STATE_IDLE
                invalidateState(); return
            }
            val incoming = candidate
            if (incoming != null && state.playback.id == incoming.identity) {
                active?.let(::releaseSlot)
                active = incoming; candidate = null
                clearAutoMix()
                selected = items.indexOfFirst { it.queueId() == incoming.item.queueId() }
                if (selected < 0) { selected = 0.coerceAtMost(items.lastIndex); restart(0); return }
                rejectedCandidate = null
                trackInfo = incoming.decoder.player.currentTracks
                discontinuity = Player.DISCONTINUITY_REASON_AUTO_TRANSITION to state.playback.positionUs / 1000
            }
            position = state.playback.positionUs / 1000
            if (incoming?.cancelling == true && state.playback.nextId != incoming.identity && state.playback.activeId != incoming.identity) {
                clearAutoMix()
                releaseSlot(incoming); candidate = null
            }
            status = when {
                state.output.ended -> Player.STATE_ENDED
                (!intent || focus.suppressed) && active?.decoder?.pcm?.sampleRate != 0 -> Player.STATE_READY
                state.output.buffering -> Player.STATE_BUFFERING
                else -> Player.STATE_READY
            }
            val nextPhase = when {
                state.playback.recovering -> CrossfadePhase.Recovering
                state.playback.mixing -> CrossfadePhase.Mixing
                analysisPhase != null -> analysisPhase!!
                candidate?.installed == true || preparedMix != null -> CrossfadePhase.Waiting
                candidate != null -> CrossfadePhase.Preparing
                else -> CrossfadePhase.Idle
            }
            publishTransition(CrossfadeState(nextPhase, state.playback.skippedReason ?: unavailableReason,
                state.playback.mode, state.playback.progress, unavailableCode))
            if (state.output.ended) {
                val nextIndex = nextIndex()
                if (nextIndex != C.INDEX_UNSET) {
                    selected = nextIndex
                    discontinuity = Player.DISCONTINUITY_REASON_AUTO_TRANSITION to 0L
                    restart(0)
                    return
                }
            }
        }
        if (output != null) {
            validateCandidate()
            prepareCandidate()
            prepareAutoMix()
            installCandidate()
            if (!settings().enabled) output?.command { mixer?.disableUpcomingFade() }
        }
        if ((!intent || focus.suppressed) && output != null && failure == null && status != Player.STATE_ENDED) status = Player.STATE_READY
        invalidateState()
    }

    private fun updateFormat(slot: Slot) {
        val duration = slot.decoder.player.duration
        val id = slot.item.queueId()
        var changed = false
        if (duration > 0 && durations[id] != duration * 1000) { durations[id] = duration * 1000; changed = true }
        if (slot.decoder.player.isCurrentMediaItemSeekable && seekable.add(id)) changed = true
        if (changed) rebuildTimeline()
        if (slot === active) trackInfo = slot.decoder.player.currentTracks
    }
    private fun startOutput(slot: Slot) {
        val pcm = slot.decoder.pcm
        val rate = if (remote()) 44100 else pcm.sampleRate.takeIf {
            AudioTrack.getMinBufferSize(it, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT) > 0
        } ?: 48000
        val source = PcmMixer(rate, input(slot))
        outputRate = rate
        mixer = source
        val token = generation
        val pipeline = PcmOutputPipeline(rate, source, remote(), equalizer, { createOutput(rate) }) { snapshot ->
            if (generation == token) outputState = OutputState(snapshot, source.playback(snapshot.audibleFrames))
        }
        output = pipeline
        pipeline.setGain(volumeValue); pipeline.setPreferredDevice(preferredDevice)
        if (intent && !focus.suppressed) pipeline.play()
    }
    private fun input(slot: Slot) = PcmMixer.Input(slot.identity, slot.decoder.pcm,
        durations[slot.item.queueId()] ?: C.TIME_UNSET, slot.decoder.pcm.startTimeUs ?: 0)
    private fun nextIndex() = if (selected in items.indices)
        timeline.getNextWindowIndex(selected, repeat, shuffle) else C.INDEX_UNSET

    private fun prepareCandidate() {
        if (candidate != null || selected !in items.indices || active == null) return
        val durationMs = durations[items[selected].queueId()]?.div(1000) ?: return
        val lead = maxOf(15_000L, lastPreparationMs * 2 + settings().durationSeconds * 1000 + 2500)
        if (settings().mode != TransitionMode.AutoMix && durationMs - position > lead) return
        val index = nextIndex()
        if (index == C.INDEX_UNSET || items[index].queueId() == rejectedCandidate) return
        candidate = newSlot(items[index], 0)
        publishTransition(CrossfadeState(CrossfadePhase.Preparing))
    }
    private fun installCandidate() {
        val slot = candidate ?: return
        if (slot.installed || slot.cancelling || slot.decoder.pcm.availableFrames() == 0) return
        val source = mixer ?: return
        val incoming = input(slot)
        // Wait for the actual timeline; an unknown-duration source can still switch normally at EOS.
        val config = settings()
        if (config.mode == TransitionMode.AutoMix && repeat != Player.REPEAT_MODE_ONE) {
            if (analysisJob?.isActive == true || !slot.autoAttempted) return
            if (preparedMix != null) { installAutoMix(slot, source); return }
        }
        val useFade = config.mode == TransitionMode.Crossfade || (config.mode == TransitionMode.AutoMix && config.autoMixCrossfadeFallback)
        val seconds = if (useFade && repeat != Player.REPEAT_MODE_ONE && slot.item.queueId() in seekable) config.durationSeconds else 0
        slot.installed = true
        lastPreparationMs = android.os.SystemClock.elapsedRealtime() - slot.startedAt
        output?.command { source.setNext(incoming, seconds) }
    }
    private fun validateCandidate() {
        val slot = candidate ?: return
        val expected = items.getOrNull(nextIndex())
        if (expected == null || expected.queueId() != slot.item.queueId() || expected.localConfiguration != slot.item.localConfiguration) cancelCandidate()
    }
    private fun prepareAutoMix() {
        val slot = candidate ?: return
        val outgoing = active ?: return
        val config = settings()
        if (analysisQuality != null && analysisQuality != PlayerDependencies.quality()) { cancelCandidate(); return }
        if (analysisSettings != null && analysisSettings != config && outputState?.playback?.autoMixCommitted != true) {
            cancelCandidate(); return
        }
        if (config.mode != TransitionMode.AutoMix || repeat == Player.REPEAT_MODE_ONE || slot.autoAttempted || slot.cancelling || slot.installed) return
        val outDuration = durations[outgoing.item.queueId()]?.div(1000) ?: return
        val inDuration = durations[slot.item.queueId()]?.div(1000) ?: return
        if (slot.item.queueId() !in seekable || outgoing.item.queueId() !in seekable) {
            slot.autoAttempted = true; rejectAutoMix(TransitionUnavailableReason.UnsupportedSource); return
        }
        slot.autoAttempted = true
        if (outgoing.suppressAutoMix) { rejectAutoMix(TransitionUnavailableReason.PreparationFailed); return }
        val analyzer = PlayerDependencies.autoMix ?: run { rejectAutoMix(TransitionUnavailableReason.ModelsMissing); return }
        val token = generation
        val epoch = PlayerDependencies.playbackContext.value
        val quality = PlayerDependencies.quality()
        if (outgoing.quality != quality || slot.quality != quality) { rejectAutoMix(TransitionUnavailableReason.SourceChanged); return }
        fun identity(item: MediaItem) = "$epoch|$quality|${item.queueId()}|${item.localConfiguration?.uri}"
        val out = AutoMixSource(identity(outgoing.item), outDuration)
        val into = AutoMixSource(identity(slot.item), inDuration)
        val extractor = AutoMixWindowDecoder(context, mapOf(out.identity to outgoing.item, into.identity to slot.item), quality, playbackHealthy = {
            val pcm = outgoing.decoder.pcm
            pcm.ended || pcm.availableFrames() > pcm.sampleRate / 2
        })
        analysisSettings = config
        analysisQuality = quality
        analysisPhase = CrossfadePhase.Analyzing
        analysisJob = preparationScope.launch {
            var pending: PreparedAutoMix? = null
            try {
                val result = withTimeout((outDuration - position - 2000).coerceAtLeast(1)) {
                    analyzer.prepare(out, into, extractor, valid = {
                        generation == token && PlayerDependencies.playbackContext.value == epoch &&
                            PlayerDependencies.quality() == quality && settings() == config
                    }, canEnter = { start ->
                        val clock = outputState?.output
                        val lead = clock?.let { (it.renderedFrames - it.audibleFrames).coerceAtLeast(0) * 1000 / outputRate } ?: 0
                        position + lead + 2000 < start
                    }, onPhase = { phase -> handler.post {
                        if (generation == token && candidate === slot) analysisPhase =
                            if (phase == "分析节拍") CrossfadePhase.Analyzing else CrossfadePhase.Separating
                    } }).also { pending = it }
                }
                if (generation != token || candidate !== slot) { result.close(); return@launch }
                if (position + 2000 >= result.arrangement.candidate.outStartMs) {
                    result.close(); rejectAutoMix(TransitionUnavailableReason.DeadlineMissed)
                } else { preparedMix = result; pending = null; analysisPhase = null }
            } catch (_: TimeoutCancellationException) { rejectAutoMix(TransitionUnavailableReason.DeadlineMissed) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (e: AutoMixUnavailable) { rejectAutoMix(e.reason) }
            catch (_: Exception) { rejectAutoMix(TransitionUnavailableReason.PreparationFailed) }
            finally { pending?.close(); if (generation == token && candidate === slot) analysisPhase = null }
        }
    }
    private fun installAutoMix(slot: Slot, source: PcmMixer) {
        val plan = preparedMix?.arrangement?.candidate ?: return
        if (plan.outStartMs - position > 45_000) return
        if (position + 2000 >= plan.outStartMs && !continuationReady) {
            clearAutoMix(); rejectAutoMix(TransitionUnavailableReason.DeadlineMissed); return
        }
        if (!continuationReady) {
            val replacement = newSlot(slot.item, (plan.inStartMs + plan.durationMs).toLong())
            replacement.autoAttempted = true
            candidate = replacement; continuationReady = true
            releaseSlot(slot)
            stemStream = preparedMix!!.openStream(outputRate)
            return
        }
        val stream = stemStream ?: return
        if (stream.error != null || position + 2000 >= plan.outStartMs) {
            val item = slot.item
            clearAutoMix(); releaseSlot(slot)
            candidate = newSlot(item, 0).apply { autoAttempted = true }
            rejectAutoMix(TransitionUnavailableReason.DeadlineMissed); return
        }
        if (stream.availableFrames() < outputRate / 4 || slot.decoder.pcm.availableFrames() < slot.decoder.pcm.sampleRate / 4) return
        val pcm = slot.decoder.pcm
        val targetUs = ((plan.inStartMs + plan.durationMs) * 1000).toLong()
        val positionUs = pcm.positionUs() ?: return
        if (positionUs > targetUs + 2000) {
            val item = slot.item
            clearAutoMix(); releaseSlot(slot); candidate = newSlot(item, 0).apply { autoAttempted = true }
            rejectAutoMix(TransitionUnavailableReason.UnsupportedSource); return
        }
        // Align compressed seek output with the exact end of the prepared incoming window.
        val scratch = FloatArray(2)
        while ((pcm.positionUs() ?: targetUs) + 1_000_000 / pcm.sampleRate < targetUs) {
            if (!pcm.readFrame(scratch)) return
        }
        val incoming = PcmMixer.Input(slot.identity, pcm, durations[slot.item.queueId()] ?: C.TIME_UNSET, targetUs)
        slot.installed = true
        val token = generation
        output?.command {
            if (!source.setAutoMix(incoming, stream)) handler.post {
                if (generation == token && candidate === slot) {
                    val item = slot.item
                    clearAutoMix(); releaseSlot(slot); candidate = newSlot(item, 0).apply { autoAttempted = true }
                    rejectAutoMix(TransitionUnavailableReason.DeadlineMissed)
                }
            }
        }
    }
    private fun rejectAutoMix(reason: TransitionUnavailableReason) {
        unavailableCode = reason
        unavailableReason = when (reason) {
            TransitionUnavailableReason.ModelsMissing -> "请先下载 AutoMix 模型"
            TransitionUnavailableReason.ModelInvalid -> "模型校验失败"
            TransitionUnavailableReason.ResourcePressure -> "可用内存不足或设备温度过高"
            TransitionUnavailableReason.VocalLoss -> "本次混音可能截断人声"
            TransitionUnavailableReason.DeadlineMissed -> "未能在入场前完成准备"
            TransitionUnavailableReason.UnstableBeat, TransitionUnavailableReason.TempoMismatch -> "两首歌曲的节奏不适合混音"
            TransitionUnavailableReason.InsufficientContext, TransitionUnavailableReason.WindowTooLarge -> "没有足够的音频窗口完成混音"
            else -> "本次 AutoMix 不可用"
        } + if (settings().autoMixCrossfadeFallback) "，将尝试交叉过渡" else "，将正常切歌"
    }
    private fun clearAutoMix() {
        analysisJob?.cancel(); analysisJob = null
        stemStream?.close(); stemStream = null
        preparedMix?.close(); preparedMix = null
        continuationReady = false; analysisPhase = null; analysisSettings = null; analysisQuality = null
    }
    private fun cancelCandidate() {
        val slot = candidate ?: return
        if (slot.cancelling) return
        if (!slot.installed) { clearAutoMix(); releaseSlot(slot); candidate = null; return }
        slot.cancelling = true
        val token = generation
        val source = mixer ?: return
        output?.command {
            val cancelled = source.cancelNext(slot.identity)
            if (!cancelled) handler.post {
                if (generation == token && candidate === slot) restart(position)
            }
        }
    }
    private fun newSlot(item: MediaItem, positionMs: Long): Slot {
        val owner = UUID.randomUUID().toString()
        val decoder = PcmDecodeSlot(context, mediaSources(owner))
        decoder.prepare(item, positionMs)
        return Slot(item, decoder, identity = owner)
    }
    private fun releaseSlot(slot: Slot) {
        slot.decoder.close()
        PlayerDependencies.releaseTranscodeLease(slot.identity)
    }
    private fun restart(positionMs: Long) {
        clearEngine()
        failure = null; rejectedCandidate = null; unavailableReason = null; unavailableCode = null
        position = positionMs.coerceAtLeast(0)
        if (intent && !focus.acquire()) intent = false
        if (prepared && selected in items.indices) {
            status = Player.STATE_BUFFERING
            active = newSlot(items[selected], position)
        } else status = Player.STATE_IDLE
        invalidateState()
    }
    private fun clearEngine() {
        generation++
        output?.close(); mixer?.close(); output = null; mixer = null; outputState = null
        clearAutoMix()
        active?.let(::releaseSlot); candidate?.let(::releaseSlot); active = null; candidate = null
        publishTransition(CrossfadeState())
    }
    fun setPreferredDevice(device: AudioDeviceInfo?) {
        val changed = preferredDevice?.id != device?.id
        preferredDevice = device
        // Route changes restart at the audible position of the displayed item, discarding the old mix.
        if (changed && output != null) restart(position) else output?.setPreferredDevice(device)
    }
    fun activeTranscodes(): Map<String, Long> = listOfNotNull(active, candidate).associate {
        it.identity to if (it === active) position / 1000 else (it.decoder.pcm.positionUs() ?: 0L) / 1_000_000
    }

    override fun setPlaybackOrder(order: IntArray) {
        require(order.size == items.size && order.toSet() == items.indices.toSet())
        this.order = order.map { items[it].queueId() }.toMutableList()
        rebuildTimeline(); validateCandidate(); invalidateState()
    }
    override fun handleSetPlayWhenReady(playWhenReady: Boolean) = done {
        intent = playWhenReady && focus.acquire()
        if (intent) { if (!focus.suppressed) output?.play() }
        else { output?.pause(); focus.abandon() }
    }
    override fun handlePrepare() = done {
        if (!prepared || status in listOf(Player.STATE_IDLE, Player.STATE_ENDED)) {
            prepared = true; restart(if (status == Player.STATE_ENDED) 0 else position)
        }
    }
    override fun handleStop() = done { clearEngine(); prepared = false; status = Player.STATE_IDLE; focus.abandon() }
    override fun handleRelease() = done {
        released = true; handler.removeCallbacks(poll); clearEngine(); focus.close()
        preparationScope.cancel()
    }
    override fun handleSetRepeatMode(repeatMode: Int) = done { repeat = repeatMode; validateCandidate() }
    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean) = done {
        if (shuffleModeEnabled && !shuffle) order.shuffle()
        shuffle = shuffleModeEnabled; rebuildTimeline(); validateCandidate()
    }
    override fun handleSetVolume(volume: Float) = done { volumeValue = volume; output?.setGain(volume) }
    override fun handleSetAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean) = done { attributes = audioAttributes }
    override fun handleSetPlaylistMetadata(playlistMetadata: MediaMetadata) = done { playlist = playlistMetadata }
    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) = done {
        items.clear(); items.addAll(mediaItems.map(::identify)); durations.clear(); seekable.clear()
        order = items.map { it.queueId() }.toMutableList().also { if (shuffle) it.shuffle() }
        selected = if (items.isEmpty()) C.INDEX_UNSET else startIndex.coerceIn(0, items.lastIndex)
        rebuildTimeline(); restart(if (startPositionMs == C.TIME_UNSET) 0 else startPositionMs)
    }
    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>) = done {
        val current = items.getOrNull(selected)?.queueId()
        val additions = mediaItems.map(::identify)
        items.addAll(index, additions); order.addAll(additions.map { it.queueId() })
        selected = if (current == null) if (items.isEmpty()) C.INDEX_UNSET else 0 else items.indexOfFirst { it.queueId() == current }
        rebuildTimeline(); validateCandidate()
        if (prepared && active == null && selected >= 0) restart(0)
    }
    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) = done {
        val current = items.getOrNull(selected)?.queueId()
        val moved = items.subList(fromIndex, toIndex).toList()
        items.subList(fromIndex, toIndex).clear(); items.addAll(newIndex, moved)
        selected = items.indexOfFirst { it.queueId() == current }
        rebuildTimeline(); validateCandidate()
    }
    override fun handleReplaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: List<MediaItem>) = done {
        val old = items.getOrNull(selected)
        val replacements = mediaItems.map(::identify)
        items.subList(fromIndex, toIndex).clear(); items.addAll(fromIndex, replacements)
        reconcileOrder()
        val same = old?.let { previous -> items.indexOfFirst { it.queueId() == previous.queueId() } } ?: -1
        selected = if (same >= 0) same else if (items.isEmpty()) C.INDEX_UNSET else fromIndex.coerceAtMost(items.lastIndex)
        rebuildTimeline()
        if (same < 0 || items.getOrNull(selected)?.localConfiguration != old?.localConfiguration) restart(if (same < 0) 0 else position)
        else validateCandidate()
    }
    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int) = handleReplaceMediaItems(fromIndex, toIndex, emptyList())
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int) = done {
        if (mediaItemIndex in items.indices) {
            selected = mediaItemIndex
            val target = if (positionMs == C.TIME_UNSET) 0 else positionMs
            discontinuity = Player.DISCONTINUITY_REASON_SEEK to target
            restart(target)
        }
    }
    private fun reconcileOrder() {
        val ids = items.map { it.queueId() }
        order.retainAll(ids.toSet()); order.addAll(ids.filterNot { it in order })
    }
    private fun identify(item: MediaItem): MediaItem {
        if (item.mediaMetadata.extras?.getString(QUEUE_ENTRY_ID) != null) return item
        return item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(
            Bundle(item.mediaMetadata.extras ?: Bundle.EMPTY).apply { putString(QUEUE_ENTRY_ID, UUID.randomUUID().toString()) },
        ).build()).build()
    }
    private inline fun done(action: () -> Unit) = Futures.immediateVoidFuture().also { action() }
}
