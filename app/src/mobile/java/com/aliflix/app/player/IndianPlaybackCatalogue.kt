package com.aliflix.app.player

import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.PlaybackSelection
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale

internal object IndianPlaybackCatalogue {
    private val playerHosts = setOf(
        "moviesapi.to", "megacloudx.net", "vidfast.vc", "vidfast.pro", "vixsrc.to",
        "vidsrcme.ru", "vidsrc.cc", "vidsrc.sh", "vidsrc.su", "vidlink.pro",
        "primesrc.me", "player.vidlove.cc", "cinextream.cc", "ntwwju5fb.org",
    )
    private val hiMoviesId = Regex("[A-Za-z0-9]{3,40}")
    private val yearPattern = Regex("(?:18|19|20)[0-9]{2}")
    private val durationMinutesPattern = Regex("""(\d{2,3})\s*m(?:in(?:utes?)?)?""", RegexOption.IGNORE_CASE)
    private val cinegoPlayers = Regex("""\bconst\s+pl_url\s*=\s*['"]([^'"]+)['"]""")

    suspend fun resolveServers(selection: PlaybackSelection): List<SitePlaybackLink> = withTimeout(11_000) {
        val hiMovies = selection.source.identity == MobilePlaybackProvider.HIMOVIES
        val base = selection.source.baseUrl.trimEnd('/')
        val query = URLEncoder.encode(selection.media.title.trim(), "UTF-8")
        val hiSlug = slugifyCatalogueTitle(selection.media.title).ifBlank { query.lowercase(Locale.ROOT).replace('+', '-') }
        val url = if (hiMovies) "$base/search/$hiSlug"
            else "$base/search?keyword=$query"
        val search = page(url, base)
        val verified = findTitle(search, base, selection.media, hiMovies)
        val missingYear = if (verified == null) findTitle(search, base, selection.media, hiMovies, allowMissingYear = true) else null
        val nearYear = if (verified == null && missingYear == null) {
            findTitle(search, base, selection.media, hiMovies, maxYearDelta = if (selection.media.type == MediaType.MOVIE) 2 else 1)
        } else null
        val title = verified ?: missingYear ?: nearYear
            ?: throw ProviderItemUnavailable(selection.source.identity)
        val links = if (hiMovies) {
            if (missingYear != null && !releaseMatches(page(title, base), selection.media, true)) {
                throw ProviderItemUnavailable(selection.source.identity)
            }
            hiMoviesServers(base, title, selection)
        } else cinegoServers(base, title, selection, verifyRelease = missingYear != null)
        if (links.isEmpty()) throw ProviderItemUnavailable(selection.source.identity)
        links
    }

    suspend fun playerUrl(link: SitePlaybackLink): String {
        if (link.token.isBlank()) return normalizeNativeEmbedUrl(link.url)
        val response = SerienstreamHttp.get(link.url, link.token)
        require(sameProviderOrigin(URI(link.url), URI(response.finalUrl)))
        val verified = verifiedPlayerUrl(JSONObject(response.bytes.toString(Charsets.UTF_8)).getString("link"))
            ?: error("Unrecognized video player")
        return normalizeNativeEmbedUrl(verified)
    }

    private suspend fun hiMoviesServers(base: String, title: String, selection: PlaybackSelection): List<SitePlaybackLink> {
        val id = URI(title).path.substringAfterLast('-').takeIf(hiMoviesId::matches)
            ?: throw ProviderItemUnavailable(selection.source.identity)
        val route = if (selection.media.type == MediaType.MOVIE) "/ajax/episode/list/$id" else {
            val season = selection.seasonNumber ?: 1
            val seasonId = hiMoviesNumberedId(page("$base/ajax/season/list/$id", title), ".ss-item[data-id]", "Season", season)
                ?: throw ProviderItemUnavailable(selection.source.identity)
            val episodeId = hiMoviesNumberedId(page("$base/ajax/season/episodes/$seasonId", title), ".eps-item[data-id]", "Eps", selection.episodeNumber ?: 1)
                ?: throw ProviderItemUnavailable(selection.source.identity)
            "/ajax/episode/servers/$episodeId"
        }
        return parseHiMoviesServers(page(base + route, title), base, title)
    }

    private suspend fun cinegoServers(base: String, title: String, selection: PlaybackSelection, verifyRelease: Boolean): List<SitePlaybackLink> {
        val tv = selection.media.type == MediaType.TV
        val season = selection.seasonNumber ?: 1
        val watch = if (tv) "${title.trimEnd('/')}/$season-${selection.episodeNumber ?: 1}/" else title
        val detail = page(watch, title)
        if (verifyRelease && !releaseMatches(detail, selection.media, false)) throw ProviderItemUnavailable(selection.source.identity)
        if (tv && (URI(detail.location()).path.trimEnd('/') != URI(watch).path.trimEnd('/') ||
                detail.selectFirst("#current-ss")?.text()?.trim() != "Season $season")) {
            throw ProviderItemUnavailable(selection.source.identity)
        }
        val action = detail.select("script").firstNotNullOfOrNull { cinegoPlayers.find(it.data())?.groupValues?.get(1) }
            ?.let { sameSite(it, base, Regex("/ajax/ajax\\.php")) }
            ?: throw ProviderItemUnavailable(selection.source.identity)
        return parseCinegoServers(page(action, watch))
    }

    private suspend fun page(url: String, referer: String): Document {
        val response = SerienstreamHttp.get(url, referer)
        require(sameProviderOrigin(URI(url), URI(response.finalUrl)))
        return Jsoup.parse(response.bytes.toString(Charsets.UTF_8), response.finalUrl)
    }

    internal fun findTitle(
        document: Document,
        base: String,
        media: Media,
        hiMovies: Boolean,
        allowMissingYear: Boolean = false,
        maxYearDelta: Int = 0,
    ): String? {
        val mediaMinutes = durationMinutesPattern.find(media.runtime)?.groupValues?.get(1)?.toIntOrNull()
        return sharedFindCatalogueTitle(
            document = document,
            base = base,
            title = media.title,
            year = media.year,
            runtimeMinutes = mediaMinutes,
            isMovie = media.type == MediaType.MOVIE,
            hiMovies = hiMovies,
            allowMissingYear = allowMissingYear,
            maxYearDelta = maxYearDelta,
        )
    }

    internal fun releaseMatches(document: Document, media: Media, hiMovies: Boolean): Boolean =
        sharedCatalogueReleaseMatches(document, media.year, hiMovies)

    internal fun hiMoviesNumberedId(document: Document, selector: String, label: String, number: Int): String? =
        sharedHiMoviesNumberedId(document, selector, label, number)

    internal fun parseHiMoviesServers(document: Document, base: String, referer: String): List<SitePlaybackLink> =
        sharedParseHiMoviesServers(document, base, referer)
            .map { SitePlaybackLink(it.server, it.language, it.url, it.token, it.variant) }

    internal fun parseCinegoServers(document: Document): List<SitePlaybackLink> =
        sharedParseCinegoServers(document)
            .map { SitePlaybackLink(it.server, it.language, it.url, it.token, it.variant) }

    private fun verifiedPlayerUrl(value: String): String? = verifiedCataloguePlayerUrl(value)

    private fun sameSite(value: String, base: String, path: Regex): String? = ownedCatalogueUrl(value, base, path)
}
