package com.aliflix.tv.playback

import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvMediaType
import com.aliflix.tv.data.TvSubtitleOption
import com.aliflix.tv.data.fetch
import com.aliflix.tv.data.fetchWithFinalUrl
import com.aliflix.tv.data.isHearingImpairedName
import com.aliflix.tv.data.isPartialSubtitleName
import com.aliflix.tv.data.subtitleLanguage
import com.aliflix.tvlink.TvStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal data class TvDirectLink(
    val server: String,
    val language: String,
    val url: String,
    val token: String = "",
    val referer: String = "",
)

internal data class TvDirectStreamHit(
    val label: String,
    val stream: TvStream,
    val matchesOriginalAudio: Boolean = true,
    val subtitles: List<TvSubtitleOption> = emptyList(),
    val durationMs: Long = 0L,
)

private val ISO_LANG_GROUPS: List<Set<String>> = listOf(
    setOf("en", "eng"),
    setOf("de", "ger", "deu"),
    setOf("ko", "kor"),
    setOf("ja", "jpn"),
    setOf("fr", "fre", "fra"),
    setOf("es", "spa"),
    setOf("it", "ita"),
    setOf("pt", "por"),
    setOf("ru", "rus"),
    setOf("zh", "zho", "chi"),
    setOf("ar", "ara"),
    setOf("hi", "hin"),
    setOf("te", "tel"),
    setOf("ta", "tam"),
    setOf("tr", "tur"),
    setOf("nl", "dut", "nld"),
    setOf("pl", "pol"),
    setOf("sv", "swe"),
    setOf("da", "dan"),
    setOf("no", "nor"),
    setOf("fi", "fin"),
    setOf("id", "ind"),
    setOf("th", "tha"),
    setOf("vi", "vie"),
)

internal fun languageMatches(candidate: String, originalLanguage: String): Boolean {
    val c = candidate.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
    val o = originalLanguage.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
    if (c.isBlank() || o.isBlank()) return false
    if (c == o) return true
    return ISO_LANG_GROUPS.any { c in it && o in it }
}

internal fun parsePunkflixResponse(jsonText: String, originalLanguage: String): TvDirectStreamHit? {
    val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
    val streamObj = root.optJSONObject("stream") ?: return null
    val url = streamObj.optString("hls").ifBlank { streamObj.optString("original") }.trim()
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) return null
    val audioArr = root.optJSONArray("audio")
    val langs = if (audioArr != null) {
        (0 until audioArr.length()).mapNotNull { i ->
            audioArr.optJSONObject(i)?.optString("language")?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it.isNotBlank() }
        }
    } else emptyList()
    val normOrig = originalLanguage.trim().lowercase(Locale.ROOT)
    val matchesOriginal = normOrig.isBlank() || normOrig == "und" || langs.isEmpty() ||
        langs.any { it == "und" || languageMatches(it, normOrig) }
    val subArr = root.optJSONArray("subtitles")
    val subtitles = if (subArr != null) {
        (0 until subArr.length()).mapNotNull { i ->
            val sub = subArr.optJSONObject(i) ?: return@mapNotNull null
            val subUrl = sub.optString("url").trim()
            val subUri = runCatching { URI(subUrl) }.getOrNull() ?: return@mapNotNull null
            if (subUri.scheme != "https" || subUri.host.isNullOrBlank() || subUri.userInfo != null) return@mapNotNull null
            val rawLang = sub.optString("language").trim()
            val langCode = subtitleLanguage(rawLang)
            if (langCode.length !in 2..3) return@mapNotNull null
            val title = sub.optString("title").ifBlank { sub.optString("label") }.trim()
            if (isPartialSubtitleName(title) || isPartialSubtitleName(subUrl)) return@mapNotNull null
            val hi = isHearingImpairedName(title)
            TvSubtitleOption(
                id = "punkflix:$subUrl",
                languageCode = langCode,
                languageName = title.ifBlank { langCode.uppercase(Locale.ROOT) },
                releaseName = "Stream · ${title.ifBlank { langCode.uppercase(Locale.ROOT) }}",
                fileName = subUri.path.substringAfterLast('/').ifBlank { "$langCode.vtt" },
                hearingImpaired = hi,
                downloadToken = "",
                hashMatched = true,
                directUrl = subUrl,
                referer = "https://player.vidcine.net/",
                exactMuxed = true,
                source = "punkflix",
            )
        }.distinctBy { it.directUrl }
    } else emptyList()
    return TvDirectStreamHit(
        label = "Punkflix",
        stream = TvStream(
            url = url,
            mime = "application/x-mpegURL",
            referer = "https://player.vidcine.net/",
            userAgent = TV_DIRECT_BROWSER_UA,
        ),
        matchesOriginalAudio = matchesOriginal,
        subtitles = subtitles,
        durationMs = root.optLong("duration_ms", 0L).coerceAtLeast(0L),
    )
}

internal fun parseVixSrcMasterUrl(embedHtml: String): String? {
    val idx = embedHtml.indexOf("window.masterPlaylist")
    if (idx < 0) return null
    val slice = embedHtml.substring(idx, minOf(embedHtml.length, idx + 800))
    val rawUrl = Regex("""url\s*:\s*['"]([^'"]+)['"]""").find(slice)?.groupValues?.get(1)?.trim() ?: return null
    val token = Regex("""['"]token['"]\s*:\s*['"]([^'"]+)['"]""").find(slice)?.groupValues?.get(1)?.trim() ?: return null
    val expires = Regex("""['"]expires['"]\s*:\s*['"]([^'"]+)['"]""").find(slice)?.groupValues?.get(1)?.trim() ?: return null
    val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) return null
    val canPlayFhd = Regex("""window\.canPlayFHD\s*=\s*true\b""").containsMatchIn(embedHtml)
    val sep = if ('?' in rawUrl) '&' else '?'
    val encToken = URLEncoder.encode(token, "UTF-8")
    val encExpires = URLEncoder.encode(expires, "UTF-8")
    return "$rawUrl${sep}token=$encToken&expires=$encExpires${if (canPlayFhd) "&h=1" else ""}"
}

