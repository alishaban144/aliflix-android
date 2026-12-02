package com.aliflix.app.data

import android.util.Log
import com.aliflix.app.BuildConfig
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.text.Normalizer

/** One catalogue record returned by the Rotten Tomatoes search index. */
internal data class RottenTomatoesSearchHit(
    val path: String,
    val title: String,
    val year: Int?,
    val type: MediaType,
    val criticsScore: Int?,
    val aliases: List<String> = emptyList(),
    val castCrew: List<String> = emptyList(),
    val popularity: Double = 0.0,
)

internal data class RottenTomatoesSearchResponse(
    val statusCode: Int,
    val body: String,
)

/**
 * Resolves a title to its canonical Rotten Tomatoes record via Rotten Tomatoes' own Algolia
 * search index (`content_rt`).
 *
 * Rotten Tomatoes replaced its server-rendered search results with a client-rendered page, so
 * scraping `/search` HTML yields no result links. Querying `content_rt` directly resolves
 * non-derivable vanity slugs (e.g. `marvels_the_avengers`, `1012928-m`, `perfect_blue_1999`,
 * `hausu`, `case_closed_1996`), carries alternate titles (`aka`), cast/crew, release year, and
 * the Tomatometer `criticsScore`, and stays reachable on Algolia's CDN even when
 * `www.rottentomatoes.com` throttles or blocks mobile HTML requests.
 *
 * Bundled read-only search credentials are used immediately to avoid blocking on an upfront
 * `/search` HTML fetch; credentials are refreshed from `rottentomatoes.com/search` only if
 * Algolia rejects the cached key with HTTP 401/403.
 */
