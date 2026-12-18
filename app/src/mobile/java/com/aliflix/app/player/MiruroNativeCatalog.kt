package com.aliflix.app.player

import android.util.Base64
import androidx.activity.ComponentActivity
import com.aliflix.app.model.Media
import com.aliflix.app.model.PlaybackSelection
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal data class MiruroNativeStream(val label: String, val url: String, val hls: Boolean, val referer: String, val rules: String)

/**
 * Resolves Miruro anime episodes cleanly via Miruro's binary `/api/` catalogue when reachable,
 * falling back seamlessly to its HTTP-200 sitemap + AniList-verified `/info/` SSR pages +
 * `/watch/<id>/<slug>?ep=<n>` WebView player route when Cloudflare blocks direct `/api/` socket calls.
 */
internal class MiruroNativeCatalog(private val activity: ComponentActivity) : AutoCloseable {
    suspend fun resolve(
        selection: PlaybackSelection,
        positionMs: Long,
        excluded: Set<String>,
        preferred: String?,
        strict: Boolean,
        onServers: (List<String>) -> Unit,
        onServer: (String) -> Unit,
        validate: Boolean,
        embedded: (suspend (String, String) -> NativePlaybackRequest)? = null,
    ): NativePlaybackRequest {
        val mapped = AniListEpisodeMapping.map(activity, selection)
        android.util.Log.d("AliflixAnime", "miruro mapped anilist=${mapped.first} ep=${mapped.second}")
        if (System.currentTimeMillis() >= apiBlockedUntilMs) {
            try {
                val catalogue = api("v1/anime", JSONObject().put("anilist_id_in", mapped.first).put("limit", 100))
                val matches = catalogue.optJSONArray("data").objects().filter { anime ->
                    anime.optJSONObject("external_ids")?.optJSONArray("anilist")?.let { ids ->
                        (0 until ids.length()).any { ids.optString(it).toIntOrNull() == mapped.first }
                    } == true
                }
                val id = matches.singleOrNull()?.optString("id")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{32}")) }
                    ?: throw NoNativeServersException()
                val config = api("config")
                val play = api("v1/anime/$id/episodes/${mapped.second}/play")
                val streams = miruroNativeStreams(play, config)
                onServers(streams.map { it.label })
                val ordered = streams.filter { it.label !in excluded && (!strict || it.label == preferred) }
                    .sortedBy { if (it.label == preferred) 0 else 1 }
                if (ordered.isEmpty()) throw NoNativeServersException()
                val winner = firstSuccessful(ordered.map { stream ->
                    suspend {
                        val request = NativePlaybackRequest(
                            stream.url,
                            if (stream.hls) "application/x-mpegURL" else "video/mp4",
                            stream.referer,
                            USER_AGENT,
                            "",
                            selection.media.title,
                            positionMs,
                            true,
                            selectionJson = selection.nativeJson(),
                            streamUrlRules = stream.rules,
                        )
                        val resolved = request.copy(url = request.resolveStreamUrl(request.url))
                        if (validate) {
                            try {
                                StartupStreamCache.awaitPlayable(activity, resolved)
                            } catch (error: Exception) {
                                currentCoroutineContext().ensureActive()
                                android.util.Log.d("AliflixAnime", "miruro_candidate_failed:${stream.label}:${error.javaClass.simpleName}")
                                throw error
                            }
                        }
                        stream.label to resolved
                    }
                }, parallelism = if (strict) 1 else 2)
                onServer(winner.first)
                return winner.second
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (httpError: AnimeCatalogueHttpException) {
                if (httpError.status != 403 && httpError.status != 503) throw httpError
                apiBlockedUntilMs = System.currentTimeMillis() + API_BLOCK_COOLDOWN_MS
                android.util.Log.d("AliflixAnime", "miruro api HTTP ${httpError.status}; using SSR+WebView fallback")
                if (embedded == null) throw httpError
            }
        } else if (embedded == null) {
            throw AnimeCatalogueHttpException(403)
        }

        return resolveViaSsrWatch(selection, mapped.first, mapped.second, excluded, preferred, strict, onServers, onServer, validate, embedded)
    }

    private suspend fun resolveViaSsrWatch(
        selection: PlaybackSelection,
        anilistId: Int,
        absoluteEpisode: Int,
        excluded: Set<String>,
        preferred: String?,
        strict: Boolean,
        onServers: (List<String>) -> Unit,
        onServer: (String) -> Unit,
        validate: Boolean,
        embedded: suspend (String, String) -> NativePlaybackRequest,
    ): NativePlaybackRequest {
        val label = SSR_SERVER_LABEL
        if (label in excluded || (strict && preferred != null && preferred != label)) {
            throw NoNativeServersException()
        }
        val infoPath = resolveVerifiedInfoPath(selection.media, anilistId)
        val watchUrl = miruroWatchUrl(infoPath, absoluteEpisode, BASE)
        android.util.Log.d("AliflixAnime", "miruro opening watch fallback")
        onServers(listOf(label))
        onServer(label)
        val resolved = embedded(label, watchUrl)
        android.util.Log.d("AliflixAnime", "miruro embed resolved (urlLen=${resolved.url.length})")
        if (validate) {
            StartupStreamCache.awaitPlayable(activity, resolved)
            android.util.Log.d("AliflixAnime", "miruro awaitPlayable passed")
        }
        return resolved
    }

    private suspend fun resolveVerifiedInfoPath(media: Media, anilistId: Int): String {
        verifiedInfoPaths[anilistId]?.let { return it }
        val allPaths = sitemapPaths()
        val baseTitles = listOf(media.title, media.originalTitle).filter { it.isNotBlank() }
        var candidates = withContext(Dispatchers.Default) { miruroCandidateInfoPaths(baseTitles, allPaths) }
        android.util.Log.d("AliflixAnime", "miruro sitemap=${allPaths.size} candidates=${candidates.size}")
        if (candidates.isEmpty()) {
            val anilistTitles = withTimeoutOrNull(4_000L) { fetchAnilistTitles(anilistId) }.orEmpty()
            if (anilistTitles.isNotEmpty()) {
                candidates = miruroCandidateInfoPaths(anilistTitles + baseTitles, allPaths)
            }
        }
        if (candidates.isEmpty()) throw NoNativeServersException()
        val verified = try {
            firstSuccessful(candidates.map { path ->
                suspend {
                    val infoUrl = BASE.trimEnd('/') + path
                    val html = AnimeCatalogueHttp.get(infoUrl, USER_AGENT, BASE).bytes.toString(Charsets.UTF_8)
                    val ids = withContext(Dispatchers.Default) { miruroInfoAnilistIds(html) }
                    check(anilistId in ids) { "Miruro info AniList mismatch" }
                    path
                }
            }, parallelism = 2)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val extraTitles = withTimeoutOrNull(4_000L) { fetchAnilistTitles(anilistId) }.orEmpty()
            val retryCandidates = miruroCandidateInfoPaths(extraTitles, allPaths).filter { it !in candidates }
            if (retryCandidates.isEmpty()) throw error
            firstSuccessful(retryCandidates.map { path ->
                suspend {
                    val infoUrl = BASE.trimEnd('/') + path
                    val html = AnimeCatalogueHttp.get(infoUrl, USER_AGENT, BASE).bytes.toString(Charsets.UTF_8)
                    val ids = withContext(Dispatchers.Default) { miruroInfoAnilistIds(html) }
                    check(anilistId in ids) { "Miruro info AniList mismatch" }
                    path
                }
            }, parallelism = 2)
        }
        verifiedInfoPaths[anilistId] = verified
        return verified
    }

    private suspend fun sitemapPaths(): List<String> {
        val now = System.currentTimeMillis()
        val cached = cachedSitemapPaths
        if (cached.isNotEmpty() && now - sitemapLoadedAtMs < SITEMAP_TTL_MS) return cached
        return sitemapMutex.withLock {
            val currentNow = System.currentTimeMillis()
            val inner = cachedSitemapPaths
            if (inner.isNotEmpty() && currentNow - sitemapLoadedAtMs < SITEMAP_TTL_MS) return@withLock inner
            val xmlBytes = AnimeCatalogueHttp.get(BASE + "sitemaps/anime.xml", USER_AGENT, BASE).bytes
            val parsed = withContext(Dispatchers.Default) {
                miruroSitemapInfoPaths(xmlBytes.toString(Charsets.UTF_8))
            }
            android.util.Log.d("AliflixAnime", "miruro fetched sitemap bytes=${xmlBytes.size} paths=${parsed.size}")
            if (parsed.isNotEmpty()) {
                cachedSitemapPaths = parsed
                sitemapLoadedAtMs = currentNow
            }
            parsed
        }
    }

    private suspend fun fetchAnilistTitles(anilistId: Int): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            val query = "query(\$id:Int){Media(id:\$id,type:ANIME){title{english romaji} synonyms}}"
            val payload = JSONObject().put("query", query).put("variables", JSONObject().put("id", anilistId)).toString()
            val conn = (URL("https://graphql.anilist.co").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4_000
                readTimeout = 4_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            try {
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val raw = conn.inputStream.bufferedReader().readText()
                val media = JSONObject(raw).optJSONObject("data")?.optJSONObject("Media") ?: return@runCatching emptyList()
                val titles = mutableListOf<String>()
                media.optJSONObject("title")?.let { t ->
                    t.optString("english").takeIf { it.isNotBlank() }?.let(titles::add)
                    t.optString("romaji").takeIf { it.isNotBlank() }?.let(titles::add)
                }
                media.optJSONArray("synonyms")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf { it.isNotBlank() }?.let(titles::add)
                    }
                }
                titles.distinct()
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(emptyList())
    }

