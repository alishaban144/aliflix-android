package com.aliflix.app.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Shared bytes, never shared credentials: each candidate retains its own upstream factory. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object StartupStreamCache {
    private var cache: SimpleCache? = null
    @Volatile private var sharedMeter: DefaultBandwidthMeter? = null

    fun bandwidthMeter(context: Context): DefaultBandwidthMeter {
        sharedMeter?.let { return it }
        return synchronized(this) {
            sharedMeter ?: DefaultBandwidthMeter.Builder(context.applicationContext)
                .setInitialBitrateEstimate(NetworkPlaybackProfile.current(context).initialBitrateEstimateBps)
                .build().also { sharedMeter = it }
        }
    }
    @Synchronized fun factory(context: Context, upstream: androidx.media3.datasource.DataSource.Factory): CacheDataSource.Factory {
        val app = context.applicationContext
        val disk = cache ?: SimpleCache(java.io.File(app.cacheDir, "playback-streams"),
            LeastRecentlyUsedCacheEvictor(128L * 1024 * 1024), StandaloneDatabaseProvider(app)).also { cache = it }
        return CacheDataSource.Factory().setCache(disk).setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    fun mediaFactory(context: Context, request: NativePlaybackRequest, adaptiveVideo: Boolean = false): androidx.media3.datasource.DataSource.Factory {
        if (request.isLocalMedia) return DefaultDataSource.Factory(context)
        val config = NetworkPlaybackProfile.current(context)
        val okClient = SharedCatalogueHttp.streamingClientWithTimeouts(
            connectTimeoutMs = config.httpConnectTimeoutMs,
            readTimeoutMs = config.httpReadTimeoutMs,
        )
        val http = OkHttpDataSource.Factory(okClient)
            .setUserAgent(request.userAgent.ifBlank { DIRECT_BROWSER_UA })
            .setTransferListener(NetworkPlaybackProfile.transferListener())
        val adaptiveHttp = AdaptiveHeaderHttpDataSource.Factory(http) { request.referer }
        val scoped = ResolvingDataSource.Factory(adaptiveHttp) { spec ->
            request.resolveStreamSpec(spec)
        }
        val fragments = androidx.media3.datasource.DataSource.Factory {
            val source = scoped.createDataSource()
            if (request.referer == CineJoyNativeCatalog.REFERER) CineJoyFragmentDataSource(source, request.url) else source
        }
        val playlists = androidx.media3.datasource.DataSource.Factory {
            val source = fragments.createDataSource()
            if (request.referer == CineJoyNativeCatalog.REFERER) CineJoyAudioPlaylistDataSource(source, request.url, fragments) else source
        }
        val upstream = factory(context, DefaultDataSource.Factory(context, playlists))
        val isPunkflix = needsPunkflixSubtitleSanitizer(request.url, request.referer)
        return androidx.media3.datasource.DataSource.Factory {
            val cached = CachedPlaylistDataSource(upstream.createDataSource(), InMemoryManifestCache.shared)
            val compat = HlsPlaylistCompatDataSource(cached)
            val sanitized = if (isPunkflix) PunkflixPlaylistSanitizerDataSource(compat) else compat
            if (request.referer == CineJoyNativeCatalog.REFERER) CineJoyManifestDataSource(sanitized, request.url, request.preferredVideoWidth, request.preferredVideoHeight, adaptiveVideo) else sanitized
        }
    }

    suspend fun awaitPlayable(
        context: Context,
        request: NativePlaybackRequest,
        audioLanguage: String = "",
        bufferMs: Long = 250,
        requireVideoFrame: Boolean = false,
        expectedDuration: LongRange? = null,
        requireAudioLanguage: Boolean = false,
    ) {
        val config = NetworkPlaybackProfile.current(context)
        withContext(Dispatchers.Main.immediate) {
            withTimeout(config.validationTimeoutMs) {
                val selection = request.selectionJson.takeIf { it.isNotBlank() }
                    ?.let { runCatching { nativeSelection(it) }.getOrNull() }
                val expectsAudio = selection?.expectsAudio() == true
                val durationRange = expectedDuration ?: selection?.let(::nativeDurationRange)
                val media = mediaFactory(context, request)
                val bandwidthMeter = bandwidthMeter(context)
                val player = ExoPlayer.Builder(context.applicationContext)
                    .setBandwidthMeter(bandwidthMeter)
                    .setMediaSourceFactory(DefaultMediaSourceFactory(media).setLoadErrorHandlingPolicy(UniversalLoadErrorPolicy()))
                    .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(
                        // Sparse video keyframes can lie beyond a tiny seek buffer.
                        // Keep the fast READY threshold, but permit two HLS segments
                        // of loading so resume validation cannot stall below READY.
                        4_000, 12_000,
                        if (bufferMs > 250) 1_000 else 250, 500).build()).build()
                var surface: androidx.media3.exoplayer.video.PlaceholderSurface? = null
                try {
                    var renderedFrame = false
                    if (requireVideoFrame) {
                        surface = androidx.media3.exoplayer.video.PlaceholderSurface.newInstance(context, false)
                        player.setVideoSurface(surface)
                        player.addListener(object : Player.Listener {
                            override fun onRenderedFirstFrame() { renderedFrame = true }
                        })
                    }
                    player.volume = 0f
                    val preferredQuality = (context.applicationContext as? com.aliflix.app.AliflixApplication)
                        ?.playerSettingsStore?.settings?.value?.preferredVideoQuality
                    val paramsBuilder = player.trackSelectionParameters.buildUpon()
                        .setPreferredAudioLanguage(audioLanguage.takeIf { it.isNotBlank() })
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    if (preferredQuality == PreferredVideoQuality.LOW) {
                        paramsBuilder.setMaxVideoSize(854, 480)
                    }
                    player.trackSelectionParameters = paramsBuilder.build()
                    player.setMediaItem(MediaItem.Builder().setUri(request.url).setMimeType(request.mimeType.takeIf { it.isNotBlank() }).build(), request.positionMs)
                    player.prepare()
                    while (player.playbackState != Player.STATE_READY) {
                        player.playerError?.let { throw it }
                        verifyNativeDuration(player.duration, durationRange)
                        delay(50)
                    }
                    verifyNativeDuration(player.duration, durationRange)
                    while (player.bufferedPosition - player.currentPosition < bufferMs &&
                        player.bufferedPosition < player.duration) {
                        player.playerError?.let { throw it }
                        delay(50)
                    }
                    val groups = player.currentTracks.groups
                    check(groups.any { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }) { "No playable video" }
                    val maxObservedHeight = groups.asSequence()
                        .filter { it.type == C.TRACK_TYPE_VIDEO }
                        .flatMap { group -> (0 until group.length).asSequence().map { group.getTrackFormat(it).height } }
                        .filter { it > 0 }
                        .maxOrNull() ?: 0
                    if (maxObservedHeight > 0) {
                        rememberObservedStreamHeight(request.url, maxObservedHeight)
                    }
                    val audioGroups = groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                    check(audioGroups.any { it.isSelected } || !expectsAudio && audioGroups.isEmpty()) { "No playable audio" }
                    if (requireAudioLanguage) {
                        val labels = supportedAudioLanguages(player.currentTracks)
                        check(audioLanguage in labels || labels.isEmpty() || labels.all { it.isBlank() }) {
                            "Requested soundtrack unavailable"
                        }
                    }
                    while (requireVideoFrame && !renderedFrame) {
                        player.playerError?.let { throw it }
                        delay(50)
                    }
                } catch (error: Exception) {
                    if (com.aliflix.app.BuildConfig.DEBUG) {
                        val details = "${error.javaClass.simpleName}: state=${player.playbackState}, position=${player.currentPosition}, buffered=${player.bufferedPosition}, duration=${player.duration}, tracks=${player.currentTracks.groups.size}, error=${player.playerError?.errorCodeName}, url=${request.url.take(140)}, mime=${request.mimeType}, ref=${request.referer.take(80)}"
                        if (error is kotlinx.coroutines.CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) {
                            android.util.Log.d("AliflixStartup", details)
                        } else {
                            android.util.Log.w("AliflixStartup", details)
                        }
                    }
                    throw error
                } finally {
                    player.release()
                    surface?.release()
                }
            }
        }
    }
}
