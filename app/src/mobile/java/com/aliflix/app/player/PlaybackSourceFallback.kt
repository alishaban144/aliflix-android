package com.aliflix.app.player

import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import com.aliflix.app.model.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val SINGLE_ROUTE_PROVIDERS: Set<PlaybackProvider> = setOf(
    MobilePlaybackProvider.FLIXER,
    MobilePlaybackProvider.VIXSRC,
    MobilePlaybackProvider.PUNKFLIX,
    MobilePlaybackProvider.MOVY,
    MobilePlaybackProvider.ATLANTIC,
)

internal fun shouldRefreshOnMidPlaybackRecovery(reason: String, failure: Throwable?): Boolean =
    reason in setOf("buffering_stall", "frozen_ready", "premature_ended") ||
        failure?.let { refreshablePlaybackFailure(it, resolvedStream = true) } == true

internal data class MidPlaybackRecoveryDecision(
    val refreshProvider: PlaybackProvider?,
    val addTriedServer: String?,
    val exhaustSingleRouteProvider: Boolean,
    val shouldPrepare: Boolean,
)

internal fun planMidPlaybackRecovery(
    providerCycle: MobileProviderCycleState,
    contentKey: String,
    source: PlaybackProvider,
    currentServer: String,
    reason: String,
    failure: Throwable?,
    recoveryAttemptIndex: Int,
    maxRecoveryAttempts: Int = 8,
): MidPlaybackRecoveryDecision {
    val refreshEligible = shouldRefreshOnMidPlaybackRecovery(reason, failure)
    val useSameProviderRefresh = refreshEligible && providerCycle.consumeSameProviderRefresh(contentKey, source)
    val exhaustSingle = !useSameProviderRefresh && source in SINGLE_ROUTE_PROVIDERS
    if (exhaustSingle) {
        providerCycle.markUnavailable(contentKey, source)
    }
    return MidPlaybackRecoveryDecision(
        refreshProvider = source.takeIf { useSameProviderRefresh },
        addTriedServer = currentServer.takeIf { !useSameProviderRefresh && it.isNotBlank() },
        exhaustSingleRouteProvider = exhaustSingle,
        shouldPrepare = recoveryAttemptIndex < maxRecoveryAttempts,
    )
}

