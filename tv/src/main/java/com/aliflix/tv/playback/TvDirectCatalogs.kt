package com.aliflix.tv.playback

import com.aliflix.app.player.InMemorySessionCookieJar
import com.aliflix.app.player.SharedCatalogueLink
import com.aliflix.app.player.decodeSharedVoeConfig
import com.aliflix.app.player.extractSharedVoeRelayUrl
import com.aliflix.app.player.normalizeCatalogueTitle
import com.aliflix.app.player.orderAniworldLinksByLanguage
import com.aliflix.app.player.ownedCatalogueUrl
import com.aliflix.app.player.selectFilmoVoeLinksByLanguage
import com.aliflix.app.player.selectSerienstreamLinksByLanguage
import com.aliflix.app.player.sharedAniworldPlaybackLinks
import com.aliflix.app.player.sharedAniworldSearchCandidates
import com.aliflix.app.player.sharedAniworldTitleMatches
import com.aliflix.app.player.sharedCatalogueReleaseMatches
import com.aliflix.app.player.sharedExtractCinegoPlayersAction
import com.aliflix.app.player.sharedExtractRamoflixGetPlayTvUrl
import com.aliflix.app.player.sharedExtractRamoflixPlayTarget
import com.aliflix.app.player.sharedFilmoPlaybackLinks
import com.aliflix.app.player.sharedFilmoTitleMatches
import com.aliflix.app.player.sharedFindCatalogueTitle
import com.aliflix.app.player.sharedHiMoviesNumberedId
import com.aliflix.app.player.sharedParseCinegoServers
import com.aliflix.app.player.sharedParseHiMoviesServers
import com.aliflix.app.player.sharedParseMiruroSitemapEntries
import com.aliflix.app.player.sharedRamoflixPageEmbeds
import com.aliflix.app.player.sharedRamoflixTitleLinks
import com.aliflix.app.player.sharedSerienstreamLinks
import com.aliflix.app.player.sharedSerienstreamTitleCandidates
import com.aliflix.app.player.sharedSerienstreamTitleMatches
import com.aliflix.app.player.slugifyCatalogueTitle
import com.aliflix.app.player.verifiedCataloguePlayerUrl
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvMediaType
import com.aliflix.tv.data.TvSubtitleOption
import com.aliflix.tv.data.fetch
import com.aliflix.tv.data.fetchWithFinalUrl
import com.aliflix.tv.data.isHearingImpairedName
import com.aliflix.tv.data.isPartialSubtitleName
import com.aliflix.tv.data.subtitleLanguage
import com.aliflix.tvlink.TvStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal typealias TvSessionCookieJar = InMemorySessionCookieJar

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

internal fun languageMatches(candidate: String, originalLanguage: String): Boolean =
    com.aliflix.app.player.languageMatches(candidate, originalLanguage)

internal fun selectTvFilmoLinks(
    links: List<TvDirectLink>,
    originalLanguage: String,
): List<Pair<TvDirectLink, Boolean>> =
    selectFilmoVoeLinksByLanguage(
        links.map { SharedCatalogueLink(it.server, it.language, it.url, it.token) },
        originalLanguage,
    ).map { (shared, matched) ->
        TvDirectLink(shared.server, shared.language, shared.url, shared.token) to matched
    }