internal class RottenTomatoesSearchIndex(
    private val transport: RottenTomatoesSearchIndexTransport = AndroidRottenTomatoesSearchIndexTransport(),
) {
    private val credentialLock = Mutex()

    @Volatile
    private var cachedCredentials: Credentials = RottenTomatoesSearchCredentials.BUNDLED

    @Volatile
    private var refreshedFromSite: Boolean = false

    suspend fun resolve(item: Media): List<RottenTomatoesSearchHit> {
        if (item.title.isBlank() && item.originalTitle.isBlank()) return emptyList()
        val expectedYear = item.year.take(4).toIntOrNull()
        val collected = LinkedHashMap<String, RottenTomatoesSearchHit>()

        suspend fun runQuery(query: String, yearWindow: IntRange?) {
            if (query.isBlank()) return
            val body = queryBody(query, item.type, yearWindow)
            val response = executeQuery(body, item.key) ?: return
            for (hit in parseHits(response, item.type)) {
                collected.putIfAbsent(hit.path, hit)
            }
        }

        val primaryTitle = item.title.trim()
        val yearWindow = expectedYear?.let { (it - YEAR_WINDOW_RADIUS)..(it + YEAR_WINDOW_RADIUS) }
        if (yearWindow != null) {
            runQuery(primaryTitle, yearWindow)
        }
        val hasStrongYearWindowMatch = collected.values.any { hit ->
            RottenTomatoesClient.hitMatchesTitleQuickly(hit, item)
        }
        if (!hasStrongYearWindowMatch) {
            runQuery(primaryTitle, null)
        }

        val originalTitle = item.originalTitle.trim()
        val stillNeedsAlternate = collected.values.none { hit ->
            RottenTomatoesClient.hitMatchesTitleQuickly(hit, item)
        }
        if (stillNeedsAlternate && originalTitle.isNotBlank() && !originalTitle.equals(primaryTitle, ignoreCase = true)) {
            runQuery(originalTitle, yearWindow)
            if (collected.values.none { RottenTomatoesClient.hitMatchesTitleQuickly(it, item) }) {
                runQuery(originalTitle, null)
            }
        }

        val foldedTitle = foldAscii(primaryTitle)
        if (collected.isEmpty() && foldedTitle.isNotBlank() && !foldedTitle.equals(primaryTitle, ignoreCase = true)) {
            runQuery(foldedTitle, yearWindow)
            if (collected.isEmpty()) runQuery(foldedTitle, null)
        }

        return collected.values.toList()
    }

    private suspend fun executeQuery(body: String, itemKey: String): String? {
        val current = cachedCredentials
        val first = try {
            transport.queryWithStatus(current, body)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            log("search index lookup failed for $itemKey: ${error.message}")
            return null
        }

        if (first.statusCode in 200..299 && first.body.isNotBlank()) {
            return first.body
        }

        if (first.statusCode in setOf(401, 403)) {
            val refreshed = refreshCredentials(current)
            if (refreshed != null && refreshed != current) {
                val retry = try {
                    transport.queryWithStatus(refreshed, body)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    log("search index retry failed for $itemKey: ${error.message}")
                    return null
                }
                if (retry.statusCode in 200..299 && retry.body.isNotBlank()) {
                    return retry.body
                }
            }
        }

        if (first.body.isBlank()) {
            log("search index returned an empty body (HTTP ${first.statusCode}) for $itemKey")
        }
        return null
    }

    /**
     * Reads fresh search-only credentials from Rotten Tomatoes only when Algolia rejects the
     * cached/bundled key, so normal queries never block on `www.rottentomatoes.com/search`.
     */
    private suspend fun refreshCredentials(failed: Credentials): Credentials? = credentialLock.withLock {
        if (cachedCredentials != failed) return@withLock cachedCredentials
        if (refreshedFromSite) return@withLock null
        refreshedFromSite = true
        val discovered = try {
            transport.discoverCredentials(failed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
        if (discovered != null) {
            cachedCredentials = discovered
        }
        discovered
    }

    internal fun queryBody(
        title: String,
        type: MediaType,
        yearWindow: IntRange? = null,
    ): String {
        val typeFilter = "typeId = ${if (type == MediaType.MOVIE) 1 else 2}"
        val filter = if (yearWindow != null) {
            "$typeFilter AND releaseYear >= ${yearWindow.first} AND releaseYear <= ${yearWindow.last}"
        } else {
            typeFilter
        }
        return JSONObject()
            .put("query", title)
            .put("hitsPerPage", SEARCH_HIT_LIMIT)
            .put("filters", filter)
            .toString()
    }

    internal fun parseHits(body: String, type: MediaType): List<RottenTomatoesSearchHit> {
        val hits = runCatching { JSONObject(body).optJSONArray("hits") }.getOrNull() ?: return emptyList()
        val typeId = if (type == MediaType.MOVIE) 1 else 2
        val prefix = if (type == MediaType.MOVIE) "/m/" else "/tv/"
        val collected = LinkedHashMap<String, RottenTomatoesSearchHit>()
        for (index in 0 until hits.length()) {
            val hit = hits.optJSONObject(index) ?: continue
            if (hit.optInt("typeId", typeId) != typeId) continue
            val vanity = hit.optString("vanity").trim()
            if (vanity.isBlank() || !vanity.matches(SLUG_PATTERN)) continue
            val path = prefix + vanity
            if (collected.containsKey(path)) continue
            val year = hit.optYear("releaseYear") ?: hit.optDateYear("seriesPremiere")
            val aliases = buildList {
                addAll(hit.optJSONArray("aka").toStringList())
                addAll(hit.optJSONArray("titles").toStringList())
            }.distinct()
            val castCrew = buildList {
                addAll(hit.optJSONArray("castCrew").toStringList())
                addAll(hit.optJSONArray("cast").toStringList())
                addAll(hit.optJSONArray("crew").toStringList())
            }.distinct()
            val popularity = hit.optDouble("pageViews_popularity", 0.0)
                .takeIf { !it.isNaN() && it >= 0.0 } ?: 0.0
            collected[path] = RottenTomatoesSearchHit(
                path = path,
                title = hit.optString("title").trim(),
                year = year,
                type = type,
                criticsScore = hit.optJSONObject("rottenTomatoes")
                    ?.opt("criticsScore")
                    ?.let(::parseScoreInt)
                    ?.takeIf { it in 0..100 },
                aliases = aliases,
                castCrew = castCrew,
                popularity = popularity,
            )
        }
        return collected.values.toList()
    }

    private fun log(message: String) {
        if (BuildConfig.DEBUG) Log.d("AliflixRT", message)
    }

    private fun foldAscii(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .replace(Regex("[^A-Za-z0-9\\s]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val out = ArrayList<String>(length())
        for (i in 0 until length()) {
            val item = optString(i).trim()
            if (item.isNotBlank()) out.add(item)
        }
        return out
    }

    private fun JSONObject.optYear(key: String): Int? =
        opt(key)?.let { (it as? Number)?.toInt() ?: it.toString().toIntOrNull() }?.takeIf { it in 1888..2100 }

    private fun JSONObject.optDateYear(key: String): Int? =
        optString(key).trim().let { raw ->
            Regex("(18|19|20)\\d{2}").find(raw)?.value?.toIntOrNull()?.takeIf { it in 1888..2100 }
        }

    private fun parseScoreInt(value: Any?): Int? =
        (value as? Number)?.toInt() ?: value?.toString()?.trim()?.removeSuffix("%")?.toIntOrNull()

    internal data class Credentials(
        val applicationId: String,
        val searchKey: String,
        val host: String,
    )

    internal companion object {
        const val SEARCH_HIT_LIMIT = 20
        const val YEAR_WINDOW_RADIUS = 2
        val SLUG_PATTERN = Regex("^[A-Za-z0-9_.-]+$")

        /**
         * An index that never reaches the network. Used by the HTML parser test constructor so a
         * unit test can only ever exercise parsing, never a live lookup.
         */
        fun disabled(): RottenTomatoesSearchIndex = RottenTomatoesSearchIndex(
            object : RottenTomatoesSearchIndexTransport {
                override suspend fun query(
                    credentials: Credentials,
                    body: String,
                ): String = ""

                override suspend fun discoverCredentials(
                    fallback: Credentials,
                ): Credentials? = null
            },
        )
    }
}


internal object RottenTomatoesSearchCredentials {
    /**
     * The search-only key Rotten Tomatoes publishes inside its own pages for the index the website
     * queries. It is read-only, scoped to search, and refreshed from the site at runtime if
     * Algolia ever rejects the bundled key.
     */
    val BUNDLED = RottenTomatoesSearchIndex.Credentials(
        applicationId = "79FRDP12PN",
        searchKey = "175588f6e5f8319b27702e4cc4013561",
        host = "79frdp12pn-dsn.algolia.net",
    )
}

internal interface RottenTomatoesSearchIndexTransport {
    /** Returns the JSON body of the search request, or an empty string when it cannot be served. */
    suspend fun query(credentials: RottenTomatoesSearchIndex.Credentials, body: String): String

    /** Status-aware query hook; defaults to wrapping [query] for lightweight test fakes. */
    suspend fun queryWithStatus(
        credentials: RottenTomatoesSearchIndex.Credentials,
        body: String,
    ): RottenTomatoesSearchResponse {
        val bodyText = query(credentials, body)
        return RottenTomatoesSearchResponse(if (bodyText.isNotBlank()) 200 else 0, bodyText)
    }

    /** Reads the credentials the site currently publishes, or null when the page is unreachable. */
    suspend fun discoverCredentials(
        fallback: RottenTomatoesSearchIndex.Credentials,
    ): RottenTomatoesSearchIndex.Credentials?
}

internal class AndroidRottenTomatoesSearchIndexTransport : RottenTomatoesSearchIndexTransport {
    override suspend fun query(
        credentials: RottenTomatoesSearchIndex.Credentials,
        body: String,
    ): String = queryWithStatus(credentials, body).body

    override suspend fun queryWithStatus(
        credentials: RottenTomatoesSearchIndex.Credentials,
        body: String,
    ): RottenTomatoesSearchResponse = runInterruptible(Dispatchers.IO) {
        request(
            url = "https://${credentials.host}/1/indexes/${RottenTomatoesClient.INDEX_NAME}/query",
            method = "POST",
            body = body,
            headers = mapOf(
                "x-algolia-application-id" to credentials.applicationId,
                "x-algolia-api-key" to credentials.searchKey,
                "Content-Type" to "application/json",
                "Accept" to "application/json",
            ),
        )
    }

    override suspend fun discoverCredentials(
        fallback: RottenTomatoesSearchIndex.Credentials,
    ): RottenTomatoesSearchIndex.Credentials? = runInterruptible(Dispatchers.IO) {
        val response = request(
            url = "${RottenTomatoesClient.ROTTEN_TOMATOES_URL}/search",
            method = "GET",
            body = null,
            headers = mapOf("Accept" to HTML_ACCEPT),
        )
        if (response.statusCode !in 200..299 || response.body.isBlank()) return@runInterruptible null
        val match = CREDENTIALS_PATTERN.find(response.body) ?: return@runInterruptible null
        val applicationId = match.groupValues.getOrNull(1)?.trim().orEmpty()
        val searchKey = match.groupValues.getOrNull(2)?.trim().orEmpty()
        if (applicationId.isBlank() || searchKey.isBlank()) null
        else RottenTomatoesSearchIndex.Credentials(
            applicationId = applicationId,
            searchKey = searchKey,
            host = "${applicationId.lowercase()}-dsn.algolia.net",
        )
    }

    private fun request(
        url: String,
        method: String,
        body: String?,
        headers: Map<String, String>,
    ): RottenTomatoesSearchResponse {
        var connection: HttpURLConnection? = null
        return try {
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            connection = conn
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", BROWSER_USER_AGENT)
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            headers.forEach(conn::setRequestProperty)
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            RottenTomatoesSearchResponse(code, if (code in 200..299) text else "")
        } catch (_: Throwable) {
            RottenTomatoesSearchResponse(0, "")
        } finally {
            connection?.disconnect()
        }
    }

    private companion object {
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; Pixel 7a) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
        const val HTML_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        const val CONNECT_TIMEOUT_MS = 3_500
        const val READ_TIMEOUT_MS = 4_000
        val CREDENTIALS_PATTERN =
            Regex(""""algoliaSearch"\s*:\s*\{\s*"aId"\s*:\s*"([^"]+)"\s*,\s*"sId"\s*:\s*"([^"]+)"""")
    }
}