private val hlsLanguageAttrRegex = Regex("""LANGUAGE="([^"]+)"""", RegexOption.IGNORE_CASE)
private val hlsDefaultAttrRegex = Regex("""DEFAULT=(YES|NO)""", RegexOption.IGNORE_CASE)
private val hlsAutoSelectAttrRegex = Regex("""AUTOSELECT=(YES|NO)""", RegexOption.IGNORE_CASE)

internal fun rewriteVixSrcMasterAudio(playlist: String, originalLanguage: String): Pair<String, Boolean> {
    val normOrig = originalLanguage.trim().lowercase(Locale.ROOT)
    if (normOrig.isBlank() || normOrig == "und" || languageMatches("it", normOrig)) {
        return playlist to true
    }
    val lines = playlist.split('\n')
    var matchIdx = -1
    for (i in lines.indices) {
        val clean = lines[i].trim()
        if (!clean.startsWith("#EXT-X-MEDIA:", ignoreCase = true) || !clean.contains("TYPE=AUDIO", ignoreCase = true)) continue
        val lang = hlsLanguageAttrRegex.find(clean)?.groupValues?.get(1).orEmpty()
        if (languageMatches(lang, normOrig)) {
            matchIdx = i
            break
        }
    }
    if (matchIdx < 0) return playlist to false
    val out = ArrayList<String>(lines.size)
    for (i in lines.indices) {
        val line = lines[i]
        val cr = if (line.endsWith('\r')) "\r" else ""
        val clean = line.trimEnd('\r')
        if (!clean.trimStart().startsWith("#EXT-X-MEDIA:", ignoreCase = true) || !clean.contains("TYPE=AUDIO", ignoreCase = true)) {
            out.add(line)
            continue
        }
        val updated = if (i == matchIdx) {
            var next = if (hlsDefaultAttrRegex.containsMatchIn(clean)) {
                hlsDefaultAttrRegex.replace(clean, "DEFAULT=YES")
            } else "$clean,DEFAULT=YES"
            next = if (hlsAutoSelectAttrRegex.containsMatchIn(next)) {
                hlsAutoSelectAttrRegex.replace(next, "AUTOSELECT=YES")
            } else "$next,AUTOSELECT=YES"
            next
        } else {
            hlsDefaultAttrRegex.replace(clean, "DEFAULT=NO")
        }
        out.add(updated + cr)
    }
    return out.joinToString("\n") to true
}

private const val TV_DIRECT_BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

/**
 * Zero-WebView pure-HTTP fast streaming source resolvers ported cleanly from the phone app:
 * - Filmo (`filmo.to`) for Movies (public VOE config decode -> direct HLS/MP4)
 * - AniWorld (`aniworld.to`) for Japanese Anime TV (modern #episode-links + legacy markup)
 * - Miruro (`www.miruro.tv`) for Japanese Anime TV (sitemap + info + watch embed)
 * - HiMovies (`himovies.bz`) & CineGo (`cinego.ws`) for Indian titles
 */
/** Thread-safe bounded in-memory CookieJar so CSRF/session cookies persist across GET -> POST. */
internal class TvSessionCookieJar(private val maxCookies: Int = 256) : CookieJar {
    private val store = LinkedHashMap<String, Cookie>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val now = System.currentTimeMillis()
        val it = store.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.expiresAt < now) it.remove()
        }
        for (cookie in cookies) {
            val key = "${cookie.domain}|${cookie.path}|${cookie.name}"
            store.remove(key)
            if (cookie.expiresAt >= now) {
                store[key] = cookie
            }
        }
        while (store.size > maxCookies) {
            val oldest = store.entries.firstOrNull()?.key ?: break
            store.remove(oldest)
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        val matched = mutableListOf<Cookie>()
        val it = store.entries.iterator()
        while (it.hasNext()) {
            val cookie = it.next().value
            if (cookie.expiresAt < now) {
                it.remove()
            } else if (cookie.matches(url)) {
                matched += cookie
            }
        }
        return matched
    }
}

internal class TvDirectCatalogs(http: OkHttpClient) {
    private val sessionHttp = http.newBuilder().cookieJar(TvSessionCookieJar()).build()
    private val titleCache = ConcurrentHashMap<String, String>()
    @Volatile private var miruroSitemapCache: Pair<Long, List<Pair<String, String>>>? = null

    suspend fun resolvePunkflix(media: TvMedia, season: Int, episode: Int): TvDirectStreamHit? =
        withContext(Dispatchers.IO) {
            val path = if (media.type == TvMediaType.TV) {
                "tv/${media.id}/${season.coerceAtLeast(1)}/${episode.coerceAtLeast(1)}.json"
            } else {
                "movie/${media.id}.json"
            }
            val req = Request.Builder().url("https://punkflix.net/$path")
                .header("Referer", "https://player.vidcine.net/")
                .header("Origin", "https://player.vidcine.net")
                .header("User-Agent", TV_BROWSER_UA)
                .header("Accept", "application/json,*/*")
                .build()
            val body = attemptOrNull { sessionHttp.fetch(req, limit = 512 * 1024).toString(Charsets.UTF_8) }
                ?: return@withContext null
            parsePunkflixResponse(body, media.originalLanguage)
        }

