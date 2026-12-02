package com.aliflix.app.data

import android.util.Log
import com.aliflix.app.BuildConfig
import com.aliflix.app.model.Episode
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.RatingSourceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.system.measureTimeMillis

data class RtHttpResponse(
    val requestedUrl: String,
    val finalUrl: String,
    val statusCode: Int,
    val contentType: String?,
    val body: String,
    val elapsedMs: Long,
)

enum class FailureReason {
    NETWORK, TIMEOUT, HTTP_403, HTTP_429, HTTP_OTHER, BLOCKED_PAGE,
    IDENTITY_MISMATCH, EMPTY_RESPONSE, PARSER_FAILURE, SEARCH_FAILED,
}

sealed interface RottenTomatoesFetchResult {
    data class Verified(val rating: Int, val canonicalUrl: String, val elapsedMs: Long) : RottenTomatoesFetchResult
    data object ConfirmedNotRated : RottenTomatoesFetchResult
    data class Unavailable(
        val reason: FailureReason,
        val statusCode: Int? = null,
        val finalUrl: String? = null,
    ) : RottenTomatoesFetchResult
}

data class RtFetchDiagnostic(
    val requestedUrl: String,
    val statusCode: Int?,
    val finalUrl: String?,
    val networkMs: Long,
    val responseBytes: Int,
    val contentType: String?,
    val pageTitle: String?,
    val canonicalUrl: String?,
    val firstTomatometerMatch: String?,
    val identityVerified: Boolean,
    val ratingParsed: Int?,
    val finalState: RatingSourceState,
    val totalMs: Long,
    val failureReason: FailureReason? = null,
)

fun interface RottenTomatoesTransport {
    suspend fun fetch(url: String): RtHttpResponse
}

internal class AndroidRottenTomatoesTransport : RottenTomatoesTransport {
    override suspend fun fetch(url: String): RtHttpResponse = runInterruptible(Dispatchers.IO) {
        var response: RtHttpResponse? = null
        val elapsed = measureTimeMillis {
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", BROWSER_USER_AGENT)
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            conn.setRequestProperty("Sec-Fetch-Dest", "document")
            conn.setRequestProperty("Sec-Fetch-Mode", "navigate")
            conn.setRequestProperty("Sec-Fetch-Site", "none")
            conn.setRequestProperty("Upgrade-Insecure-Requests", "1")
            try {
                val code = conn.responseCode
                val stream = if (code in 200..399) conn.inputStream else conn.errorStream
                // A byte order mark ahead of the document stops the HTML parser from recognising the
                // page at all, which would silently cost every title its rating.
                val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
                    .orEmpty()
                    .removePrefix(RottenTomatoesClient.BYTE_ORDER_MARK)
                response = RtHttpResponse(url, conn.url.toString(), code, conn.contentType, body, 0)
            } finally {
                conn.disconnect()
            }
        }
        requireNotNull(response).copy(elapsedMs = elapsed)
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 3_500
        const val READ_TIMEOUT_MS = 4_500
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; Pixel 7a) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
    }
}