/** Only retry faults that a fresh connection or manifest can change. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun refreshablePlaybackFailure(error: Throwable, resolvedStream: Boolean): Boolean =
    generateSequence(error) { it.cause }.take(8).any { cause ->
        when (cause) {
            is HttpDataSource.InvalidResponseCodeException ->
                cause.responseCode == 408 || cause.responseCode in 500..599 ||
                    resolvedStream && cause.responseCode in setOf(401, 403, 404, 410)
            is PlaybackException -> cause.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                cause.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
            is java.net.UnknownHostException -> resolvedStream
            is TimeoutCancellationException, is java.net.SocketException, is java.net.SocketTimeoutException,
            is java.io.EOFException -> true
            else -> false
        }
    }

internal data class OfficialPlaybackLink(val provider: String, val url: String)

internal fun officialPlaybackLink(selection: PlaybackSelection?): OfficialPlaybackLink? = when (selection?.media?.key) {
    "movie:247620" -> OfficialPlaybackLink("Anthill Films", "https://www.anthillfilms.com/watch/arrival")
    "tv:218184" -> OfficialPlaybackLink("Netflix", "https://www.netflix.com/title/81455844")
    else -> null
}

internal fun PlaybackSelection.expectsAudio(): Boolean =
    media.originalLanguage.lowercase(java.util.Locale.ROOT) !in setOf("", "und", "zxx", "xx")

internal fun filmoStartupLanguage(media: Media): String {
    val orig = canonicalSubtitleLanguageCode(media.originalLanguage).lowercase(java.util.Locale.ROOT)
    return if (orig.length == 2 && orig !in setOf("un", "zx", "xx")) orig else "en"
}

internal fun acceptsAutomaticMovieAudio(selection: PlaybackSelection, request: NativePlaybackRequest): Boolean {
    val orig = normalizedAudioLanguage(selection.media.originalLanguage)
    return when (selection.source.identity) {
        MobilePlaybackProvider.FILMO ->
            canonicalSubtitleLanguageCode(request.sourceAudioLanguage).equals(filmoStartupLanguage(selection.media), true)
        MobilePlaybackProvider.SERIENSTREAM,
        MobilePlaybackProvider.PUNKFLIX,
        MobilePlaybackProvider.VIXSRC -> {
            if (orig.isBlank() || orig == "und" || request.sourceAudioLanguage.isBlank()) true
            else languageMatches(request.sourceAudioLanguage, orig)
        }
        else -> true
    }
}

internal fun NativePlaybackRequest.withMovieStartupAudio(selection: PlaybackSelection): NativePlaybackRequest {
    val lang = if (selection.media.type == MediaType.MOVIE) {
        filmoStartupLanguage(selection.media)
    } else {
        normalizedAudioLanguage(selection.media.originalLanguage)
    }
    return if (lang.isNotBlank() && lang != "und") copy(startupAudioLanguage = lang) else this
}

/** Keep content/progress identity while trying every available provider automatically. */
internal fun playbackSourceFallbacks(selection: PlaybackSelection, preferences: PlaybackPreferences): List<PlaybackSelection> {
    val indian = if (selection.media.isIndianTitle) listOf(MobilePlaybackProvider.HIMOVIES, MobilePlaybackProvider.CINEGO) else emptyList()
    return listOf(selection) + (indian + listOf(
        MobilePlaybackProvider.ANIWORLD,
        MobilePlaybackProvider.SERIENSTREAM,
        MobilePlaybackProvider.FILMO,
        MobilePlaybackProvider.PUNKFLIX,
        MobilePlaybackProvider.VIXSRC,
        MobilePlaybackProvider.FLIXER,
        PlaybackProviderId.MIRURO,
        PlaybackProviderId.MOVIEPIRE,
        PlaybackProviderId.CINEJOY,
        MobilePlaybackProvider.ARROWTV,
        MobilePlaybackProvider.ATLANTIC,
        PlaybackProviderId.RAMOFLIX,
        MobilePlaybackProvider.MOVY,
        MobilePlaybackProvider.HIMOVIES,
        MobilePlaybackProvider.CINEGO,
    ))
        .distinct()
        .filter { it.isAvailableFor(selection.media) && it != selection.source.identity }
        .map { selection.copy(source = preferences.sourceFor(selection.media, it)) }
}

/** Priority controls launch order; an unavailable priority must never serialize fallback. */
internal fun initialPlaybackRace(candidates: List<PlaybackSelection>): List<PlaybackSelection> {
    val anime = candidates.filter { it.source.identity.isAnimeNative }
    val ordered = when {
        candidates.firstOrNull()?.media?.let { it.type == MediaType.TV && it.isJapaneseAnime } == true && anime.isNotEmpty() ->
            anime + candidates.filterNot { it.source.identity.isAnimeNative }
        candidates.firstOrNull()?.media?.isIndianTitle == true -> candidates.sortedBy {
            when (val provider = it.source.identity) {
                MobilePlaybackProvider.PUNKFLIX, MobilePlaybackProvider.VIXSRC,
                MobilePlaybackProvider.FLIXER, PlaybackProviderId.MOVIEPIRE -> 1
                else -> if (provider.isIndianCatalogue) 0 else 2
            }
        }
        candidates.firstOrNull()?.source?.identity == MobilePlaybackProvider.FILMO -> candidates.sortedBy {
            when (it.source.identity) {
                MobilePlaybackProvider.FILMO -> 0
                MobilePlaybackProvider.PUNKFLIX -> 1
                MobilePlaybackProvider.VIXSRC -> 2
                MobilePlaybackProvider.FLIXER -> 3
                PlaybackProviderId.CINEJOY -> 4
                PlaybackProviderId.MOVIEPIRE -> 5
                MobilePlaybackProvider.ARROWTV -> 6
                MobilePlaybackProvider.ATLANTIC -> 7
                MobilePlaybackProvider.HIMOVIES -> 8
                MobilePlaybackProvider.CINEGO -> 9
                PlaybackProviderId.RAMOFLIX -> 10
                MobilePlaybackProvider.MOVY -> 11
                else -> 12
            }
        }
        else -> candidates
    }
    return ProviderHealthTracker.rankCandidates(ordered, NetworkPlaybackProfile.current().tier)
}

