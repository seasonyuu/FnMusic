package com.seasonyuu.fnmusic.core.player

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.seasonyuu.fnmusic.core.model.TrackId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.withContext

class PlaybackService : MediaSessionService() {
    private lateinit var outputs: PlaybackOutputs
    private var session: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var reportedMediaId: String? = null
    private var progressReportJob: Job? = null

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply {
                setSmallIcon(R.drawable.ic_notification_music)
            },
        )
        lateinit var playbackPlayer: Player
        var localRouter: AndroidLocalAudioRouter? = null
        outputs = PlaybackOutputs(this, player = { playbackPlayer }, localRouter = { localRouter })
        val equalizer = PlayerDependencies.equalizer
        val defaultEq = com.seasonyuu.fnmusic.core.model.EqualizerSettings()
        lateinit var localSink: AudioSink
        val renderers = object : androidx.media3.exoplayer.DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean): androidx.media3.exoplayer.audio.AudioSink =
                AirPlayAudioSink(DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setAudioProcessors(arrayOf(EqualizerAudioProcessor { equalizer?.settings?.value ?: defaultEq }))
                    .setAudioTrackProvider { config, attributes, sessionId ->
                        PlayerDependencies.audioTrackProvider
                            .getAudioTrack(config, attributes, sessionId).also { localRouter?.attach(it) }
                    }.build().also { localSink = it }, invalidateLocalTrack = { localRouter?.invalidateTrack() }, equalizer = equalizer) { outputs.connection }
        }
        val legacyPlayer = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(QualityMediaSourceFactory(this))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        val player = SessionPlayer(legacyPlayer)
        playbackPlayer = player
        val crossfade = PlayerDependencies.crossfade
        player.crossfadeEnabled = { crossfade?.settings?.value?.enabled == true }
        player.onUnsupportedPlaybackParameters = {
            crossfade?.publish(com.seasonyuu.fnmusic.core.model.CrossfadeState(
                unavailableReason = "非默认速度或音调下使用普通播放",
                reason = com.seasonyuu.fnmusic.core.model.TransitionUnavailableReason.PlaybackParameters))
        }
        player.createMixedPlayer = {
            PcmQueuePlayer(
                context = this,
                mediaSources = { owner -> QualityMediaSourceFactory(this, owner) },
                remote = { outputs.connection != null },
                createOutput = {
                    val target = outputs.connection
                    AirPlayAudioSink(
                        DefaultAudioSink.Builder(this)
                            .setEnableFloatOutput(false)
                            .setAudioTrackProvider { config, attributes, sessionId ->
                                PlayerDependencies.audioTrackProvider.getAudioTrack(config, attributes, sessionId)
                                    .also { localRouter?.attach(it) }
                            }.build(),
                        invalidateLocalTrack = { localRouter?.invalidateTrack() },
                        // Mixed PCM has already passed through the shared EQ and limiter.
                        equalizer = null,
                    ) { target }
                },
                settings = { crossfade?.settings?.value ?: com.seasonyuu.fnmusic.core.model.CrossfadeSettings() },
                equalizer = { equalizer?.settings?.value ?: defaultEq },
                publishTransition = { crossfade?.publish(it) },
                fallback = { reason ->
                    player.fallbackToLegacy()
                    crossfade?.publish(com.seasonyuu.fnmusic.core.model.CrossfadeState(unavailableReason = reason))
                },
            )
        }
        crossfade?.let { controller ->
            scope.launch {
                controller.ready.first { it }
                controller.settings.map { it.enabled }.distinctUntilChanged().collect { enabled ->
                    if (enabled) {
                        equalizer?.encoded?.value = false
                        player.enableMixedPlayback()
                    }
                }
            }
        }
        scope.launch {
            PlayerDependencies.playbackContext.drop(1).collect {
                player.pause()
                player.clearMediaItems()
            }
        }
        equalizer?.let { controller ->
            scope.launch {
                val rendererDispatcher = Handler(legacyPlayer.playbackLooper).asCoroutineDispatcher()
                legacyPlayer.observeEqualizerOutput(controller, isLocal = { !player.usesMixedOutput && outputs.connection == null }) { format ->
                    withContext(rendererDispatcher) { localSink.supportsFormat(format) }
                }
            }
        }
        localRouter = AndroidLocalAudioRouter(this, player::setPreferredAudioDevice, player::pause)
        scope.launch {
            while (true) { outputs.tickLocalRoutes(); delay(250) }
        }
        scope.launch {
            while (true) {
                delay(10_000)
                try {
                    if (player.usesMixedOutput) PlayerDependencies.maintainTranscodeLeases(player.activeTranscodes())
                    else PlayerDependencies.maintainTranscode(player.currentMediaItem?.mediaId, player.currentPosition / 1000)
                }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { /* Retry heartbeats on the next interval. */ }
            }
        }
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && outputs.connection != null && !player.usesMixedOutput) {
                    // Re-decode from the estimated audible position after clearing remote PCM.
                    val position = player.currentPosition
                    player.stop(); player.seekTo(position); player.prepare()
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val id = player.currentMediaItem?.mediaId.orEmpty()
                if (isPlaying && id.isNotBlank() && reportedMediaId != id) {
                    progressReportJob?.cancel()
                    progressReportJob = scope.launch {
                        delay(1_000)
                        if (player.currentMediaItem?.mediaId == id && player.currentPosition > 0 && reportedMediaId != id) {
                            reportedMediaId = id
                            if (player.currentMediaItem?.localConfiguration?.uri?.scheme in listOf("http", "https"))
                                runCatching { PlayerDependencies.onTrackPlayed(TrackId(id)) }
                        }
                    }
                } else if (!isPlaying) {
                    progressReportJob?.cancel()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                progressReportJob?.cancel()
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED || mediaItem?.mediaId != reportedMediaId) reportedMediaId = null
                if (player.isPlaying) onIsPlayingChanged(true)
            }
        })
        val artworkLoader = CacheBitmapLoader(DataSourceBitmapLoader(
            DataSourceBitmapLoader.DEFAULT_EXECUTOR_SERVICE.get(),
            DefaultDataSource.Factory(this, PlayerDependencies.upstreamFactory), null, 512))
        scope.publishAirPlayNowPlaying(player, artworkLoader) { outputs.connection }
        session = MediaSession.Builder(this, player)
            .setCallback(QueueSessionCallback(player, packageName, outputs))
            // Cover endpoints need the same cookies, signing and connection policy as
            // playback. The default Media3 HTTP loader has none of those credentials.
            .setBitmapLoader(artworkLoader)
            .apply {
                packageManager.getLaunchIntentForPackage(packageName)?.let { launchIntent ->
                    setSessionActivity(
                        PendingIntent.getActivity(
                            this@PlaybackService,
                            0,
                            launchIntent.setAction(ACTION_OPEN_PLAYER)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        ),
                    )
                }
            }
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    @OptIn(UnstableApi::class)
    override fun onDestroy() {
        if (::outputs.isInitialized) outputs.close()
        progressReportJob?.cancel()
        scope.cancel()
        session?.run {
            player.release()
            release()
        }
        PlayerDependencies.equalizer?.encoded?.value = false
        session = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_OPEN_PLAYER = "com.seasonyuu.fnmusic.OPEN_PLAYER"
    }
}

