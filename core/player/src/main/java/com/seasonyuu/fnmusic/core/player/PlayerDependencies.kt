package com.seasonyuu.fnmusic.core.player

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.TransferListener
import android.net.Uri
import androidx.media3.datasource.ResolvingDataSource
import com.seasonyuu.fnmusic.core.model.StreamingQuality
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSink
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.seasonyuu.fnmusic.core.model.TrackId
import okhttp3.OkHttpClient
import java.io.File

@UnstableApi
object PlayerDependencies {
    @set:androidx.annotation.VisibleForTesting
    @Volatile var audioTrackProvider = DefaultAudioSink.AudioTrackProvider.DEFAULT

    internal var equalizer: PlaybackEqualizer? = null
        private set
    fun useEqualizer(controller: PlaybackEqualizer) { equalizer = controller }
    internal var crossfade: PlaybackCrossfade? = null
        private set
    fun useCrossfade(controller: PlaybackCrossfade) { crossfade = controller }
    internal var autoMix: com.seasonyuu.fnmusic.core.automix.AutoMixPreparer? = null
        private set
    fun useAutoMix(analyzer: com.seasonyuu.fnmusic.core.automix.AutoMixPreparer?) { autoMix = analyzer }

    private var cache: SimpleCache? = null
    private val evictor = PlaybackCacheEvictor(512L * 1024L * 1024L)
    @Volatile private var writeEnabled = true
    @Volatile private var accountKey = "unresolved"
    private val mutableUsage = MutableStateFlow(0L to 0)
    val usage = mutableUsage.asStateFlow()

    fun setAccount(key: String) {
        if (accountKey != key) { accountKey = key; invalidatePlaybackContext() }
        refreshUsage()
    }

    fun configureCache(enabled: Boolean, bytes: Long, tracks: Int) {
        writeEnabled = enabled
        cache?.let { current -> synchronized(current) {
            evictor.maxBytes = bytes
            evictor.maxTracks = tracks
            evictor.trim(current)
        } }
        refreshUsage()
    }

    fun refreshUsage() {
        cache?.let { current -> synchronized(current) {
            val keys = current.keys.filter { it.startsWith("$accountKey|") && current.getCachedSpans(it).isNotEmpty() }
            mutableUsage.value = keys.sumOf { key -> current.getCachedSpans(key).sumOf { it.length } } to keys.map { it.substringBeforeLast('|') }.distinct().size
        } }
    }

    fun clearCache() {
        cache?.let { current -> synchronized(current) {
            current.keys.filter { it.startsWith("$accountKey|") }.forEach(current::removeResource)
        } }
        refreshUsage()
    }
    lateinit var upstreamFactory: OkHttpDataSource.Factory
        private set
    @Volatile var quality: () -> StreamingQuality = { StreamingQuality.Original }
    var prepareTranscode: suspend (String) -> Unit = {}
    var maintainTranscode: suspend (String?, Long) -> Unit = { _, _ -> }
    var prepareTranscodeLease: suspend (String, String) -> Unit = { _, guid -> prepareTranscode(guid) }
    var prepareAnalysisLease: suspend (String, String) -> Unit = { _, guid -> prepareTranscode(guid) }
    var maintainAnalysisLease: suspend (String, Long) -> Unit = { _, _ -> }
    var maintainTranscodeLeases: suspend (Map<String, Long>) -> Unit = {}
    var releaseTranscodeLease: (String) -> Unit = {}
    internal val playbackContext = MutableStateFlow(0L)
    fun invalidatePlaybackContext() { playbackContext.update { it + 1 } }
    var onTrackPlayed: suspend (TrackId) -> Unit = {}

    fun initialize(
        context: Context,
        httpClient: OkHttpClient,
        cacheBytes: Long = 512L * 1024L * 1024L,
        eventReporter: suspend (TrackId) -> Unit,
    ) {
        upstreamFactory = OkHttpDataSource.Factory(httpClient)
        onTrackPlayed = eventReporter
        if (cache == null) {
            cache = SimpleCache(
                File(context.cacheDir, "media"),
                evictor.apply { maxBytes = cacheBytes },
                StandaloneDatabaseProvider(context),
            )
        }
    }

    fun dataSourceFactory(owner: String? = null, analysis: Boolean = false): DataSource.Factory {
        // Legacy factories live as long as the service; decode-slot factories belong to one account epoch.
        val contextGeneration = if (owner == null) null else playbackContext.value
        val contextAccount = if (owner == null) null else accountKey
        return DataSource.Factory {
            val current = checkNotNull(cache) { "PlayerDependencies has not been initialized" }
            val resolving = ResolvingDataSource.Factory(upstreamFactory) { spec ->
                if (contextGeneration != null && contextGeneration != playbackContext.value) throw java.io.IOException("Playback account changed")
                if (spec.uri.lastPathSegment == "preset.m3u8") {
                    val segments = spec.uri.pathSegments
                    val index = segments.indexOf("hls")
                    if (index >= 0) segments.getOrNull(index + 1)?.let { guid -> kotlinx.coroutines.runBlocking {
                        if (owner == null) prepareTranscode(guid) else if (analysis) prepareAnalysisLease(owner, guid) else prepareTranscodeLease(owner, guid)
                    } }
                }
                if (contextGeneration != null && contextGeneration != playbackContext.value) throw java.io.IOException("Playback account changed")
                spec
            }
            val cached = CacheDataSource.Factory()
                .setCache(current)
                .setCacheKeyFactory { spec ->
                    val namespace = contextAccount ?: accountKey
                    val segments = spec.uri.pathSegments
                    val hls = segments.indexOf("hls")
                    val track = spec.key ?: spec.uri.getQueryParameter("guid") ?: if (hls >= 0) segments.getOrNull(hls + 1).orEmpty() else spec.uri.toString()
                    "$namespace|$track|${spec.uri.path}"
                }
                .setUpstreamDataSourceFactory(resolving)
                .setCacheWriteDataSinkFactory {
                    val sink = CacheDataSink(current, CacheDataSink.DEFAULT_FRAGMENT_SIZE)
                    object : DataSink {
                        var opened = false
                        override fun open(dataSpec: DataSpec) {
                            if (writeEnabled) { sink.open(dataSpec); opened = true }
                        }
                        override fun write(buffer: ByteArray, offset: Int, length: Int) {
                            if (opened && !writeEnabled) close()
                            if (opened) sink.write(buffer, offset, length)
                        }
                        override fun close() {
                            if (opened) { opened = false; sink.close(); refreshUsage() }
                        }
                    }
                }
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()
            val uncached = resolving.createDataSource()
            object : DataSource {
                private var active: DataSource = cached
                override fun addTransferListener(listener: TransferListener) { cached.addTransferListener(listener); uncached.addTransferListener(listener) }
                override fun open(dataSpec: DataSpec): Long {
                    if (contextGeneration != null && contextGeneration != playbackContext.value) throw java.io.IOException("Playback account changed")
                    // HLS manifests describe a live transcode session and must never survive it in cache.
                    active = if (dataSpec.uri.lastPathSegment?.endsWith(".m3u8") == true) uncached else cached
                    return active.open(dataSpec)
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int) = active.read(buffer, offset, length)
                override fun getUri(): Uri? = active.uri
                override fun getResponseHeaders(): Map<String, List<String>> = active.responseHeaders
                override fun close() = active.close()
            }
        }
    }
}
