package com.aliflix.app.recommendation

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.collect
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val sharedGetHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
}

private val sharedPostHttpClient: OkHttpClient by lazy {
    sharedGetHttpClient.newBuilder()
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
}

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

class RecommendationAiClientException(
    val code: String = "NETWORK_ERROR",
    val retryable: Boolean = true,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

class RecommendationAiClient(
    private val baseUrl: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val metadataCacheDir: java.io.File? = null,
    private val research: AskResearchClient? = null,
    private val researchLibrary: () -> JSONArray = { JSONArray() },
    private val metadataCacheDirProvider: (() -> java.io.File?)? = null,
) {
    private val resolvedMetadataCacheDir: java.io.File? by lazy {
        metadataCacheDir ?: metadataCacheDirProvider?.invoke()
    }
    private val detailsLocks = Array(32) { kotlinx.coroutines.sync.Mutex() }
    suspend fun getRecommendations(request: V3RecommendationRequest, onPartial: (suspend (V3RecommendationResponse) -> Unit)? = null): V3RecommendationResponse = withContext(ioDispatcher) {
        val generated = request.mode != "filters" || request.query.isNotBlank()
        val body = request.toJson()
        if (generated) {
            val model = RecommendationAiModel.GEMINI_4_LIVE.workerValue
            body.put("aiModel", model).put("geminiModel", model)
        }
        if (research != null && generated) {
            val account=research.accountTicket()
            body.put("library",researchLibrary())
            if(onPartial==null)return@withContext V3RecommendationResponse.fromJson(research.request("recommendations",body,account))
            var latest:V3RecommendationResponse?=null
            research.recommendations(body,account).collect{event->
                val value=V3RecommendationResponse.fromJson(event)
                latest=value
                if(value.results.isNotEmpty())onPartial(value)
            }
            return@withContext requireNotNull(latest){"Missing research response"}
        }
        V3RecommendationResponse.fromJson(JSONObject(postJson("$baseUrl/v3/recommendations", body)))
    }

    suspend fun getTitleDetails(mediaType: String, tmdbId: Int): V3TitleDetails = withContext(ioDispatcher) {
        val cacheDir = resolvedMetadataCacheDir
        if (cacheDir == null) return@withContext V3TitleDetails.fromJson(JSONObject(getJson("$baseUrl/v3/titles/$mediaType/$tmdbId")))
        require(mediaType in setOf("movie", "tv") && tmdbId > 0)
        val detailsLock = detailsLocks[(31 * mediaType.hashCode() + tmdbId) and 31]
        detailsLock.lock()
        try {
            val file = java.io.File(cacheDir, "$mediaType-$tmdbId.json")
            fun parse(raw: String) = V3TitleDetails.fromJson(JSONObject(raw)).also {
                check(it.media.tmdbId == tmdbId && it.media.mediaType == mediaType)
            }
            val cached = file.takeIf { it.isFile && System.currentTimeMillis() - it.lastModified() < 7L * 86_400_000 }
                ?.let { runCatching { parse(it.readText()) }.getOrNull() }
            if (cached != null) cached else {
                val raw = getJson("$baseUrl/v3/titles/$mediaType/$tmdbId")
                val parsed = parse(raw)
                runCatching {
                    file.parentFile?.mkdirs()
                    file.writeText(raw)
                    cacheDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(256)?.forEach { it.delete() }
                }
                parsed
            }
        } finally { detailsLock.unlock() }
    }

    suspend fun getSeasonDocument(tmdbId: Int, season: Int? = null): JSONObject = withContext(ioDispatcher) {
        require(tmdbId > 0 && (season == null || season >= 0))
        JSONObject(getJson("$baseUrl/v3/tv/$tmdbId/seasons${season?.let { "/$it" }.orEmpty()}"))
            .also { require(it.getInt("tmdbId") == tmdbId && (season == null || it.getInt("seasonNumber") == season)) }
    }

    suspend fun getPersonCredits(tmdbId: Int): V3PersonCredits = withContext(ioDispatcher) {
        require(tmdbId > 0) { "A valid TMDB person ID is required." }
        V3PersonCredits
            .fromJson(JSONObject(getJson("$baseUrl/v3/people/$tmdbId/credits")))
            .validatedFor(tmdbId)
    }

    suspend fun getEditorialPicks(): List<V3CatalogMedia> = withContext(ioDispatcher) {
        val json = JSONObject(getJson("$baseUrl/v3/editorial-picks"))
        json.optJSONArray("results").toStringList { V3CatalogMedia.fromJson(it) }
    }

    suspend fun getHomeFeed(): V3HomeFeed = withContext(ioDispatcher) {
        V3HomeFeed.fromJson(JSONObject(getJson("$baseUrl/v3/home")))
    }

    suspend fun searchTitles(query: String): List<V3CatalogMedia> = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        JSONObject(getJson("$baseUrl/v3/search/titles?query=$encoded"))
            .optJSONArray("results")
            .toStringList { V3CatalogMedia.fromJson(it) }
    }

    suspend fun categories(): JSONObject = withContext(ioDispatcher) { JSONObject(getJson("$baseUrl/v3/categories")) }

    suspend fun cataloguePage(
        category: String?,
        query: String,
        filter: String,
        page: Int,
        excludedTmdbIds: Set<Int> = emptySet(),
    ): JSONObject = withContext(ioDispatcher) {
        val type = when (filter) { "Movies" -> "movie"; "Series" -> "tv"; "People" -> if (category == null) "person" else "all"; else -> "all" }
        val endpoint = if (category != null) "discover?category=${URLEncoder.encode(category, "UTF-8")}" else
            "search/catalogue?query=${URLEncoder.encode(query.trim(), "UTF-8")}"
        val exclusions = excludedTmdbIds.filter { it > 0 }.take(500).joinToString(",")
        val exclusionQuery = if (exclusions.isBlank()) "" else "&exclude=$exclusions"
        val url = "$baseUrl/v3/$endpoint&type=$type&page=$page$exclusionQuery"
        val cache = resolvedMetadataCacheDir?.takeIf {
            page == 1 && exclusions.isEmpty() && category in setOf("trending", "new", "top-rated", "mind-bending", "feel-good", "dark", "fast-paced")
        }?.let { java.io.File(it, "discover-$category-$type.json") }
        if (cache == null) return@withContext JSONObject(getJson(url))

        val age = System.currentTimeMillis() - cache.lastModified()
        val atomicCache = android.util.AtomicFile(cache)
        val saved = if (age in 0..7L * 86_400_000) runCatching {
            JSONObject(atomicCache.readFully().decodeToString()).takeIf { it.optJSONArray("results")?.length() ?: 0 > 0 }
        }.getOrNull() else null
        if (saved != null && age < 15 * 60_000) return@withContext saved

        val fresh = try {
            withTimeoutOrNull(6_500) { JSONObject(getJson(url)) }
        } catch (error: RecommendationAiClientException) {
            saved ?: throw error
        } ?: saved ?: throw RecommendationAiClientException(message = "Catalogue request timed out")
        if (fresh !== saved && (fresh.optJSONArray("results")?.length() ?: 0) > 0) runCatching {
            cache.parentFile?.mkdirs()
            val stream = atomicCache.startWrite()
            try {
                stream.write(fresh.toString().encodeToByteArray())
                atomicCache.finishWrite(stream)
            } catch (error: IOException) {
                atomicCache.failWrite(stream)
            }
        }
        fresh
    }

    suspend fun searchCompanies(query: String): List<ProductionCompanyFilter> = withContext(ioDispatcher) {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        JSONObject(getJson("$baseUrl/v3/search/companies?query=$encoded"))
            .optJSONArray("results")
            .toStringList {
                ProductionCompanyFilter(
                    tmdbId = it.getInt("tmdbId"),
                    name = it.getString("name"),
                    logoPath = it.nullableString("logoPath"),
                    originCountry = it.nullableString("originCountry"),
                )
            }
    }

    suspend fun getTvNetworkFeed(region: String): V3TvNetworkFeed = withContext(ioDispatcher) {
        val safeRegion = region.trim().uppercase().takeIf { it.matches(Regex("[A-Z]{2}")) } ?: "US"
        V3TvNetworkFeed.fromJson(JSONObject(getJson("$baseUrl/v3/tv-networks?region=$safeRegion")))
    }

    suspend fun getTitleWatchLink(media: com.aliflix.app.model.Media, region: String): String? = withContext(ioDispatcher) {
        if (media.id !in 1..999_999_999 || !region.matches(Regex("[A-Z]{2}"))) return@withContext null
        val path = "${media.type.routeName}/${media.id}"
        val link = JSONObject(getJson("$baseUrl/v3/titles/$path/watch?region=$region")).optString("url")
        val uri = runCatching { java.net.URI(link) }.getOrNull() ?: return@withContext null
        link.takeIf {
            uri.scheme == "https" && uri.host == "www.themoviedb.org" && uri.userInfo == null &&
                uri.port == -1 && uri.path.orEmpty().matches(Regex("/$path(?:-[^/]+)?/watch/?"))
        }
    }

    private suspend fun getJson(url: String): String {
        val interactiveSearch = url.contains("/v3/search/") || url.contains("/v3/discover")
        var lastError: Throwable? = null
        repeat(2) { attempt ->
            try {
                val request = Request.Builder()
                    .url(url)
                    .get()
                    .header("Accept", "application/json")
                    .build()
                if (!interactiveSearch) return executeRequest(sharedGetHttpClient, request, "TMDB request failed")
                // A pooled HTTP/2 connection can survive a Wi-Fi/cellular handoff
                // while no longer making progress. Evict stale sockets and retry on a fresh pool.
                val client = if (attempt == 0) sharedGetHttpClient else sharedGetHttpClient.newBuilder()
                    .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
                val body = withTimeoutOrNull(if (attempt == 0) 6_000L else 9_000L) {
                    executeRequest(client, request, "Search failed")
                } ?: throw RecommendationAiClientException(code = "NETWORK_ERROR", retryable = true, message = "Search timed out")
                if (runCatching { JSONObject(body).has("results") }.getOrDefault(false).not() &&
                    !url.contains("/search/companies")) throw RecommendationAiClientException(message = "Incomplete search response")
                return body
            } catch (error: RecommendationAiClientException) {
                lastError = error
                if (error.code == "NETWORK_ERROR") runCatching { sharedGetHttpClient.connectionPool.evictAll() }
                if (!error.retryable || attempt == 1 || error.code in setOf("RATE_LIMITED", "TMDB_RATE_LIMITED")) throw error
                delay(240L)
            }
        }
        throw (lastError ?: RecommendationAiClientException(message = "Network error"))
    }

    private suspend fun postJson(url: String, jsonBody: JSONObject): String {
        val request = Request.Builder()
            .url(url)
            .post(jsonBody.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .build()
        return executeRequest(sharedPostHttpClient, request, "Recommendation request failed")
    }

    private suspend fun executeRequest(
        client: OkHttpClient,
        request: Request,
        fallbackErrorPrefix: String,
    ): String = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        RecommendationAiClientException(message = "Network error", cause = e),
                    )
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { res ->
                    val status = res.code
                    val body = runCatching { res.body?.string().orEmpty() }.getOrElse { "" }
                    if (status !in 200..299) {
                        val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                RecommendationAiClientException(
                                    code = error?.optString("code")?.takeIf(String::isNotBlank) ?: "WORKER_ERROR",
                                    retryable = error?.optBoolean("retryable", status == 429 || status >= 500)
                                        ?: (status == 429 || status >= 500),
                                    message = error?.optString("message")?.takeIf(String::isNotBlank)
                                        ?: "$fallbackErrorPrefix ($status)",
                                ),
                            )
                        }
                        return
                    }
                    if (continuation.isActive) continuation.resume(body)
                }
            }
        })
    }
}

