@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.downloads

import android.net.Uri
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.*
import androidx.media3.exoplayer.offline.DownloadRequest
import com.aliflix.app.AliflixApplication
import com.aliflix.app.data.PlaybackProviderRepository
import com.aliflix.app.data.playbackProgressKey
import com.aliflix.app.model.*
import com.aliflix.app.player.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

internal data class DownloadQuality(
    val label: String,
    val height: Int,
    val bytes: Long,
    val estimated: Boolean,
    val keys: List<StreamKey>,
    val audioGroupId: String? = null,
    val hasOriginalSubtitles: Boolean? = null,
    val subtitleTracks: DownloadSubtitleTracks? = null,
    val width: Int = 0,
    val releaseInfo: VideoReleaseInfo? = null,
    val bitrateBps: Long = 0L,
    val containerLabel: String = "",
) {
    val sizeLabel get() = if (bytes <= 0) "Size unknown" else (if (estimated) "≈ " else "") + downloadSize(bytes)
}
internal data class DownloadSubtitleTracks(
    val embedded: Set<String>,
    val playlists: Map<String, StreamKey> = emptyMap(),
) {
    fun contains(language: String): Boolean = language in embedded || language in playlists
}
internal data class DownloadAudioTrack(val label: String, val language: String?, val groupId: String, val index: Int, val bytes: Long = 0,
    val original: Boolean = false)
internal data class PreparedDownload(val selection: PlaybackSelection, val playback: NativePlaybackRequest,
    val qualities: List<DownloadQuality>, val hasOriginalSubtitles: Boolean, val server: String = "",
    val audioTracks: List<DownloadAudioTrack> = emptyList(), val options: List<DownloadOption> = emptyList()) {
    fun owner(quality: DownloadQuality): PreparedDownload = options.firstOrNull { it.quality == quality }?.source ?: this
    fun audioTracksFor(quality: DownloadQuality) = owner(quality).audioTracks.filter { it.groupId == quality.audioGroupId }
}

internal fun downloadProviderOrder(selection: PlaybackSelection): List<PlaybackProvider> {
    val specialist = if (selection.media.isJapaneseAnime && selection.media.type == MediaType.TV) MobilePlaybackProvider.ANIWORLD
        else if (selection.media.type == MediaType.TV) MobilePlaybackProvider.SERIENSTREAM
        else MobilePlaybackProvider.FILMO
    val base = (listOf(specialist, selection.source.identity) + mobileGeneralPlaybackProviders() + listOf(PlaybackProviderId.MIRURO))
        .filter { it.isAvailableFor(selection.media) }
        .distinct()
    val config = NetworkPlaybackProfile.current()
    val health = ProviderHealthTracker.store
    if (!health.hasRecordedHistory() && config.tier != NetworkTier.SLOW) return base
    val head = base.take(2)
    val rest = base.drop(2).sortedWith(
        compareBy<PlaybackProvider>(
            { if (health.isInCooldown(it)) 1 else 0 },
            { if (config.tier == NetworkTier.SLOW) it.resolutionTier().ordinal else 0 },
            { health.snapshot(it)?.ewmaMs?.takeIf { ms -> ms > 0L } ?: 2_500L },
        ),
    )
    return head + rest
}

internal fun downloadStreamKeys(quality: DownloadQuality, tracks: List<DownloadAudioTrack>, audioIndex: Int?): List<StreamKey> {
    if (audioIndex == null) return quality.keys
    val available = tracks.filter { it.groupId == quality.audioGroupId }
    val chosen = if (audioIndex == -1) available else available.filter { it.index == audioIndex }
    require(chosen.isNotEmpty()) { "The selected audio track is unavailable for this quality." }
    if (quality.audioGroupId == "serienstream-source") {
        require(audioIndex != -1) { "Separate language editions must be downloaded individually" }
        return quality.keys
    }
    return (quality.keys.filterNot { it.groupIndex == 1 } + chosen.map { StreamKey(1, it.index) }).sorted()
}

internal fun estimatedDownloadQuality(quality: DownloadQuality, tracks: List<DownloadAudioTrack>, audioIndex: Int?): DownloadQuality {
    if (audioIndex == null || tracks.isEmpty()) return quality
    if (quality.audioGroupId == "serienstream-source") return quality
    val available = tracks.filter { it.groupId == quality.audioGroupId }
    val selected = if (audioIndex == -1) available else available.filter { it.index == audioIndex }
    val defaults = available.filter { track -> quality.keys.any { it.groupIndex == 1 && it.streamIndex == track.index } }
    if (selected.map { it.index } == defaults.map { it.index }) return quality
    val bytes = if (quality.bytes <= 0 || (selected + defaults).any { it.bytes <= 0 }) 0
        else (quality.bytes - defaults.sumOf { it.bytes } + selected.sumOf { it.bytes }).coerceAtLeast(0)
    return quality.copy(bytes = bytes, estimated = true)
}

private val sourceProbeSlots = Semaphore(6)
private data class DownloadProbeRoute(val provider: PlaybackProvider, val server: String? = null)

internal suspend fun prepareDownload(activity: ComponentActivity, host: FrameLayout, selection: PlaybackSelection,
    language: String, onUpdate: (DownloadDiscovery) -> Unit = {}, requiredAudio: String = "Default",
    allowVerification: Boolean = true, browseSources: Boolean = false, failedRoute: DownloadOptionId? = null): PreparedDownload {
    val progress = (activity.application as AliflixApplication).playbackProgressStore
    val prefs = PlaybackProviderRepository(activity).preferences.value
    val networkConfig = NetworkPlaybackProfile.current(activity)
    val providers = downloadProviderOrder(selection)
    val alternateRoutes = java.util.concurrent.ConcurrentHashMap<DownloadProbeRoute, List<DownloadProbeRoute>>()
    val requiredVerification = java.util.concurrent.atomic.AtomicReference<SerienstreamVerificationRequired?>(null)
    suspend fun attempt(route: DownloadProbeRoute, strictAudio: Boolean): PreparedDownload {
        val provider = route.provider
        val candidate = selection.copy(source = if (provider == selection.source.identity) selection.source else prefs.sourceFor(selection.media, provider))
        val excluded = failedRoute?.takeIf { it.source == candidate.source && it.server.isNotBlank() }
            ?.let { setOf(it.server) }.orEmpty()
        var server = route.server.orEmpty()
        var listedServers = emptyList<String>()
        try {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val request = NativeStreamResolver(activity, progress, host).use {
                it.resolve(candidate, 0, excluded, preferredServer = route.server,
                    strictPreferredServer = route.server != null,
                    automaticMovieAudio = strictAudio,
                    allowVerification = allowVerification && !browseSources,
                    respectPlaybackQualityPreference = false,
                    onServers = { names -> listedServers = names }, onServer = { name -> server = name })
            }
            check(route.server == null || route.server == server) { "The selected server changed." }
            if (provider == MobilePlaybackProvider.SERIENSTREAM) DownloadSession.get(activity).let {
                it.verifications.remove(it.key(candidate, language))
            }
            val readyRequest = request.copy(selectionJson = candidate.nativeJson(), subtitleLanguage = language.lowercase(), positionMs = 0)
            val inspected = inspectDownload(candidate, readyRequest, language).copy(server = server)
            val useful = inspected.qualities.filter { quality -> requiredAudio == "Default" ||
                inspected.audioTracksFor(quality).let { tracks -> if (requiredAudio == "All tracks") tracks.isNotEmpty() else tracks.any { it.label == requiredAudio } } }
            require(useful.isNotEmpty()) { "Selected audio unavailable" }
            ProviderHealthTracker.recordSuccess(provider, server, android.os.SystemClock.elapsedRealtime() - startedAt)
            return inspected.copy(qualities = useful)
        } catch (verification: SerienstreamVerificationRequired) {
            val session = DownloadSession.get(activity)
            session.verifications[session.key(candidate, language)] = candidate to verification
            requiredVerification.set(verification)
            throw verification
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            currentCoroutineContext().ensureActive()
            if (!isDownloadAudioMismatch(error)) {
                ProviderHealthTracker.recordFailure(provider, route.server.orEmpty(), error)
            }
            throw error
        } finally {
            if (route.server == null) {
                alternateRoutes[route] = listedServers.filter { it.isNotBlank() && it != server && it !in excluded }.distinct()
                    .take(2).map { DownloadProbeRoute(provider, it) }
            }
        }
    }
    fun routeBudgetFor(provider: PlaybackProvider): Long = when {
        provider == MobilePlaybackProvider.SERIENSTREAM && networkConfig.tier == NetworkTier.SLOW -> 45_000L
        provider == MobilePlaybackProvider.SERIENSTREAM -> 38_000L
        provider == MobilePlaybackProvider.MOVY -> 14_000L
        networkConfig.tier == NetworkTier.SLOW -> 32_000L
        else -> 25_000L
    }
    val strictAudio = requiredAudio == "Default"
    var preloadedPrepared: PreparedDownload? = null
    if (failedRoute == null && strictAudio) {
        val preloaded = DetailPreloadStore.takeReadyOrCancelForDownload(selection)
        val usablePreload = preloaded?.takeUnless { entry ->
            entry.request.mimeType == "video/mp4" && entry.request.preferredVideoHeight in 1..480
        }
        if (usablePreload != null) {
            preloadedPrepared = runCatching {
                val readyReq = usablePreload.request.copy(
                    selectionJson = usablePreload.selection.nativeJson(),
                    subtitleLanguage = language.lowercase(),
                    positionMs = 0,
                    preferredVideoWidth = 0,
                    preferredVideoHeight = 0,
                )
                inspectDownload(usablePreload.selection, readyReq, language).copy(server = usablePreload.server)
                    .takeIf { it.qualities.isNotEmpty() }
            }.getOrNull()
        }
    }
    if (preloadedPrepared != null) {
        val initialOptions = preloadedPrepared.qualities.map { DownloadOption(it, preloadedPrepared) }
        if (!browseSources) {
            onUpdate(DownloadDiscovery(initialOptions, true))
            return preloadedPrepared
        }
        onUpdate(DownloadDiscovery(initialOptions, false))
    }
    val preloadedProvider = preloadedPrepared?.selection?.source?.identity
    val routes = providers
        .filterNot { it == preloadedProvider }
        .map { DownloadProbeRoute(it) }
    val preloadedOptions = preloadedPrepared?.qualities?.map { DownloadOption(it, preloadedPrepared) }.orEmpty()
    val mergedOnUpdate: (DownloadDiscovery) -> Unit = if (preloadedOptions.isEmpty()) onUpdate else { update ->
        val combined = (preloadedOptions + update.options).distinctBy { it.id }
        onUpdate(update.copy(options = combined))
    }
    val discovery = if (routes.isEmpty() && preloadedOptions.isNotEmpty()) {
        DownloadDiscovery(preloadedOptions, true).also(onUpdate)
    } else {
        try {
            discoverDownloadWithAudioFallback(
                routes = routes,
                strictAudio = strictAudio,
                stopAtFirst = !browseSources,
                budgetMs = if (networkConfig.tier == NetworkTier.SLOW) 75_000L else 55_000L,
                parallelism = networkConfig.downloadDiscoveryParallelism,
                alternates = { alternateRoutes[it].orEmpty() },
                onUpdate = mergedOnUpdate,
            ) { route, strict ->
                sourceProbeSlots.withPermit {
                    withTimeout(routeBudgetFor(route.provider)) { attempt(route, strictAudio = strict) }
                }
            }.let { result ->
                if (preloadedOptions.isEmpty()) result
                else result.copy(options = (preloadedOptions + result.options).distinctBy { it.id })
            }
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            if (preloadedOptions.isEmpty()) throw error
            DownloadDiscovery(preloadedOptions, true).also(onUpdate)
        }
    }
    if (discovery.options.isEmpty()) {
        requiredVerification.get()?.let { throw it }
    }
    return discovery.prepared()
}

private val downloadQualityHeightRegex = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)

internal fun parseDownloadQualityHeight(label: String): Int =
    downloadQualityHeightRegex.find(label)?.groupValues?.get(1)?.toIntOrNull() ?: 0

internal suspend fun refreshExpiredDownloadRequestInternal(
    qualityLabel: String,
    language: String,
    autoSubtitles: Boolean,
    preferredAudioLanguage: String,
    existingSubtitlesVtt: String,
    resolvePreferred: suspend () -> PreparedDownload?,
    discoverFallback: suspend () -> PreparedDownload,
    buildRequest: suspend (
        prepared: PreparedDownload,
        chosenQuality: DownloadQuality,
        language: String,
        autoSubtitles: Boolean,
        audioIndex: Int?,
    ) -> DownloadRequest,
    preferAllAudio: Boolean = false,
    preferredAudioLabel: String = "",
): DownloadRequest {
    val targetHeight = parseDownloadQualityHeight(qualityLabel)
    val basePrepared = try {
        resolvePreferred()?.takeIf { it.qualities.isNotEmpty() }
    } catch (error: Exception) {
        if (error is CancellationException && error !is TimeoutCancellationException) throw error
        null
    } ?: discoverFallback()
    val refreshedPrepared = if (existingSubtitlesVtt.isNotBlank() && basePrepared.playback.subtitlesVtt.isBlank()) {
        basePrepared.copy(playback = basePrepared.playback.copy(subtitlesVtt = existingSubtitlesVtt))
    } else basePrepared
    val chosenQuality = closestDownloadQuality(refreshedPrepared.qualities, targetHeight)
    val tracks = refreshedPrepared.audioTracksFor(chosenQuality)
    val matchingAudioIndex = when {
        preferAllAudio && tracks.size > 1 -> -1
        preferredAudioLabel.isNotBlank() -> tracks.firstOrNull { it.label.equals(preferredAudioLabel, ignoreCase = true) }?.index
            ?: preferredAudioLanguage.takeIf { it.isNotBlank() }?.let { lang ->
                tracks.firstOrNull { it.language.equals(lang, ignoreCase = true) }?.index
            }
        preferredAudioLanguage.isNotBlank() -> tracks.firstOrNull { it.language.equals(preferredAudioLanguage, ignoreCase = true) }?.index
        else -> null
    }
    return buildRequest(refreshedPrepared, chosenQuality, language, autoSubtitles, matchingAudioIndex)
}

/**
 * Re-resolves a fresh stream URL for a paused/failed download whose signed CDN token expired,
 * preserving the user's chosen quality, audio language, and already-fetched subtitles when possible.
 */
internal suspend fun refreshExpiredDownloadRequest(
    activity: ComponentActivity,
    host: FrameLayout,
    saved: SavedDownload,
): DownloadRequest {
    val selection = saved.selection
    val language = saved.playback.subtitleLanguage
    val progress = (activity.application as AliflixApplication).playbackProgressStore
    val preferredProvider = selection.source.identity
    val savedMeta = runCatching { JSONObject(String(saved.download.request.data, Charsets.UTF_8)) }.getOrNull()
    val savedAudioAll = savedMeta?.optBoolean("audioAll", false) == true
    val savedAudioLang = savedMeta?.optString("audioLang").orEmpty().ifBlank { saved.playback.sourceAudioLanguage }
    val savedAudioLabel = savedMeta?.optString("audioLabel").orEmpty()
    return refreshExpiredDownloadRequestInternal(
        qualityLabel = saved.quality,
        language = language,
        autoSubtitles = saved.playback.offlineAutoSubtitles,
        preferredAudioLanguage = savedAudioLang,
        existingSubtitlesVtt = saved.playback.subtitlesVtt,
        preferAllAudio = savedAudioAll,
        preferredAudioLabel = savedAudioLabel,
        resolvePreferred = {
            withTimeoutOrNull(22_000L) {
                var server = ""
                val request = NativeStreamResolver(activity, progress, host).use { resolver ->
                    resolver.resolve(
                        selection = selection,
                        positionMs = 0,
                        excluded = emptySet(),
                        automaticMovieAudio = true,
                        allowVerification = false,
                        respectPlaybackQualityPreference = false,
                        onServer = { server = it },
                    )
                }
                val readyReq = request.copy(
                    selectionJson = selection.nativeJson(),
                    subtitleLanguage = language.lowercase(),
                    subtitlesVtt = saved.playback.subtitlesVtt,
                    positionMs = 0,
                )
                inspectDownload(selection, readyReq, language).copy(server = server)
                    .takeIf { it.qualities.isNotEmpty() }
            }
        },
        discoverFallback = {
            prepareDownload(
                activity = activity,
                host = host,
                selection = selection.copy(
                    source = PlaybackProviderRepository(activity).preferences.value.sourceFor(selection.media, preferredProvider),
                ),
                language = language,
                allowVerification = false,
                browseSources = false,
            )
        },
        buildRequest = { prepared, chosenQuality, lang, autoSub, audioIndex ->
            prepared.downloadRequest(
                quality = chosenQuality,
                language = lang,
                autoSubtitles = autoSub,
                audioIndex = audioIndex,
            )
        },
    )
}