    suspend fun resolveVixSrc(
        media: TvMedia,
        season: Int,
        episode: Int,
        manifestCache: TvManifestCache,
    ): TvDirectStreamHit? = withContext(Dispatchers.IO) {
        val apiUrl = if (media.type == TvMediaType.TV) {
            "$VIXSRC_BASE/api/tv/${media.id}/${season.coerceAtLeast(1)}/${episode.coerceAtLeast(1)}"
        } else {
            "$VIXSRC_BASE/api/movie/${media.id}"
        }
        val apiReq = Request.Builder().url(apiUrl)
            .header("Referer", "$VIXSRC_BASE/")
            .header("Origin", VIXSRC_BASE)
            .header("User-Agent", TV_BROWSER_UA)
            .header("Accept", "application/json,*/*")
            .build()
        val apiBody = attemptOrNull { sessionHttp.fetch(apiReq, limit = 64 * 1024).toString(Charsets.UTF_8) }
            ?: return@withContext null
        val src = runCatching { JSONObject(apiBody).optString("src") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return@withContext null
        val embedUri = runCatching { URI(VIXSRC_BASE).resolve(src) }.getOrNull() ?: return@withContext null
        if (embedUri.scheme != "https" || embedUri.userInfo != null ||
            !embedUri.host.orEmpty().lowercase(Locale.ROOT).removePrefix("www.").equals("vixsrc.to", true)
        ) {
            return@withContext null
        }
        val embedUrl = embedUri.toString()
        val (finalEmbedUrl, embedBytes) = attemptOrNull {
            sessionHttp.fetchWithFinalUrl(getReq(embedUrl, "$VIXSRC_BASE/"), limit = 512 * 1024)
        } ?: return@withContext null
        val masterUrl = parseVixSrcMasterUrl(embedBytes.toString(Charsets.UTF_8)) ?: return@withContext null
        val masterReq = Request.Builder().url(masterUrl)
            .header("Referer", finalEmbedUrl)
            .header("Origin", VIXSRC_BASE)
            .header("User-Agent", TV_BROWSER_UA)
            .header("Accept", "*/*")
            .build()
        val (finalMasterUrl, masterBytes) = attemptOrNull {
            sessionHttp.fetchWithFinalUrl(masterReq, limit = 512 * 1024)
        } ?: return@withContext null
        val masterText = masterBytes.toString(Charsets.UTF_8)
        if (!masterText.trimStart().startsWith("#EXTM3U")) return@withContext null
        val (rewritten, matchesOriginal) = rewriteVixSrcMasterAudio(masterText, media.originalLanguage)
        manifestCache.put(
            requestedUrl = masterUrl,
            finalUrl = finalMasterUrl,
            bytes = rewritten.toByteArray(Charsets.UTF_8),
            contentType = "application/vnd.apple.mpegurl",
        )
        TvDirectStreamHit(
            label = "VixSrc",
            stream = TvStream(
                url = masterUrl,
                mime = "application/x-mpegURL",
                referer = finalEmbedUrl,
                userAgent = TV_BROWSER_UA,
            ),
            matchesOriginalAudio = matchesOriginal,
        )
    }

    suspend fun resolveRamoflix(media: TvMedia, season: Int, episode: Int): List<TvProviderCandidate> {
        val cacheKey = "ramoflix:${media.key}"
        titleCache[cacheKey]?.let { cached ->
            val embeds = attemptOrNull { tvRamoflixEmbeds(fetchDoc(cached, RAMOFLIX_BASE), media, season, episode) }.orEmpty()
            if (embeds.isNotEmpty()) return unwrapRamoflixEmbeds(embeds)
            titleCache.remove(cacheKey)
        }
        val search = "$RAMOFLIX_BASE/?s=${enc(media.title)}"
        val results = fetchDoc(search, RAMOFLIX_BASE)
        val links = results.select(".filmlist .item a[href]").mapNotNull { item ->
            val url = item.absUrl("href")
            val uri = runCatching { URI(url) }.getOrNull()
            url.takeIf { uri?.scheme == "https" && uri.host == "ramoflix.org" && uri.userInfo == null }
        }.distinct().take(12)
        for (batch in links.chunked(3)) {
            val matches = coroutineScope {
                batch.map { link ->
                    async {
                        val embeds = attemptOrNull { tvRamoflixEmbeds(fetchDoc(link, search), media, season, episode) }.orEmpty()
                        if (embeds.isNotEmpty()) link to embeds else null
                    }
                }.awaitAll()
            }
            matches.firstOrNull { it != null }?.let { (matchedLink, embeds) ->
                titleCache[cacheKey] = matchedLink
                return unwrapRamoflixEmbeds(embeds)
            }
        }
        return emptyList()
    }

    private suspend fun unwrapRamoflixEmbeds(embeds: List<TvProviderCandidate>): List<TvProviderCandidate> =
        coroutineScope {
            embeds.map { candidate ->
                if (!candidate.embedUrl.contains("?player_tv=")) {
                    async { candidate }
                } else {
                    async {
                        attemptOrNull {
                            withTimeoutOrNull(1_800L) {
                                val (hop1Url, hop1Bytes) = sessionHttp.fetchWithFinalUrl(
                                    getReq(candidate.embedUrl, candidate.referer),
                                    limit = 128 * 1024,
                                )
                                val hop1Doc = Jsoup.parse(hop1Bytes.toString(Charsets.UTF_8), hop1Url)
                                val getPlaySrc = hop1Doc.selectFirst("iframe[src*=getPlayTV.php]")?.absUrl("src")
                                    ?.takeIf { it.startsWith("https://") }
                                    ?: Regex("""['"](\.?/?getPlayTV\.php[^'"]+)['"]""")
                                        .find(hop1Bytes.toString(Charsets.UTF_8))?.groupValues?.get(1)
                                        ?.let { runCatching { URI(hop1Url).resolve(it).toString() }.getOrNull() }
                                    ?: return@withTimeoutOrNull candidate
                                val hop2Bytes = sessionHttp.fetch(getReq(getPlaySrc, hop1Url), limit = 64 * 1024)
                                val hop2Text = hop2Bytes.toString(Charsets.UTF_8)
                                val target = Regex("""window\.location\.href\s*=\s*['"](https://[^'"]+)['"]""")
                                    .find(hop2Text)?.groupValues?.get(1)
                                    ?: Jsoup.parse(hop2Text, getPlaySrc).selectFirst("iframe[src^=https://]")?.attr("src")
                                    ?: return@withTimeoutOrNull candidate
                                val uri = runCatching { URI(target) }.getOrNull() ?: return@withTimeoutOrNull candidate
                                val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.").orEmpty()
                                if (uri.scheme != "https" || host.isBlank() || uri.userInfo != null || host == "cinesrc.st") {
                                    return@withTimeoutOrNull candidate
                                }
                                candidate.copy(embedUrl = target, referer = "$RAMOFLIX_BASE/")
                            }
                        } ?: candidate
                    }
                }
            }.awaitAll()
        }

    suspend fun resolveFilmo(media: TvMedia): TvStream? = withContext(Dispatchers.IO) {
        if (media.type != TvMediaType.MOVIE) return@withContext null
        val base = FILMO_BASE
        val cacheKey = "filmo:${media.key}"
        val slug = slugify(media.title)
        val cachedUrl = titleCache[cacheKey]
        val directDoc = (cachedUrl ?: if (slug.isNotBlank()) "$base/movies/$slug" else null)?.let { url ->
            attemptOrNull { fetchDoc(url, base) }?.takeIf { tvFilmoTitleMatches(it, media, allowMissingYear = true) }
        }
        val doc = directDoc ?: run {
            val suggestJson = attemptOrNull {
                sessionHttp.fetch(getReq("$base/search/suggest?q=${enc(media.title)}", base)).toString(Charsets.UTF_8)
            } ?: return@withContext null
            val movies = runCatching { JSONObject(suggestJson).optJSONArray("movies") }.getOrNull() ?: return@withContext null
            val matches = mutableListOf<Document>()
            for (i in 0 until minOf(movies.length(), 8)) {
                currentCoroutineContext().ensureActive()
                val raw = movies.optJSONObject(i)?.optString("url").orEmpty()
                val url = ownedUrl(raw, base, Regex("/movies/[^/]+")) ?: continue
                val candidate = attemptOrNull { fetchDoc(url, base) } ?: continue
                if (tvFilmoTitleMatches(candidate, media, allowMissingYear = false)) {
                    matches.clear()
                    matches += candidate
                    break
                } else if (media.year.trim().take(4).length != 4 && tvFilmoTitleMatches(candidate, media, allowMissingYear = true)) {
                    matches += candidate
                }
            }
            if (matches.size == 1) matches.first() else return@withContext null
        }
        titleCache[cacheKey] = doc.location()
        val links = tvFilmoLinks(doc).filter { it.server.equals("VOE", true) && it.token.isNotBlank() }
            .sortedBy {
                when {
                    it.language == media.originalLanguage.lowercase(Locale.ROOT) -> 0
                    it.language == "en" -> 1
                    it.language == "de" -> 2
                    else -> 3
                }
            }
        val csrf = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: return@withContext null
        val docUri = runCatching { URI(doc.location()) }.getOrNull() ?: return@withContext null
        val origin = "${docUri.scheme}://${docUri.rawAuthority}"
        for (link in links.take(3)) {
            currentCoroutineContext().ensureActive()
            val stream = attemptOrNull {
                val postBody = JSONObject().put("p", link.token).toString()
                    .toRequestBody("application/json".toMediaType())
                val postReq = Request.Builder().url("$origin/n")
                    .post(postBody)
                    .header("Referer", doc.location())
                    .header("Origin", origin)
                    .header("X-CSRF-TOKEN", csrf)
                    .header("X-Requested-With", "XMLHttpRequest")
                    .header("Accept", "application/json")
                    .header("User-Agent", TV_BROWSER_UA)
                    .build()
                val tokenResp = JSONObject(sessionHttp.fetch(postReq).toString(Charsets.UTF_8))
                val target = "$origin/n/${enc(tokenResp.getString("x"))}"
                resolvePublicVoeStream(target, doc.location())
            }
            if (stream != null) return@withContext stream
        }
        null
    }

    suspend fun resolveAniWorld(media: TvMedia, season: Int, episode: Int): Pair<TvStream?, TvProviderCandidate?> =
        withContext(Dispatchers.IO) {
            if (!media.isJapaneseAnimeTv()) return@withContext null to null
            val base = ANIWORLD_BASE
            val cacheKey = "aniworld:${media.key}"
            val slug = slugify(media.title)
            val index = titleCache[cacheKey]?.let { url ->
                attemptOrNull { fetchDoc(url, base) }?.takeIf { tvAniWorldTitleMatches(it, media) }
            } ?: run {
                val direct = if (slug.isNotBlank()) attemptOrNull { fetchDoc("$base/anime/$slug", base) }
                    ?.takeIf { tvAniWorldTitleMatches(it, media) } else null
                direct ?: run {
                    val searchDoc = attemptOrNull { fetchDoc("$base/suche?term=${enc(media.title)}", base) }
                    val candidates = searchDoc?.let { tvAniWorldSearchCandidates(it, base) }.orEmpty()
                    var matched: Document? = null
                    for (url in candidates.take(6)) {
                        currentCoroutineContext().ensureActive()
                        val page = attemptOrNull { fetchDoc(url, base) } ?: continue
                        if (tvAniWorldTitleMatches(page, media)) {
                            matched = page
                            break
                        }
                    }
                    matched ?: return@withContext null to null
                }
            }
            titleCache[cacheKey] = index.location()
            val siteSeasons = index.select("a[href]").mapNotNull {
                ownedUrl(it.absUrl("href"), base, Regex("/anime/(?:stream/)?[^/]+/staffel-[1-9][0-9]*"))
            }.distinct().sortedBy { it.substringAfterLast("staffel-").toIntOrNull() ?: Int.MAX_VALUE }
            val sUrl = siteSeasons.firstOrNull { it.endsWith("/staffel-${season.coerceAtLeast(1)}") }
                ?: siteSeasons.firstOrNull() ?: return@withContext null to null
            val sDoc = attemptOrNull { fetchDoc(sUrl, index.location()) } ?: return@withContext null to null
            val sPath = runCatching { URI(sUrl).path }.getOrNull().orEmpty()
            val epUrls = sDoc.select("a[href]").mapNotNull {
                ownedUrl(it.absUrl("href"), base, Regex(Regex.escape(sPath) + "/episode-[1-9][0-9]*"))
            }.distinct().sortedBy { it.substringAfterLast("episode-").toIntOrNull() ?: Int.MAX_VALUE }
            val epUrl = epUrls.firstOrNull { it.endsWith("/episode-${episode.coerceAtLeast(1)}") }
                ?: return@withContext null to null
            val epDoc = attemptOrNull { fetchDoc(epUrl, sUrl) } ?: return@withContext null to null
            val links = tvAniWorldLinks(epDoc)
            for (link in links.filter { it.server.equals("VOE", true) }.take(3)) {
                currentCoroutineContext().ensureActive()
                val stream = attemptOrNull { resolvePublicVoeStream(link.url, epDoc.location()) }
                if (stream != null) return@withContext stream to null
            }
            val fallback = links.firstOrNull()?.let {
                TvProviderCandidate("AniWorld / ${it.server}", it.url, epDoc.location())
            }
            null to fallback
        }

    suspend fun resolveMiruroEmbed(media: TvMedia, episode: Int): TvProviderCandidate? = withContext(Dispatchers.IO) {
        if (!media.isJapaneseAnimeTv()) return@withContext null
        val entries = loadMiruroSitemap()
        if (entries.isEmpty()) return@withContext null
        val targetNorm = normalizeText(media.title)
        val candidates = entries.filter { (_, slug) ->
            val sn = normalizeText(slug.replace('-', ' '))
            sn == targetNorm || (targetNorm.length >= 4 && (sn.contains(targetNorm) || targetNorm.contains(sn)))
        }.take(6)
        for ((id, slug) in candidates) {
            currentCoroutineContext().ensureActive()
            val infoHtml = attemptOrNull {
                sessionHttp.fetch(getReq("$MIRURO_BASE/info/$id/$slug", "$MIRURO_BASE/")).toString(Charsets.UTF_8)
            } ?: continue
            val normTitle = normalizeText(media.title)
            val h1 = Jsoup.parse(infoHtml).selectFirst("h1")?.text().orEmpty()
            if (normalizeText(h1) != normTitle && !infoHtml.contains(media.title, ignoreCase = true)) continue
            if (media.year.length == 4 && media.year !in infoHtml) continue
            val watchUrl = "$MIRURO_BASE/watch/$id/$slug?ep=${episode.coerceAtLeast(1)}"
            return@withContext TvProviderCandidate("Miruro", watchUrl, "$MIRURO_BASE/")
        }
        null
    }

    suspend fun resolveIndianEmbeds(media: TvMedia, season: Int, episode: Int): List<TvProviderCandidate> =
        withContext(Dispatchers.IO) {
            if (!media.isIndianTitle()) return@withContext emptyList()
            val out = mutableListOf<TvProviderCandidate>()
            // HiMovies
            attemptOrNull {
                val base = HIMOVIES_BASE
                val q = enc(media.title.trim()).lowercase(Locale.ROOT).replace('+', '-')
                val search = fetchDoc("$base/search/$q", base)
                val titleUrl = tvFindIndianTitle(search, base, media, hiMovies = true) ?: return@attemptOrNull
                val id = URI(titleUrl).path.substringAfterLast('-').takeIf { it.matches(Regex("[A-Za-z0-9]{3,40}")) }
                    ?: return@attemptOrNull
                val route = if (media.type == TvMediaType.MOVIE) "/ajax/episode/list/$id" else {
                    val sDoc = fetchDoc("$base/ajax/season/list/$id", titleUrl)
                    val sId = tvHiMoviesNumberedId(sDoc, ".ss-item[data-id]", "Season", season.coerceAtLeast(1))
                        ?: return@attemptOrNull
                    val eDoc = fetchDoc("$base/ajax/season/episodes/$sId", titleUrl)
                    val eId = tvHiMoviesNumberedId(eDoc, ".eps-item[data-id]", "Eps", episode.coerceAtLeast(1))
                        ?: return@attemptOrNull
                    "/ajax/episode/servers/$eId"
                }
                val sList = fetchDoc(base + route, titleUrl)
                for (item in sList.select(".link-item[data-id]").take(3)) {
                    val sid = item.attr("data-id").takeIf { it.matches(Regex("[A-Za-z0-9]{3,40}")) } ?: continue
                    val name = item.text().trim().takeIf { it.length in 1..40 } ?: continue
                    val raw = sessionHttp.fetch(getReq("$base/ajax/episode/sources/$sid", titleUrl)).toString(Charsets.UTF_8)
                    val link = verifiedIndianPlayerUrl(JSONObject(raw).optString("link")) ?: continue
                    out += TvProviderCandidate("HiMovies / $name", link, "$base/")
                }
            }
            // CineGo
            attemptOrNull {
                val base = CINEGO_BASE
                val search = fetchDoc("$base/search?keyword=${enc(media.title.trim())}", base)
                val titleUrl = tvFindIndianTitle(search, base, media, hiMovies = false) ?: return@attemptOrNull
                val watch = if (media.type == TvMediaType.TV) "${titleUrl.trimEnd('/')}/${season.coerceAtLeast(1)}-${episode.coerceAtLeast(1)}/" else titleUrl
                val detail = fetchDoc(watch, titleUrl)
                val plRegex = Regex("""\bconst\s+pl_url\s*=\s*['"]([^'"]+)['"]""")
                val action = detail.select("script").firstNotNullOfOrNull { plRegex.find(it.data())?.groupValues?.get(1) }
                    ?.let { ownedUrl(it, base, Regex("/ajax/ajax\\.php")) } ?: return@attemptOrNull
                val srvDoc = fetchDoc(action, watch)
                for (item in srvDoc.select(".sv-item[data-id][data-srv]").take(3)) {
                    val link = verifiedIndianPlayerUrl(item.attr("data-id")) ?: continue
                    val label = item.attr("data-srv").trim().takeIf { it.length in 1..40 } ?: continue
                    out += TvProviderCandidate("CineGo / $label", link, "$base/")
                }
            }
            out.distinctBy { it.embedUrl }
        }

    private suspend fun resolvePublicVoeStream(url: String, referer: String): TvStream? {
        val initial = fetchDoc(url, referer)
        val doc = followVoeRelay(initial, url)
        val config = decodeTvVoeConfig(doc) ?: return null
        val source = config.optString("source").takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?: return null
        val mime = if (source.substringBefore('?').endsWith(".m3u8", true)) "application/x-mpegURL" else "video/mp4"
        return TvStream(
            url = source,
            mime = mime,
            referer = doc.location(),
            userAgent = TV_BROWSER_UA,
        )
    }

    private suspend fun followVoeRelay(initial: Document, referer: String): Document {
        val from = runCatching { URI(initial.location()) }.getOrNull() ?: return initial
        val fromHost = from.host?.lowercase()?.removePrefix("www.").orEmpty()
        if (fromHost.isBlank()) return initial
        val raw = Regex("window\\.location\\.href\\s*=\\s*['\"](https://[^'\"]+)['\"]")
            .find(initial.html())?.groupValues?.get(1) ?: return initial
        val to = runCatching { URI(raw) }.getOrNull() ?: return initial
        val host = to.host?.lowercase().orEmpty()
        if (to.scheme != "https" || to.userInfo != null || from.rawPath != to.rawPath || host.isBlank()) return initial
        return fetchDoc(to.toString(), referer)
    }

    private suspend fun loadMiruroSitemap(): List<Pair<String, String>> {
        miruroSitemapCache?.takeIf { System.nanoTime() - it.first < 900_000_000_000L }?.let { return it.second }
        val xml = withTimeoutOrNull(6_000L) {
            attemptOrNull { sessionHttp.fetch(getReq("$MIRURO_BASE/sitemaps/anime.xml", "$MIRURO_BASE/"), limit = 4 * 1024 * 1024).toString(Charsets.UTF_8) }
        } ?: return emptyList()
        val marker = "/info/"
        val parsed = ArrayList<Pair<String, String>>(1024)
        var pos = 0
        while (true) {
            val idx = xml.indexOf(marker, pos)
            if (idx < 0) break
            val start = idx + marker.length
            val end = xml.indexOf('<', start)
            if (end <= start) break
            val tail = xml.substring(start, end).trim()
            val slash = tail.indexOf('/')
            if (slash > 0) {
                val id = tail.substring(0, slash)
                val slug = tail.substring(slash + 1).substringBefore('/').substringBefore('?')
                if (id.all(Char::isDigit) && slug.isNotBlank()) parsed += id to slug
            }
            pos = end + 1
        }
        if (parsed.isNotEmpty()) miruroSitemapCache = System.nanoTime() to parsed
        return parsed
    }

    internal suspend fun fetchDoc(url: String, referer: String): Document {
        val (finalUrl, bytes) = sessionHttp.fetchWithFinalUrl(getReq(url, referer))
        return Jsoup.parse(bytes.toString(Charsets.UTF_8), finalUrl)
    }

    private fun getReq(url: String, referer: String): Request =
        Request.Builder().url(url)
            .header("Referer", referer)
            .header("User-Agent", TV_BROWSER_UA)
            .header("Accept", "text/html,application/json,*/*")
            .build()

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")

    private fun slugify(title: String): String =
        Normalizer.normalize(title.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}"), "")
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')

    private companion object {
        const val RAMOFLIX_BASE = "https://ramoflix.org"
        const val VIXSRC_BASE = "https://vixsrc.to"
        const val FILMO_BASE = "https://filmo.to"
        const val ANIWORLD_BASE = "https://aniworld.to"
        const val MIRURO_BASE = "https://www.miruro.tv"
        const val HIMOVIES_BASE = "https://himovies.bz"
        const val CINEGO_BASE = "https://cinego.ws"
        const val TV_BROWSER_UA = TV_DIRECT_BROWSER_UA
        val INDIAN_PLAYER_HOSTS = setOf(
            "moviesapi.to", "megacloudx.net", "vidfast.vc", "vidfast.pro", "vixsrc.to",
            "vidsrcme.ru", "vidsrc.cc", "vidsrc.sh", "primesrc.me", "player.vidlove.cc",
        )

        fun verifiedIndianPlayerUrl(value: String): String? = runCatching {
            val uri = URI(value)
            value.takeIf {
                uri.scheme == "https" && uri.userInfo == null &&
                    uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") in INDIAN_PLAYER_HOSTS
            }
        }.getOrNull()
    }
}

internal fun tvRamoflixEmbeds(
    page: Document,
    media: TvMedia,
    season: Int,
    episode: Int,
): List<TvProviderCandidate> {
    val series = media.type == TvMediaType.TV
    val variable = if (series) "Episodes" else "Servers"
    val script = page.getElementById(if (series) "episodes-js-extra" else "servers-js-extra")?.data()
        ?: return emptyList()
    val raw = Regex("""var\s+$variable\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
        .find(script)?.groupValues?.get(1) ?: return emptyList()
    val config = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
    if (config.optString(if (series) "tvid" else "id") != media.id.toString()) return emptyList()
    val origin = URI(page.location())
    if (origin.scheme != "https" || origin.host != "ramoflix.org" || origin.userInfo != null) return emptyList()
    return page.select("#servers .server").mapNotNull { server ->
        val name = server.text().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val link = if (series) {
            val post = config.optString("post_id").takeIf { it.matches(Regex("[0-9]+")) } ?: return@mapNotNull null
            val key = server.attr("data-load-embed-host").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val encoded = URLEncoder.encode(key, "UTF-8")
            "https://ramoflix.org/?player_tv=$post&s=$season&e=$episode&sv=$encoded&tv=true"
        } else {
            val key = Regex("""loadServer\(\s*([A-Za-z0-9_]+)\s*\)""")
                .find(server.attr("onclick"))?.groupValues?.get(1) ?: return@mapNotNull null
            config.optString(key)
        }
        val url = runCatching { URI(link) }.getOrNull() ?: return@mapNotNull null
        val host = url.host?.lowercase(Locale.ROOT)?.removePrefix("www.")
        if (url.scheme != "https" || host.isNullOrBlank() || url.userInfo != null ||
            url.path == "/api/movie.php" || host == "cinesrc.st") {
            return@mapNotNull null
        }
        val key = if (series) server.attr("data-load-embed-host").lowercase(Locale.ROOT)
        else Regex("""loadServer\(\s*([A-Za-z0-9_]+)\s*\)""").find(server.attr("onclick"))?.groupValues?.get(1)?.lowercase(Locale.ROOT).orEmpty()
        val priority = when {
            key == "movieclub" || name.equals("111movies", true) -> 0
            key == "vidlink" || name.equals("Videasy", true) -> 1
            else -> 2
        }
        priority to TvProviderCandidate("Ramoflix / $name", link, page.location())
    }.sortedBy { it.first }.map { it.second }.distinctBy { it.embedUrl }
}

internal fun TvMedia.isJapaneseAnimeTv(): Boolean =
    type == TvMediaType.TV && originalLanguage.equals("ja", true) &&
        genres.any { it.equals("Animation", true) || it.equals("Anime", true) }

internal fun TvMedia.isIndianTitle(): Boolean =
    originalLanguage.lowercase(Locale.ROOT) in setOf(
        "as", "bn", "bho", "gu", "hi", "kn", "kok", "ks", "mai", "ml", "mni", "mr", "ne", "or", "pa", "sa", "sd", "ta", "te", "ur",
    )

internal fun normalizeText(value: String): String =
    Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}"), "")
        .replace(Regex("[^\\p{L}\\p{N}]"), "")

internal fun ownedUrl(raw: String, base: String, path: Regex): String? = runCatching {
    val origin = URI(base)
    val resolved = origin.resolve(raw)
    resolved.takeIf {
        it.scheme == "https" && it.host?.equals(origin.host, true) == true &&
            it.userInfo == null && path.matches(it.path)
    }?.toString()
}.getOrNull()

internal fun tvFilmoTitleMatches(page: Document, media: TvMedia, allowMissingYear: Boolean = false): Boolean {
    val visible = normalizeText(page.selectFirst("h1")?.text().orEmpty())
    if (visible.isBlank() || visible != normalizeText(media.title)) return false
    val year = media.year.trim().take(4)
    return if (year.length == 4 && year.all(Char::isDigit)) {
        page.select(".ft-meta-label").any { it.text().trim() == year }
    } else {
        allowMissingYear
    }
}

internal fun tvFilmoLinks(page: Document): List<TvDirectLink> = page.select(".provider-row").flatMap { row ->
    val language = when (row.selectFirst(".provider-row__lang")?.text()?.lowercase(Locale.ROOT)) {
        "english" -> "en"
        "deutsch", "german" -> "de"
        "español", "spanish" -> "es"
        else -> return@flatMap emptyList()
    }
    row.select("[data-provider-chip][data-p]").mapNotNull { chip ->
        val name = chip.selectFirst(".provider-chip__name")?.text().orEmpty()
        val token = chip.attr("data-p").takeIf(String::isNotBlank) ?: return@mapNotNull null
        if (name !in setOf("VOE", "Byse")) null else TvDirectLink(name, language, page.location(), token)
    }
}.distinctBy { "${it.language}:${it.server}:${it.token.take(12)}" }

internal fun tvAniWorldSearchCandidates(page: Document, base: String): List<String> =
    page.select("a.show-cover[href], .show-cover[href], a[href^=/anime/]").mapNotNull { anchor ->
        ownedUrl(anchor.absUrl("href").ifBlank { anchor.attr("href") }, base, Regex("/anime/(?:stream/)?[^/]+"))
    }.distinct()

internal fun tvAniWorldTitleMatches(page: Document, media: TvMedia): Boolean {
    val imdb = (page.select("a[data-imdb]").map { it.attr("data-imdb") } +
        page.select("a[href*=imdb.com/title/]").mapNotNull { Regex("tt[0-9]+").find(it.attr("href"))?.value })
        .filter { it.matches(Regex("tt[0-9]+")) }.distinct()
    if (media.imdbId.isNotBlank() && imdb.isNotEmpty()) return media.imdbId in imdb
    val title = page.selectFirst("h1") ?: return false
    val matchesTitle = (listOf(title.text()) + title.attr("data-alternativeTitles").split(','))
        .any { normalizeText(it) == normalizeText(media.title) }
    val year = media.year.take(4)
    return matchesTitle && (year.length != 4 || page.select("a[href*=/jahr/]").any { it.text().trim() == year })
}

internal fun tvAniWorldLinks(page: Document): List<TvDirectLink> {
    val supported = setOf("VOE", "Doodstream", "Filemoon", "Vidmoly")
    val modern = page.select("#episode-links [data-play-url]").mapNotNull { button ->
        val name = button.attr("data-provider-name").trim()
        if (name !in supported) return@mapNotNull null
        val audio = when (button.attr("data-track-key").lowercase(Locale.ROOT).trim()) {
            "de" -> "de"
            "ja+en" -> "ja-en"
            "ja+de" -> "ja-de"
            else -> when (button.attr("data-language-id").trim()) {
                "1" -> "de"
                "2" -> "ja-en"
                "3" -> "ja-de"
                else -> return@mapNotNull null
            }
        }
        val url = ownedUrl(button.absUrl("data-play-url").ifBlank { button.attr("data-play-url") }, page.location(), Regex("/r"))
            ?: return@mapNotNull null
        TvDirectLink(name, audio, url)
    }
    if (modern.isNotEmpty()) return modern.distinctBy { "${it.language}:${it.server}" }.sortedBy { if (it.server.equals("VOE", true)) 0 else 1 }
    return page.select(".hosterSiteVideo li[data-link-target]").mapNotNull { link ->
        val name = link.selectFirst("h4")?.text().orEmpty()
        val audio = when (link.attr("data-lang-key")) { "1" -> "de"; "2" -> "ja-en"; "3" -> "ja-de"; else -> return@mapNotNull null }
        val url = ownedUrl(link.attr("data-link-target"), page.location(), Regex("/redirect/[0-9]+")) ?: return@mapNotNull null
        if (name !in supported) null else TvDirectLink(name, audio, url)
    }.distinctBy { "${it.language}:${it.server}" }
}

internal fun tvFindIndianTitle(doc: Document, base: String, media: TvMedia, hiMovies: Boolean): String? {
    val type = if (media.type == TvMediaType.MOVIE) "movie" else if (hiMovies) "tv" else "series"
    val path = Regex("/$type/[^/]+/?")
    val expected = normalizeText(media.title)
    val year = media.year.take(4).takeIf { it.length == 4 && it.all(Char::isDigit) }
    val dates = if (hiMovies) ".fdi-item" else ".film-info .item"
    return doc.select(if (hiMovies) ".flw-item" else ".item-film").mapNotNull { card ->
        val anchor = card.selectFirst(".film-name a[href]") ?: return@mapNotNull null
        if (normalizeText(anchor.text()) != expected) return@mapNotNull null
        if (year != null) {
            val years = card.select(dates).map { it.text().trim() }.filter { it.matches(Regex("(?:18|19|20)[0-9]{2}")) }
            if (years.isNotEmpty() && year !in years) return@mapNotNull null
        }
        ownedUrl(anchor.attr("href"), base, path)
    }.distinct().firstOrNull()
}

internal fun tvHiMoviesNumberedId(doc: Document, selector: String, label: String, number: Int): String? {
    val cue = Regex("^${Regex.escape(label)}\\s+([0-9]+)(?:\\s*:|\\s*$)", RegexOption.IGNORE_CASE)
    return doc.select(selector).firstNotNullOfOrNull { item ->
        val text = item.attr("title").ifBlank(item::text)
        item.attr("data-id").takeIf {
            cue.find(text)?.groupValues?.get(1)?.toIntOrNull() == number && it.matches(Regex("[A-Za-z0-9]{3,40}"))
        }
    }
}

/** Decodes VOE's public JSON-in-script payload without executing remote JavaScript. */
internal fun decodeTvVoeConfig(page: Document): JSONObject? {
    val raw = page.select("script[type=application/json]").firstNotNullOfOrNull { script ->
        val text = script.data().trim()
        runCatching {
            val arr = JSONArray(text)
            if (arr.length() > 0) arr.optString(0).takeIf { it.length > 20 } else null
        }.getOrNull()
    } ?: return null
    return runCatching {
        val rot = buildString(raw.length) {
            for (c in raw) {
                append(
                    when (c) {
                        in 'A'..'Z' -> ('A'.code + (c.code - 'A'.code + 13) % 26).toChar()
                        in 'a'..'z' -> ('a'.code + (c.code - 'a'.code + 13) % 26).toChar()
                        else -> c
                    },
                )
            }
        }
        val stripped = rot.replace(Regex("@\\$|\\^\\^|~@|%\\?|\\*~|!!|#&"), "")
        val b1 = String(Base64.getDecoder().decode(stripped), Charsets.ISO_8859_1)
        val shifted = buildString(b1.length) { for (c in b1) append((c.code - 3).toChar()) }
        val reversed = shifted.reversed()
        val jsonText = String(Base64.getDecoder().decode(reversed), Charsets.UTF_8)
        JSONObject(jsonText)
    }.getOrNull()
}