internal fun parsePunkflixResponse(jsonText: String, originalLanguage: String): TvDirectStreamHit? {
    val parsed = com.aliflix.app.player.parsePunkflixJson(jsonText, originalLanguage) ?: return null
    val subtitles = parsed.subtitles.mapNotNull { sub ->
        val subUri = runCatching { URI(sub.url) }.getOrNull() ?: return@mapNotNull null
        val langCode = subtitleLanguage(sub.rawLanguage)
        if (langCode.length !in 2..3) return@mapNotNull null
        if (isPartialSubtitleName(sub.title) || isPartialSubtitleName(sub.url)) return@mapNotNull null
        TvSubtitleOption(
            id = "punkflix:${sub.url}",
            languageCode = langCode,
            languageName = sub.title.ifBlank { langCode.uppercase(Locale.ROOT) },
            releaseName = "Stream · ${sub.title.ifBlank { langCode.uppercase(Locale.ROOT) }}",
            fileName = subUri.path.substringAfterLast('/').ifBlank { "$langCode.vtt" },
            hearingImpaired = sub.hearingImpaired || isHearingImpairedName(sub.title),
            downloadToken = "",
            hashMatched = true,
            directUrl = sub.url,
            referer = com.aliflix.app.player.PUNKFLIX_REFERER,
            exactMuxed = true,
            source = "punkflix",
        )
    }.distinctBy { it.directUrl }
    return TvDirectStreamHit(
        label = "Punkflix",
        stream = TvStream(
            url = parsed.url,
            mime = parsed.mimeType,
            referer = parsed.referer,
            userAgent = TV_DIRECT_BROWSER_UA,
        ),
        matchesOriginalAudio = parsed.matchesOriginalAudio,
        subtitles = subtitles,
        durationMs = parsed.durationMs,
    )
}

internal fun parseVixSrcMasterUrl(embedHtml: String): String? =
    com.aliflix.app.player.parseVixSrcMasterUrl(embedHtml)

internal fun rewriteVixSrcMasterAudio(playlist: String, originalLanguage: String): Pair<String, Boolean> =
    com.aliflix.app.player.rewriteVixSrcMasterAudio(playlist, originalLanguage)

private const val TV_DIRECT_BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