data class V3RecommendationAnchor(val tmdbId: Int, val title: String, val mediaType: String) {
    init {
        require(tmdbId > 0) { "A canonical TMDB anchor ID is required." }
    }

    fun toJson() = JSONObject().apply { put("tmdbId", tmdbId); put("title", title); put("mediaType", mediaType) }
}

data class V3RecommendationFilters(
    val minimumYear: Int? = null,
    val maximumYear: Int? = null,
    val originalLanguage: String? = null,
    val originCountries: List<String> = emptyList(),
    val minimumRuntimeMinutes: Int? = null,
    val maximumRuntimeMinutes: Int? = null,
    val includedGenres: List<String> = emptyList(),
    val excludedGenres: List<String> = emptyList(),
    val minimumTmdbRating: Double? = null,
    val productionCompanyIds: List<Int> = emptyList(),
    val seriesStatus: String? = null,
    val sortBy: String? = null,
    val excludedTmdbIds: List<Int> = emptyList(),
    val excludedTitles: List<String> = emptyList(),
) {
    fun toJson() = JSONObject().apply {
        minimumYear?.let { put("minimumYear", it) }; maximumYear?.let { put("maximumYear", it) }
        originalLanguage?.let { put("originalLanguage", it) }; put("originCountries", JSONArray(originCountries))
        minimumRuntimeMinutes?.let { put("minimumRuntimeMinutes", it) }; maximumRuntimeMinutes?.let { put("maximumRuntimeMinutes", it) }
        put("includedGenres", JSONArray(includedGenres)); put("excludedGenres", JSONArray(excludedGenres))
        minimumTmdbRating?.let { put("minimumTmdbRating", it) }
        put("productionCompanyIds", JSONArray(productionCompanyIds)); seriesStatus?.let { put("seriesStatus", it) }
        sortBy?.let { put("sortBy", it) }
        put("excludedTmdbIds", JSONArray(excludedTmdbIds)); put("excludedTitles", JSONArray(excludedTitles))
    }
}

data class V3RecommendationRequest(
    val requestId: String,
    val mode: String = "describe",
    val aiModel: String = RecommendationAiModel.GEMINI_4_LIVE.workerValue,
    val query: String,
    val mediaType: String,
    val anchor: V3RecommendationAnchor? = null,
    val anchors: List<V3RecommendationAnchor> = emptyList(),
    val previousQuery: String? = null,
    val refinementQuery: String? = null,
    val filters: V3RecommendationFilters = V3RecommendationFilters(),
    val pageSize: Int = 24,
    val cursor: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("requestId", requestId)
        put("mode", mode)
        put("aiModel", aiModel)
        // Keep the legacy field during the Worker rollout. Older Workers fail
        // closed for Groq instead of silently running a different model.
        put("geminiModel", aiModel)
        put("query", query)
        put("mediaType", mediaType)
        anchor?.let { put("anchor", it.toJson()) }
        if (anchors.isNotEmpty()) {
            put("anchors", JSONArray().apply { anchors.forEach { put(it.toJson()) } })
        }
        previousQuery?.let { put("previousQuery", it) }
        refinementQuery?.let { put("refinementQuery", it) }
        put("filters", filters.toJson())
        put("pageSize", pageSize)
        cursor?.let { put("cursor", it) }
    }
}

data class V3RecommendationResponse(
    val requestId: String,
    val results: List<V3RecommendationResult>,
    val totalResults: Int,
    val nextCursor: String?,
    val hasMore: Boolean,
    val inProgress: Boolean = false,
    val incomplete: Boolean = false,
) {
    companion object {
        fun fromJson(json: JSONObject): V3RecommendationResponse {
            val results = json.optJSONArray("results")
                .toStringList { V3RecommendationResult.fromJson(it) }
            return V3RecommendationResponse(
                requestId = json.optString("requestId"),
                results = results,
                totalResults = json.optInt("totalResults", results.size)
                    .coerceAtLeast(results.size),
                nextCursor = json.optString("nextCursor")
                    .takeIf { it.isNotBlank() && it != "null" },
                hasMore = json.optBoolean("hasMore"),
                inProgress = json.optBoolean("inProgress"),
                incomplete = json.optBoolean("incomplete"),
            )
        }
    }
}

data class V3RecommendationResult(
    val tmdbId: Int, val mediaType: String, val title: String, val originalTitle: String?, val overview: String?,
    val posterPath: String?, val backdropPath: String?, val releaseDate: String?, val genres: List<String>, val runtimeMinutes: Int?,
    val originalLanguage: String?, val originCountries: List<String>, val tmdbRating: Double?, val tmdbVoteCount: Int?, val status: String?,
    val matchLevel: String, val finalScore: Double, val matchReasons: List<String>, val retrievalSources: List<String>,
) {
    companion object {
        fun fromJson(json: JSONObject) = V3RecommendationResult(
            tmdbId = json.getInt("tmdbId"), mediaType = json.getString("mediaType"), title = json.getString("title"),
            originalTitle = json.nullableString("originalTitle"), overview = json.nullableString("overview"), posterPath = json.nullableString("posterPath"),
            backdropPath = json.nullableString("backdropPath"), releaseDate = json.nullableString("releaseDate"), genres = json.optJSONArray("genres").stringValues(),
            runtimeMinutes = json.optInt("runtimeMinutes").takeIf { json.has("runtimeMinutes") && !json.isNull("runtimeMinutes") },
            originalLanguage = json.nullableString("originalLanguage"), originCountries = json.optJSONArray("originCountries").stringValues(),
            tmdbRating = json.optDouble("tmdbRating").takeIf { json.has("tmdbRating") && !json.isNull("tmdbRating") },
            tmdbVoteCount = json.optInt("tmdbVoteCount").takeIf { json.has("tmdbVoteCount") && !json.isNull("tmdbVoteCount") },
            status = json.nullableString("status"),
            matchLevel = json.optString("matchLevel", "Relevant"), finalScore = json.optDouble("finalScore"),
            matchReasons = json.optJSONArray("matchReasons").stringValues(), retrievalSources = json.optJSONArray("retrievalSources").stringValues(),
        )
    }
}

