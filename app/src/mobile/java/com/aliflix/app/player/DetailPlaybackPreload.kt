package com.aliflix.app.player

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.aliflix.app.data.PlaybackProgressStore
import com.aliflix.app.data.playbackProgressKey
import com.aliflix.app.model.*
import kotlinx.coroutines.*

/** A muted preparation can transfer from details to Play without restarting its requests. */
internal suspend fun isCompletedOfflineDownload(
    peekLoadedCompleted: () -> Boolean?,
    hasPotentialOnDisk: suspend () -> Boolean,
    queryDownloadIndexCompleted: suspend () -> Boolean,
): Boolean {
    peekLoadedCompleted()?.let { return it }
    return if (!hasPotentialOnDisk()) false else queryDownloadIndexCompleted()
}

internal object DetailPreloadStore {
    data class Entry(val selection: PlaybackSelection, val server: String, val request: NativePlaybackRequest)
    class Session(val selection: PlaybackSelection, val positionMs: Long, val scope: CoroutineScope) {
        val at = SystemClock.elapsedRealtime()
        lateinit var result: Deferred<Entry?>
        var transferred = false
        val isResultInitialized: Boolean get() = ::result.isInitialized
        fun matchesContent(other: PlaybackSelection) = playbackProgressKey(selection) == playbackProgressKey(other) &&
            SystemClock.elapsedRealtime() - at < 120_000
        fun matches(other: PlaybackSelection) = matchesContent(other) && selection.source == other.source
        fun cancel() = scope.cancel()
    }
    var current: Session? = null
    var claimed: Session? = null

    /**
     * Hands a ready Detail preload to Download (avoiding redundant resolution), or cancels an
     * in-flight Detail preload for the same title so WebView slots are released immediately.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun takeReadyOrCancelForDownload(selection: PlaybackSelection): Entry? {
        val session = current ?: return null
        if (session.selection.media.key != selection.media.key) return null
        if (session.isResultInitialized && session.result.isCompleted) {
            if (!session.matchesContent(selection)) return null
            val entry = runCatching { session.result.getCompleted() }.getOrNull() ?: return null
            val expiry = PlaybackRouteStore.extractTokenExpiryMillis(entry.request.url)
            if (expiry != null && System.currentTimeMillis() >= expiry - PlaybackRouteStore.TOKEN_EXPIRY_SAFETY_MARGIN_MS) {
                return null
            }
            return entry
        }
        current = null
        session.cancel()
        return null
    }

    /** Cancels an in-flight Detail preload for [mediaKey] when Download starts probing WebViews. */
    fun cancelRunningForMedia(mediaKey: String) {
        val session = current ?: return
        if (session.selection.media.key == mediaKey && (!session.isResultInitialized || !session.result.isCompleted)) {
            current = null
            session.cancel()
        }
    }

    suspend fun take(selection: PlaybackSelection, positionMs: Long): Triple<PlaybackSelection, String, NativePlaybackRequest>? {
        val session = claimed.also { claimed = null } ?: return null
        try {
            if (!session.matches(selection) || kotlin.math.abs(session.positionMs - positionMs) > 3_000) return null
            // Providers are already racing. Keep a bounded handoff rather than discard their progress.
            val entry = withTimeoutOrNull(3_500) { session.result.await() } ?: return null
            val selected = entry.selection.copy(media = selection.media, availableEpisodes = selection.availableEpisodes)
            PlaybackStartupTiming.mark("details_preload_reused")
            return Triple(selected, entry.server, entry.request.copy(positionMs = positionMs, selectionJson = selected.nativeJson()))
        } finally { session.cancel() }
    }
}