internal fun alternativePlaybackSources(
    selection: PlaybackSelection,
    preferences: PlaybackPreferences,
): List<PlaybackSelection> {
    val anime = selection.media.isJapaneseAnime
    val specialist = when {
        anime -> null
        selection.media.type == MediaType.TV -> MobilePlaybackProvider.SERIENSTREAM
        else -> MobilePlaybackProvider.FILMO
    }
    return playbackSourceFallbacks(selection, preferences).drop(1).sortedBy { candidate ->
        val provider = candidate.source.identity
        when {
            selection.media.isIndianTitle && provider.isIndianCatalogue -> 0
            (anime && provider.isAnimeNative) || provider == specialist -> 0
            provider == preferences.effectiveGeneralProvider -> 1
            else -> 2
        }
    }
}

/**
 * Tracks visited and unavailable providers for a single content key (movie or episode) so
 * "Next provider" visits every available provider exactly once before wrapping cleanly in FIFO order.
 */
internal class MobileProviderCycleState {
    private var ownerKey: String? = null
    private val visited = linkedSetOf<PlaybackProvider>()
    private val unavailable = linkedSetOf<PlaybackProvider>()
    private val refreshed = linkedSetOf<PlaybackProvider>()
    private val visitedIdentities = linkedSetOf<String>()
    private val duplicateCdnProviders = linkedSetOf<PlaybackProvider>()

    fun ensureOwner(contentKey: String) {
        if (ownerKey != contentKey) {
            ownerKey = contentKey
            visited.clear()
            unavailable.clear()
            refreshed.clear()
            visitedIdentities.clear()
            duplicateCdnProviders.clear()
        }
    }

    fun markVisitedIdentity(contentKey: String, url: String) {
        ensureOwner(contentKey)
        val identity = PlaybackNavigationPolicy.normalizedStreamIdentity(url)
        if (identity.isNotBlank()) visitedIdentities.add(identity)
    }

    fun isVisitedIdentity(contentKey: String, url: String): Boolean {
        ensureOwner(contentKey)
        val identity = PlaybackNavigationPolicy.normalizedStreamIdentity(url)
        return identity.isNotBlank() && identity in visitedIdentities
    }

    fun markDuplicateCdn(contentKey: String, provider: PlaybackProvider) {
        ensureOwner(contentKey)
        duplicateCdnProviders.add(provider)
    }

    fun resetDuplicateCdnForWrap(contentKey: String, activeUrl: String) {
        ensureOwner(contentKey)
        duplicateCdnProviders.clear()
        visitedIdentities.clear()
        val identity = PlaybackNavigationPolicy.normalizedStreamIdentity(activeUrl)
        if (identity.isNotBlank()) visitedIdentities.add(identity)
    }

    fun consumeSameProviderRefresh(contentKey: String, provider: PlaybackProvider): Boolean {
        ensureOwner(contentKey)
        return refreshed.add(provider)
    }

    fun resetRefreshHistory(contentKey: String) {
        if (ownerKey == contentKey) refreshed.clear()
    }

    fun markVisited(contentKey: String, provider: PlaybackProvider) {
        ensureOwner(contentKey)
        unavailable.remove(provider)
        duplicateCdnProviders.remove(provider)
        // Move to MRU tail so wrap-around always revisits in strict LRU (oldest-visited-first) order.
        visited.remove(provider)
        visited.add(provider)
    }

    fun markUnavailable(contentKey: String, provider: PlaybackProvider) {
        ensureOwner(contentKey)
        unavailable.add(provider)
    }

    fun unvisitedCandidates(
        current: PlaybackSelection,
        preferences: PlaybackPreferences,
        contentKey: String,
    ): List<PlaybackSelection> {
        ensureOwner(contentKey)
        if (current.source.identity !in visited) visited.add(current.source.identity)
        return alternativePlaybackSources(current, preferences)
            .filter {
                it.source.identity !in visited &&
                    it.source.identity !in unavailable &&
                    it.source.identity !in duplicateCdnProviders
            }
    }