@OptIn(UnstableApi::class)
internal suspend fun ExoPlayer.observeEqualizerOutput(
    controller: PlaybackEqualizer,
    isLocal: () -> Boolean,
    supportsEncoded: suspend (Format) -> Boolean,
) {
    var wasEnabled = false
    var switchedItem: MediaItem? = null
    controller.settings.map { it.enabled }.distinctUntilChanged().collectLatest { enabled ->
        val previouslyEnabled = wasEnabled
        wasEnabled = enabled
        if (enabled) {
            val item = currentMediaItem ?: return@collectLatest
            if (isLocal() && awaitPcmSwitch(item, controller, isLocal)) {
                switchedItem = item
                reprepareAtCurrentPosition()
            }
        } else if (previouslyEnabled) {
            val item = currentMediaItem
            val switchingThisItem = item != null && item.isSameQueueEntry(switchedItem)
            switchedItem = null
            if (item == null || !isLocal() || !canReprepare()) return@collectLatest
            val format = audioFormat
            // A fast second tap can arrive before the renderer publishes its new format.
            // Also handle tracks that started with EQ enabled and never reported encoded output.
            val restore = if (format == null || controller.encoded.value) switchingThisItem
                else format.sampleMimeType != MimeTypes.AUDIO_RAW && supportsEncoded(format)
            if (restore && isLocal() && item.isSameQueueEntry(currentMediaItem) && canReprepare()) reprepareAtCurrentPosition()
        }
    }
}

private fun MediaItem.isSameQueueEntry(other: MediaItem?): Boolean {
    val entryId = mediaMetadata.extras?.getString(QUEUE_ENTRY_ID) ?: return this == other
    return entryId == other?.mediaMetadata?.extras?.getString(QUEUE_ENTRY_ID)
}

@OptIn(UnstableApi::class)
private suspend fun ExoPlayer.awaitPcmSwitch(
    item: MediaItem,
    controller: PlaybackEqualizer,
    isLocal: () -> Boolean,
): Boolean {
    // The sink, timeline and input format can become ready in any order.
    controller.encoded.first { it }
    val changes = Channel<Unit>(Channel.CONFLATED)
    val listener = object : AnalyticsListener {
        override fun onEvents(player: Player, events: AnalyticsListener.Events) {
            if (events.containsAny(AnalyticsListener.EVENT_TIMELINE_CHANGED,
                    AnalyticsListener.EVENT_PLAYBACK_STATE_CHANGED, AnalyticsListener.EVENT_MEDIA_ITEM_TRANSITION,
                    AnalyticsListener.EVENT_AUDIO_INPUT_FORMAT_CHANGED)) {
                changes.trySend(Unit)
            }
        }
    }
    addAnalyticsListener(listener)
    try {
        while (item.isSameQueueEntry(currentMediaItem) && isLocal() &&
            controller.settings.value.enabled && controller.encoded.value) {
            if (canReprepare()) audioFormat?.let { return canDecodeToPcm(it) }
            changes.receive()
        }
        return false
    } finally {
        removeAnalyticsListener(listener)
    }
}

private fun ExoPlayer.canReprepare() =
    (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING) && isCurrentMediaItemSeekable

private fun ExoPlayer.reprepareAtCurrentPosition() {
    val position = currentPosition
    stop()
    seekTo(position)
    prepare()
}