class RottenTomatoesClient internal constructor(
    private val transport: RottenTomatoesTransport,
    private val diagnosticSink: (RtFetchDiagnostic) -> Unit = { diagnostic ->
        if (BuildConfig.DEBUG) Log.d("AliflixRT", diagnostic.toString())
    },
    /**
     * Discovery is disabled unless a real index is supplied, so a test that injects its own
     * transport can only ever exercise parsing. Production supplies the live index explicitly.
     */
    private val searchIndex: RottenTomatoesSearchIndex = RottenTomatoesSearchIndex.disabled(),
) {
    private val canonicalTvPaths = ConcurrentHashMap<String, String>()

    constructor() : this(AndroidRottenTomatoesTransport(), searchIndex = RottenTomatoesSearchIndex())

    /** Compatibility constructor for HTML parser tests; production never uses the catalogue page loader. */
    constructor(pageLoader: suspend (String) -> String) : this(
        RottenTomatoesTransport { url ->
            val started = System.currentTimeMillis()
            RtHttpResponse(url, url, 200, "text/html", pageLoader(url), System.currentTimeMillis() - started)
        },
        {},
    )

    suspend fun loadRating(item: Media): RottenTomatoesSnapshot = when (val result = loadFetchResult(item)) {
        is RottenTomatoesFetchResult.Verified -> RottenTomatoesSnapshot(result.rating, RatingSourceState.VERIFIED)
        RottenTomatoesFetchResult.ConfirmedNotRated -> RottenTomatoesSnapshot(null, RatingSourceState.NOT_RATED)
        is RottenTomatoesFetchResult.Unavailable -> RottenTomatoesSnapshot(null, RatingSourceState.UNAVAILABLE)
    }

    suspend fun loadEpisodeRatings(
        series: Media,
        episodes: List<Episode>,
    ): Map<Int, RottenTomatoesSnapshot> {
        val requested = episodes
            .filter { series.type == MediaType.TV && it.seasonNumber >= 0 && it.number > 0 }
            .distinctBy(Episode::number)
        if (requested.isEmpty()) return emptyMap()
        val seriesPath = resolveTvSeriesPath(series)
            ?: return requested.associate { episode ->
                episode.number to RottenTomatoesSnapshot(null, RatingSourceState.UNAVAILABLE)
            }

        val results = linkedMapOf<Int, RottenTomatoesSnapshot>()
        for (batch in requested.chunked(MAX_EPISODE_CONCURRENCY)) {
            coroutineScope {
                batch.map { episode ->
                    async {
                        episode.number to loadEpisodeRating(seriesPath, series, episode)
                    }
                }.awaitAll()
            }.forEach { (number, snapshot) -> results[number] = snapshot }
        }
        return results
    }

    suspend fun loadFetchResult(item: Media): RottenTomatoesFetchResult {
        val started = System.currentTimeMillis()
        return try {
            withTimeout(ABSOLUTE_TIMEOUT_MS) { loadWithinDeadline(item, started) }
        } catch (cancelled: TimeoutCancellationException) {
            RottenTomatoesFetchResult.Unavailable(FailureReason.TIMEOUT).also {
                emitFailure(item, started, FailureReason.TIMEOUT)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            RottenTomatoesFetchResult.Unavailable(FailureReason.NETWORK).also {
                emitFailure(item, started, FailureReason.NETWORK)
            }
        }
    }

    private suspend fun loadWithinDeadline(item: Media, started: Long): RottenTomatoesFetchResult {
        val triedPaths = LinkedHashSet<String>()
        val rawIndexHits = searchIndex.resolve(item)
        val rankedHits = rankSearchHits(rawIndexHits, item)

        // 1. Canonical Algolia-first lookup (fast JSON on Algolia CDN, immune to www.rottentomatoes.com
        //    bot blocks/origin timeouts, and resolves vanity slugs + year offsets in a single page fetch).
        if (rankedHits.isNotEmpty()) {
            val top = rankedHits.first()
            val topAuthoritative = isAuthoritativeAlgoliaHit(top, rankedHits, item)
            val topAliases = aliasesForHit(top, item)
            val topAcceptedYears = acceptedYearsForHit(top, item)
            triedPaths += top.hit.path

            val topPageResult = if (topAuthoritative && top.hit.criticsScore != null) {
                withTimeoutOrNull(PAGE_VERIFICATION_TIMEOUT_MS) {
                    evaluatePage(
                        fetchOrUnavailable("$ROTTEN_TOMATOES_URL${top.hit.path}"),
                        item,
                        started,
                        topAliases,
                        topAcceptedYears,
                    )
                } ?: RottenTomatoesFetchResult.Unavailable(
                    FailureReason.TIMEOUT,
                    finalUrl = "$ROTTEN_TOMATOES_URL${top.hit.path}",
                )
            } else {
                evaluatePage(
                    fetchOrUnavailable("$ROTTEN_TOMATOES_URL${top.hit.path}"),
                    item,
                    started,
                    topAliases,
                    topAcceptedYears,
                )
            }

            if (topPageResult is RottenTomatoesFetchResult.Verified ||
                topPageResult == RottenTomatoesFetchResult.ConfirmedNotRated
            ) {
                return topPageResult
            }

            // If www.rottentomatoes.com blocked, timed out, errored, or shifted layout on the
            // exact authoritative canonical hit, fall back to Rotten Tomatoes' own Algolia
            // criticsScore rather than showing N/A.
            if (topAuthoritative && top.hit.criticsScore != null &&
                topPageResult is RottenTomatoesFetchResult.Unavailable &&
                topPageResult.reason != FailureReason.IDENTITY_MISMATCH
            ) {
                return verifiedFromIndex(top.hit, item, started)
            }

            val remainingHits = rankedHits.drop(1)
                .filter { it.hit.path !in triedPaths }
                .take(SEARCH_INDEX_CANDIDATE_LIMIT - 1)
            if (remainingHits.isNotEmpty() &&
                !(topPageResult is RottenTomatoesFetchResult.Unavailable && topPageResult.reason in HARD_BLOCKED_REASONS)
            ) {
                remainingHits.forEach { triedPaths += it.hit.path }
                val fromRemaining = raceDirect(
                    paths = remainingHits.map { it.hit.path },
                    item = item,
                    started = started,
                    aliasesByPath = remainingHits.associate { it.hit.path to aliasesForHit(it, item) },
                    acceptedYearsByPath = remainingHits.associate { it.hit.path to acceptedYearsForHit(it, item) },
                )
                if (fromRemaining is RottenTomatoesFetchResult.Verified ||
                    fromRemaining == RottenTomatoesFetchResult.ConfirmedNotRated
                ) {
                    return fromRemaining
                }
            }

            // Last check across authoritative ranked hits if RT HTML was hard-blocked or timed out.
            rankedHits.firstOrNull { candidate ->
                candidate.hit.criticsScore != null && isAuthoritativeAlgoliaHit(candidate, rankedHits, item)
            }?.let { fallbackHit ->
                if (topPageResult is RottenTomatoesFetchResult.Unavailable &&
                    topPageResult.reason in setOf(
                        FailureReason.HTTP_403,
                        FailureReason.HTTP_429,
                        FailureReason.BLOCKED_PAGE,
                        FailureReason.TIMEOUT,
                        FailureReason.NETWORK,
                    )
                ) {
                    return verifiedFromIndex(fallbackHit.hit, item, started)
                }
            }

            if (topPageResult is RottenTomatoesFetchResult.Unavailable &&
                topPageResult.reason in HARD_BLOCKED_REASONS
            ) {
                return topPageResult
            }
        }

        // 2. Direct guessed slugs (covers unit tests with disabled search index, brand-new titles
        //    not yet indexed in Algolia, or Algolia network outages).
        val directPaths = directPathsFor(item).filterNot { it in triedPaths }
        if (directPaths.isNotEmpty()) {
            val directOutcomes = ConcurrentHashMap<String, FetchOutcome>()
            val direct = raceDirect(directPaths, item, started, capturedOutcomes = directOutcomes)
            if (direct is RottenTomatoesFetchResult.Verified || direct == RottenTomatoesFetchResult.ConfirmedNotRated) {
                return direct
            }
            if (direct is RottenTomatoesFetchResult.Unavailable && direct.reason in HARD_BLOCKED_REASONS) {
                return direct
            }

            // If the canonical bare slug returned HTTP 200 with an exact title match and all
            // year-suffixed direct slugs were 404 (meaning RT has no disambiguated remake page for
            // expectedYear), accept a 1-2 year festival/theatrical release offset cleanly.
            val expectedYear = item.year.take(4).toIntOrNull()
            val barePath = directPaths.firstOrNull()
            if (expectedYear != null &&
                barePath != null &&
                direct is RottenTomatoesFetchResult.Unavailable &&
                direct.reason == FailureReason.IDENTITY_MISMATCH
            ) {
                val bareResponse = (directOutcomes[barePath] as? FetchOutcome.Success)?.response
                val suffixedPaths = directPaths.drop(1)
                val allSuffixedMissing = suffixedPaths.isNotEmpty() && suffixedPaths.all { path ->
                    val resp = (directOutcomes[path] as? FetchOutcome.Success)?.response
                    resp != null && resp.statusCode == 404
                }
                if (bareResponse != null && bareResponse.statusCode in 200..299 && allSuffixedMissing) {
                    val nearbyYears = ((expectedYear - NEARBY_YEAR_TOLERANCE)..(expectedYear + NEARBY_YEAR_TOLERANCE)).toSet()
                    if (isExactTitleMatch(bareResponse.body, item)) {
                        val relaxed = evaluatePage(
                            FetchOutcome.Success(bareResponse),
                            item,
                            started,
                            acceptedYears = nearbyYears,
                        )
                        if (relaxed is RottenTomatoesFetchResult.Verified ||
                            relaxed == RottenTomatoesFetchResult.ConfirmedNotRated
                        ) {
                            return relaxed
                        }
                    }
                }
            }
        }

        // 3. Guarded HTML search fallback (only fetches candidates whose slug/context actually
        //    resembles the requested title, never unrelated homepage promotional links).
        val query = URLEncoder.encode(item.title, StandardCharsets.UTF_8.toString())
        val searchResponse = fetchOrUnavailable("$ROTTEN_TOMATOES_URL/search?search=$query")
        if (searchResponse is FetchOutcome.Failure) return searchResponse.result.copyReason(FailureReason.SEARCH_FAILED)
        val response = (searchResponse as FetchOutcome.Success).response
        if (isBlockedPage(response.body)) return unavailable(response, FailureReason.BLOCKED_PAGE, item, started)
        val candidatePaths = parseCandidatePaths(response.body, item)
            .filterNot { it in triedPaths }
            .filter { path -> pathMatchesTitleForFallback(path, item) }
        val bestPath = candidatePaths.firstOrNull()
            ?: return unavailable(response, FailureReason.SEARCH_FAILED, item, started)
        val searchCandidatesToTry = candidatePaths.take(2)
        val searchDirect = raceDirect(searchCandidatesToTry, item, started)
        if (searchDirect is RottenTomatoesFetchResult.Verified || searchDirect == RottenTomatoesFetchResult.ConfirmedNotRated) {
            return searchDirect
        }
        return evaluatePage(fetchOrUnavailable("$ROTTEN_TOMATOES_URL$bestPath"), item, started)
    }

    private fun verifiedFromIndex(
        hit: RottenTomatoesSearchHit,
        item: Media,
        started: Long,
    ): RottenTomatoesFetchResult.Verified {
        val canonicalUrl = "$ROTTEN_TOMATOES_URL${hit.path}"
        val elapsed = System.currentTimeMillis() - started
        val rating = requireNotNull(hit.criticsScore)
        diagnosticSink(
            RtFetchDiagnostic(
                requestedUrl = canonicalUrl,
                statusCode = 200,
                finalUrl = canonicalUrl,
                networkMs = elapsed,
                responseBytes = 0,
                contentType = "application/json; source=algolia-fallback",
                pageTitle = hit.title.takeIf(String::isNotBlank),
                canonicalUrl = canonicalUrl,
                firstTomatometerMatch = "$rating% (index)",
                identityVerified = true,
                ratingParsed = rating,
                finalState = RatingSourceState.VERIFIED,
                totalMs = elapsed,
                failureReason = null,
            ),
        )
        return RottenTomatoesFetchResult.Verified(rating, canonicalUrl, elapsed)
    }

    internal data class RankedSearchHit(
        val hit: RottenTomatoesSearchHit,
        val titleScore: Int,
        val yearDiff: Int?,
        val peopleOverlap: Int,
    )

    internal fun rankSearchHits(
        hits: List<RottenTomatoesSearchHit>,
        item: Media,
    ): List<RankedSearchHit> {
        if (hits.isEmpty()) return emptyList()
        val expectedYear = item.year.take(4).toIntOrNull()
        val wantedNames = wantedNamesFor(item)
        val itemPeople = (item.cast + item.creators.map { it.name })
            .map(::normalizeText)
            .filter(String::isNotBlank)
            .toSet()

        val scored = hits.mapNotNull { hit ->
            if (hit.type != item.type) return@mapNotNull null
            val candidateNames = buildList {
                if (hit.title.isNotBlank()) add(hit.title)
                addAll(hit.aliases)
            }
            val titleScore = bestTitleMatchScore(wantedNames, candidateNames)
            val slugYear = slugYear(hit.path)
            val candidateYears = listOfNotNull(hit.year, slugYear)
            val yearDiff = if (expectedYear == null) {
                null
            } else {
                candidateYears.minOfOrNull { abs(it - expectedYear) }
            }
            val peopleOverlap = if (itemPeople.isEmpty() || hit.castCrew.isEmpty()) {
                0
            } else {
                hit.castCrew.map(::normalizeText).count { it in itemPeople }
            }

            val accepted = when {
                expectedYear == null -> titleScore >= 65 || peopleOverlap >= 2
                // Exact year match: accept strong title matches AND translated-title index hits
                // (e.g., Detective Conan -> Case Closed 1996); translated hits are still verified
                // against the HTML page and never used for HTML-less Algolia fallback.
                yearDiff == 0 -> true
                // Off by 1-2 years (festival vs theatrical vs local premiere, e.g., On the Silver
                // Globe 1989 vs 1987, Perfect Blue 1997 vs 1999, The Office UK 2001 vs 2002).
                yearDiff != null && yearDiff in 1..NEARBY_YEAR_TOLERANCE ->
                    titleScore >= 90 || (titleScore >= 65 && peopleOverlap >= 1)
                // Larger theatrical delay (3-5 years) requires exact title + strong cast/crew match.
                yearDiff != null && yearDiff in 3..5 ->
                    titleScore >= 95 && peopleOverlap >= 2
                // Undated index record: only accept if title is an exact/strong match (HTML page
                // must still verify expectedYear).
                yearDiff == null -> titleScore >= 90
                else -> false
            }
            if (!accepted) return@mapNotNull null
            RankedSearchHit(hit, titleScore, yearDiff, peopleOverlap)
        }

        val hasExactYearStrongTitle = scored.any { it.yearDiff == 0 && it.titleScore >= 90 }
        return scored.filter { candidate ->
            // When an exact-year strong-title match exists, drop off-year candidates so a remake
            // or adjacent-year homonym can never overtake the exact film.
            if (hasExactYearStrongTitle && candidate.yearDiff != null && candidate.yearDiff > 0) {
                false
            } else {
                true
            }
        }.sortedWith(
            compareBy<RankedSearchHit>(
                {
                    when {
                        it.titleScore >= 95 -> 0
                        it.titleScore >= 85 -> 1
                        it.titleScore >= 65 -> 2
                        else -> 3
                    }
                },
                { it.yearDiff ?: 50 },
                { -it.peopleOverlap },
                { -it.titleScore },
                { if (it.hit.criticsScore != null) 0 else 1 },
                { -it.hit.popularity },
            ),
        )
    }

    private fun isAuthoritativeAlgoliaHit(
        candidate: RankedSearchHit,
        ranked: List<RankedSearchHit>,
        item: Media,
    ): Boolean {
        if (candidate.hit.type != item.type) return false
        if (candidate.titleScore < 85 && candidate.peopleOverlap == 0) return false
        val expectedYear = item.year.take(4).toIntOrNull()
        if (expectedYear == null) {
            val peers = ranked.filter { it.titleScore >= 95 }
            return candidate.titleScore >= 95 && peers.mapNotNull { it.hit.criticsScore }.distinct().size <= 1
        }
        return when {
            candidate.yearDiff == 0 -> true
            candidate.yearDiff != null && candidate.yearDiff in 1..NEARBY_YEAR_TOLERANCE -> {
                val hasCloserPeer = ranked.any { other ->
                    other.hit.path != candidate.hit.path &&
                        other.titleScore >= 90 &&
                        other.yearDiff != null &&
                        other.yearDiff < candidate.yearDiff
                }
                !hasCloserPeer && (candidate.titleScore >= 95 || candidate.peopleOverlap >= 1)
            }
            candidate.yearDiff != null && candidate.yearDiff in 3..5 ->
                candidate.titleScore >= 95 && candidate.peopleOverlap >= 2
            else -> false
        }
    }

    private fun aliasesForHit(candidate: RankedSearchHit, item: Media): List<String> = buildList {
        if (candidate.hit.title.isNotBlank()) add(candidate.hit.title)
        addAll(candidate.hit.aliases)
        // Only treat the requested title as an alias for the page when this hit is an exact-year
        // catalogue answer (e.g., Detective Conan -> Case Closed 1996) or already matches the title.
        if (candidate.yearDiff == 0 || candidate.titleScore >= 65) {
            add(item.title)
            if (item.originalTitle.isNotBlank()) add(item.originalTitle)
        }
    }.distinct()

    private fun acceptedYearsForHit(candidate: RankedSearchHit, item: Media): Set<Int> {
        val expectedYear = item.year.take(4).toIntOrNull() ?: return emptySet()
        return buildSet {
            add(expectedYear)
            candidate.hit.year?.let(::add)
            slugYear(candidate.hit.path)?.let(::add)
        }
    }

    private fun directPathsFor(item: Media): List<String> {
        val slug = rottenTomatoesSlug(item.title)
        val prefix = if (item.type == MediaType.MOVIE) "/m/" else "/tv/"
        val year = item.year.take(4).takeIf { it.matches(Regex("\\d{4}")) }
        val yearInt = year?.toIntOrNull()
        return buildList {
            add("$prefix$slug")
            year?.let { add("$prefix${slug}_$it") }
            yearInt?.let {
                add("$prefix${slug}_${it - 1}")
                add("$prefix${slug}_${it + 1}")
            }
        }.distinct().take(4)
    }

    private suspend fun resolveTvSeriesPath(series: Media): String? {
        canonicalTvPaths[series.key]?.let { return it }
        val resolved = withTimeoutOrNull(SERIES_PATH_TIMEOUT_MS) {
            val rankedHits = rankSearchHits(searchIndex.resolve(series), series)
                .take(SEARCH_INDEX_CANDIDATE_LIMIT)
            val tried = LinkedHashSet<String>()

            for (candidate in rankedHits) {
                val path = candidate.hit.path
                tried += path
                when (val outcome = fetchOrUnavailable("$ROTTEN_TOMATOES_URL$path")) {
                    is FetchOutcome.Failure -> if (outcome.result.reason in setOf(
                            FailureReason.HTTP_403,
                            FailureReason.HTTP_429,
                            FailureReason.BLOCKED_PAGE,
                        )
                    ) return@withTimeoutOrNull null
                    is FetchOutcome.Success -> {
                        verifiedSeriesPath(
                            outcome.response,
                            series,
                            aliasesForHit(candidate, series),
                            acceptedYearsForHit(candidate, series),
                        )?.let { return@withTimeoutOrNull it }
                    }
                }
            }

            val slug = rottenTomatoesSlug(series.title)
            val year = series.year.take(4).takeIf { it.matches(Regex("\\d{4}")) }
            val yearInt = year?.toIntOrNull()
            val directPaths = buildList {
                add("/tv/$slug")
                year?.let { add("/tv/${slug}_$it") }
                yearInt?.let {
                    add("/tv/${slug}_${it - 1}")
                    add("/tv/${slug}_${it + 1}")
                }
            }.distinct().filterNot { it in tried }

            for (path in directPaths) {
                when (val outcome = fetchOrUnavailable("$ROTTEN_TOMATOES_URL$path")) {
                    is FetchOutcome.Failure -> if (outcome.result.reason in setOf(
                            FailureReason.HTTP_403,
                            FailureReason.HTTP_429,
                            FailureReason.BLOCKED_PAGE,
                        )
                    ) return@withTimeoutOrNull null
                    is FetchOutcome.Success -> {
                        verifiedSeriesPath(outcome.response, series)?.let {
                            return@withTimeoutOrNull it
                        }
                    }
                }
            }

            val query = URLEncoder.encode(series.title, StandardCharsets.UTF_8.toString())
            val search = fetchOrUnavailable("$ROTTEN_TOMATOES_URL/search?search=$query")
            if (search !is FetchOutcome.Success || isBlockedPage(search.response.body)) {
                return@withTimeoutOrNull null
            }
            for (path in parseCandidatePaths(search.response.body, series)
                .mapNotNull(::rootTvPath)
                .distinct()
                .filterNot { it in tried }
                .filter { pathMatchesTitleForFallback(it, series) }
                .take(2)
            ) {
                val outcome = fetchOrUnavailable("$ROTTEN_TOMATOES_URL$path")
                if (outcome is FetchOutcome.Success) {
                    verifiedSeriesPath(outcome.response, series)?.let {
                        return@withTimeoutOrNull it
                    }
                }
            }
            null
        }
        if (resolved != null) canonicalTvPaths[series.key] = resolved
        return resolved
    }

    private fun verifiedSeriesPath(
        response: RtHttpResponse,
        series: Media,
        aliases: List<String> = emptyList(),
        acceptedYears: Set<Int> = emptySet(),
    ): String? {
        if (response.statusCode !in 200..299 || response.body.isBlank() || isBlockedPage(response.body)) {
            return null
        }
        if (!isIdentityVerified(response.body, series, aliases, acceptedYears)) return null
        val document = Jsoup.parse(response.body, response.finalUrl)
        val canonical = document.selectFirst("link[rel=canonical]")
            ?.absUrl("href")
            .orEmpty()
            .ifBlank { response.finalUrl }
        return rootTvPath(canonical)
    }

    private fun rootTvPath(raw: String): String? {
        val path = runCatching {
            if (raw.startsWith("http://") || raw.startsWith("https://")) {
                URI(raw).path
            } else {
                raw.substringBefore('?').substringBefore('#')
            }
        }.getOrNull()?.trimEnd('/') ?: return null
        return path.takeIf { it.matches(Regex("^/tv/[A-Za-z0-9_.-]+$")) }
    }

    private suspend fun loadEpisodeRating(
        seriesPath: String,
        series: Media,
        episode: Episode,
    ): RottenTomatoesSnapshot {
        val season = episode.seasonNumber.toString().padStart(2, '0')
        val number = episode.number.toString().padStart(2, '0')
        val url = "$ROTTEN_TOMATOES_URL$seriesPath/s$season/e$number"
        val started = System.currentTimeMillis()
        return try {
            withTimeout(ABSOLUTE_TIMEOUT_MS) {
                evaluateEpisodePage(fetchOrUnavailable(url), series, episode, started)
            }
        } catch (cancelled: TimeoutCancellationException) {
            emitFailure(series, started, FailureReason.TIMEOUT, url = url)
            RottenTomatoesSnapshot(null, RatingSourceState.UNAVAILABLE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            emitFailure(series, started, FailureReason.NETWORK, url = url)
            RottenTomatoesSnapshot(null, RatingSourceState.UNAVAILABLE)
        }
    }

    private fun evaluateEpisodePage(
        outcome: FetchOutcome,
        series: Media,
        episode: Episode,
        started: Long,
    ): RottenTomatoesSnapshot {
        if (outcome is FetchOutcome.Failure) {
            emitFailure(
                series,
                started,
                outcome.result.reason,
                outcome.result.statusCode,
                outcome.result.finalUrl,
            )
            return RottenTomatoesSnapshot(null, RatingSourceState.UNAVAILABLE)
        }
        val response = (outcome as FetchOutcome.Success).response
        val reason = when {
            response.statusCode == 403 -> FailureReason.HTTP_403
            response.statusCode == 429 -> FailureReason.HTTP_429
            response.statusCode !in 200..299 -> FailureReason.HTTP_OTHER
            response.body.isBlank() -> FailureReason.EMPTY_RESPONSE
            isBlockedPage(response.body) -> FailureReason.BLOCKED_PAGE
            !isEpisodeIdentityVerified(response.body, response.finalUrl, series, episode) ->
                FailureReason.IDENTITY_MISMATCH
            else -> null
        }
        if (reason != null) {
            emitDiagnostic(
                response,
                series,
                System.currentTimeMillis() - started,
                RatingSourceState.UNAVAILABLE,
                null,
                reason,
            )
            return RottenTomatoesSnapshot(null, RatingSourceState.UNAVAILABLE)
        }

        val rating = parseRating(response.body)
        val state = when {
            rating != null -> RatingSourceState.VERIFIED
            hasConfirmedNoCriticRating(response.body) -> RatingSourceState.NOT_RATED
            else -> RatingSourceState.UNAVAILABLE
        }
        val failure = if (state == RatingSourceState.UNAVAILABLE) FailureReason.PARSER_FAILURE else null
        emitDiagnostic(
            response,
            series,
            System.currentTimeMillis() - started,
            state,
            rating,
            failure,
        )
        return RottenTomatoesSnapshot(rating, state)
    }

    internal fun isEpisodeIdentityVerified(
        html: String,
        finalUrl: String,
        series: Media,
        episode: Episode,
    ): Boolean {
        if (html.isBlank()) return false
        val document = Jsoup.parse(html, finalUrl)
        val canonical = document.selectFirst("link[rel=canonical]")
            ?.absUrl("href")
            .orEmpty()
            .ifBlank { finalUrl }
        val canonicalPath = runCatching { URI(canonical).path }.getOrNull().orEmpty().trimEnd('/')
        val expectedSuffix = "/s${episode.seasonNumber.toString().padStart(2, '0')}" +
            "/e${episode.number.toString().padStart(2, '0')}"
        if (!canonicalPath.endsWith(expectedSuffix)) return false

        var jsonIdentityMatches = false
        document.select("script[type=application/ld+json]").forEach { script ->
            val json = runCatching { JSONObject(script.data()) }.getOrNull()
                ?: return@forEach
            if (!json.optString("@type").equals("TVEpisode", ignoreCase = true)) {
                return@forEach
            }
            val returnedNumber = json.opt("episodeNumber")?.toString()?.toIntOrNull()
            val returnedSeries = json.optJSONObject("partOfSeries")
                ?.optString("name")
                .orEmpty()
            val returnedTitle = json.optString("name")
            val seriesMatches = titleIdentityScore(
                normalizeText(series.title),
                normalizeText(returnedSeries),
            ) >= 65
            val episodeMatches = episode.title.equals("Episode ${episode.number}", ignoreCase = true) ||
                titleIdentityScore(
                    normalizedEpisodeRatingTitle(episode.title),
                    normalizedEpisodeRatingTitle(returnedTitle),
                ) >= 55
            // Current RT episode JSON-LD can omit episodeNumber and the part
            // suffix. The exact canonical S/E path plus primary series/season
            // identity still distinguishes adjacent parts without guessing.
            val exactEpisodePath = canonicalPath == runCatching { URI(finalUrl).path.trimEnd('/') }.getOrNull()
            val returnedSeason = json.optJSONObject("partOfSeason")?.optString("seasonNumber")?.toIntOrNull()
            val mobilePrimaryMatch = returnedNumber == null && exactEpisodePath &&
                returnedSeason == episode.seasonNumber &&
                normalizedEpisodeRatingTitle(returnedTitle) == episodeRatingTitleBase(episode.title)
            if (seriesMatches && ((returnedNumber == episode.number && episodeMatches) || mobilePrimaryMatch)) {
                jsonIdentityMatches = true
            }
        }
        if (jsonIdentityMatches) return true

        val pageTitle = normalizeText(document.title())
        return pageTitle.contains(normalizeText(series.title)) &&
            (
                episode.title.equals("Episode ${episode.number}", ignoreCase = true) ||
                    (normalizedEpisodeRatingTitle(document.title()).contains(episodeRatingTitleBase(episode.title)))
                )
    }

    internal fun hasConfirmedNoCriticRating(html: String): Boolean {
        if (html.isBlank()) return false
        val document = Jsoup.parse(html, ROTTEN_TOMATOES_URL)
        reviewScoreBlocks(document).forEach { json ->
            sequenceOf("criticsScore", "criticsAll", "criticsTop").forEach { key ->
                val critics = json.optJSONObject(key) ?: return@forEach
                val score = critics.optScorePercent("score") ?: critics.optScorePercent("scorePercent")
                val ratingCount = critics.optIntValue("ratingCount")
                val reviewCount = critics.optIntValue("reviewCount")
                // Rotten Tomatoes requires at least 5 critic reviews before publishing a Tomatometer
                // score, so a structured critics block with no score and 0..4 reviews is genuinely
                // unrated rather than a parser failure.
                if (score == null && ((ratingCount != null && ratingCount in 0..4) || (reviewCount != null && reviewCount in 0..4))) {
                    return true
                }
            }
        }
        return Regex("Tomatometer\\s+[0-4]\\s+Reviews?", RegexOption.IGNORE_CASE)
            .containsMatchIn(document.text())
    }

    /**
     * Every embedded reviews payload on the page.
     *
     * The critic score is published in a JSON island the site marks up as either `application/json`
     * or `text/javascript`, so both script types have to be read.
     */
    private fun reviewScoreBlocks(document: Document): List<JSONObject> =
        sequenceOf(
            document.select("script[type=application/json]"),
            document.select("script[type=text/javascript]"),
        ).flatten()
            .mapNotNull { script -> runCatching { JSONObject(script.data()) }.getOrNull() }
            .toList()

    private fun JSONObject.optIntValue(key: String): Int? =
        opt(key)?.let { (it as? Number)?.toInt() ?: it.toString().trim().toIntOrNull() }

    private fun JSONObject.optScorePercent(key: String): Int? =
        opt(key)?.let { value ->
            when (value) {
                is Number -> value.toInt()
                else -> value.toString().trim().removeSuffix("%").trim().toIntOrNull()
            }
        }?.takeIf { it in 0..100 }

    private suspend fun raceDirect(
        paths: List<String>,
        item: Media,
        started: Long,
        aliasesByPath: Map<String, List<String>> = emptyMap(),
        acceptedYearsByPath: Map<String, Set<Int>> = emptyMap(),
        capturedOutcomes: MutableMap<String, FetchOutcome>? = null,
    ): RottenTomatoesFetchResult = coroutineScope {
        val jobs = paths.map { path ->
            async {
                val outcome = fetchOrUnavailable("$ROTTEN_TOMATOES_URL$path")
                capturedOutcomes?.put(path, outcome)
                evaluatePage(
                    outcome,
                    item,
                    started,
                    aliasesByPath[path].orEmpty(),
                    acceptedYearsByPath[path].orEmpty(),
                )
            }
        }
        val remaining = jobs.toMutableList()
        var bestFailure: RottenTomatoesFetchResult.Unavailable? = null
        var confirmedNotRated = false
        while (remaining.isNotEmpty()) {
            val (job, result) = select {
                remaining.forEach { candidate -> candidate.onAwait { candidate to it } }
            }
            remaining.remove(job)
            when (result) {
                is RottenTomatoesFetchResult.Verified -> {
                    remaining.forEach { it.cancel() }
                    return@coroutineScope result
                }
                RottenTomatoesFetchResult.ConfirmedNotRated -> confirmedNotRated = true
                is RottenTomatoesFetchResult.Unavailable -> {
                    val currentFailure = bestFailure
                    if (currentFailure == null || failurePriority(result.reason) > failurePriority(currentFailure.reason)) {
                        bestFailure = result
                    }
                }
            }
        }
        if (confirmedNotRated) RottenTomatoesFetchResult.ConfirmedNotRated
        else bestFailure ?: RottenTomatoesFetchResult.Unavailable(FailureReason.EMPTY_RESPONSE)
    }

    private suspend fun fetchOrUnavailable(url: String): FetchOutcome = try {
        FetchOutcome.Success(transport.fetch(url))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: java.net.SocketTimeoutException) {
        FetchOutcome.Failure(RottenTomatoesFetchResult.Unavailable(FailureReason.TIMEOUT, finalUrl = url))
    } catch (_: Throwable) {
        FetchOutcome.Failure(RottenTomatoesFetchResult.Unavailable(FailureReason.NETWORK, finalUrl = url))
    }

    private fun evaluatePage(
        outcome: FetchOutcome,
        item: Media,
        started: Long,
        aliases: List<String> = emptyList(),
        acceptedYears: Set<Int> = emptySet(),
    ): RottenTomatoesFetchResult {
        if (outcome is FetchOutcome.Failure) {
            emitFailure(item, started, outcome.result.reason, outcome.result.statusCode, outcome.result.finalUrl)
            return outcome.result
        }
        val response = (outcome as FetchOutcome.Success).response
        val reason = when {
            response.statusCode == 403 -> FailureReason.HTTP_403
            response.statusCode == 429 -> FailureReason.HTTP_429
            response.statusCode !in 200..299 -> FailureReason.HTTP_OTHER
            response.body.isBlank() -> FailureReason.EMPTY_RESPONSE
            isBlockedPage(response.body) -> FailureReason.BLOCKED_PAGE
            !isIdentityVerified(response.body, item, aliases, acceptedYears) -> FailureReason.IDENTITY_MISMATCH
            else -> null
        }
        if (reason != null) return unavailable(response, reason, item, started)

        val rating = parseRating(response.body)
        val document = Jsoup.parse(response.body, response.finalUrl)
        // A page that positively states it has no critic reviews is answered as "not rated" rather
        // than as a failure. The identity is already confirmed here, so the honest answer is the one
        // the site itself publishes.
        val confirmedUnrated = rating == null && hasConfirmedNoCriticRating(response.body)
        if (rating == null && !confirmedUnrated && document.text().contains("Tomatometer", ignoreCase = true)) {
            return unavailable(response, FailureReason.PARSER_FAILURE, item, started)
        }
        val canonical = document.selectFirst("link[rel=canonical]")?.absUrl("href").orEmpty().ifBlank { response.finalUrl }
        val total = System.currentTimeMillis() - started
        val state = if (rating != null) RatingSourceState.VERIFIED else RatingSourceState.NOT_RATED
        emitDiagnostic(response, item, total, state, rating, null, aliases, acceptedYears)
        return rating?.let { RottenTomatoesFetchResult.Verified(it, canonical, total) }
            ?: RottenTomatoesFetchResult.ConfirmedNotRated
    }

    private fun unavailable(
        response: RtHttpResponse,
        reason: FailureReason,
        item: Media,
        started: Long,
    ): RottenTomatoesFetchResult.Unavailable {
        emitDiagnostic(response, item, System.currentTimeMillis() - started, RatingSourceState.UNAVAILABLE, null, reason)
        return RottenTomatoesFetchResult.Unavailable(reason, response.statusCode, response.finalUrl)
    }

    private fun emitFailure(item: Media, started: Long, reason: FailureReason, status: Int? = null, url: String? = null) {
        diagnosticSink(
            RtFetchDiagnostic(
                url ?: item.title,
                status,
                url,
                0,
                0,
                null,
                null,
                null,
                null,
                false,
                null,
                RatingSourceState.UNAVAILABLE,
                System.currentTimeMillis() - started,
                reason,
            ),
        )
    }

    private fun emitDiagnostic(
        response: RtHttpResponse,
        item: Media,
        total: Long,
        state: RatingSourceState,
        rating: Int?,
        reason: FailureReason?,
        aliases: List<String> = emptyList(),
        acceptedYears: Set<Int> = emptySet(),
    ) {
        val doc = Jsoup.parse(response.body, response.finalUrl)
        diagnosticSink(
            RtFetchDiagnostic(
                response.requestedUrl,
                response.statusCode,
                response.finalUrl,
                response.elapsedMs,
                response.body.toByteArray(StandardCharsets.UTF_8).size,
                response.contentType,
                doc.title().takeIf(String::isNotBlank),
                doc.selectFirst("link[rel=canonical]")?.absUrl("href")?.takeIf(String::isNotBlank),
                visibleTomatometerPattern.find(doc.text())?.value,
                isIdentityVerified(response.body, item, aliases, acceptedYears),
                rating,
                state,
                total,
                reason,
            ),
        )
    }

    internal fun isIdentityVerified(
        html: String,
        item: Media,
        aliases: List<String> = emptyList(),
        acceptedYears: Set<Int> = emptySet(),
    ): Boolean {
        if (html.isBlank()) return false
        val expectedPrefix = if (item.type == MediaType.MOVIE) "/m/" else "/tv/"
        val doc = Jsoup.parse(html, ROTTEN_TOMATOES_URL)
        val canonical = doc.selectFirst("link[rel=canonical]")?.attr("href").orEmpty()
        if (canonical.isNotBlank() && !canonical.contains(expectedPrefix)) return false
        val rawTitle = extractPageTitle(doc)
        val wantedNames = wantedNamesFor(item)
        val candidateNames = buildList {
            if (rawTitle.isNotBlank()) add(rawTitle)
            addAll(aliases)
        }
        val titleMatches = bestTitleMatchScore(wantedNames, candidateNames) >= 65
        if (!titleMatches) return false
        val expectedYear = item.year.take(4).toIntOrNull()
        if (expectedYear != null) {
            // A page must state a year and it must match the requested year (or a year explicitly
            // corroborated by Rotten Tomatoes' own Algolia catalogue entry). An undated page stays
            // unverified so a remake can never be accepted on title alone.
            val known = releaseYears(html, doc, canonical)
            val allowedYears = if (acceptedYears.isNotEmpty()) acceptedYears else setOf(expectedYear)
            if (known.none { it in allowedYears }) return false
        }
        return true
    }

    private fun isExactTitleMatch(html: String, item: Media): Boolean {
        if (html.isBlank()) return false
        val doc = Jsoup.parse(html, ROTTEN_TOMATOES_URL)
        val rawTitle = extractPageTitle(doc)
        if (rawTitle.isBlank()) return false
        return bestTitleMatchScore(wantedNamesFor(item), listOf(rawTitle)) >= 95
    }

    private fun extractPageTitle(doc: Document): String = doc.title()
        .substringBefore(" | Rotten Tomatoes")
        .substringBefore(" - Rotten Tomatoes")
        .substringBefore(" - Movie Reviews")
        .replace(Regex("\\(\\d{4}\\)"), "")
        .trim()

    /**
     * Every release year the page states.
     *
     * `dateCreated` is deliberately excluded unless the page states no other year. Rotten Tomatoes
     * sets it to the most recent release event (e.g., Avatar's 2022 4K re-release). Real signals
     * include `releaseYear`, structured start dates, the year shown in the title, `media-hero`
     * metadata props (including TV ranges like `"2005 - 2007"` and `"1999 - Present"`), and the
     * canonical slug year.
     */
    private fun releaseYears(html: String, doc: Document, canonical: String): Set<Int> {
        val years = LinkedHashSet<Int>()
        fun add(candidate: Int?) {
            candidate?.takeIf { it in 1888..2100 }?.let(years::add)
        }
        // The release year is published inside a JSON island, so it is read from the markup itself:
        // rendered text never contains script contents.
        RELEASE_YEAR_PATTERN.findAll(html).forEach { match ->
            add(match.groupValues.getOrNull(1)?.toIntOrNull())
        }
        doc.select("script[type=application/ld+json]").forEach { script ->
            val json = runCatching { JSONObject(script.data()) }.getOrNull() ?: return@forEach
            add(json.optString("datePublished").take(4).toIntOrNull())
            add(json.optString("startDate").take(4).toIntOrNull())
            add(json.optJSONObject("partOfSeries")?.optString("startDate")?.take(4)?.toIntOrNull())
        }
        add(yearInTitlePattern.find(doc.title())?.groupValues?.getOrNull(1)?.toIntOrNull())
        doc.selectFirst("[slot=releaseYear], [data-qa=release-year]")?.text()?.let { text ->
            METADATA_YEAR_PATTERN.find(text.trim())?.groupValues?.getOrNull(1)?.toIntOrNull()?.let(::add)
        }
        // Current title headers publish movie years as "1987" and TV years as "2005 - 2007" or
        // "1999 - Present". Extract both bounds of a TV range when present.
        doc.select("media-hero [slot=metadata-prop]").forEach { prop ->
            METADATA_YEAR_PATTERN.matchEntire(prop.text().trim())?.let { match ->
                add(match.groupValues.getOrNull(1)?.toIntOrNull())
                add(match.groupValues.getOrNull(2)?.toIntOrNull())
            }
        }
        SLUG_YEAR_PATTERN.findAll(canonical.ifBlank { doc.location() }).forEach { match ->
            add(match.groupValues.getOrNull(1)?.toIntOrNull())
        }
        if (years.isEmpty()) {
            CAG_RELEASE_YEAR_PATTERN.findAll(html).forEach { match ->
                add(match.groupValues.getOrNull(1)?.toIntOrNull())
            }
        }
        // `dateCreated` is only ever a last resort, and only for a page that states no other year.
        // It tracks the most recent release event, so trusting it ahead of a real release year made
        // Avatar (2009) fail against its own 4K re-release page, which is dated 2022-09-23.
        if (years.isEmpty()) {
            doc.select("script[type=application/ld+json]").forEach { script ->
                val json = runCatching { JSONObject(script.data()) }.getOrNull() ?: return@forEach
                add(json.optString("dateCreated").take(4).toIntOrNull())
            }
        }
        return years
    }

    internal fun parseRating(html: String): Int? {
        if (html.isBlank()) return null
        val document = Jsoup.parse(html, ROTTEN_TOMATOES_URL)
        document.select("script[type=application/ld+json]").forEach { script ->
            val rating = runCatching {
                val json = JSONObject(script.data())
                val agg = json.optJSONObject("aggregateRating")
                val aggScore = if (agg != null && !isAudienceAggregateRating(agg)) {
                    val ratingVal = agg.opt("ratingValue")
                    when (ratingVal) {
                        is Number -> ratingVal.toInt()
                        is String -> ratingVal.trim().removeSuffix("%").toIntOrNull()
                        else -> null
                    }
                } else {
                    null
                }
                aggScore?.takeIf { it in 0..100 }
                    ?: json.optInt("tomatometerScore", -1).takeIf { it in 0..100 }
            }.getOrNull()
            if (rating != null) return rating
        }
        val board = document.selectFirst("score-board")
        sequenceOf(
            board?.attr("tomatometerscore"), board?.attr("tomatometerScore"),
            document.selectFirst("media-scorecard rt-text[slot=criticsScore], rt-text[slot=criticsScore]")?.text(),
            document.selectFirst("[data-qa=tomatometer], [data-qa=score-panel-critics-score], [data-qa=critics-score]")?.text(),
        ).filterNotNull().mapNotNull { scoreText.find(it)?.value?.toIntOrNull() }.firstOrNull { it in 0..100 }?.let { return it }
        // The reviews payload separates critic and audience scores cleanly and currently uses
        // `scorePercent` (e.g. "100%") as well as legacy `score`.
        parseReviewsCriticScore(document)?.let { return it }
        visibleTomatometerPattern.find(document.text())?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 0..100 }?.let { return it }
        return rottenTomatoesPatterns.firstNotNullOfOrNull { pattern ->
            pattern.find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 0..100 }
        }
    }

    private fun isAudienceAggregateRating(agg: JSONObject): Boolean {
        val name = agg.optString("name").lowercase()
        val description = agg.optString("description").lowercase()
        return name.contains("audience") ||
            name.contains("popcorn") ||
            description.contains("audience score") ||
            description.contains("popcornmeter")
    }

    private fun parseReviewsCriticScore(document: Document): Int? {
        for (json in reviewScoreBlocks(document)) {
            for (key in listOf("criticsScore", "criticsAll")) {
                val critics = json.optJSONObject(key) ?: continue
                val score = critics.optScorePercent("score") ?: critics.optScorePercent("scorePercent")
                if (score != null && score in 0..100) return score
            }
        }
        return null
    }

    internal fun parseCandidatePaths(html: String, item: Media): List<String> {
        if (html.isBlank()) return emptyList()
        val prefix = if (item.type == MediaType.MOVIE) "/m/" else "/tv/"
        val wantedTitle = normalizeText(item.title)
        val wantedSlug = rottenTomatoesSlug(item.title)
        val wantedTokens = wantedTitle.split(' ').filter(String::isNotBlank).toSet()
        val wantedYear = item.year.take(4).takeIf { it.matches(Regex("\\d{4}")) }
        val scores = linkedMapOf<String, Int>()
        fun add(raw: String, context: String) {
            val path = raw.substringBefore('?').substringBefore('#').trimEnd('/')
            if (!path.startsWith(prefix)) return
            val slug = path.substringAfter(prefix).substringBefore('/')
            if (slug.isBlank()) return
            val normalizedSlug = normalizeText(slug.replace('_', ' '))
            var score = 0
            if (slug == wantedSlug) score += 180
            if (normalizedSlug == wantedTitle) score += 160
            score += (normalizedSlug.split(' ').toSet() intersect wantedTokens).size * 18
            if (normalizeText(context).contains(wantedTitle)) score += 110
            if (wantedYear != null && (wantedYear in path || wantedYear in context)) score += 24
            scores[path] = maxOf(scores[path] ?: Int.MIN_VALUE, score)
        }
        val doc = Jsoup.parse(html, ROTTEN_TOMATOES_URL)
        doc.select("a[href^=\"$prefix\"]").forEach { add(it.attr("href"), it.parent()?.text().orEmpty() + " " + it.text()) }
        val unescaped = html.replace("\\/", "/").replace("\\u002F", "/").replace("\\u002f", "/")
        rottenTomatoesPathPattern.findAll(unescaped).forEach { add(it.value, "") }
        return scores.entries.sortedByDescending(Map.Entry<String, Int>::value).map(Map.Entry<String, Int>::key)
    }

    private fun pathMatchesTitleForFallback(path: String, item: Media): Boolean {
        val slugPart = path.substringAfterLast('/').replace(Regex("^\\d+-"), "").replace(Regex("[_-]\\d{4}$"), "")
        val slugTitle = slugPart.replace('_', ' ').replace('-', ' ')
        return bestTitleMatchScore(wantedNamesFor(item), listOf(slugTitle)) >= 65
    }

    private fun isBlockedPage(html: String): Boolean {
        val normalized = html.lowercase()
        return blockedMarkers.any(normalized::contains)
    }

    private fun rottenTomatoesSlug(value: String) =
        Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()
            .replace("&", " and ")
            .replace(Regex("['’‘`]"), "")
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')

    private fun failurePriority(reason: FailureReason) = when (reason) {
        FailureReason.HTTP_403, FailureReason.HTTP_429, FailureReason.BLOCKED_PAGE -> 3
        FailureReason.NETWORK, FailureReason.TIMEOUT -> 2
        else -> 1
    }

    private fun RottenTomatoesFetchResult.Unavailable.copyReason(reason: FailureReason) = copy(reason = reason)

    private sealed interface FetchOutcome {
        data class Success(val response: RtHttpResponse) : FetchOutcome
        data class Failure(val result: RottenTomatoesFetchResult.Unavailable) : FetchOutcome
    }

    companion object {
        const val ROTTEN_TOMATOES_URL = "https://www.rottentomatoes.com"

        /**
         * A leading byte order mark stops the HTML parser from recognising the page at all, which
         * discards the title and every script on it. It is stripped from every response.
         */
        const val BYTE_ORDER_MARK = "\uFEFF"

        /** The catalogue index Rotten Tomatoes' own search queries. */
        const val INDEX_NAME = "content_rt"
        const val ABSOLUTE_TIMEOUT_MS = 8_000L
        const val PAGE_VERIFICATION_TIMEOUT_MS = 3_500L
        const val SEARCH_INDEX_CANDIDATE_LIMIT = 4
        const val NEARBY_YEAR_TOLERANCE = 2
        val HARD_BLOCKED_REASONS = setOf(
            FailureReason.HTTP_403,
            FailureReason.HTTP_429,
            FailureReason.BLOCKED_PAGE,
            FailureReason.NETWORK,
        )
        val scoreText = Regex("\\d{1,3}")
        val visibleTomatometerPattern = Regex("""(\d{1,3})%\s*(?:Avg\.\s*)?Tomatometer""", RegexOption.IGNORE_CASE)
        val rottenTomatoesPathPattern = Regex("""/(?:m|tv)/[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*""")
        val dateCreatedPattern = Regex(""""dateCreated"\s*:\s*"(\d{4})[^"]*"""", RegexOption.IGNORE_CASE)
        val yearInTitlePattern = Regex("""\((\d{4})\)""")

        /** `"releaseYear":"2009"` as published in the where-to-watch block of a title page. */
        val RELEASE_YEAR_PATTERN = Regex(""""releaseYear"\s*:\s*"?(\d{4})""", RegexOption.IGNORE_CASE)

        /** `"cag[release]":"Oct 28, 2005"` fallback year metadata published on RT title pages. */
        val CAG_RELEASE_YEAR_PATTERN = Regex(""""cag\[release]"\s*:\s*"[^"]*?((?:18|19|20)\d{2})"""", RegexOption.IGNORE_CASE)

        /** Matches bare movie years ("1987") and TV premiere/range props ("2005 - 2007", "1999 - Present"). */
        val METADATA_YEAR_PATTERN = Regex("""^((?:18|19|20)\d{2})(?:\s*[-–—]\s*(?:((?:18|19|20)\d{2})|Present))?$""", RegexOption.IGNORE_CASE)

        /** A four-digit year that Rotten Tomatoes appends to a slug to disambiguate same-name titles. */
        val SLUG_YEAR_PATTERN = Regex("""[_-](\d{4})(?:$|[/?#])""")
        val rottenTomatoesPatterns = listOf(
            Regex("""tomatometerscore\s*=\s*["']?(\d{1,3})""", RegexOption.IGNORE_CASE),
            Regex(""""criticsScore"\s*:\s*"?(\d{1,3})""", RegexOption.IGNORE_CASE),
            Regex(""""criticsScore"\s*:\s*\{[^{}]*"score"\s*:\s*"?(\d{1,3})""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
            Regex(""""criticsScore"\s*:\s*\{[^{}]*"scorePercent"\s*:\s*"(\d{1,3})%?"""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
        )
        const val SERIES_PATH_TIMEOUT_MS = 8_000L
        const val MAX_EPISODE_CONCURRENCY = 4
        private val LEADING_ARTICLE_PATTERN = Regex("^(?:the|a|an)\\s+")
        private val blockedMarkers = listOf(
            "captcha", "access denied", "request blocked", "challenge page", "security challenge",
            "verify you are human", "enable javascript to continue", "are you a robot", "robot check",
            "too many requests",
        )

        internal fun hitMatchesTitleQuickly(hit: RottenTomatoesSearchHit, item: Media): Boolean {
            val candidates = buildList {
                if (hit.title.isNotBlank()) add(hit.title)
                addAll(hit.aliases)
            }
            return bestTitleMatchScore(wantedNamesFor(item), candidates) >= 85
        }

        private fun wantedNamesFor(item: Media): List<String> = buildList {
            if (item.title.isNotBlank()) add(item.title)
            if (item.originalTitle.isNotBlank()) add(item.originalTitle)
        }.distinct()

        internal fun slugYear(path: String): Int? =
            SLUG_YEAR_PATTERN.findAll(path)
                .lastOrNull()
                ?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.takeIf { it in 1888..2100 }

        internal fun normalizeText(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()
            // An apostrophe sits inside a word, so it is removed rather than turned into a separator.
            // Otherwise "Marvel's the Avengers" normalizes to "marvel s the avengers" and scores as a
            // weak match against "the avengers".
            .replace(Regex("['’‘`´]"), "")
            .replace("&", " and ")
            .replace(Regex("[^a-z0-9]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        private fun compactText(normalized: String): String = normalized.replace(" ", "")

        private fun stripLeadingArticle(normalized: String): String =
            normalized.replace(LEADING_ARTICLE_PATTERN, "").trim()

        internal fun bestTitleMatchScore(wantedNames: List<String>, candidateNames: List<String>): Int {
            var best = 0
            for (rawWanted in wantedNames) {
                val wanted = normalizeText(rawWanted)
                if (wanted.isBlank()) continue
                val wantedCompact = compactText(wanted)
                val wantedNoArticle = stripLeadingArticle(wanted)
                for (rawCandidate in candidateNames) {
                    val candidate = normalizeText(rawCandidate)
                    if (candidate.isBlank()) continue
                    val candidateCompact = compactText(candidate)
                    val candidateNoArticle = stripLeadingArticle(candidate)
                    val score = when {
                        wanted == candidate -> 100
                        wantedCompact.length >= 4 && wantedCompact == candidateCompact -> 98
                        wantedNoArticle.isNotBlank() && wantedNoArticle == candidateNoArticle -> 95
                        wantedNoArticle.length >= 4 && compactText(wantedNoArticle) == compactText(candidateNoArticle) -> 93
                        candidate.startsWith("$wanted ") || wanted.startsWith("$candidate ") ||
                            candidate.endsWith(" $wanted") || wanted.endsWith(" $candidate") -> 88
                        else -> titleIdentityScore(wanted, candidate)
                    }
                    if (score > best) best = score
                    if (best == 100) return 100
                }
            }
            return best
        }

        internal fun titleIdentityScore(wanted: String, candidate: String): Int {
            if (wanted == candidate) return 100
            if (wanted.isBlank() || candidate.isBlank()) return 0
            val wantedTokens = wanted.split(' ').filter(String::isNotBlank).toSet()
            val candidateTokens = candidate.split(' ').filter(String::isNotBlank).toSet()
            val union = wantedTokens union candidateTokens
            val overlap = if (union.isEmpty()) 0.0 else (wantedTokens intersect candidateTokens).size.toDouble() / union.size
            val containment = wanted.contains(candidate) || candidate.contains(wanted)
            return (overlap * 82.0).toInt() + if (containment) 16 else 0
        }
    }
}