    private suspend fun api(path: String, query: JSONObject = JSONObject()): JSONObject = withContext(Dispatchers.IO) {
        val parameters = query.keys().asSequence().joinToString("&") {
            java.net.URLEncoder.encode(it, "UTF-8") + "=" + java.net.URLEncoder.encode(query.get(it).toString(), "UTF-8")
        }
        val response = AnimeCatalogueHttp.get(BASE + "api/" + path + if (parameters.isEmpty()) "" else "?$parameters", USER_AGENT, BASE)
        miruroCataloguePayload(response.bytes, response.contentType)
    }

    override fun close() = Unit

    private companion object {
        const val BASE = "https://www.miruro.tv/"
        const val SSR_SERVER_LABEL = "Miruro"
        const val API_BLOCK_COOLDOWN_MS = 10 * 60_000L
        const val SITEMAP_TTL_MS = 6 * 3600_000L
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"

        @Volatile
        private var apiBlockedUntilMs = 0L

        @Volatile
        private var cachedSitemapPaths: List<String> = emptyList()

        @Volatile
        private var sitemapLoadedAtMs = 0L
        private val sitemapMutex = Mutex()
        private val verifiedInfoPaths = ConcurrentHashMap<Int, String>()
    }
}

internal fun miruroCataloguePayload(bytes: ByteArray, contentType: String): JSONObject {
    require(bytes.size <= 8_000_000)
    if (!contentType.startsWith("application/octet-stream")) return JSONObject(String(bytes, Charsets.UTF_8))
    // This public fixed transport mask is defined in Miruro's fa6 API module.
    val key = "miruro/catalog".toByteArray(Charsets.UTF_8)
    val decoded = ByteArray(bytes.size) { (bytes[it].toInt() xor key[it % key.size].toInt()).toByte() }
    val output = java.io.ByteArrayOutputStream()
    GZIPInputStream(ByteArrayInputStream(decoded)).use { input ->
        val chunk = ByteArray(8192)
        while (true) {
            val count = input.read(chunk)
            if (count < 0) break
            require(output.size() + count <= 8_000_000)
            output.write(chunk, 0, count)
        }
    }
    return JSONObject(output.toString("UTF-8"))
}