internal suspend fun prepareDownloadBatch(activity: ComponentActivity, host: FrameLayout,
    selections: List<Pair<String, PlaybackSelection>>, language: String, cached: Map<String, PreparedDownload>,
    onPrepared: (String, PreparedDownload) -> Unit, onError: (String, String) -> Unit,
    pinnedAnchor: DownloadOption? = null, requiredAudio: String = "Default", preferredTier: DownloadQualityTier? = null): Unit = withContext(Dispatchers.Main.immediate) {
    val progress = (activity.application as AliflixApplication).playbackProgressStore
    val prefs = PlaybackProviderRepository(activity).preferences.value
    prepareDownloadBatchInternal(selections, language, cached,
        discover = { selection -> prepareDownload(activity, host, selection, language, requiredAudio = requiredAudio,
            allowVerification = pinnedAnchor == null, failedRoute = pinnedAnchor?.id) },
        resolvePinned = { selection, server ->
            var actualServer = ""
            val request = NativeStreamResolver(activity, progress, host).use {
                it.resolve(selection, 0, emptySet(), preferredServer = server, strictPreferredServer = true,
                    automaticMovieAudio = pinnedAnchor == null && requiredAudio == "Default",
                    allowVerification = pinnedAnchor == null, respectPlaybackQualityPreference = false,
                    onServer = { name -> actualServer = name })
            }
            check(actualServer == server) { "The selected server changed." }
            request.copy(selectionJson = selection.nativeJson(), subtitleLanguage = language.lowercase(), positionMs = 0)
        },
        inspect = ::inspectDownload,
        sourceIsCurrent = { selection ->
            selection.source == prefs.sourceFor(selection.media, selection.source.identity) ||
                selections.any { it.second.source == selection.source }
        },
        onPrepared = onPrepared, onError = onError, pinnedAnchor = pinnedAnchor, requiredAudio = requiredAudio, preferredTier = preferredTier)
}

private val preparationSlots = kotlinx.coroutines.sync.Semaphore(4)