    fun revisitCandidates(
        current: PlaybackSelection,
        preferences: PlaybackPreferences,
        contentKey: String,
    ): List<PlaybackSelection> {
        ensureOwner(contentKey)
        if (current.source.identity !in visited) visited.add(current.source.identity)
        val byProvider = alternativePlaybackSources(current, preferences).associateBy { it.source.identity }
        return visited
            .filter { it != current.source.identity && it !in unavailable }
            .mapNotNull { byProvider[it] }
    }

    fun resetUnavailableForRetry(
        current: PlaybackSelection,
        preferences: PlaybackPreferences,
        contentKey: String,
    ): List<PlaybackSelection> {
        ensureOwner(contentKey)
        val previouslyUnavailable = unavailable.toSet()
        unavailable.clear()
        val byProvider = alternativePlaybackSources(current, preferences).associateBy { it.source.identity }
        return previouslyUnavailable
            .filter { it != current.source.identity }
            .mapNotNull { byProvider[it] }
    }

    fun nextCandidates(
        current: PlaybackSelection,
        preferences: PlaybackPreferences,
        contentKey: String,
    ): List<PlaybackSelection> =
        unvisitedCandidates(current, preferences, contentKey)
            .ifEmpty { revisitCandidates(current, preferences, contentKey) }

    fun wrapAround(current: PlaybackSelection, preferences: PlaybackPreferences, contentKey: String): List<PlaybackSelection> =
        revisitCandidates(current, preferences, contentKey)
            .ifEmpty { resetUnavailableForRetry(current, preferences, contentKey) }

    fun visitedSnapshot(): Set<PlaybackProvider> = visited.toSet()
    fun unavailableSnapshot(): Set<PlaybackProvider> = unavailable.toSet()
}

/**
 * Returns unvisited & available alternative providers first; once exhausted, wraps around
 * through previously visited providers in FIFO order (excluding [current]).
 */
internal fun nextAlternativeProviders(
    current: PlaybackSelection,
    preferences: PlaybackPreferences,
    visited: Set<PlaybackProvider>,
    unavailable: Set<PlaybackProvider>,
): List<PlaybackSelection> {
    val all = alternativePlaybackSources(current, preferences)
    val unvisited = all.filter { it.source.identity !in visited && it.source.identity !in unavailable }
    if (unvisited.isNotEmpty()) return unvisited
    // Wrap around through visited providers in FIFO order (excluding current and unavailable).
    val byProvider = all.associateBy { it.source.identity }
    return visited
        .filter { it != current.source.identity && it !in unavailable }
        .mapNotNull { byProvider[it] }
}

private val runtimeHoursMinutes = Regex("""^(\d{1,2})\s*h(?:ours?)?(?:\s*(\d{1,2})\s*m(?:in(?:utes?)?)?)?$""", RegexOption.IGNORE_CASE)
private val runtimeMinutes = Regex("""^(\d{1,3})\s*(?:m(?:in(?:utes?)?)?)?$""", RegexOption.IGNORE_CASE)

internal fun parseRuntimeMinutes(raw: String): Long? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    runtimeHoursMinutes.matchEntire(trimmed)?.let { m ->
        val hours = m.groupValues[1].toLongOrNull() ?: return null
        val mins = m.groupValues[2].toLongOrNull() ?: 0L
        return (hours * 60L + mins).takeIf { it > 0L }
    }
    return runtimeMinutes.matchEntire(trimmed)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0L }
}

internal fun nativeDurationRange(selection: PlaybackSelection): LongRange? {
    val indian = selection.media.isIndianTitle
    val length = if (selection.media.type == MediaType.MOVIE) {
        selection.media.runtime
    } else {
        selection.availableEpisodes.firstOrNull {
            it.seasonNumber == selection.seasonNumber && it.number == selection.episodeNumber
        }?.runtime.orEmpty().ifBlank { selection.media.runtime }
    }
    val minutes = parseRuntimeMinutes(length)
    if (minutes == null || minutes <= 0L) return if (indian) 10_000L..Long.MAX_VALUE else null
    val expected = minutes * 60_000L
    // Alternate cuts vary in length. Reject previews, half-length wrong episodes, and grossly mismatched titles.
    val tolerance = if (indian) maxOf(90_000L, expected * 15 / 100)
        else maxOf(180_000L, expected * 25 / 100)
    return (expected - tolerance).coerceAtLeast(10_000L)..(expected + tolerance)
}