internal fun claimDetailPreload(selection: PlaybackSelection, explicitProvider: Boolean = false) {
    if (NativePlaybackService.canReuseSession(selection, explicitProvider = explicitProvider)) {
        DetailPreloadStore.current?.cancel()
        DetailPreloadStore.current = null
        DetailPreloadStore.claimed?.cancel()
        DetailPreloadStore.claimed = null
        return
    }
    DetailPreloadStore.claimed?.cancel()
    val session = DetailPreloadStore.current
    DetailPreloadStore.current = null
    if (session?.matches(selection) == true) {
        session.transferred = true
        DetailPreloadStore.claimed = session
    } else {
        session?.cancel()
        DetailPreloadStore.claimed = null
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable internal fun DetailPlaybackPreload(media: Media, episode: Episode?, episodes: List<Episode>, enabled: Boolean) {
    val activity = LocalActivity.current as? ComponentActivity ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val preferences = remember(activity) { com.aliflix.app.data.PlaybackProviderRepository(activity) }.preferences.collectAsState().value
    val selection = remember(media.key, episode?.seasonNumber, episode?.number, episode?.runtime, episodes, preferences) {
        PlaybackSelection(media, episode?.seasonNumber, episode?.number, episode?.title, episodes, preferences.sourceFor(media))
    }
    LaunchedEffect(selection.key, selection.source, enabled, lifecycle) {
        if (!enabled || (media.type == MediaType.TV && episode == null)) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (NativePlaybackService.canReuseSession(selection)) return@repeatOnLifecycle
            val network = activity.getSystemService(android.net.ConnectivityManager::class.java)
            val caps = network.getNetworkCapabilities(network.activeNetwork)
            if (caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true) return@repeatOnLifecycle
            val peeked = com.aliflix.app.downloads.OfflineDownloads.peek()
            val completedOffline = isCompletedOfflineDownload(
                peekLoadedCompleted = {
                    peeked?.takeIf { it.loaded.value }?.let { it.completed(selection) != null }
                },
                hasPotentialOnDisk = {
                    peeked != null || withContext(Dispatchers.IO) {
                        com.aliflix.app.downloads.OfflineDownloads.hasPotentialDownloadsOnDisk(activity)
                    }
                },
                queryDownloadIndexCompleted = {
                    withContext(Dispatchers.IO) {
                        (peeked ?: com.aliflix.app.downloads.OfflineDownloads.get(activity)).manager.downloadIndex
                            .getDownload(playbackProgressKey(selection))?.state ==
                            androidx.media3.exoplayer.offline.Download.STATE_COMPLETED
                    }
                },
            )
            if (completedOffline) return@repeatOnLifecycle
            val config = NetworkPlaybackProfile.current(activity)
            val ranked = initialPlaybackRace(playbackSourceFallbacks(selection, preferences))
                .filterNot { it.source.identity == MobilePlaybackProvider.MOVY }
            val preferred = ranked.firstOrNull { it.source.identity == preferences.effectiveGeneralProvider }
            val candidates = if (config.detailPreloadAllowWebView) {
                buildList {
                    val fastHttp = ranked.filter { it.source.identity.resolutionTier() == ProviderResolutionTier.LIGHTWEIGHT_HTTP }
                    addAll(fastHttp.take(config.detailPreloadMaxSources))
                    if (size < config.detailPreloadMaxSources) {
                        addAll(ranked.filterNot { existing -> any { it.source.identity == existing.source.identity } }
                            .take(config.detailPreloadMaxSources - size))
                    }
                    if (preferred != null && none { it.source.identity == preferred.source.identity } &&
                        !ProviderHealthTracker.store.isInCooldown(preferred.source.identity)) {
                        add(preferred)
                    }
                }
            } else {
                ranked.filter { it.source.identity.resolutionTier() == ProviderResolutionTier.LIGHTWEIGHT_HTTP }
                    .take(config.detailPreloadMaxSources)
            }
            if (candidates.isEmpty()) return@repeatOnLifecycle
            val progress = (activity.application as? com.aliflix.app.AliflixApplication)?.playbackProgressStore
                ?: PlaybackProgressStore(activity)
            val position = mobileSavedResumeMs(progress.progressFor(selection))
            val parent = activity.findViewById<ViewGroup>(android.R.id.content)
            val host = FrameLayout(activity).apply {
                alpha = 0f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                isClickable = false
                isFocusable = false
            }
            parent.addView(host, 0, ViewGroup.LayoutParams(-1, -1))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val session = DetailPreloadStore.Session(selection, position, scope)
            DetailPreloadStore.current?.cancel()
            session.result = scope.async {
                try {
                    withTimeoutOrNull(if (config.tier == NetworkTier.SLOW) 45_000L else 30_000L) {
                        racePlaybackSources(candidates) { candidate ->
                            val adapter = NativeStreamResolver(activity, progress, host)
                            val startedAt = SystemClock.elapsedRealtime()
                            var server = candidate.source.identity.displayName
                            try {
                                val baseBudget = resolveBudgetMillis(candidate.source.identity)
                                val budget = if (config.tier == NetworkTier.SLOW) maxOf(baseBudget, 35_000L) else baseBudget
                                val request = withTimeout(budget) {
                                    adapter.resolve(candidate, position, emptySet(), parallelism = 1,
                                        automaticMovieAudio = true, allowVerification = false) { server = it }
                                }
                                ProviderHealthTracker.recordSuccess(candidate.source.identity, server, SystemClock.elapsedRealtime() - startedAt)
                                DetailPreloadStore.Entry(candidate, server, request)
                            } catch (error: Exception) {
                                currentCoroutineContext().ensureActive()
                                ProviderHealthTracker.recordFailure(candidate.source.identity, error = error)
                                throw error
                            } finally { adapter.close() }
                        }
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                } finally {
                    host.removeAllViews()
                    parent.removeView(host)
                }
            }
            DetailPreloadStore.current = session
            try { awaitCancellation() }
            finally {
                if (DetailPreloadStore.current === session) DetailPreloadStore.current = null
                if (!session.transferred) session.cancel()
            }
        }
    }
}