internal suspend fun prepareDownloadBatchInternal(
    selections: List<Pair<String, PlaybackSelection>>, language: String, cached: Map<String, PreparedDownload>,
    discover: suspend (PlaybackSelection) -> PreparedDownload,
    resolvePinned: suspend (PlaybackSelection, String) -> NativePlaybackRequest,
    inspect: suspend (PlaybackSelection, NativePlaybackRequest, String) -> PreparedDownload,
    sourceIsCurrent: (PlaybackSelection) -> Boolean = { true },
    onPrepared: (String, PreparedDownload) -> Unit, onError: (String, String) -> Unit,
    pinnedAnchor: DownloadOption? = null, requiredAudio: String = "Default", preferredTier: DownloadQualityTier? = null,
) {
    fun group(selection: PlaybackSelection) = selection.media.key to
        if (selection.media.type == MediaType.TV) selection.seasonNumber ?: 1 else null
    fun sameContent(first: PlaybackSelection, second: PlaybackSelection) =
        first.media.key == second.media.key && first.seasonNumber == second.seasonNumber && first.episodeNumber == second.episodeNumber
    val snapshot = cached.filterValues { it.qualities.isNotEmpty() && sourceIsCurrent(it.selection) }
    coroutineScope {
        val anchors = snapshot.values.filter { it.server.isNotBlank() }.groupBy { group(it.selection) }.mapValues { it.value.first() }.toMutableMap()
        pinnedAnchor?.let { anchors[group(it.source.selection)] = it.source }
        fun requireAudio(item: PreparedDownload): PreparedDownload {
            val available = item.qualities.filter { quality -> (pinnedAnchor?.quality?.height?.let { it <= 0 } != false || quality.height > 0) && (requiredAudio == "Default" || item.audioTracksFor(quality).let { tracks ->
                if (requiredAudio == "All tracks") tracks.isNotEmpty() else tracks.any { it.label == requiredAudio }
            }) }
            require(available.isNotEmpty()) { "Selected audio unavailable" }
            val height = pinnedAnchor?.quality?.height ?: item.qualities.first().height
            val quality = if (preferredTier != null) requireNotNull(preferredDownloadQuality(item.copy(qualities = available), preferredTier))
                else closestDownloadQuality(available, height)
            if (requiredAudio != "Default") require(item.audioTracksFor(quality).let { tracks ->
                if (requiredAudio == "All tracks") tracks.isNotEmpty() else tracks.any { it.label == requiredAudio }
            }) { "Selected audio unavailable" }
            return if (requiredAudio == "Default") item else item.copy(qualities = available)
        }
        val discoveries = mutableMapOf<String, CompletableDeferred<PreparedDownload>>()
        suspend fun discoverOnce(selection: PlaybackSelection): Pair<PreparedDownload, Boolean> {
            var leader = false
            val key = group(selection).toString()
            val deferred = synchronized(discoveries) {
                discoveries[key] ?: CompletableDeferred<PreparedDownload>().also {
                    discoveries[key] = it
                    leader = true
                }
            }
            if (leader) {
                try {
                    deferred.complete(discover(selection))
                } catch (cancelled: CancellationException) {
                    deferred.completeExceptionally(cancelled)
                    throw cancelled
                } catch (error: Exception) {
                    deferred.completeExceptionally(error)
                    throw error
                }
            }
            return deferred.await() to leader
        }
        suspend fun inspectFromAnchor(selection: PlaybackSelection, anchor: PreparedDownload): PreparedDownload {
            val candidate = selection.copy(source = anchor.selection.source)
            return try {
                withTimeout(30_000) {
                    requireAudio(inspect(candidate, resolvePinned(candidate, anchor.server), language).copy(server = anchor.server))
                }
            } catch (timeout: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return requireAudio(discover(selection))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return requireAudio(discover(selection))
            }
        }
        selections.distinctBy { it.first }.map { (key, selection) -> async {
            preparationSlots.withPermit {
                try {
                    val saved = snapshot[key]?.takeIf { sameContent(it.selection, selection) }
                    val result = if (saved != null) {
                        if (saved.playback.subtitleLanguage == language.lowercase()) saved
                        else inspect(saved.selection, saved.playback.copy(subtitleLanguage = language.lowercase(),
                            subtitlesVtt = "", preferEmbeddedSubtitles = false), language).copy(server = saved.server)
                    } else {
                        val existingAnchor = anchors[group(selection)]
                        if (existingAnchor != null) {
                            inspectFromAnchor(selection, existingAnchor)
                        } else {
                            val (discovered, leader) = discoverOnce(selection)
                            if (leader) {
                                anchors[group(selection)] = discovered
                                discovered
                            } else {
                                inspectFromAnchor(selection, anchors[group(selection)] ?: discovered)
                            }
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    require(result.qualities.isNotEmpty())
                    val accepted = requireAudio(result)
                    if (result.server.isNotBlank() && group(selection) !in anchors) anchors[group(selection)] = result
                    onPrepared(key, accepted)
                } catch (timeout: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive(); onError(key, "The episode timed out. Retry this episode.")
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    val message = error.message.orEmpty().ifBlank { "Unavailable" }
                    val retry = if (message.contains("No playable", ignoreCase = true)) {
                        "$message. Retry."
                    } else {
                        "$message. Retry this episode."
                    }
                    onError(key, retry)
                }
            }
        } }.awaitAll()
    }
}

internal suspend fun inspectDownload(selection: PlaybackSelection, request: NativePlaybackRequest, language: String): PreparedDownload {
    val inspected = inspectDownloadMedia(selection, request, language)
    if (!selection.source.identity.hasSourceEditions) return inspected
    // Actual multiaudio masters retain their native rendition groups and stream keys.
    if (inspected.audioTracks.size > 1) return inspected
    val tracks = request.sourceAudioChoices().mapIndexed { index, audio ->
        DownloadAudioTrack(audio.label, audio.language, "serienstream-source", index,
            original = audio.language.equals(selection.media.originalLanguage, true))
    }
    return inspected.copy(qualities = inspected.qualities.map { it.copy(audioGroupId = "serienstream-source") }, audioTracks = tracks)
}

private suspend fun inspectDownloadMedia(selection: PlaybackSelection, request: NativePlaybackRequest, language: String): PreparedDownload = withContext(Dispatchers.IO) {
    val factory = downloadHttpFactory(request)
    suspend fun originalTracks(): List<androidx.media3.common.Format> {
        val item = androidx.media3.common.MediaItem.Builder().setUri(request.url).setMimeType(request.mimeType).build()
        return androidx.media3.inspector.MetadataRetriever.Builder(null, item)
            .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(factory)).build().use { retriever ->
                val future = retriever.retrieveTrackGroups()
                val groups = runInterruptible { future.get(10, java.util.concurrent.TimeUnit.SECONDS) }
                buildList { for (g in 0 until groups.length) for (t in 0 until groups[g].length) add(groups[g].getFormat(t)) }
            }
    }
    val requestedLanguage = canonicalSubtitleLanguageCode(language)
    val forcedSubtitleRegex = Regex("(?i)\\b(forced|foreign[ ._-]*parts?|signs[ ._-]*only|songs[ ._-]*only)\\b")
    fun androidx.media3.common.Format.isForcedSubtitle(): Boolean =
        (selectionFlags and C.SELECTION_FLAG_FORCED) != 0 ||
            forcedSubtitleRegex.containsMatchIn(label.orEmpty())
    fun List<androidx.media3.common.Format>.subtitleLanguages(): Set<String> = filter {
        androidx.media3.common.MimeTypes.isText(it.sampleMimeType) && !it.isForcedSubtitle()
    }.map { canonicalSubtitleLanguageCode(it.language.orEmpty()) }.filter(String::isNotBlank).toSet()
    val mediaTitle = selection.media.title.ifBlank { request.title }
    val mediaYear = selection.media.year.take(4).toIntOrNull()
    val mediaSeason = if (selection.media.type == MediaType.TV) selection.seasonNumber else null
    val mediaEpisode = if (selection.media.type == MediaType.TV) selection.episodeNumber else null
    val requestSeedRelease = VideoReleaseInspector.initialFromRequest(selection, request)
    fun releaseFromFormats(
        videoFormat: androidx.media3.common.Format?,
        audioFormats: List<androidx.media3.common.Format>,
        bytes: Long,
        headerBytes: ByteArray?,
        dispositionFileName: String = "",
        isHls: Boolean = true,
    ): VideoReleaseInfo? {
        val width = videoFormat?.width?.coerceAtLeast(0) ?: 0
        val height = videoFormat?.height?.coerceAtLeast(0) ?: 0
        val resolution = VideoReleaseParser.resolutionFromDimensions(width, height)
        var videoCodec = ""
        var bitDepth = ""
        var dynamicRange = ""
        var audioCodec = ""
        var audioChannels = ""
        var audioObject = ""

        val codecTokens = buildList {
            videoFormat?.codecs?.split(',')?.forEach { add(it.trim().lowercase(java.util.Locale.ROOT)) }
            audioFormats.forEach { af ->
                af.codecs?.split(',')?.forEach { add(it.trim().lowercase(java.util.Locale.ROOT)) }
            }
        }
        codecTokens.forEach { token ->
            when {
                token.startsWith("dvh1") || token.startsWith("dvhe") || token.startsWith("dav1") -> {
                    dynamicRange = "DV"
                    bitDepth = "10bit"
                    if (videoCodec.isBlank()) videoCodec = if (token.startsWith("dav1")) "AV1" else "HEVC"
                }
                token.startsWith("hvc1") || token.startsWith("hev1") -> {
                    if (videoCodec.isBlank()) videoCodec = "HEVC"
                    val profile = token.split('.').getOrNull(1)?.toIntOrNull()
                    if (profile == 2 || profile == 4) bitDepth = "10bit"
                }
                token.startsWith("avc1") -> {
                    if (videoCodec.isBlank()) videoCodec = "H264"
                    if (token.startsWith("avc1.6e")) bitDepth = "10bit"
                }
                token.startsWith("av01") -> {
                    if (videoCodec.isBlank()) videoCodec = "AV1"
                    val bits = token.split('.').getOrNull(2)?.filter(Char::isDigit)?.toIntOrNull()
                    if (bits != null && bits >= 10) bitDepth = "${bits}bit"
                }
                token.startsWith("vp09") -> {
                    if (videoCodec.isBlank()) videoCodec = "VP9"
                    val profile = token.split('.').getOrNull(1)?.toIntOrNull()
                    if (profile == 2 || profile == 3) bitDepth = "10bit"
                }
                token.startsWith("ec-3") || token.contains("ec3") -> audioCodec = "DD+"
                token.startsWith("ac-3") -> if (audioCodec.isBlank()) audioCodec = "DD"
                token.startsWith("dtsc") || token.startsWith("dtse") || token.startsWith("dtsh") || token.startsWith("dtsl") -> audioCodec = "DTS"
                token.startsWith("mp4a") -> if (audioCodec.isBlank()) audioCodec = "AAC"
                token.startsWith("opus") -> if (audioCodec.isBlank()) audioCodec = "Opus"
                token.startsWith("flac") -> audioCodec = "FLAC"
            }
        }
        videoFormat?.let { vf ->
            val mime = vf.sampleMimeType.orEmpty().lowercase(java.util.Locale.ROOT)
            if (videoCodec.isBlank()) {
                videoCodec = when (mime) {
                    MimeTypes.VIDEO_H265, MimeTypes.VIDEO_DOLBY_VISION -> "HEVC"
                    MimeTypes.VIDEO_AV1 -> "AV1"
                    MimeTypes.VIDEO_VP9 -> "VP9"
                    MimeTypes.VIDEO_H264 -> "H264"
                    else -> ""
                }
            }
            if (vf.colorInfo?.lumaBitdepth == 10 && bitDepth.isBlank()) bitDepth = "10bit"
            if (dynamicRange.isBlank()) {
                dynamicRange = when {
                    mime == MimeTypes.VIDEO_DOLBY_VISION -> { bitDepth = "10bit"; "DV" }
                    vf.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> { if (bitDepth.isBlank()) bitDepth = "10bit"; "HDR10" }
                    vf.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> { if (bitDepth.isBlank()) bitDepth = "10bit"; "HLG" }
                    else -> ""
                }
            }
        }
        val primaryAudio = audioFormats.firstOrNull { (it.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0 }
            ?: audioFormats.maxByOrNull { it.channelCount }
        primaryAudio?.let { af ->
            val mime = af.sampleMimeType.orEmpty().lowercase(java.util.Locale.ROOT)
            val label = af.label.orEmpty()
            if (audioCodec.isBlank()) {
                audioCodec = when (mime) {
                    MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_E_AC3 -> "DD+"
                    MimeTypes.AUDIO_AC3 -> "DD"
                    MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD -> "DTS"
                    MimeTypes.AUDIO_TRUEHD -> "TrueHD"
                    MimeTypes.AUDIO_AAC -> "AAC"
                    MimeTypes.AUDIO_OPUS -> "Opus"
                    MimeTypes.AUDIO_FLAC -> "FLAC"
                    else -> ""
                }
            }
            if (mime == MimeTypes.AUDIO_E_AC3_JOC || label.contains("Atmos", ignoreCase = true)) {
                audioObject = "Atmos"
                if (audioCodec.isBlank() || audioCodec == "AAC") audioCodec = "DD+"
            }
            audioChannels = when {
                af.channelCount >= 8 || label.contains("7.1") -> "7.1"
                af.channelCount == 6 || label.contains("5.1") -> "5.1"
                af.channelCount == 2 || label.contains("2.0") -> "2.0"
                else -> ""
            }
        }
        val fps = videoFormat?.frameRate?.takeIf { it > 1f }?.let {
            String.format(java.util.Locale.ROOT, "%.3f", it).trimEnd('0').trimEnd('.')
        }.orEmpty()
        val formatInfo = VideoReleaseInfo(
            title = mediaTitle,
            year = mediaYear,
            season = mediaSeason,
            episode = mediaEpisode,
            resolution = resolution,
            bitDepth = bitDepth,
            dynamicRange = dynamicRange,
            sourceType = if (isHls && resolution.isNotBlank()) "WEB" else "",
            sizeTag = VideoReleaseParser.formatSizeTag(bytes),
            audioCodec = audioCodec,
            audioChannels = audioChannels,
            audioObjectTag = audioObject,
            videoCodec = videoCodec,
            frameRate = fps,
            confidence = ReleaseConfidence.STREAM_DETECTED,
            sourceSignal = if (isHls) "hls-variant" else "progressive-tracks",
        ).takeIf { it.hasTechnicalSignals() }
        val binInfo = headerBytes?.takeIf { it.size >= 16 }?.let {
            VideoReleaseParser.parseBinaryStreamBytes(it, mediaTitle, mediaYear, mediaSeason, mediaEpisode)
        }
        val dispInfo = dispositionFileName.takeIf { VideoReleaseParser.looksInformativeReleaseName(it) }?.let {
            VideoReleaseParser.parseReleaseString(
                raw = it,
                fallbackTitle = mediaTitle,
                fallbackYear = mediaYear,
                season = mediaSeason,
                episode = mediaEpisode,
                confidence = ReleaseConfidence.EXACT_SOURCE,
                sourceSignal = "content-disposition",
            )
        }
        val merged = VideoReleaseParser.mergeReleaseInfo(
            VideoReleaseParser.mergeReleaseInfo(requestSeedRelease, dispInfo),
            VideoReleaseParser.mergeReleaseInfo(binInfo, formatInfo),
        )
        // Always ensure each variant keeps its own resolution/size/videoCodec rather than inheriting another tier's.
        return merged?.copy(
            resolution = resolution.ifBlank { merged.resolution },
            sizeTag = VideoReleaseParser.formatSizeTag(bytes).ifBlank { merged.sizeTag },
        )
    }
    fun readHead(source: androidx.media3.datasource.DataSource, maxBytes: Int = 65_536): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 16_384))
        val buf = ByteArray(8_192)
        var total = 0
        while (total < maxBytes) {
            val n = source.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
    suspend fun playlist(url: String): HlsPlaylist {
        val source = factory.createDataSource()
        val spec = DataSpec.Builder().setUri(Uri.parse(url)).setFlags(DataSpec.FLAG_ALLOW_GZIP).build()
        return inspectDownloadSource(source) { DataSourceInputStream(source, spec).use {
            HlsPlaylistParser().parse(Uri.parse(url), it)
        } }
    }
    suspend fun estimateSegments(playlist: HlsMediaPlaylist, firstLength: Long): Long {
        val segments = playlist.segments
        if (segments.all { it.byteRangeLength > 0 }) return segments.sumOf { it.byteRangeLength }
        if (segments.size == 1) return firstLength.coerceAtLeast(0)
        val samples = listOf(0, segments.size / 3, segments.size * 2 / 3).distinct()
        val rates = withTimeoutOrNull(1_500) {
            coroutineScope {
                samples.map { index -> async {
                    val segment = segments[index]
                    val bytes = when {
                        segment.byteRangeLength > 0 -> segment.byteRangeLength
                        index == 0 -> firstLength
                        else -> try {
                            val source = factory.createDataSource()
                            inspectDownloadSource(source) { source.open(DataSpec(UriUtil.resolveToUri(playlist.baseUri, segment.url))) }
                        } catch (_: Exception) {
                            currentCoroutineContext().ensureActive()
                            0
                        }
                    }
                    if (bytes > 0 && segment.durationUs > 0) bytes.toDouble() / segment.durationUs else null
                } }.awaitAll().filterNotNull().sorted()
            }
        }.orEmpty()
        // The first segment can be a short intro or logo with a very different bitrate.
        return when (rates.size) {
            3 -> (rates[1] * playlist.durationUs).toLong()
            2 -> (rates.average() * playlist.durationUs).toLong()
            else -> 0
        }
    }
    val expectedDuration = nativeDurationRange(selection)
    fun matchesTitleLength(media: HlsMediaPlaylist) =
        media.durationUs > 0 && (expectedDuration == null || media.durationUs / 1_000 in expectedDuration)
    fun List<androidx.media3.common.Format>.hasVideo() = any { it.height > 0 || MimeTypes.isVideo(it.sampleMimeType) }
    if (!request.mimeType.contains("mpegurl", true) && !request.url.substringBefore('?').endsWith(".m3u8")) {
        val source = factory.createDataSource()
        val (size, headBytes, dispName) = inspectDownloadSource(source) {
            val len = source.open(DataSpec(Uri.parse(request.url)))
            val dispHeader = source.responseHeaders.entries
                .firstOrNull { it.key.equals("Content-Disposition", ignoreCase = true) }
                ?.value?.firstOrNull()
            val urlName = runCatching {
                java.net.URLDecoder.decode(java.net.URI(request.url).path?.substringAfterLast('/').orEmpty(), "UTF-8")
            }.getOrDefault("")
            val hint = VideoReleaseParser.parseContentDispositionFileName(dispHeader).ifBlank { urlName }
            Triple(len, readHead(source, 65_536), hint)
        }
        val tracks = originalTracks()
        require(tracks.none { it.drmInitData != null }) { "This video is protected." }
        require(tracks.hasVideo()) { "No downloadable video track." }
        val videoTrack = tracks.filter { it.height > 0 || MimeTypes.isVideo(it.sampleMimeType) }.maxByOrNull { it.height }
        val audioFormats = tracks.filter { MimeTypes.isAudio(it.sampleMimeType) }
        val rawWidth = videoTrack?.width?.coerceAtLeast(0) ?: 0
        val rawHeight = videoTrack?.height?.coerceAtLeast(0) ?: 0
        val stdHeight = VideoReleaseParser.standardResolutionHeight(rawWidth, rawHeight)
        val resLabel = VideoReleaseParser.resolutionFromDimensions(rawWidth, rawHeight).ifBlank { "Original" }
        val subtitles = DownloadSubtitleTracks(tracks.subtitleLanguages())
        val progAudioTracks = audioFormats.mapIndexed { idx, af ->
            DownloadAudioTrack(
                label = formatAudioTrackLabel(af.language, af.label),
                language = af.language,
                groupId = "mp4-audio",
                index = idx,
                original = selection.media.originalLanguage.isNotBlank() &&
                    canonicalSubtitleLanguageCode(af.language.orEmpty()) == canonicalSubtitleLanguageCode(selection.media.originalLanguage),
            )
        }
        val relInfo = releaseFromFormats(videoTrack, audioFormats, size.coerceAtLeast(0), headBytes, dispName, isHls = false)
        return@withContext PreparedDownload(
            selection = selection,
            playback = request.copy(releaseInfoJson = relInfo?.toJson() ?: request.releaseInfoJson),
            qualities = listOf(
                DownloadQuality(
                    label = resLabel,
                    height = stdHeight,
                    bytes = size.coerceAtLeast(0),
                    estimated = false,
                    keys = emptyList(),
                    audioGroupId = if (progAudioTracks.size > 1) "mp4-audio" else null,
                    subtitleTracks = subtitles,
                    width = rawWidth,
                    releaseInfo = relInfo,
                    bitrateBps = videoTrack?.bitrate?.takeIf { it > 0 }?.toLong() ?: 0L,
                    containerLabel = if (request.url.substringBefore('?').endsWith(".mkv", true)) "MKV" else "MP4",
                ),
            ),
            hasOriginalSubtitles = subtitles.contains(requestedLanguage),
            audioTracks = if (progAudioTracks.size > 1) progAudioTracks else emptyList(),
        )
    }
    data class SegmentProbe(val length: Long, val headerBytes: ByteArray)
    // A readable VOD segment can be usable even if HTTP did not report its length.
    suspend fun probeSegment(media: HlsMediaPlaylist): SegmentProbe? {
        if (!media.hasEndTag || media.protectionSchemes != null || media.segments.isEmpty() ||
            "#EXT-X-I-FRAMES-ONLY" in media.tags) return null
        val segment = media.segments.first()
        val initSeg = segment.initializationSegment
        val source = factory.createDataSource()
        return try {
            val (length, segHead) = inspectDownloadSource(source) {
                val uri = UriUtil.resolveToUri(media.baseUri, segment.url)
                val openLen = source.open(DataSpec.Builder().setUri(uri).setPosition(segment.byteRangeOffset.coerceAtLeast(0))
                    .setLength(segment.byteRangeLength.takeIf { it > 0 } ?: androidx.media3.common.C.LENGTH_UNSET.toLong()).build())
                val head = readHead(source, 32_768)
                if (head.isNotEmpty()) openLen to head else null
            } ?: return null
            val initHead = if (initSeg != null) {
                val initSource = factory.createDataSource()
                runCatching {
                    inspectDownloadSource(initSource) {
                        val initUri = UriUtil.resolveToUri(media.baseUri, initSeg.url)
                        initSource.open(DataSpec.Builder().setUri(initUri).setPosition(initSeg.byteRangeOffset.coerceAtLeast(0))
                            .setLength(initSeg.byteRangeLength.takeIf { it > 0 } ?: androidx.media3.common.C.LENGTH_UNSET.toLong()).build())
                        readHead(initSource, 32_768)
                    }
                }.getOrDefault(ByteArray(0))
            } else ByteArray(0)
            val combined = if (initHead.isNotEmpty()) initHead + segHead else segHead
            SegmentProbe(length, combined)
        } catch (_: Exception) { currentCoroutineContext().ensureActive(); null }
    }
    when (val manifest = playlist(request.url)) {
        is HlsMultivariantPlaylist -> {
            require(manifest.variants.isNotEmpty()) { "No downloadable qualities found." }
            suspend fun inspectRendition(url: String): Pair<HlsMediaPlaylist, SegmentProbe>? {
                val media = try { playlist(url) as? HlsMediaPlaylist }
                    catch (_: Exception) { currentCoroutineContext().ensureActive(); null } ?: return null
                return media to (probeSegment(media) ?: return null)
            }
            val videoVariants = manifest.variants.withIndex().filter { (_, variant) ->
                val format = variant.format
                val codecs = format.codecs
                format.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 && format.drmInitData == null &&
                    (codecs.isNullOrBlank() || MimeTypes.getVideoMediaMimeType(codecs) != null ||
                        MimeTypes.getAudioMediaMimeType(codecs) == null)
            }
            // Share one inspection for renditions with the same playlist URL.
            val renditions = (manifest.audios.mapNotNull { it.url } + videoVariants.map { it.value.url })
                .distinct().associateWith { url -> async { inspectRendition(url.toString()) } }
            val audioTracks = manifest.audios.withIndex().map { (index, rendition) -> async {
                val (media, segProbe) = rendition.url?.let { renditions.getValue(it).await() } ?: return@async null
                DownloadAudioTrack(formatAudioTrackLabel(rendition.format.language, rendition.format.label),
                    rendition.format.language, rendition.groupId, index, estimateSegments(media, segProbe.length),
                    original = selection.media.originalLanguage.isNotBlank() && canonicalSubtitleLanguageCode(rendition.format.language.orEmpty()) == canonicalSubtitleLanguageCode(selection.media.originalLanguage))
            } }.awaitAll().filterNotNull()
            // Do not treat HLS muxedCaptionFormats (often empty CEA-608 declarations) as guaranteed
            // full subtitles; only trust explicit non-forced #EXT-X-MEDIA:TYPE=SUBTITLES playlists.
            val embedded = emptySet<String>()
            val videoRenditions = videoVariants.mapNotNull { (index, variant) ->
                val rendition = renditions.getValue(variant.url).await() ?: return@mapNotNull null
                if (!matchesTitleLength(rendition.first)) return@mapNotNull null
                index to rendition
            }
            val longestDuration = videoRenditions.maxOfOrNull { (_, rendition) -> rendition.first.durationUs } ?: 0L
            val qualities = videoRenditions.filter { (_, rendition) -> rendition.first.durationUs >= longestDuration * 9 / 10 }
                .map { (index, rendition) -> async {
                currentCoroutineContext().ensureActive()
                val variant = manifest.variants[index]
                val (mediaPlaylist, segProbe) = rendition
                val duration = mediaPlaylist.durationUs / 1_000_000.0
                val groupAudios = manifest.audios.withIndex().filter { it.value.groupId == variant.audioGroupId && audioTracks.any { track -> track.index == it.index } }
                val audio = groupAudios.firstOrNull { it.value.format.selectionFlags and 1 != 0 } ?: groupAudios.firstOrNull()
                if (variant.audioGroupId != null && audio == null && manifest.audios.any { it.groupId == variant.audioGroupId && it.url != null })
                    return@async null
                val subtitles = DownloadSubtitleTracks(embedded, buildMap {
                    manifest.subtitles.forEachIndexed { subIndex, subRendition ->
                        if (subRendition.format.isForcedSubtitle()) return@forEachIndexed
                        val code = canonicalSubtitleLanguageCode(subRendition.format.language.orEmpty())
                        if (subRendition.groupId == variant.subtitleGroupId && code.isNotBlank()) putIfAbsent(code, StreamKey(2, subIndex))
                    }
                })
                val keys = buildList {
                    add(StreamKey(0, index))
                    audio?.let { add(StreamKey(1, it.index)) }
                    subtitles.playlists[requestedLanguage]?.let(::add)
                }
                val audioBytes = audio?.let { track -> audioTracks.first { it.index == track.index }.bytes }
                val bitrate = variant.format.averageBitrate.takeIf { it > 0 } ?: variant.format.peakBitrate
                val bytes = when {
                    mediaPlaylist.segments.all { it.byteRangeLength > 0 } &&
                        (audioBytes == null || audioBytes > 0) -> estimateSegments(mediaPlaylist, segProbe.length) + (audioBytes ?: 0)
                    bitrate > 0 && duration > 0 -> (bitrate * duration / 8).toLong()
                    audioBytes == null || audioBytes > 0 -> estimateSegments(mediaPlaylist, segProbe.length)
                        .takeIf { it > 0 }?.plus(audioBytes ?: 0) ?: 0
                    else -> 0
                }
                val rawWidth = variant.format.width.coerceAtLeast(0)
                val rawHeight = variant.format.height.coerceAtLeast(0)
                val stdHeight = VideoReleaseParser.standardResolutionHeight(rawWidth, rawHeight)
                val resLabel = VideoReleaseParser.resolutionFromDimensions(rawWidth, rawHeight).ifBlank { "Original" }
                val relInfo = releaseFromFormats(
                    videoFormat = variant.format,
                    audioFormats = groupAudios.map { it.value.format },
                    bytes = bytes,
                    headerBytes = segProbe.headerBytes,
                    isHls = true,
                )
                val effectiveBitrate = bitrate.takeIf { it > 0 }?.toLong()
                    ?: if (bytes > 0 && duration > 30.0) (bytes * 8.0 / duration).toLong() else 0L
                val container = if (mediaPlaylist.segments.firstOrNull()?.initializationSegment != null) "fMP4" else "TS"
                DownloadQuality(
                    label = resLabel,
                    height = stdHeight,
                    bytes = bytes,
                    estimated = true,
                    keys = keys,
                    audioGroupId = variant.audioGroupId,
                    hasOriginalSubtitles = subtitles.contains(requestedLanguage),
                    subtitleTracks = subtitles,
                    width = rawWidth,
                    releaseInfo = relInfo,
                    bitrateBps = effectiveBitrate,
                    containerLabel = container,
                )
            } }.awaitAll().filterNotNull().sortedByDescending { it.height }
            require(qualities.isNotEmpty()) { "No downloadable qualities found." }
            PreparedDownload(selection, request, qualities, qualities.any { it.hasOriginalSubtitles == true }, audioTracks = audioTracks)
        }
        is HlsMediaPlaylist -> {
            require(matchesTitleLength(manifest)) { "The video length doesn't match the selected title." }
            val segProbe = requireNotNull(probeSegment(manifest)) { "No downloadable video found." }
            val tracks = withTimeoutOrNull(4_000) { originalTracks() }.orEmpty()
            require(tracks.isEmpty() || tracks.hasVideo()) { "No downloadable video track." }
            val videoTrack = tracks.filter { it.height > 0 || MimeTypes.isVideo(it.sampleMimeType) }.maxByOrNull { it.height }
            val audioFormats = tracks.filter { MimeTypes.isAudio(it.sampleMimeType) }
            val rawWidth = videoTrack?.width?.coerceAtLeast(0) ?: 0
            val rawHeight = videoTrack?.height?.coerceAtLeast(0) ?: 0
            val stdHeight = VideoReleaseParser.standardResolutionHeight(rawWidth, rawHeight)
            val resLabel = VideoReleaseParser.resolutionFromDimensions(rawWidth, rawHeight).ifBlank { "Original" }
            val subtitles = DownloadSubtitleTracks(tracks.subtitleLanguages())
            val bytes = estimateSegments(manifest, segProbe.length)
            val duration = manifest.durationUs / 1_000_000.0
            val effectiveBitrate = videoTrack?.bitrate?.takeIf { it > 0 }?.toLong()
                ?: if (bytes > 0 && duration > 30.0) (bytes * 8.0 / duration).toLong() else 0L
            val relInfo = releaseFromFormats(videoTrack, audioFormats, bytes, segProbe.headerBytes, isHls = true)
            val container = if (manifest.segments.firstOrNull()?.initializationSegment != null) "fMP4" else "TS"
            PreparedDownload(
                selection = selection,
                playback = request.copy(releaseInfoJson = relInfo?.toJson() ?: request.releaseInfoJson),
                qualities = listOf(
                    DownloadQuality(
                        label = resLabel,
                        height = stdHeight,
                        bytes = bytes,
                        estimated = true,
                        keys = emptyList(),
                        subtitleTracks = subtitles,
                        width = rawWidth,
                        releaseInfo = relInfo,
                        bitrateBps = effectiveBitrate,
                        containerLabel = container,
                    ),
                ),
                hasOriginalSubtitles = subtitles.contains(requestedLanguage),
            )
        }
        else -> error("No downloadable video found.")
    }
}

internal suspend fun PreparedDownload.downloadRequest(quality: DownloadQuality, language: String, autoSubtitles: Boolean,
    audioIndex: Int? = null, resolveAudio: suspend (PlaybackSelection,String)->NativePlaybackRequest = { _,_->error("Audio edition needs a running download picker") }, approveProvider: suspend (SerienstreamVerificationRequired) -> Boolean = { false }): DownloadRequest {
    val source = owner(quality)
    if (source !== this) return source.downloadRequest(quality, language, autoSubtitles, audioIndex, resolveAudio, approveProvider)
    if (quality.audioGroupId == "serienstream-source" && audioIndex != null) {
        require(audioIndex >= 0) { "Download one language edition at a time" }
        val audio = audioTracks.firstOrNull { it.index == audioIndex } ?: error("Selected audio unavailable")
        if (audio.language != playback.sourceAudioLanguage) {
            suspend fun resolveEdition() = if (selection.source.identity == MobilePlaybackProvider.SERIENSTREAM)
                SerienstreamNativeCatalog.resolve(selection, 0, emptySet(), null, false, {}, {}, audio.language)
                else resolveAudio(selection,requireNotNull(audio.language))
            val request = try { resolveEdition() } catch (gate: SerienstreamVerificationRequired) {
                if (!approveProvider(gate)) throw gate
                resolveEdition()
            }
            val refreshed = inspectDownload(selection, request, language)
            return refreshed.downloadRequest(closestDownloadQuality(refreshed.qualities, quality.height), language, autoSubtitles, resolveAudio = resolveAudio, approveProvider = approveProvider)
        }
    }
    val requestedLanguage = canonicalSubtitleLanguageCode(language)
    val originalSubtitles = quality.subtitleTracks?.contains(requestedLanguage) ?: (quality.hasOriginalSubtitles ?: hasOriginalSubtitles)
    var resolvedRelease = buildDownloadReleaseInfo(selection, playback, quality, audioTracks, audioIndex)
    val releaseHint = resolvedRelease?.displayReleaseName().orEmpty()
        .ifBlank { playback.detectedReleaseName }
        .ifBlank { selection.media.title }
    val preferredFps = resolvedRelease?.frameRate?.toFloatOrNull()?.takeIf { it > 1f }
    val expectedDurationSec = (nativeDurationRange(selection)?.let { (it.first + it.last) / 2.0 } ?: 0.0) / 1000.0
    var matchedTrack: SubtitleTrack? = null
    var vtt = playback.subtitlesVtt.takeIf { playback.subtitleLanguage.isBlank() ||
        canonicalSubtitleLanguageCode(playback.subtitleLanguage) == requestedLanguage }.orEmpty()
    if (!originalSubtitles && vtt.isBlank() && language.isNotBlank()) {
        val sourceCaptions = playback.sourceCaptionTracks(selection.source.identity.displayName)
            .filter { canonicalSubtitleLanguageCode(it.languageCode) == requestedLanguage }
            .filterNot(::isForcedOrPartialSubtitleTrack)
            .sortedBy { it.hearingImpaired }
        if (sourceCaptions.isNotEmpty()) {
            val repo = SubtitleRepository()
            resolveDownloadSubtitleResult(sourceCaptions, language, maxCandidates = 3, perCandidateTimeoutMs = 8_000L, selection = selection, durationSeconds = expectedDurationSec) { track ->
                repo.download(track, selection).getOrNull().orEmpty()
            }?.let { (resolvedVtt, track) ->
                vtt = resolvedVtt
                matchedTrack = track
            }
        }
    }
    if (!originalSubtitles && vtt.isBlank() && selection.source.identity == MobilePlaybackProvider.FLIXER && language.isNotBlank()) {
        val originals = FlixerSubtitleRepository.tracks(selection)
            .filter { canonicalSubtitleLanguageCode(it.languageCode) == requestedLanguage }
            .filterNot(::isForcedOrPartialSubtitleTrack)
            .sortedBy { it.hearingImpaired }
        val repo = SubtitleRepository()
        resolveDownloadSubtitleResult(originals, language, maxCandidates = 3, perCandidateTimeoutMs = 5_000L, selection = selection, durationSeconds = expectedDurationSec) { track ->
            repo.download(track, selection).getOrNull().orEmpty()
        }?.let { (resolvedVtt, track) ->
            vtt = resolvedVtt
            matchedTrack = track
        }
    }
    if (!originalSubtitles && vtt.isBlank() && language.isNotBlank()) {
        val repo = SubtitleRepository()
        val isHls = playback.mimeType.contains("mpegurl", true) || playback.url.substringBefore('?').endsWith(".m3u8", true)
        val fingerprint = if (!isHls) {
            withTimeoutOrNull(3_000L) { subtitleVideoFingerprint(playback) }
        } else null
        val tracks = try {
            withTimeout(20_000) {
                repo.search(selection, language, fingerprint = fingerprint, filenameHint = releaseHint).getOrThrow()
            }
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            emptyList()
        }
        val candidates = mobileSubtitleCandidates(
            tracks = normalizeMobileSubtitleTracks(tracks),
            language = language,
            season = selection.seasonNumber,
            episode = selection.episodeNumber,
            releaseHint = releaseHint,
            preferredFps = preferredFps,
        )
        resolveDownloadSubtitleResult(candidates, language, maxCandidates = 6, perCandidateTimeoutMs = 12_000L, selection = selection, durationSeconds = expectedDurationSec) { track ->
            repo.download(track, selection).getOrNull().orEmpty()
        }?.let { (resolvedVtt, track) ->
            vtt = resolvedVtt
            matchedTrack = track
            if (track.hashMatched) {
                resolvedRelease = VideoReleaseInspector.corroborateFromVerifiedSubtitle(resolvedRelease, selection, track)
            }
        }
        if (vtt.isBlank()) {
            val flixerFallback = runCatching {
                FlixerSubtitleRepository.tracks(selection)
                    .filter { canonicalSubtitleLanguageCode(it.languageCode) == requestedLanguage }
                    .filterNot(::isForcedOrPartialSubtitleTrack)
                    .sortedBy { it.hearingImpaired }
            }.getOrDefault(emptyList())
            if (flixerFallback.isNotEmpty()) {
                resolveDownloadSubtitleResult(flixerFallback, language, maxCandidates = 3, perCandidateTimeoutMs = 5_000L, selection = selection, durationSeconds = expectedDurationSec) { track ->
                    repo.download(track, selection).getOrNull().orEmpty()
                }?.let { (resolvedVtt, track) ->
                    vtt = resolvedVtt
                    matchedTrack = track
                }
            }
        }
        if (vtt.isBlank()) {
            throw IllegalStateException("Subtitles unavailable. Choose another language or None.")
        }
    }
    val chosenAudio = audioIndex?.takeIf { it >= 0 }?.let { idx ->
        audioTracksFor(quality).firstOrNull { it.index == idx }
    }
    val subtitleLabel = matchedTrack?.releaseName?.takeIf { it.isNotBlank() }
        ?: matchedTrack?.fileName?.takeIf { it.isNotBlank() }
        ?: playback.subtitleLabel
    val saved = playback.copy(
        subtitlesVtt = if (language.isBlank()) "" else vtt,
        subtitleLanguage = language.lowercase(),
        subtitleLabel = if (language.isBlank()) "" else subtitleLabel,
        preferEmbeddedSubtitles = originalSubtitles && language.isNotBlank(),
        offlineDownloadId = playbackProgressKey(selection),
        offlineAutoSubtitles = autoSubtitles,
        releaseInfoJson = resolvedRelease?.toJson() ?: playback.releaseInfoJson,
    )
    val size = estimatedDownloadQuality(quality, audioTracks, audioIndex)
    val keys = downloadStreamKeys(quality, audioTracks, audioIndex)
    val requestedKeys = when {
        language.isBlank() -> keys.filterNot { it.groupIndex == 2 }
        quality.subtitleTracks != null -> (keys.filterNot { it.groupIndex == 2 } +
            listOfNotNull(quality.subtitleTracks.playlists[requestedLanguage])).sorted()
        else -> keys
    }
    val metadataJson = JSONObject()
        .put("playback", saved.toJson())
        .put("quality", quality.label)
        .put("estimate", size.bytes)
        .put("sizeEstimated", size.estimated)
        .put("audioAll", audioIndex == -1)
    if (server.isNotBlank()) metadataJson.put("server", server)
    if (subtitleLabel.isNotBlank() && language.isNotBlank()) metadataJson.put("subtitleRelease", subtitleLabel)
    chosenAudio?.language?.takeIf { it.isNotBlank() }?.let { metadataJson.put("audioLang", it) }
    chosenAudio?.label?.takeIf { it.isNotBlank() }?.let { metadataJson.put("audioLabel", it) }
    return DownloadRequest.Builder(playbackProgressKey(selection), Uri.parse(playback.url))
        .setMimeType(playback.mimeType).setStreamKeys(requestedKeys)
        .setData(metadataJson.toString().toByteArray(Charsets.UTF_8)).build()
}

private fun buildDownloadReleaseInfo(
    selection: PlaybackSelection,
    playback: NativePlaybackRequest,
    quality: DownloadQuality,
    audioTracks: List<DownloadAudioTrack>,
    audioIndex: Int?,
): VideoReleaseInfo? {
    val seed = VideoReleaseParser.mergeReleaseInfo(
        VideoReleaseInspector.initialFromRequest(selection, playback),
        quality.releaseInfo,
    )
    val media = selection.media
    val title = media.title.ifBlank { playback.title }
    val year = media.year.take(4).toIntOrNull()
    val season = if (media.type == MediaType.TV) selection.seasonNumber else null
    val episode = if (media.type == MediaType.TV) selection.episodeNumber else null
    val res = if (quality.height > 0 || quality.width > 0) VideoReleaseParser.resolutionFromDimensions(quality.width, quality.height) else ""
    val sizeTag = VideoReleaseParser.formatSizeTag(estimatedDownloadQuality(quality, audioTracks, audioIndex).bytes)
    val audioSpec = audioTracks.firstOrNull { it.index == audioIndex }?.label.orEmpty()
    val parsedAudio = if (audioSpec.isNotBlank()) {
        VideoReleaseParser.parseReleaseString(audioSpec, confidence = ReleaseConfidence.STREAM_DETECTED)
    } else null
    val fromQuality = VideoReleaseInfo(
        title = title,
        year = year,
        season = season,
        episode = episode,
        resolution = res,
        sourceType = if (playback.mimeType.contains("mpegurl", true)) "WEB" else "",
        sizeTag = sizeTag,
        audioCodec = parsedAudio?.audioCodec.orEmpty(),
        audioChannels = parsedAudio?.audioChannels.orEmpty(),
        audioObjectTag = parsedAudio?.audioObjectTag.orEmpty(),
        confidence = ReleaseConfidence.STREAM_DETECTED,
        sourceSignal = "download-prep",
    ).takeIf { it.hasTechnicalSignals() }
    return VideoReleaseParser.mergeReleaseInfo(seed, fromQuality)
}

internal suspend fun resolveDownloadSubtitleResult(
    candidates: List<SubtitleTrack>,
    language: String,
    maxCandidates: Int = 5,
    perCandidateTimeoutMs: Long = 12_000L,
    selection: PlaybackSelection? = null,
    durationSeconds: Double = 0.0,
    download: suspend (SubtitleTrack) -> List<SubtitleCue>,
): Pair<String, SubtitleTrack>? {
    var fallback: Pair<String, SubtitleTrack>? = null
    for (candidate in candidates.take(maxCandidates)) {
        val cues = try {
            withTimeoutOrNull(perCandidateTimeoutMs) { download(candidate) }.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        if (cues.isEmpty() || !subtitleLanguageIsPlausible(cues, language)) continue
        val vtt = nativeSubtitlesVtt(
            JSONArray().apply {
                cues.forEach { put(JSONArray().put(it.startSeconds).put(it.endSeconds).put(it.text)) }
            }.toString(),
            0.0,
        )
        if (selection != null && durationSeconds > 120.0 &&
            !automaticCaptionCoversMovie(cues, selection, (durationSeconds * 1000.0).toLong())
        ) {
            if (fallback == null) fallback = vtt to candidate
            continue
        }
        return vtt to candidate
    }
    return fallback
}

internal suspend fun resolveDownloadSubtitleVtt(
    candidates: List<SubtitleTrack>,
    language: String,
    maxCandidates: Int = 5,
    perCandidateTimeoutMs: Long = 12_000L,
    download: suspend (SubtitleTrack) -> List<SubtitleCue>,
): String? = resolveDownloadSubtitleResult(candidates, language, maxCandidates, perCandidateTimeoutMs, null, 0.0, download)?.first

internal fun isDownloadAudioMismatch(error: Throwable): Boolean =
    error is DirectAudioLanguageMismatchException ||
        error.message?.contains("Requested soundtrack unavailable", ignoreCase = true) == true

internal suspend fun <T> discoverDownloadWithAudioFallback(
    routes: List<T>,
    strictAudio: Boolean,
    stopAtFirst: Boolean,
    budgetMs: Long,
    relaxedBudgetMs: Long = 25_000L,
    parallelism: Int = 4,
    alternates: (T) -> List<T> = { emptyList() },
    onUpdate: (DownloadDiscovery) -> Unit = {},
    attempt: suspend (route: T, strictAudio: Boolean) -> PreparedDownload,
): DownloadDiscovery {
    val audioMismatchRoutes = java.util.Collections.synchronizedSet(linkedSetOf<T>())
    val strictDiscovery = discoverDownloadOptions(
        providers = routes,
        attempt = { route ->
            try {
                attempt(route, strictAudio)
            } catch (error: Exception) {
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (strictAudio && isDownloadAudioMismatch(error)) {
                    audioMismatchRoutes.add(route)
                }
                throw error
            }
        },
        onUpdate = { update ->
            val willRunRelaxed = update.finished && update.options.isEmpty() &&
                strictAudio && synchronized(audioMismatchRoutes) { audioMismatchRoutes.isNotEmpty() }
            if (!willRunRelaxed) onUpdate(update)
        },
        budgetMs = budgetMs,
        alternates = alternates,
        stopAtFirst = stopAtFirst,
        parallelism = parallelism,
    )
    if (strictDiscovery.options.isNotEmpty() || !strictAudio) return strictDiscovery
    val relaxedRoutes = synchronized(audioMismatchRoutes) { audioMismatchRoutes.toList() }
    if (relaxedRoutes.isEmpty()) return strictDiscovery
    return discoverDownloadOptions(
        providers = relaxedRoutes,
        attempt = { route -> attempt(route, false) },
        onUpdate = onUpdate,
        budgetMs = relaxedBudgetMs,
        stopAtFirst = stopAtFirst,
        parallelism = minOf(parallelism, 2),
    )
}