private val miruroAnilistSameAsRegex = Regex("""anilist\.co/anime/([0-9]+)""")
private val miruroSsrDataRegex = Regex("""__SSR_DATA__\s*=\s*"([^"]+)"""")

internal fun miruroSitemapInfoPaths(xml: String): List<String> {
    if (!xml.contains("/info/")) return emptyList()
    val out = LinkedHashSet<String>()
    var idx = 0
    while (true) {
        val start = xml.indexOf("/info/", idx)
        if (start < 0) break
        // Require Miruro host prefix or opening tag boundary just before `/info/`
        val prefix = xml.substring((start - 24).coerceAtLeast(0), start)
        if (prefix.contains("miruro.tv", ignoreCase = true)) {
            var end = start + 6
            while (end < xml.length) {
                val ch = xml[end]
                if (ch == '<' || ch == '"' || ch == '\'' || ch == '?' || ch == '#' || ch.isWhitespace()) break
                end++
            }
            val candidate = xml.substring(start, end)
            val afterInfo = candidate.removePrefix("/info/")
            val id = afterInfo.substringBefore('/', "")
            val slug = afterInfo.substringAfter('/', "")
            if (id.length == 32 && slug.isNotEmpty() && id.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
                out.add(candidate)
            }
            idx = end
        } else {
            idx = start + 6
        }
    }
    return out.toList()
}

private fun miruroSlug(value: String): String =
    Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}"), "")
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')