data class V3CatalogPerson(
    val tmdbId: Int,
    val name: String,
    val profilePath: String?,
    val role: String? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = V3CatalogPerson(
            tmdbId = json.getInt("tmdbId"),
            name = json.getString("name"),
            profilePath = json.nullableString("profilePath"),
            role = json.nullableString("role"),
        )
    }
}

data class V3CatalogMedia(
    val tmdbId: Int,
    val mediaType: String,
    val title: String,
    val originalTitle: String?,
    val overview: String?,
    val posterPath: String?,
    val backdropPath: String?,
    val releaseDate: String?,
    val genres: List<String>,
    val originalLanguage: String?,
    val originCountries: List<String>,
    val runtimeMinutes: Int?,
    val tmdbRating: Double?,
    val tmdbVoteCount: Int?,
) {
    companion object {
        fun fromJson(json: JSONObject) = V3CatalogMedia(
            tmdbId = json.getInt("tmdbId"),
            mediaType = json.getString("mediaType"),
            title = json.getString("title"),
            originalTitle = json.nullableString("originalTitle"),
            overview = json.nullableString("overview"),
            posterPath = json.nullableString("posterPath"),
            backdropPath = json.nullableString("backdropPath"),
            releaseDate = json.nullableString("releaseDate"),
            genres = json.optJSONArray("genres").stringValues(),
            originalLanguage = json.nullableString("originalLanguage"),
            originCountries = json.optJSONArray("originCountries").stringValues(),
            runtimeMinutes = json.optInt("runtimeMinutes").takeIf { json.has("runtimeMinutes") && !json.isNull("runtimeMinutes") },
            tmdbRating = json.optDouble("tmdbRating").takeIf { json.has("tmdbRating") && !json.isNull("tmdbRating") },
            tmdbVoteCount = json.optInt("tmdbVoteCount").takeIf { json.has("tmdbVoteCount") && !json.isNull("tmdbVoteCount") },
        )
    }
}

data class V3HomeRail(
    val title: String,
    val items: List<V3CatalogMedia>,
) {
    companion object {
        fun fromJson(json: JSONObject) = V3HomeRail(
            title = json.getString("title"),
            items = json.optJSONArray("items").toStringList { V3CatalogMedia.fromJson(it) },
        )
    }
}

data class V3HomeFeed(
    val hero: V3CatalogMedia,
    val rails: List<V3HomeRail>,
    val editorialPicks: List<V3CatalogMedia>,
) {
    companion object {
        fun fromJson(json: JSONObject) = V3HomeFeed(
            hero = V3CatalogMedia.fromJson(json.getJSONObject("hero")),
            rails = json.optJSONArray("rails").toStringList { V3HomeRail.fromJson(it) },
            editorialPicks = json.optJSONArray("editorialPicks").toStringList { V3CatalogMedia.fromJson(it) },
        )
    }
}

data class V3TvEntityRail(
    val entityId: Int,
    val title: String,
    val category: String,
    val logoPath: String?,
    val popularityScore: Double,
    val items: List<V3CatalogMedia>,
) {
    companion object {
        fun fromJson(json: JSONObject) = V3TvEntityRail(
            entityId = json.getInt("entityId"),
            title = json.getString("title"),
            category = json.getString("category"),
            logoPath = json.nullableString("logoPath"),
            popularityScore = json.optDouble("popularityScore"),
            items = json.optJSONArray("items").toStringList { V3CatalogMedia.fromJson(it) },
        )
    }
}

data class V3TvNetworkFeed(
    val region: String,
    val attribution: String,
    val rails: List<V3TvEntityRail>,
) {
    companion object {
        fun fromJson(json: JSONObject) = V3TvNetworkFeed(
            region = json.optString("region", "US"),
            attribution = json.optString("attribution", "Streaming availability data by JustWatch"),
            rails = json.optJSONArray("rails").toStringList { V3TvEntityRail.fromJson(it) },
        )
    }
}

data class V3Review(
    val id: String,
    val author: String,
    val authorName: String?,
    val authorUsername: String?,
    val avatarPath: String?,
    val rating: Double?,
    val content: String,
    val createdAt: String?,
    val url: String?,
) {
    companion object {
        fun fromJson(json: JSONObject) = V3Review(
            id = json.getString("id"),
            author = json.optString("author", "Anonymous"),
            authorName = json.nullableString("authorName"),
            authorUsername = json.nullableString("authorUsername"),
            avatarPath = json.nullableString("avatarPath"),
            rating = json.optDouble("rating").takeIf { json.has("rating") && !json.isNull("rating") && !it.isNaN() },
            content = json.optString("content"),
            createdAt = json.nullableString("createdAt"),
            url = json.nullableString("url"),
        )
    }
}

data class V3TitleDetails(
    val keywords: List<com.aliflix.app.model.MediaKeyword> = emptyList(),
    val trailerKey: String? = null,
    val media: V3CatalogMedia,
    val imdbId: String? = null,
    val status: String?,
    val creators: List<V3CatalogPerson>,
    val cast: List<V3CatalogPerson>,
    val reviews: List<V3Review> = emptyList(),
    val recommendations: List<V3CatalogMedia> = emptyList(),
) {
    companion object {
        fun fromJson(json: JSONObject) = V3TitleDetails(
            keywords = json.optJSONArray("keywords").toStringList { com.aliflix.app.model.MediaKeyword(it.getInt("id"), it.getString("name")) },
            trailerKey = json.nullableString("trailerKey")?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{11}")) },
            media = V3CatalogMedia.fromJson(json),
            imdbId = json.nullableString("imdbId"),
            status = json.nullableString("status"),
            creators = json.optJSONArray("creators").toStringList { V3CatalogPerson.fromJson(it) },
            cast = json.optJSONArray("cast").toStringList { V3CatalogPerson.fromJson(it) },
            reviews = json.optJSONArray("reviews").toStringList { V3Review.fromJson(it) },
            recommendations = json.optJSONArray("recommendations").toStringList { V3CatalogMedia.fromJson(it) },
        )
    }
}

data class V3PersonCredits(
    val person: V3CatalogPerson,
    val results: List<V3CatalogMedia>,
) {
    companion object {
        fun fromJson(json: JSONObject) = V3PersonCredits(
            person = V3CatalogPerson.fromJson(json.getJSONObject("person")),
            results = json.optJSONArray("results").toStringList { V3CatalogMedia.fromJson(it) },
        )
    }
}

internal fun V3PersonCredits.validatedFor(requestedTmdbId: Int): V3PersonCredits {
    if (person.tmdbId != requestedTmdbId) {
        throw RecommendationAiClientException(
            code = "PERSON_IDENTITY_MISMATCH",
            retryable = false,
            message = "Creator identity could not be verified.",
        )
    }
    return this
}

private fun JSONObject.nullableString(name: String) = optString(name).takeIf { has(name) && !isNull(name) && it.isNotBlank() && it != "null" }
private fun JSONArray?.stringValues(): List<String> = if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf(String::isNotBlank) }
private fun <T> JSONArray?.toStringList(transform: (JSONObject) -> T): List<T> = if (this == null) emptyList() else (0 until length()).map { transform(getJSONObject(it)) }
