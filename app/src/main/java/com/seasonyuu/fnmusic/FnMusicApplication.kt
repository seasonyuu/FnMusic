package com.seasonyuu.fnmusic

import android.app.Application
import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.seasonyuu.fnmusic.core.player.PlayerDependencies
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import com.seasonyuu.fnmusic.core.model.SessionState
import com.seasonyuu.fnmusic.core.network.sha256

@HiltAndroidApp
class FnMusicApplication : Application(), SingletonImageLoader.Factory {
    @Inject lateinit var graphProvider: dagger.Lazy<AppGraph>
    val graph: AppGraph get() = graphProvider.get()

    private val settingsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        if (com.seasonyuu.fnmusic.core.automix.ApplicationProcess.isAutoMixProcess()) return
        PlayerDependencies.useEqualizer(graph.equalizer)
        PlayerDependencies.useCrossfade(graph.crossfade)
        PlayerDependencies.useAutoMix(graph.autoMixAnalyzer)
        PlayerDependencies.initialize(
            context = this,
            httpClient = graph.network.httpClient,
            cacheBytes = runBlocking { graph.settings.currentCacheBytes() },
            eventReporter = { id -> graph.events.reportPlayed(id) },
        )
        val transcoding = com.seasonyuu.fnmusic.core.network.MusicTranscoding(graph.network)
        PlayerDependencies.prepareTranscode = transcoding::prepare
        PlayerDependencies.maintainTranscode = transcoding::maintain
        PlayerDependencies.prepareTranscodeLease = { owner, guid -> transcoding.acquire(owner, guid) }
        PlayerDependencies.prepareAnalysisLease = { owner, guid -> transcoding.acquire(owner, guid,
            com.seasonyuu.fnmusic.core.network.MusicTranscoding.Purpose.Analysis) }
        PlayerDependencies.maintainAnalysisLease = transcoding::maintainAnalysis
        PlayerDependencies.maintainTranscodeLeases = transcoding::maintainLeases
        PlayerDependencies.releaseTranscodeLease = { owner ->
            settingsScope.launch {
                try { transcoding.release(owner) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* The next maintenance pass retries failed quits. */ }
            }
        }
        settingsScope.launch {
            graph.settings.streamingQuality.collect { preference ->
                PlayerDependencies.quality = {
                    val connectivity = getSystemService(android.net.ConnectivityManager::class.java)
                    val wifi = connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
                    if (wifi) preference.wifi else preference.mobile
                }
                graph.player.refreshPendingQuality()
            }
        }
        settingsScope.launch {
            graph.settings.playbackCache.collect { PlayerDependencies.configureCache(it.enabled, it.bytes, it.tracks) }
        }
        settingsScope.launch {
            var transcodeAccount: String? = null
            graph.session.state.collect { state ->
                if (state is SessionState.Unresolved) {
                    PlayerDependencies.invalidatePlaybackContext()
                    transcoding.reset()
                    transcodeAccount = null
                }
                if (state is SessionState.Ready) {
                    val account = (state.profile.endpoint.toString() + "|" + state.profile.username).sha256()
                    if (transcodeAccount != account) { transcoding.reset(); transcodeAccount = account }
                    PlayerDependencies.setAccount(account)
                }
            }
        }
    }

    override fun newImageLoader(context: Context): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = graph.network.httpClient))
            }
            .crossfade(true)
            .build()
}
