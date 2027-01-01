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

internal data class DownloadQuality(val label: String, val height: Int, val bytes: Long, val estimated: Boolean,
    val keys: List<StreamKey>, val audioGroupId: String? = null, val hasOriginalSubtitles: Boolean? = null,
    val subtitleTracks: DownloadSubtitleTracks? = null) {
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
    fun List<androidx.media3.common.Format>.subtitleLanguages(): Set<String> = filter {
        androidx.media3.common.MimeTypes.isText(it.sampleMimeType)
    }.map { canonicalSubtitleLanguageCode(it.language.orEmpty()) }.filter(String::isNotBlank).toSet()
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
        val size = inspectDownloadSource(source) { source.open(DataSpec(Uri.parse(request.url))) }
        val tracks = originalTracks()
        require(tracks.none { it.drmInitData != null }) { "This video is protected." }
        require(tracks.hasVideo()) { "No downloadable video track." }
        val height = tracks.maxOfOrNull { it.height }?.coerceAtLeast(0) ?: 0
        val subtitles = DownloadSubtitleTracks(tracks.subtitleLanguages())
        return@withContext PreparedDownload(selection, request,
            listOf(DownloadQuality(if (height > 0) "${height}p" else "Original", height, size.coerceAtLeast(0), false,
                emptyList(), subtitleTracks = subtitles)), subtitles.contains(requestedLanguage))
    }
    // A readable VOD segment can be usable even if HTTP did not report its length.
    suspend fun probeSegment(media: HlsMediaPlaylist): Long? {
        if (!media.hasEndTag || media.protectionSchemes != null || media.segments.isEmpty() ||
            "#EXT-X-I-FRAMES-ONLY" in media.tags) return null
        val segment = media.segments.first()
        val source = factory.createDataSource()
        return try {
            inspectDownloadSource(source) {
                val uri = UriUtil.resolveToUri(media.baseUri, segment.url)
                val length = source.open(DataSpec.Builder().setUri(uri).setPosition(segment.byteRangeOffset.coerceAtLeast(0))
                    .setLength(segment.byteRangeLength.takeIf { it > 0 } ?: androidx.media3.common.C.LENGTH_UNSET.toLong()).build())
                if (source.read(ByteArray(1), 0, 1) == 1) length else null
            }
        } catch (_: Exception) { currentCoroutineContext().ensureActive(); null }
    }
    when (val manifest = playlist(request.url)) {
        is HlsMultivariantPlaylist -> {
            require(manifest.variants.isNotEmpty()) { "No downloadable qualities found." }
            suspend fun inspectRendition(url: String): Pair<HlsMediaPlaylist, Long>? {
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
                val (media, firstLength) = rendition.url?.let { renditions.getValue(it).await() } ?: return@async null
                DownloadAudioTrack(formatAudioTrackLabel(rendition.format.language, rendition.format.label),
                    rendition.format.language, rendition.groupId, index, estimateSegments(media, firstLength),
                    original = selection.media.originalLanguage.isNotBlank() && canonicalSubtitleLanguageCode(rendition.format.language.orEmpty()) == canonicalSubtitleLanguageCode(selection.media.originalLanguage))
            } }.awaitAll().filterNotNull()
            val embedded = manifest.muxedCaptionFormats.orEmpty().subtitleLanguages()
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
                val (mediaPlaylist, firstLength) = rendition
                val duration = mediaPlaylist.durationUs / 1_000_000.0
                val audio = manifest.audios.withIndex().filter { it.value.groupId == variant.audioGroupId && audioTracks.any { track -> track.index == it.index } }
                    .let { tracks -> tracks.firstOrNull { it.value.format.selectionFlags and 1 != 0 } ?: tracks.firstOrNull() }
                if (variant.audioGroupId != null && audio == null && manifest.audios.any { it.groupId == variant.audioGroupId && it.url != null })
                    return@async null
                val subtitles = DownloadSubtitleTracks(embedded, buildMap {
                    manifest.subtitles.forEachIndexed { index, rendition ->
                        val code = canonicalSubtitleLanguageCode(rendition.format.language.orEmpty())
                        if (rendition.groupId == variant.subtitleGroupId && code.isNotBlank()) putIfAbsent(code, StreamKey(2, index))
                    }
                })
                val keys = buildList {
                    add(StreamKey(0, index))
                    audio?.let { add(StreamKey(1, it.index)) }
                    subtitles.playlists[requestedLanguage]?.let(::add)
                }
                val audioBytes = audio?.let { track -> audioTracks.first { it.index == track.index }.bytes }
                val bitrate = variant.format.averageBitrate
                val bytes = when {
                    mediaPlaylist.segments.all { it.byteRangeLength > 0 } &&
                        (audioBytes == null || audioBytes > 0) -> estimateSegments(mediaPlaylist, firstLength) + (audioBytes ?: 0)
                    bitrate > 0 && duration > 0 -> (bitrate * duration / 8).toLong()
                    audioBytes == null || audioBytes > 0 -> estimateSegments(mediaPlaylist, firstLength)
                        .takeIf { it > 0 }?.plus(audioBytes ?: 0) ?: 0
                    else -> 0
                }
                val height = variant.format.height.coerceAtLeast(0)
                DownloadQuality(if (height > 0) "${height}p" else "Original", height, bytes, true, keys, variant.audioGroupId,
                    subtitles.contains(requestedLanguage), subtitles)
            } }.awaitAll().filterNotNull().sortedByDescending { it.height }
            require(qualities.isNotEmpty()) { "No downloadable qualities found." }
            PreparedDownload(selection, request, qualities, qualities.any { it.hasOriginalSubtitles == true }, audioTracks = audioTracks)
        }
        is HlsMediaPlaylist -> {
            require(matchesTitleLength(manifest)) { "The video length doesn't match the selected title." }
            val firstLength = requireNotNull(probeSegment(manifest)) { "No downloadable video found." }
            val tracks = withTimeoutOrNull(4_000) { originalTracks() }.orEmpty()
            require(tracks.isEmpty() || tracks.hasVideo()) { "No downloadable video track." }
            val height = tracks.maxOfOrNull { it.height }?.coerceAtLeast(0) ?: 0
            val subtitles = DownloadSubtitleTracks(tracks.subtitleLanguages())
            PreparedDownload(selection, request, listOf(DownloadQuality(if (height > 0) "${height}p" else "Original", height,
                estimateSegments(manifest, firstLength), true, emptyList(), subtitleTracks = subtitles)), subtitles.contains(requestedLanguage))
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
    var vtt = playback.subtitlesVtt.takeIf { playback.subtitleLanguage.isBlank() ||
        canonicalSubtitleLanguageCode(playback.subtitleLanguage) == requestedLanguage }.orEmpty()
    if (!originalSubtitles && vtt.isBlank() && language.isNotBlank()) {
        val sourceCaptions = playback.sourceCaptionTracks(selection.source.identity.displayName)
            .filter { canonicalSubtitleLanguageCode(it.languageCode) == requestedLanguage }
            .sortedBy { it.hearingImpaired }
        if (sourceCaptions.isNotEmpty()) {
            val repo = SubtitleRepository()
            vtt = resolveDownloadSubtitleVtt(sourceCaptions, language, maxCandidates = 3, perCandidateTimeoutMs = 8_000L) { track ->
                repo.download(track, selection).getOrNull().orEmpty()
            }.orEmpty()
        }
    }
    if (!originalSubtitles && vtt.isBlank() && selection.source.identity == MobilePlaybackProvider.FLIXER && language.isNotBlank()) {
        val originals = FlixerSubtitleRepository.tracks(selection).filter { it.languageCode.equals(language, true) }.sortedBy { it.hearingImpaired }
        val repo = SubtitleRepository()
        vtt = resolveDownloadSubtitleVtt(originals, language, maxCandidates = 3, perCandidateTimeoutMs = 5_000L) { track ->
            repo.download(track, selection).getOrNull().orEmpty()
        }.orEmpty()
    }
    if (!originalSubtitles && vtt.isBlank() && language.isNotBlank()) {
        val repo = SubtitleRepository()
        val tracks = try {
            withTimeout(20_000) { repo.search(selection, language).getOrThrow() }
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            emptyList()
        }
        val candidates = mobileSubtitleCandidates(normalizeMobileSubtitleTracks(tracks), language,
            selection.seasonNumber, selection.episodeNumber, selection.media.title)
        vtt = resolveDownloadSubtitleVtt(candidates, language, maxCandidates = 5, perCandidateTimeoutMs = 12_000L) { track ->
            repo.download(track, selection).getOrNull().orEmpty()
        }.orEmpty()
        if (vtt.isBlank()) {
            val flixerFallback = runCatching {
                FlixerSubtitleRepository.tracks(selection)
                    .filter { canonicalSubtitleLanguageCode(it.languageCode) == requestedLanguage }
                    .sortedBy { it.hearingImpaired }
            }.getOrDefault(emptyList())
            if (flixerFallback.isNotEmpty()) {
                vtt = resolveDownloadSubtitleVtt(flixerFallback, language, maxCandidates = 3, perCandidateTimeoutMs = 5_000L) { track ->
                    repo.download(track, selection).getOrNull().orEmpty()
                }.orEmpty()
            }
        }
        if (vtt.isBlank()) {
            throw IllegalStateException("Subtitles unavailable. Choose another language or None.")
        }
    }
    val chosenAudio = audioIndex?.takeIf { it >= 0 }?.let { idx ->
        audioTracksFor(quality).firstOrNull { it.index == idx }
    }
    val saved = playback.copy(subtitlesVtt = if (language.isBlank()) "" else vtt, subtitleLanguage = language.lowercase(),
        preferEmbeddedSubtitles = originalSubtitles && language.isNotBlank(), offlineDownloadId = playbackProgressKey(selection),
        offlineAutoSubtitles = autoSubtitles, releaseInfoJson = buildDownloadReleaseInfo(selection, playback, quality, audioTracks, audioIndex)?.toJson() ?: playback.releaseInfoJson)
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
    val seed = VideoReleaseInspector.initialFromRequest(selection, playback)
    val media = selection.media
    val title = media.title.ifBlank { playback.title }
    val year = media.year.take(4).toIntOrNull()
    val season = if (media.type == MediaType.TV) selection.seasonNumber else null
    val episode = if (media.type == MediaType.TV) selection.episodeNumber else null
    val res = if (quality.height > 0) VideoReleaseParser.resolutionFromDimensions(0, quality.height) else ""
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

internal suspend fun resolveDownloadSubtitleVtt(
    candidates: List<SubtitleTrack>,
    language: String,
    maxCandidates: Int = 5,
    perCandidateTimeoutMs: Long = 12_000L,
    download: suspend (SubtitleTrack) -> List<SubtitleCue>,
): String? {
    for (candidate in candidates.take(maxCandidates)) {
        val cues = try {
            withTimeoutOrNull(perCandidateTimeoutMs) { download(candidate) }.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        if (cues.isEmpty() || !subtitleLanguageIsPlausible(cues, language)) continue
        return nativeSubtitlesVtt(
            JSONArray().apply {
                cues.forEach { put(JSONArray().put(it.startSeconds).put(it.endSeconds).put(it.text)) }
            }.toString(),
            0.0,
        )
    }
    return null
}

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