internal fun verifyNativeDuration(durationMs: Long, expected: LongRange?) {
    check(expected == null || durationMs <= 0 || durationMs in expected) {
        "The video length doesn't match the selected title."
    }
}

private val masterResolutionHeightRegex = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
private val observedStreamHeights = java.util.concurrent.ConcurrentHashMap<String, Int>()

internal fun rememberObservedStreamHeight(url: String, height: Int) {
    if (url.isBlank() || height <= 0) return
    val key = PlaybackNavigationPolicy.normalizedStreamIdentity(url).ifBlank { url }
    if (observedStreamHeights.size >= 256 && !observedStreamHeights.containsKey(key)) {
        observedStreamHeights.clear()
    }
    observedStreamHeights[key] = maxOf(observedStreamHeights[key] ?: 0, height)
}

internal fun clearObservedStreamHeights() {
    observedStreamHeights.clear()
}

/** Zero-network resolution estimate from validated tracks, request hints, or cached HLS manifests. */
internal fun cachedStreamHeight(request: NativePlaybackRequest): Int {
    val key = PlaybackNavigationPolicy.normalizedStreamIdentity(request.url).ifBlank { request.url }
    val observed = observedStreamHeights[key] ?: 0
    if (observed > 0) return observed
    if (request.preferredVideoHeight > 0) return request.preferredVideoHeight
    val cached = InMemoryManifestCache.shared.get(request.url) ?: return 0
    val text = cached.bytes.toString(Charsets.UTF_8)
    if (!text.contains("#EXT-X-STREAM-INF", ignoreCase = true)) return 0
    return masterResolutionHeightRegex.findAll(text)
        .mapNotNull { it.groupValues[1].toIntOrNull() }
        .maxOrNull() ?: 0
}

/** Give the chosen catalogue a brief head start, with bounded concurrent alternatives. */
internal suspend fun <T : Any> racePlaybackSources(
    candidates: List<PlaybackSelection>,
    qualityGraceMs: Long = 0L,
    qualityScore: (T) -> Int = { 0 },
    attempt: suspend (PlaybackSelection) -> T,
): T = coroutineScope {
    val config = NetworkPlaybackProfile.current()
    val indianCatalogue = candidates.firstOrNull()?.source?.identity?.isIndianCatalogue == true
    val filmoFirst = candidates.firstOrNull()
        ?.takeIf {
            it.source.identity == MobilePlaybackProvider.FILMO &&
                !ProviderHealthTracker.store.isInCooldown(MobilePlaybackProvider.FILMO)
        }
    // Give the first source one head start. Queued mirrors must not pay that delay
    // again every time a slot opens, especially on a two-slot connection.
    val startBackups = CompletableDeferred<Unit>()
    val stagger = launch {
        delay(if (indianCatalogue) 250L else config.staggerDelayMs)
        startBackups.complete(Unit)
    }
    val filmoPriority = filmoFirst?.let { CompletableDeferred<Unit>() }
    val priorityDeadline = filmoFirst?.let {
        launch {
            delay(if (filmoStartupLanguage(it.media) == "de") 4_500 else 1_200)
            filmoPriority?.complete(Unit)
        }
    }
    try {
        firstSuccessfulWithQualityGrace(candidates.mapIndexed { index, candidate ->
            suspend {
                if (index == 0) {
                    try {
                        attempt(candidate)
                    } catch (error: Exception) {
                        startBackups.complete(Unit)
                        filmoPriority?.complete(Unit)
                        throw error
                    }
                } else {
                    if (filmoPriority == null) startBackups.await()
                    attempt(candidate).also { filmoPriority?.await() }
                }
            }
        }, parallelism = config.maxRaceParallelism, awaitLoserCleanup = false,
            graceWindowMs = qualityGraceMs, qualityScore = qualityScore)
    } finally {
        stagger.cancel()
        priorityDeadline?.cancel()
    }
}