/**
 * Zero-WebView pure-HTTP fast streaming source resolvers backed by `:tv-link`'s shared parsers & OkHttp pool:
 * - Punkflix (`punkflix.net`) & VixSrc (`vixsrc.to`, including direct embed URL override for HiMovies/CineGo `AKCloud`)
 * - Filmo (`filmo.to`) for Movies (public VOE config decode -> direct HLS/MP4, multi-language including Hindi/international)
 * - Serienstream (`serienstream.to`) for TV Series (public VOE config decode -> direct HLS/MP4, skips verification gates cleanly)
 * - AniWorld (`aniworld.to`) & Miruro (`www.miruro.tv`) for Japanese Anime TV (original-language-first audio ranking)
 * - HiMovies (`himovies.bz`), CineGo (`cinego.ws`), & Ramoflix (`ramoflix.org`) with ±2 year runtime-corroborated matching
 */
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
        embedUrlOverride: String? = null,
        labelOverride: String = "VixSrc",
    ): TvDirectStreamHit? = withContext(Dispatchers.IO) {
        val embedUrl = if (!embedUrlOverride.isNullOrBlank()) {
            val overrideUri = runCatching { URI(embedUrlOverride) }.getOrNull() ?: return@withContext null
            if (overrideUri.scheme != "https" || overrideUri.userInfo != null ||
                !overrideUri.host.orEmpty().lowercase(Locale.ROOT).removePrefix("www.").equals("vixsrc.to", true)
            ) {
                return@withContext null
            }
            overrideUri.toString()
        } else {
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
            embedUri.toString()
        }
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
            label = labelOverride,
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
        val links = sharedRamoflixTitleLinks(results, RAMOFLIX_BASE).take(12)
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
                                val getPlaySrc = sharedExtractRamoflixGetPlayTvUrl(hop1Bytes.toString(Charsets.UTF_8), hop1Url)
                                    ?: return@withTimeoutOrNull candidate
                                val hop2Bytes = sessionHttp.fetch(getReq(getPlaySrc, hop1Url), limit = 64 * 1024)
                                val target = sharedExtractRamoflixPlayTarget(hop2Bytes.toString(Charsets.UTF_8), getPlaySrc)
                                    ?: return@withTimeoutOrNull candidate
                                candidate.copy(embedUrl = target, referer = "$RAMOFLIX_BASE/")
                            }
                        } ?: candidate
                    }
                }
            }.awaitAll()
        }

    suspend fun resolveFilmo(media: TvMedia): TvDirectStreamHit? = withContext(Dispatchers.IO) {
        if (media.type != TvMediaType.MOVIE) return@withContext null
        val base = FILMO_BASE
        val cacheKey = "filmo:${media.key}"
        val slug = slugifyCatalogueTitle(media.title)
        val cachedUrl = titleCache[cacheKey]
        val directDoc = (cachedUrl ?: if (slug.isNotBlank()) "$base/movies/$slug" else null)?.let { url ->
            attemptOrNull { fetchDoc(url, base) }?.takeIf { tvFilmoTitleMatches(it, media, allowMissingYear = true, maxYearDelta = 1) }
        }
        val doc = directDoc ?: run {
            val queries = listOf(media.title, media.originalTitle).map { it.trim() }.filter { it.isNotBlank() }.distinct()
            val candidateUrls = linkedSetOf<String>()
            for (query in queries) {
                val suggestJson = attemptOrNull {
                    sessionHttp.fetch(getReq("$base/search/suggest?q=${enc(query)}", base)).toString(Charsets.UTF_8)
                } ?: continue
                val movies = runCatching { JSONObject(suggestJson).optJSONArray("movies") }.getOrNull() ?: continue
                for (i in 0 until minOf(movies.length(), 8)) {
                    val raw = movies.optJSONObject(i)?.optString("url").orEmpty()
                    ownedCatalogueUrl(raw, base, Regex("/movies/[^/]+"))?.let(candidateUrls::add)
                }
            }
            if (candidateUrls.isEmpty()) return@withContext null
            val exactMatches = mutableListOf<Document>()
            val nearMatches = mutableListOf<Document>()
            val missingYearMatches = mutableListOf<Document>()
            for (url in candidateUrls.take(10)) {
                currentCoroutineContext().ensureActive()
                val candidate = attemptOrNull { fetchDoc(url, base) } ?: continue
                when {
                    tvFilmoTitleMatches(candidate, media, allowMissingYear = false, maxYearDelta = 0) -> {
                        exactMatches += candidate
                        break
                    }
                    tvFilmoTitleMatches(candidate, media, allowMissingYear = false, maxYearDelta = 1) -> {
                        nearMatches += candidate
                    }
                    media.year.trim().take(4).length != 4 && tvFilmoTitleMatches(candidate, media, allowMissingYear = true) -> {
                        missingYearMatches += candidate
                    }
                }
            }
            exactMatches.firstOrNull()
                ?: nearMatches.singleOrNull()
                ?: missingYearMatches.singleOrNull()
                ?: return@withContext null
        }
        titleCache[cacheKey] = doc.location()
        val links = selectTvFilmoLinks(tvFilmoLinks(doc), media.originalLanguage)
        val csrf = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: return@withContext null
        val docUri = runCatching { URI(doc.location()) }.getOrNull() ?: return@withContext null
        val origin = "${docUri.scheme}://${docUri.rawAuthority}"
        for ((link, matchesOriginal) in links.take(3)) {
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
            if (stream != null) {
                return@withContext TvDirectStreamHit(
                    label = "Filmo",
                    stream = stream,
                    matchesOriginalAudio = matchesOriginal,
                )
            }
        }
        null
    }

    /**
     * Pure-HTTP Serienstream (`serienstream.to`) resolver for TV series using public VOE config decoding.
     * Skips cleanly when human verification (`frameBridge` / HTTP 403) is required — never bypasses gates.
     */
    suspend fun resolveSerienstream(media: TvMedia, season: Int, episode: Int): TvDirectStreamHit? =
        withContext(Dispatchers.IO) {
            if (media.type != TvMediaType.TV) return@withContext null
            val base = SERIENSTREAM_BASE
            val cacheKey = "serienstream:${media.key}"
            val slug = slugifyCatalogueTitle(media.title)
            val titleUrl = titleCache[cacheKey] ?: run {
                val direct = if (slug.isNotBlank()) "$base/serie/$slug" else null
                val directOk = direct != null && attemptOrNull { fetchDoc(direct, base) }
                    ?.let { tvSerienstreamTitleMatches(it, media) } == true
                if (directOk) {
                    direct
                } else {
                    val searchDoc = attemptOrNull { fetchDoc("$base/suche?term=${enc(media.title)}", base) }
                        ?: return@withContext null
                    val candidates = sharedSerienstreamTitleCandidates(searchDoc, media.title)
                    var matched: String? = null
                    for (url in candidates.take(6)) {
                        currentCoroutineContext().ensureActive()
                        val page = attemptOrNull { fetchDoc(url, base) } ?: continue
                        if (tvSerienstreamTitleMatches(page, media)) {
                            matched = url
                            break
                        }
                    }
                    matched ?: return@withContext null
                }
            }
            titleCache[cacheKey] = titleUrl
            val epUrl = "${titleUrl.trimEnd('/')}/staffel-${season.coerceAtLeast(1)}/episode-${episode.coerceAtLeast(1)}"
            val epDoc = attemptOrNull { fetchDoc(epUrl, titleUrl) } ?: return@withContext null
            val ordered = selectSerienstreamLinksByLanguage(sharedSerienstreamLinks(epDoc), media.originalLanguage)
            for ((link, matchesOriginal) in ordered.take(2)) {
                currentCoroutineContext().ensureActive()
                val stream = attemptOrNull {
                    val initial = fetchDoc(link.url, epDoc.location())
                    if (initial.html().contains("frameBridge", ignoreCase = true)) return@attemptOrNull null
                    val doc = followVoeRelay(initial, link.url)
                    val config = decodeTvVoeConfig(doc) ?: return@attemptOrNull null
                    val source = config.optString("source").takeIf { it.startsWith("https://") || it.startsWith("http://") }
                        ?: return@attemptOrNull null
                    val mime = if (source.substringBefore('?').endsWith(".m3u8", true)) "application/x-mpegURL" else "video/mp4"
                    TvStream(
                        url = source,
                        mime = mime,
                        referer = doc.location(),
                        userAgent = TV_BROWSER_UA,
                    )
                }
                if (stream != null) {
                    return@withContext TvDirectStreamHit(
                        label = "Serienstream",
                        stream = stream,
                        matchesOriginalAudio = matchesOriginal,
                    )
                }
            }
            null
        }

    suspend fun resolveAniWorld(media: TvMedia, season: Int, episode: Int): Pair<TvStream?, TvProviderCandidate?> =
        withContext(Dispatchers.IO) {
            if (!media.isJapaneseAnimeTv()) return@withContext null to null
            val base = ANIWORLD_BASE
            val cacheKey = "aniworld:${media.key}"
            val slug = slugifyCatalogueTitle(media.title)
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
                ownedCatalogueUrl(it.absUrl("href"), base, Regex("/anime/(?:stream/)?[^/]+/staffel-[1-9][0-9]*"))
            }.distinct().sortedBy { it.substringAfterLast("staffel-").toIntOrNull() ?: Int.MAX_VALUE }
            val sUrl = siteSeasons.firstOrNull { it.endsWith("/staffel-${season.coerceAtLeast(1)}") }
                ?: return@withContext null to null
            val sDoc = attemptOrNull { fetchDoc(sUrl, index.location()) } ?: return@withContext null to null
            val sPath = runCatching { URI(sUrl).path }.getOrNull().orEmpty()
            val epUrls = sDoc.select("a[href]").mapNotNull {
                ownedCatalogueUrl(it.absUrl("href"), base, Regex(Regex.escape(sPath) + "/episode-[1-9][0-9]*"))
            }.distinct().sortedBy { it.substringAfterLast("episode-").toIntOrNull() ?: Int.MAX_VALUE }
            val epUrl = epUrls.firstOrNull { it.endsWith("/episode-${episode.coerceAtLeast(1)}") }
                ?: return@withContext null to null
            val epDoc = attemptOrNull { fetchDoc(epUrl, sUrl) } ?: return@withContext null to null
            // Prefer original Japanese audio (`ja-en` / `ja-de`) before German dub (`de`), and VOE first within each tier.
            val orderedLinks = orderAniworldLinksByLanguage(
                sharedAniworldPlaybackLinks(epDoc),
                desiredLanguage = media.originalLanguage.ifBlank { "ja" },
            )
            for (link in orderedLinks.filter { it.server.equals("VOE", true) }.take(3)) {
                currentCoroutineContext().ensureActive()
                val stream = attemptOrNull { resolvePublicVoeStream(link.url, epDoc.location()) }
                if (stream != null) return@withContext stream to null
            }
            val fallback = orderedLinks.firstOrNull()?.let {
                TvProviderCandidate("AniWorld / ${it.server}", it.url, epDoc.location())
            }
            null to fallback
        }

    suspend fun resolveMiruroEmbed(media: TvMedia, season: Int = 1, episode: Int): TvProviderCandidate? = withContext(Dispatchers.IO) {
        if (!media.isJapaneseAnimeTv()) return@withContext null
        val entries = loadMiruroSitemap()
        if (entries.isEmpty()) return@withContext null
        val targetNorm = normalizeCatalogueTitle(media.title)
        val cleanSeason = season.coerceAtLeast(1)
        val ordinal = when (cleanSeason) {
            2 -> "2nd"
            3 -> "3rd"
            else -> "${cleanSeason}th"
        }
        val seasonMatchRegex = Regex("(?i)(?:^|[^a-z0-9])(?:season[-\\s]?$cleanSeason|${ordinal}[-\\s]?season|s$cleanSeason|part[-\\s]?$cleanSeason)(?:[^a-z0-9]|$)")
        val otherSeasonRegex = Regex("(?i)(?:^|[^a-z0-9])(?:season[-\\s]?[2-9]|(?:2nd|3rd|[4-9]th)[-\\s]?season|part[-\\s]?[2-9]|ova|movie)(?:[^a-z0-9]|$)")
        val candidates = entries.filter { (_, slug) ->
            val sn = normalizeCatalogueTitle(slug.replace('-', ' '))
            sn == targetNorm || (targetNorm.length >= 4 && (sn.contains(targetNorm) || targetNorm.contains(sn)))
        }.sortedBy { (_, slug) ->
            val raw = slug.replace('-', ' ')
            when {
                cleanSeason > 1 && seasonMatchRegex.containsMatchIn(raw) -> 0
                cleanSeason == 1 && !otherSeasonRegex.containsMatchIn(raw) -> 0
                cleanSeason == 1 -> 2
                else -> 1
            }
        }.take(8)
        for ((id, slug) in candidates) {
            currentCoroutineContext().ensureActive()
            val rawSlug = slug.replace('-', ' ')
            if (cleanSeason > 1 && !seasonMatchRegex.containsMatchIn(rawSlug) && candidates.any { seasonMatchRegex.containsMatchIn(it.second.replace('-', ' ')) }) {
                continue
            }
            val infoHtml = attemptOrNull {
                sessionHttp.fetch(getReq("$MIRURO_BASE/info/$id/$slug", "$MIRURO_BASE/")).toString(Charsets.UTF_8)
            } ?: continue
            val normTitle = normalizeCatalogueTitle(media.title)
            val h1 = Jsoup.parse(infoHtml).selectFirst("h1")?.text().orEmpty()
            val normH1 = normalizeCatalogueTitle(h1)
            val titleOk = normH1 == normTitle ||
                (normTitle.length >= 4 && normH1.contains(normTitle)) ||
                infoHtml.contains(media.title, ignoreCase = true)
            if (!titleOk) continue
            if (cleanSeason == 1 && media.year.length == 4 && media.year !in infoHtml) continue
            val watchUrl = "$MIRURO_BASE/watch/$id/$slug?ep=${episode.coerceAtLeast(1)}"
            return@withContext TvProviderCandidate("Miruro", watchUrl, "$MIRURO_BASE/")
        }
        null
    }

    suspend fun resolveCatalogueEmbeds(media: TvMedia, season: Int, episode: Int): List<TvProviderCandidate> =
        withContext(Dispatchers.IO) {
            val out = mutableListOf<TvProviderCandidate>()
            // HiMovies — unified with Phone's festival-premiere ±2 year runtime fallback & AKCloud/UpCloud server ranking
            attemptOrNull {
                val base = HIMOVIES_BASE
                val q = slugifyCatalogueTitle(media.title).ifBlank { enc(media.title.trim()).lowercase(Locale.ROOT).replace('+', '-') }
                val search = fetchDoc("$base/search/$q", base)
                val verified = tvFindIndianTitle(search, base, media, hiMovies = true)
                val missingYear = if (verified == null) {
                    tvFindIndianTitle(search, base, media, hiMovies = true, allowMissingYear = true)
                } else null
                val nearYear = if (verified == null && missingYear == null) {
                    tvFindIndianTitle(search, base, media, hiMovies = true, maxYearDelta = if (media.type == TvMediaType.MOVIE) 2 else 1)
                } else null
                val titleUrl = verified ?: missingYear ?: nearYear ?: return@attemptOrNull
                if (missingYear != null && media.year.take(4).length == 4 &&
                    !sharedCatalogueReleaseMatches(fetchDoc(titleUrl, base), media.year, hiMovies = true)
                ) {
                    return@attemptOrNull
                }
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
                for (srv in sharedParseHiMoviesServers(sList, base, titleUrl).take(3)) {
                    val raw = attemptOrNull { sessionHttp.fetch(getReq(srv.url, titleUrl)).toString(Charsets.UTF_8) } ?: continue
                    val link = verifiedCataloguePlayerUrl(JSONObject(raw).optString("link"))
                        ?.let { com.aliflix.app.player.normalizeNativeEmbedUrl(it) } ?: continue
                    out += TvProviderCandidate("HiMovies / ${srv.server}", link, "$base/")
                }
            }
            // CineGo — unified with Phone's ±2 year runtime fallback & vixsrc/vidfast priority
            attemptOrNull {
                val base = CINEGO_BASE
                val search = fetchDoc("$base/search?keyword=${enc(media.title.trim())}", base)
                val verified = tvFindIndianTitle(search, base, media, hiMovies = false)
                val missingYear = if (verified == null) {
                    tvFindIndianTitle(search, base, media, hiMovies = false, allowMissingYear = true)
                } else null
                val nearYear = if (verified == null && missingYear == null) {
                    tvFindIndianTitle(search, base, media, hiMovies = false, maxYearDelta = if (media.type == TvMediaType.MOVIE) 2 else 1)
                } else null
                val titleUrl = verified ?: missingYear ?: nearYear ?: return@attemptOrNull
                val reqSeason = season.coerceAtLeast(1)
                val watch = if (media.type == TvMediaType.TV) "${titleUrl.trimEnd('/')}/$reqSeason-${episode.coerceAtLeast(1)}/" else titleUrl
                val detail = fetchDoc(watch, titleUrl)
                if (missingYear != null && media.year.take(4).length == 4 &&
                    !sharedCatalogueReleaseMatches(detail, media.year, hiMovies = false)
                ) {
                    return@attemptOrNull
                }
                if (media.type == TvMediaType.TV &&
                    (URI(detail.location()).path.trimEnd('/') != URI(watch).path.trimEnd('/') ||
                        detail.selectFirst("#current-ss")?.text()?.trim() != "Season $reqSeason")
                ) {
                    return@attemptOrNull
                }
                val action = sharedExtractCinegoPlayersAction(detail, base) ?: return@attemptOrNull
                val srvDoc = fetchDoc(action, watch)
                for (srv in sharedParseCinegoServers(srvDoc).take(3)) {
                    out += TvProviderCandidate("CineGo / ${srv.server}", srv.url, "$base/")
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
        val target = extractSharedVoeRelayUrl(initial) ?: return initial
        return fetchDoc(target, referer)
    }

    private suspend fun loadMiruroSitemap(): List<Pair<String, String>> {
        miruroSitemapCache?.takeIf { System.nanoTime() - it.first < 900_000_000_000L }?.let { return it.second }
        val xml = withTimeoutOrNull(6_000L) {
            attemptOrNull { sessionHttp.fetch(getReq("$MIRURO_BASE/sitemaps/anime.xml", "$MIRURO_BASE/"), limit = 4 * 1024 * 1024).toString(Charsets.UTF_8) }
        } ?: return emptyList()
        val parsed = withContext(Dispatchers.Default) { sharedParseMiruroSitemapEntries(xml) }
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

    private companion object {
        const val RAMOFLIX_BASE = "https://ramoflix.org"
        const val VIXSRC_BASE = "https://vixsrc.to"
        const val FILMO_BASE = "https://filmo.to"
        const val SERIENSTREAM_BASE = "https://serienstream.to"
        const val ANIWORLD_BASE = "https://aniworld.to"
        const val MIRURO_BASE = "https://www.miruro.tv"
        const val HIMOVIES_BASE = "https://himovies.bz"
        const val CINEGO_BASE = "https://cinego.ws"
        const val TV_BROWSER_UA = TV_DIRECT_BROWSER_UA
    }
}

internal fun tvRamoflixEmbeds(
    page: Document,
    media: TvMedia,
    season: Int,
    episode: Int,
): List<TvProviderCandidate> {
    val origin = runCatching { URI(page.location()) }.getOrNull() ?: return emptyList()
    if (origin.scheme != "https" || origin.host != "ramoflix.org" || origin.userInfo != null) return emptyList()
    return sharedRamoflixPageEmbeds(
        page = page,
        tmdbId = media.id,
        isTv = media.type == TvMediaType.TV,
        season = season,
        episode = episode,
        fallbackBase = "https://ramoflix.org",
        preferVidFastFirst = false,
    ).map { (name, url) ->
        TvProviderCandidate("Ramoflix / $name", url, page.location())
    }.distinctBy { it.embedUrl }
}

internal fun TvMedia.isJapaneseAnimeTv(): Boolean =
    type == TvMediaType.TV && originalLanguage.equals("ja", true) &&
        genres.any { it.equals("Animation", true) || it.equals("Anime", true) }

internal fun TvMedia.isIndianTitle(): Boolean =
    originalLanguage.lowercase(Locale.ROOT) in setOf(
        "as", "bn", "bho", "gu", "hi", "kn", "kok", "ks", "mai", "ml", "mni", "mr", "ne", "or", "pa", "sa", "sd", "ta", "te", "ur",
    )

internal fun normalizeText(value: String): String = normalizeCatalogueTitle(value)

internal fun ownedUrl(raw: String, base: String, path: Regex): String? = ownedCatalogueUrl(raw, base, path)

internal fun tvFilmoTitleMatches(page: Document, media: TvMedia, allowMissingYear: Boolean = false, maxYearDelta: Int = 0): Boolean =
    sharedFilmoTitleMatches(page, media.title, media.originalTitle, media.year, allowMissingYear, maxYearDelta)

internal fun tvFilmoLinks(page: Document): List<TvDirectLink> =
    sharedFilmoPlaybackLinks(page).map { TvDirectLink(it.server, it.language, it.url, it.token) }

internal fun tvSerienstreamTitleMatches(page: Document, media: TvMedia): Boolean =
    sharedSerienstreamTitleMatches(page, media.title, media.year, media.imdbId.ifBlank { null }, media.originalTitle)

internal fun tvAniWorldSearchCandidates(page: Document, base: String): List<String> =
    sharedAniworldSearchCandidates(page, base)

internal fun tvAniWorldTitleMatches(page: Document, media: TvMedia): Boolean =
    sharedAniworldTitleMatches(page, media.title, media.year, media.imdbId.ifBlank { null }, media.originalTitle)

internal fun tvAniWorldLinks(page: Document): List<TvDirectLink> =
    sharedAniworldPlaybackLinks(page).map { TvDirectLink(it.server, it.language, it.url, it.token) }

internal fun tvFindIndianTitle(
    doc: Document,
    base: String,
    media: TvMedia,
    hiMovies: Boolean,
    allowMissingYear: Boolean = false,
    maxYearDelta: Int = 0,
): String? = sharedFindCatalogueTitle(
    document = doc,
    base = base,
    title = media.title,
    year = media.year,
    runtimeMinutes = media.runtimeMinutes.takeIf { it > 0 },
    isMovie = media.type == TvMediaType.MOVIE,
    hiMovies = hiMovies,
    allowMissingYear = allowMissingYear,
    maxYearDelta = maxYearDelta,
)

internal fun tvHiMoviesNumberedId(doc: Document, selector: String, label: String, number: Int): String? =
    sharedHiMoviesNumberedId(doc, selector, label, number)

/** Decodes VOE's public JSON-in-script payload without executing remote JavaScript. */
internal fun decodeTvVoeConfig(page: Document): JSONObject? =
    runCatching { decodeSharedVoeConfig(page) }.getOrNull()