internal fun miruroCandidateInfoPaths(titles: List<String>, paths: List<String>): List<String> {
    val targetSlugs = titles.map(::miruroSlug).filter { it.isNotBlank() }.distinct()
    if (targetSlugs.isEmpty() || paths.isEmpty()) return emptyList()
    val targetTokenSets = targetSlugs.map { it.split('-').filter { tok -> tok.isNotBlank() }.toSet() }
        .filter { it.isNotEmpty() }

    data class Ranked(val tier: Int, val lengthDelta: Int, val overlap: Int, val path: String)

    return paths.mapNotNull { path ->
        val slug = path.substringAfterLast('/').lowercase(Locale.ROOT)
        if (slug.isBlank()) return@mapNotNull null
        val slugTokens = slug.split('-').filter { it.isNotBlank() }.toSet()
        var bestTier = Int.MAX_VALUE
        var bestDelta = Int.MAX_VALUE
        var bestOverlap = 0
        for (i in targetSlugs.indices) {
            val target = targetSlugs[i]
            val delta = kotlin.math.abs(slug.length - target.length)
            when {
                slug == target -> {
                    bestTier = 0
                    bestDelta = 0
                    bestOverlap = slugTokens.size
                    break
                }
                slug.startsWith("$target-") || target.startsWith("$slug-") -> {
                    if (bestTier > 1 || (bestTier == 1 && delta < bestDelta)) {
                        bestTier = 1
                        bestDelta = delta
                    }
                }
            }
            val tokens = targetTokenSets.getOrNull(i) ?: continue
            val common = tokens.count { it in slugTokens }
            if (common > 0 && common * 2 >= tokens.size) {
                if (bestTier > 2 || (bestTier == 2 && common > bestOverlap)) {
                    bestTier = 2
                    bestDelta = delta
                    bestOverlap = common
                }
            }
        }
        if (bestTier == Int.MAX_VALUE) null else Ranked(bestTier, bestDelta, bestOverlap, path)
    }.sortedWith(compareBy<Ranked>({ it.tier }, { -it.overlap }, { it.lengthDelta }, { it.path.length }))
        .take(12)
        .map { it.path }
}

internal fun miruroInfoAnilistIds(html: String): Set<Int> {
    val ids = linkedSetOf<Int>()
    for (match in miruroAnilistSameAsRegex.findAll(html)) {
        match.groupValues[1].toIntOrNull()?.takeIf { it > 0 }?.let(ids::add)
    }
    val ssrEncoded = miruroSsrDataRegex.find(html)?.groupValues?.get(1)
    if (!ssrEncoded.isNullOrBlank()) {
        runCatching {
            val bytes = Base64.decode(ssrEncoded, Base64.DEFAULT)
            val json = miruroCataloguePayload(bytes, "application/octet-stream")
            json.optJSONObject("external_ids")?.optJSONArray("anilist")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).toIntOrNull()?.takeIf { it > 0 }?.let(ids::add)
                }
            }
        }
    }
    return ids
}

internal fun miruroWatchUrl(infoPath: String, episode: Int, base: String = "https://www.miruro.tv/"): String {
    val cleanBase = base.trimEnd('/')
    val cleanPath = "/" + infoPath.trimStart('/')
    val watchPath = if (cleanPath.startsWith("/info/")) {
        "/watch/" + cleanPath.removePrefix("/info/")
    } else {
        cleanPath
    }
    return "$cleanBase$watchPath?ep=${episode.coerceAtLeast(1)}"
}

internal fun miruroNativeStreams(play: JSONObject, config: JSONObject): List<MiruroNativeStream> {
    val order = config.optJSONArray("providerOrder").strings()
    val settings = config.optJSONObject("streaming") ?: JSONObject()
    return play.optJSONArray("tracks").objects().filter { it.optString("track") in setOf("ssub", "sub") }
        .sortedBy { if (it.optString("track") == "ssub") 0 else 1 }.flatMap { track ->
            val variant = track.getString("track")
            track.optJSONArray("providers").objects().sortedBy { order.indexOf(it.optString("provider")).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE }
                .flatMap providerLoop@{ provider ->
                    val name = provider.optString("provider")
                    val rules = settings.optJSONObject(name)?.optJSONObject("hls")?.toString().orEmpty()
                    if (settings.optJSONObject(name)?.optBoolean("visible", true) == false) return@providerLoop emptyList()
                    provider.optJSONArray("servers").objects().flatMap { server ->
                        val headers = server.optJSONObject("headers")
                        val referer = (headers?.optString("Referer").orEmpty().ifBlank { headers?.optString("referer").orEmpty() })
                            .takeIf(::isNativeStreamUrl) ?: "https://www.miruro.tv/"
                        server.optJSONArray("streams").objects().mapNotNull { stream ->
                            val format = stream.optString("format")
                            val url = stream.optString("url")
                            if (format !in setOf("hls", "mp4") || !isNativeStreamUrl(url)) return@mapNotNull null
                            MiruroNativeStream(
                                "Miruro / $name / $variant / ${server.optString("server")} / ${stream.optString("quality")}",
                                url,
                                format == "hls",
                                referer,
                                rules,
                            )
                        }
                    }
                }
        }.distinctBy { it.label }
}

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)
private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }
