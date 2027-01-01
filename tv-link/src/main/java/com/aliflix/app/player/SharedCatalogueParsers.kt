package com.aliflix.app.player

import java.net.URI
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Base64
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document

/**
 * Unified pure-Kotlin/Jsoup provider catalogue parsers & decoders shared between Phone (`:app`) and TV (`:tv`).
 *
 * Single source of truth for:
 *  - VOE public JSON config decoding & relay extraction
 *  - Filmo (`filmo.to`) title verification, multi-language chip parsing & language ranking
 *  - Serienstream (`serienstream.to`) title verification, search absence check & VOE link parsing
 *  - AniWorld (`aniworld.to`) title verification, modern + legacy link parsing & language ordering
 *  - HiMovies (`himovies.bz`) & CineGo (`cinego.ws`) search matching (with strict ±2 year runtime-corroborated
 *    festival-premiere fallback) & prioritized server parsing (`AKCloud` / `vidfast` first)
 *  - Ramoflix (`ramoflix.org`) Fmovie search link & server embed extraction
 */
data class SharedCatalogueLink(
    val server: String,
    val language: String,
    val url: String,
    val token: String = "",
    val variant: String = "",
)

private val year4Regex = Regex("(?:18|19|20)[0-9]{2}")
private val imdbIdRegex = Regex("tt[0-9]+")
private val durationMinutesRegex = Regex("""(\d{2,3})\s*m(?:in(?:utes?)?)?""", RegexOption.IGNORE_CASE)
private val hiMoviesIdRegex = Regex("[A-Za-z0-9]{3,40}")
private val voeRelayRegex = Regex("""window\.location\.href\s*=\s*['"](https://[^'"]+)['"]""")
private val ramoflixLoadServerRegex = Regex("""loadServer\(\s*([A-Za-z0-9_]+)\s*\)""")
private val cinegoPlUrlRegex = Regex("""\bconst\s+pl_url\s*=\s*['"]([^'"]+)['"]""")

val SHARED_INDIAN_PLAYER_HOSTS: Set<String> = setOf(
    "moviesapi.to",
    "megacloudx.net",
    "vidfast.vc",
    "vidfast.pro",
    "vixsrc.to",
    "vidsrcme.ru",
    "vidsrc.cc",
    "vidsrc.sh",
    "vidsrc.su",
    "vidlink.pro",
    "primesrc.me",
    "player.vidlove.cc",
    "cinextream.cc",
    "ntwwju5fb.org",
)

val SHARED_ALLOWED_PROVIDER_REDIRECT_HOSTS: Set<String> = setOf(
    "serienstream.to",
    "serienstream.cx",
    "filmo.to",
    "aniworld.to",
    "voe.sx",
    "megankiddifference.com",
)

fun normalizeCatalogueTitle(value: String): String =
    Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}"), "")
        .replace(Regex("[^\\p{L}\\p{N}]"), "")

fun slugifyCatalogueTitle(title: String): String =
    Normalizer.normalize(title.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}"), "")
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')

fun sameCatalogueOrigin(from: URI, to: URI): Boolean =
    to.scheme == "https" &&
        from.scheme == "https" &&
        to.userInfo == null &&
        from.userInfo == null &&
        to.port in setOf(-1, 443) &&
        from.port in setOf(-1, 443) &&
        !from.host.isNullOrBlank() &&
        from.host.equals(to.host, ignoreCase = true)

fun isAllowedCatalogueRedirect(target: URI): Boolean =
    target.scheme == "https" &&
        target.userInfo == null &&
        target.port in setOf(-1, 443) &&
        target.host?.lowercase(Locale.ROOT)?.removePrefix("www.") in SHARED_ALLOWED_PROVIDER_REDIRECT_HOSTS

fun ownedCatalogueUrl(raw: String, base: String, path: Regex): String? = runCatching {
    val origin = URI(if (base.endsWith("/")) base else "$base/")
    val resolved = origin.resolve(raw)
    resolved.takeIf { sameCatalogueOrigin(origin, it) && path.matches(it.path) }?.toString()
}.getOrNull()

fun verifiedCataloguePlayerUrl(value: String): String? = runCatching {
    val uri = URI(value)
    value.takeIf {
        uri.scheme == "https" &&
            uri.userInfo == null &&
            uri.port in setOf(-1, 443) &&
            uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") in SHARED_INDIAN_PLAYER_HOSTS
    }
}.getOrNull()

// ---------------------------------------------------------------------------
// VOE public player configuration decoder & relay extractor
// ---------------------------------------------------------------------------

/** Pure decoding of VOE's public JSON-in-script payload without executing remote JavaScript. */
fun decodeSharedVoeConfig(page: Document): JSONObject {
    val raw = page.select("script[type=application/json]").firstNotNullOfOrNull { script ->
        runCatching { JSONArray(script.data()).optString(0).takeIf { it.isNotBlank() } }.getOrNull()
    } ?: error("VOE configuration unavailable")
    require(raw.length <= 1_000_000) { "VOE configuration exceeds size limit" }
    var text = buildString(raw.length) {
        for (c in raw) {
            append(
                when (c) {
                    in 'a'..'z' -> ('a'.code + (c.code - 'a'.code + 13) % 26).toChar()
                    in 'A'..'Z' -> ('A'.code + (c.code - 'A'.code + 13) % 26).toChar()
                    else -> c
                },
            )
        }
    }
    for (marker in listOf("@$", "^^", "~@", "%?", "*~", "!!", "#&")) {
        text = text.replace(marker, "")
    }
    val decoded1 = String(Base64.getDecoder().decode(text), Charsets.ISO_8859_1)
    val shifted = buildString(decoded1.length) {
        for (c in decoded1) append((c.code - 3).toChar())
    }.reversed()
    return JSONObject(String(Base64.getDecoder().decode(shifted), Charsets.UTF_8))
}

/** Extracts an HTTPS same-path VOE mirror relay (`window.location.href = 'https://...'`) when present. */
fun extractSharedVoeRelayUrl(page: Document): String? {
    val from = runCatching { URI(page.location()) }.getOrNull() ?: return null
    val fromHost = from.host?.lowercase(Locale.ROOT)?.removePrefix("www.").orEmpty()
    if (fromHost.isBlank()) return null
    val raw = voeRelayRegex.find(page.html())?.groupValues?.get(1) ?: return null
    val to = runCatching { URI(raw) }.getOrNull() ?: return null
    val toHost = to.host?.lowercase(Locale.ROOT).orEmpty()
    if (to.scheme != "https" || to.userInfo != null || to.port !in setOf(-1, 443) || toHost.isBlank()) return null
    if (from.rawPath != to.rawPath) return null
    return to.toString()
}

// ---------------------------------------------------------------------------
// Filmo (`filmo.to`)
// ---------------------------------------------------------------------------

/** Normalizes Filmo's `.provider-row__lang` text (e.g. "English", "Deutsch", "HIN", "Français") into ISO-639-1. */
fun filmoLanguageCode(raw: String): String? {
    val key = Normalizer.normalize(raw.trim().lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}"), "")
        .replace(Regex("\\s+"), " ")
    if (key.isBlank()) return null
    return when (key) {
        "english", "englisch", "en", "eng" -> "en"
        "deutsch", "german", "de", "ger", "deu" -> "de"
        "espanol", "spanish", "spanisch", "es", "spa" -> "es"
        "hindi", "hin", "hi" -> "hi"
        "francais", "french", "franzosisch", "fr", "fra", "fre" -> "fr"
        "italiano", "italian", "italienisch", "it", "ita" -> "it"
        "japanese", "japanisch", "ja", "jpn" -> "ja"
        "korean", "koreanisch", "ko", "kor" -> "ko"
        "turkish", "turkisch", "turkce", "tr", "tur" -> "tr"
        "arabic", "arabisch", "ar", "ara" -> "ar"
        "russian", "russisch", "ru", "rus" -> "ru"
        "portuguese", "portugues", "portugiesisch", "pt", "por" -> "pt"
        "polish", "polnisch", "polski", "pl", "pol" -> "pl"
        "dutch", "niederlandisch", "nederlands", "nl", "nld", "dut" -> "nl"
        "tamil", "ta", "tam" -> "ta"
        "telugu", "te", "tel" -> "te"
        "malayalam", "ml", "mal" -> "ml"
        "kannada", "kn", "kan" -> "kn"
        "punjabi", "pa", "pan" -> "pa"
        "bengali", "bn", "ben" -> "bn"
        "urdu", "ur", "urd" -> "ur"
        "chinese", "chinesisch", "mandarin", "cantonese", "zh", "zho", "chi" -> "zh"
        "swedish", "schwedisch", "sv", "swe" -> "sv"
        "norwegian", "norwegisch", "no", "nor" -> "no"
        "danish", "danisch", "da", "dan" -> "da"
        "thai", "th", "tha" -> "th"
        "indonesian", "id", "ind" -> "id"
        else -> null
    }
}

fun sharedFilmoTitleMatches(
    page: Document,
    title: String,
    originalTitle: String = "",
    year: String = "",
    allowMissingYear: Boolean = false,
    maxYearDelta: Int = 0,
): Boolean {
    val visibleTitle = normalizeCatalogueTitle(page.selectFirst("h1")?.text().orEmpty())
    if (visibleTitle.isBlank()) return false
    val acceptedTitles = listOf(title, originalTitle)
        .filter { it.isNotBlank() }
        .map(::normalizeCatalogueTitle)
        .toSet()
    if (visibleTitle !in acceptedTitles) return false
    val expectedYear = year.trim().take(4).toIntOrNull()
    return if (expectedYear != null && year.trim().take(4).length == 4) {
        val pageYears = page.select(".ft-meta-label").mapNotNull { it.text().trim().toIntOrNull() }
        pageYears.any { kotlin.math.abs(it - expectedYear) <= maxYearDelta.coerceAtLeast(0) }
    } else {
        allowMissingYear
    }
}

fun sharedFilmoSearchMovies(raw: String): JSONArray =
    requireNotNull(JSONObject(raw).optJSONArray("movies")) { "Filmo search response changed" }

fun sharedFilmoPlaybackLinks(page: Document): List<SharedCatalogueLink> =
    page.select(".provider-row").flatMap { row ->
        val language = filmoLanguageCode(row.selectFirst(".provider-row__lang")?.text().orEmpty())
            ?: return@flatMap emptyList()
        row.select("[data-provider-chip][data-p]").mapNotNull { chip ->
            val name = chip.selectFirst(".provider-chip__name")?.text().orEmpty().trim()
            val token = chip.attr("data-p").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val variant = chip.text().trim().removePrefix(name).trim()
            if (name !in setOf("VOE", "Byse")) null
            else SharedCatalogueLink(name, language, page.location(), token, variant)
        }
    }.distinctBy { "${it.language}:${it.server}:${it.variant}:${it.token.take(12)}" }

fun selectFilmoVoeLinksByLanguage(
    links: List<SharedCatalogueLink>,
    originalLanguage: String,
): List<Pair<SharedCatalogueLink, Boolean>> {
    val orig = originalLanguage.trim().lowercase(Locale.ROOT)
    val expectedLang = if (orig.isNotBlank() && orig != "und") orig else "en"
    return links
        .filter { it.server.equals("VOE", true) && it.token.isNotBlank() }
        .map { link -> link to languageMatches(link.language, expectedLang) }
        .sortedWith(
            compareBy<Pair<SharedCatalogueLink, Boolean>>(
                { if (it.second) 0 else 1 },
                {
                    when (it.first.language.lowercase(Locale.ROOT)) {
                        expectedLang -> 0
                        "en" -> 1
                        "de" -> 2
                        else -> 3
                    }
                },
            ),
        )
}

// ---------------------------------------------------------------------------
// Serienstream (`serienstream.to`)
// ---------------------------------------------------------------------------

fun sharedSerienstreamTitleCandidates(page: Document, title: String): List<String> =
    page.select(".show-cover[href]").mapNotNull { anchor ->
        val candidateTitle = anchor.selectFirst(".show-title")?.text()
            ?: anchor.attr("title").ifBlank { anchor.selectFirst("img")?.attr("alt").orEmpty() }
        val uri = runCatching { URI(anchor.absUrl("href")) }.getOrNull() ?: return@mapNotNull null
        val pageHost = runCatching { URI(page.location()).host }.getOrNull()
        if (uri.host != pageHost || uri.scheme != "https" || !uri.path.matches(Regex("/serie/[^/]+"))) {
            return@mapNotNull null
        }
        uri.toString() to (normalizeCatalogueTitle(candidateTitle) == normalizeCatalogueTitle(title))
    }.distinctBy { it.first }.sortedByDescending { it.second }.take(8).map { it.first }

fun sharedSerienstreamSearchProvesAbsence(page: Document): Boolean =
    page.select(".search-results .results-group[data-group=shows]").any { it.text().trim() == "Keine Serien gefunden" }

fun sharedSerienstreamTitleMatches(
    page: Document,
    title: String,
    year: String,
    imdbId: String? = null,
    originalTitle: String = "",
): Boolean {
    val imdb = page.select("a[href*=imdb.com/title/]").mapNotNull { imdbIdRegex.find(it.attr("href"))?.value }.distinct()
    if (!imdbId.isNullOrBlank() && imdb.isNotEmpty()) return imdbId in imdb
    val visible = normalizeCatalogueTitle(page.selectFirst("h1")?.text().orEmpty())
    val accepted = listOf(title, originalTitle).filter { it.isNotBlank() }.map(::normalizeCatalogueTitle).toSet()
    val pageYear = page.select("a[href^=/jahr/]").firstOrNull()?.text().orEmpty().trim()
    val expectedYear = year.trim().take(4)
    return visible.isNotBlank() && visible in accepted && expectedYear.length == 4 && pageYear == expectedYear
}

fun sharedSerienstreamLinks(page: Document): List<SharedCatalogueLink> {
    val pageHost = runCatching { URI(page.location()).host }.getOrNull()
    return page.select("#episode-links [data-play-url]").mapNotNull { button ->
        if (!button.attr("data-provider-name").equals("VOE", true)) return@mapNotNull null
        val language = when (button.attr("data-language-id").trim()) {
            "1" -> "de"
            "2" -> "en"
            else -> return@mapNotNull null
        }
        val url = button.absUrl("data-play-url")
        val uri = runCatching { URI(url) }.getOrNull() ?: return@mapNotNull null
        if (uri.scheme != "https" || uri.host != pageHost || uri.path != "/r" || uri.userInfo != null) {
            return@mapNotNull null
        }
        SharedCatalogueLink("VOE", language, url)
    }.distinctBy { "${it.language}:${it.server}" }
}

fun selectSerienstreamLinksByLanguage(
    links: List<SharedCatalogueLink>,
    originalLanguage: String,
): List<Pair<SharedCatalogueLink, Boolean>> {
    val orig = originalLanguage.trim().lowercase(Locale.ROOT)
    val expectedLang = if (orig.isNotBlank() && orig != "und") orig else "en"
    return links
        .map { link -> link to languageMatches(link.language, expectedLang) }
        .sortedWith(
            compareBy<Pair<SharedCatalogueLink, Boolean>>(
                { if (it.second) 0 else 1 },
                {
                    when (it.first.language.lowercase(Locale.ROOT)) {
                        expectedLang -> 0
                        "en" -> 1
                        "de" -> 2
                        else -> 3
                    }
                },
            ),
        )
}

// ---------------------------------------------------------------------------
// AniWorld (`aniworld.to`)
// ---------------------------------------------------------------------------

fun sharedAniworldSearchCandidates(page: Document, base: String): List<String> =
    page.select("a.show-cover[href], .show-cover[href], a[href^=/anime/]").mapNotNull { anchor ->
        ownedCatalogueUrl(anchor.absUrl("href").ifBlank { anchor.attr("href") }, base, Regex("/anime/(?:stream/)?[^/]+"))
    }.distinct()

fun sharedAniworldTitleMatches(
    page: Document,
    title: String,
    year: String,
    imdbId: String? = null,
    originalTitle: String = "",
): Boolean {
    val imdb = (page.select("a[data-imdb]").map { it.attr("data-imdb") } +
        page.select("a[href*=imdb.com/title/]").mapNotNull { imdbIdRegex.find(it.attr("href"))?.value })
        .filter { imdbIdRegex.matches(it) }.distinct()
    if (!imdbId.isNullOrBlank() && imdb.isNotEmpty()) return imdbId in imdb
    val heading = page.selectFirst("h1") ?: return false
    val accepted = listOf(title, originalTitle).filter { it.isNotBlank() }.map(::normalizeCatalogueTitle).toSet()
    val matchesTitle = (listOf(heading.text()) + heading.attr("data-alternativeTitles").split(','))
        .any { normalizeCatalogueTitle(it) in accepted }
    val expectedYear = year.trim().take(4)
    return matchesTitle && (expectedYear.length != 4 || page.select("a[href*=/jahr/]").any { it.text().trim() == expectedYear })
}

fun sharedAniworldPlaybackLinks(page: Document): List<SharedCatalogueLink> {
    val supportedHosts = setOf("VOE", "Doodstream", "Filemoon", "Vidmoly")
    val modern = page.select("#episode-links [data-play-url]").mapNotNull { button ->
        val name = button.attr("data-provider-name").trim()
        if (name !in supportedHosts) return@mapNotNull null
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
        val url = ownedCatalogueUrl(button.absUrl("data-play-url").ifBlank { button.attr("data-play-url") }, page.location(), Regex("/r"))
            ?: return@mapNotNull null
        SharedCatalogueLink(name, audio, url)
    }
    if (modern.isNotEmpty()) {
        return modern.distinctBy { "${it.language}:${it.server}" }
            .sortedBy { if (it.server.equals("VOE", true)) 0 else 1 }
    }
    return page.select(".hosterSiteVideo li[data-link-target]").mapNotNull { link ->
        val name = link.selectFirst("h4")?.text().orEmpty().trim()
        val audio = when (link.attr("data-lang-key").trim()) {
            "1" -> "de"
            "2" -> "ja-en"
            "3" -> "ja-de"
            else -> return@mapNotNull null
        }
        val url = ownedCatalogueUrl(link.attr("data-link-target"), page.location(), Regex("/redirect/[0-9]+"))
            ?: return@mapNotNull null
        if (name !in supportedHosts) null else SharedCatalogueLink(name, audio, url)
    }.distinctBy { "${it.language}:${it.server}" }
}

/**
 * Orders AniWorld links so original Japanese audio (`ja-en` then `ja-de`) beats German dub (`de`)
 * when original language is Japanese, while preferring pure-HTTP `VOE` first within each language tier.
 */
fun orderAniworldLinksByLanguage(
    links: List<SharedCatalogueLink>,
    desiredLanguage: String,
): List<SharedCatalogueLink> {
    val desired = desiredLanguage.trim().lowercase(Locale.ROOT).ifBlank { "ja" }
    return links.sortedWith(
        compareBy<SharedCatalogueLink>(
            { link ->
                when {
                    link.language == desired -> 0
                    desired == "ja" && link.language == "ja-en" -> 0
                    desired == "ja" && link.language == "ja-de" -> 1
                    link.language.substringBefore('-') == desired -> 1
                    else -> 2
                }
            },
            { if (it.server.equals("VOE", true)) 0 else 1 },
        ),
    )
}

// ---------------------------------------------------------------------------
// HiMovies (`himovies.bz`) & CineGo (`cinego.ws`)
// ---------------------------------------------------------------------------

fun sharedFindCatalogueTitle(
    document: Document,
    base: String,
    title: String,
    year: String,
    runtimeMinutes: Int?,
    isMovie: Boolean,
    hiMovies: Boolean,
    allowMissingYear: Boolean = false,
    maxYearDelta: Int = 0,
): String? {
    val type = if (isMovie) "movie" else if (hiMovies) "tv" else "series"
    val allowedPath = Regex("/$type/[^/]+/?")
    val expected = normalizeCatalogueTitle(title)
    if (expected.isBlank()) return null
    val expectedYearStr = year.trim().take(4).takeIf(year4Regex::matches)
    if (expectedYearStr == null && !allowMissingYear) return null
    val expectedYear = expectedYearStr?.toIntOrNull()
    val dates = if (hiMovies) ".fdi-item" else ".film-info .item"
    val matches = document.select(if (hiMovies) ".flw-item" else ".item-film").mapNotNull { card ->
        val anchor = card.selectFirst(".film-name a[href]") ?: return@mapNotNull null
        if (normalizeCatalogueTitle(anchor.text()) != expected) return@mapNotNull null
        val listedYears = card.select(dates).map { it.text().trim() }.filter(year4Regex::matches)
        val matched = when {
            expectedYearStr == null -> true
            maxYearDelta <= 0 -> expectedYearStr in listedYears || (allowMissingYear && listedYears.isEmpty())
            else -> {
                val nearestDelta = listedYears.mapNotNull { it.toIntOrNull() }
                    .map { kotlin.math.abs(it - expectedYear!!) }
                    .filter { it in 1..maxYearDelta }
                    .minOrNull() ?: return@mapNotNull null
                val cardMinutes = card.selectFirst(".fdi-duration, .film-info")?.text()
                    ?.let { durationMinutesRegex.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                when {
                    cardMinutes != null && runtimeMinutes != null && runtimeMinutes > 0 &&
                        kotlin.math.abs(cardMinutes - runtimeMinutes) > 10 -> false
                    cardMinutes == null && nearestDelta > 1 -> false
                    else -> true
                }
            }
        }
        if (!matched) return@mapNotNull null
        ownedCatalogueUrl(anchor.attr("href"), base, allowedPath)
    }.distinct()
    return if (maxYearDelta > 0) matches.singleOrNull() else matches.firstOrNull()
}

fun sharedCatalogueReleaseMatches(document: Document, year: String, hiMovies: Boolean): Boolean {
    val expected = year.trim().take(4).takeIf(year4Regex::matches) ?: return false
    val date = if (hiMovies) {
        document.selectFirst("[data-field=released-value]")?.text()
    } else {
        document.select(".item").firstOrNull { it.selectFirst(".name")?.text() == "Release" }
            ?.selectFirst(".item-body span")?.text()
    }
    return date?.take(4) == expected
}

fun sharedHiMoviesNumberedId(document: Document, selector: String, label: String, number: Int): String? {
    val cue = Regex("^${Regex.escape(label)}\\s+([0-9]+)(?:\\s*:|\\s*$)", RegexOption.IGNORE_CASE)
    return document.select(selector).firstNotNullOfOrNull { item ->
        val text = item.attr("title").ifBlank(item::text)
        item.attr("data-id").takeIf {
            cue.find(text)?.groupValues?.get(1)?.toIntOrNull() == number && hiMoviesIdRegex.matches(it)
        }
    }
}

fun sharedParseHiMoviesServers(document: Document, base: String, referer: String): List<SharedCatalogueLink> =
    document.select(".link-item[data-id]").mapNotNull { item ->
        val id = item.attr("data-id").takeIf(hiMoviesIdRegex::matches) ?: return@mapNotNull null
        val name = item.text().trim().takeIf { it.length in 1..40 } ?: return@mapNotNull null
        SharedCatalogueLink(name, "", "$base/ajax/episode/sources/$id", token = referer)
    }.distinctBy { it.server }.sortedBy { link ->
        when {
            link.server.contains("AKCloud", true) -> 0   // direct vixsrc.to pure-HTTP (~2s on device)
            link.server.contains("UpCloud", true) -> 1   // vidfast.vc fallback
            link.server.contains("MegaCloud", true) -> 2 // primesrc.me fallback
            else -> 3
        }
    }

fun sharedExtractCinegoPlayersAction(detail: Document, base: String): String? =
    detail.select("script").firstNotNullOfOrNull { cinegoPlUrlRegex.find(it.data())?.groupValues?.get(1) }
        ?.let { ownedCatalogueUrl(it, base, Regex("/ajax/ajax\\.php")) }

fun sharedParseCinegoServers(document: Document): List<SharedCatalogueLink> =
    document.select(".sv-item[data-id][data-srv]").mapNotNull { item ->
        val url = verifiedCataloguePlayerUrl(item.attr("data-id"))?.let(::normalizeNativeEmbedUrl)
            ?: return@mapNotNull null
        val label = item.attr("data-srv").trim().takeIf { it.length in 1..40 } ?: return@mapNotNull null
        SharedCatalogueLink(label, "", url)
    }.distinctBy { it.url }.sortedBy { link ->
        val host = runCatching { URI(link.url).host?.lowercase(Locale.ROOT)?.removePrefix("www.") }.getOrNull().orEmpty()
        when (host) {
            "vidfast.pro", "vidfast.vc" -> 0
            "vixsrc.to", "vidlink.pro" -> 1
            "vidsrc.sh" -> 2
            "megacloudx.net", "ntwwju5fb.org" -> 3
            else -> 2
        }
    }

// ---------------------------------------------------------------------------
// Ramoflix (`ramoflix.org` / Fmovie theme)
// ---------------------------------------------------------------------------

fun sharedRamoflixTitleLinks(page: Document, fallbackBase: String): List<String> {
    val activeHost = runCatching { URI(page.location()).host }.getOrNull()?.takeIf { !it.isNullOrBlank() }
        ?: runCatching { URI(fallbackBase).host }.getOrNull()
    return page.select(".filmlist .item a[href]").map { it.absUrl("href") }
        .filter { url ->
            runCatching {
                val uri = URI(url)
                uri.scheme == "https" && uri.host != null &&
                    uri.host.equals(activeHost, ignoreCase = true) && uri.userInfo == null
            }.getOrDefault(false)
        }.distinct().take(20)
}

fun sharedRamoflixPageEmbeds(
    page: Document,
    tmdbId: Int,
    isTv: Boolean,
    season: Int,
    episode: Int,
    fallbackBase: String = "https://ramoflix.org",
    preferVidFastFirst: Boolean = true,
): List<Pair<String, String>> {
    val variable = if (isTv) "Episodes" else "Servers"
    val script = page.getElementById(if (isTv) "episodes-js-extra" else "servers-js-extra")?.data()
        ?: return emptyList()
    val raw = Regex("""var\s+$variable\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
        .find(script)?.groupValues?.get(1) ?: return emptyList()
    val config = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
    if (config.optString(if (isTv) "tvid" else "id") != tmdbId.toString()) return emptyList()
    val activeBase = runCatching {
        val loc = URI(page.location())
        if (loc.scheme == "https" && !loc.rawAuthority.isNullOrBlank()) "https://${loc.rawAuthority}" else null
    }.getOrNull() ?: fallbackBase.trimEnd('/')
    val seenUrls = mutableSetOf<String>()
    fun validEmbed(url: String): Boolean {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        val host = parsed.host?.lowercase(Locale.ROOT)?.removePrefix("www.").orEmpty()
        return parsed.scheme == "https" && parsed.userInfo == null && parsed.path != "/api/movie.php" &&
            host.isNotBlank() && host != "cinesrc.st"
    }
    fun priorityFor(host: String, key: String, name: String): Int = if (preferVidFastFirst) {
        when {
            host.contains("vidfast") || key == "superembed" -> 0
            host.contains("vidy.st") || key == "vidlink" || name.equals("Videasy", true) -> 1
            host.contains("vidrift") || key == "movieclub" || name.equals("111movies", true) -> 2
            host.contains("vidzee") || key == "vidsrc2" -> 3
            host.contains("furniturebeast") || key == "embedru" -> 5
            else -> 4
        }
    } else {
        when {
            key == "movieclub" || name.equals("111movies", true) -> 0
            key == "vidlink" || name.equals("Videasy", true) || host.contains("vidy.st") -> 1
            key == "superembed" || host.contains("vidfast") -> 2
            key == "vidsrc2" || host.contains("vidzee") -> 3
            key == "embedru" || host.contains("furniturebeast") -> 5
            else -> 4
        }
    }
    val fromButtons = page.select("#servers .server").mapNotNull { server ->
        val name = server.text().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val key: String
        val url = if (isTv) {
            key = server.attr("data-load-embed-host").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val post = config.optString("post_id").takeIf { it.matches(Regex("[0-9]+")) } ?: return@mapNotNull null
            "$activeBase/?player_tv=$post&s=${season.coerceAtLeast(1)}&e=${episode.coerceAtLeast(1)}&sv=${URLEncoder.encode(key, "UTF-8")}&tv=true"
        } else {
            key = ramoflixLoadServerRegex.find(server.attr("onclick"))?.groupValues?.get(1) ?: return@mapNotNull null
            config.optString(key)
        }
        val normalizedUrl = normalizeNativeEmbedUrl(url)
        if (!validEmbed(normalizedUrl) || !seenUrls.add(normalizedUrl)) return@mapNotNull null
        val host = runCatching { URI(normalizedUrl).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
        Triple(priorityFor(host, key.lowercase(Locale.ROOT), name), name, normalizedUrl)
    }
    val fromConfig = if (isTv) emptyList() else listOf(
        "superembed" to "VidFast",
        "vidsrc2" to "VidZee",
        "vidlink" to "Videasy",
        "embedru" to "Vidsrc",
        "movieclub" to "111movies",
    ).mapNotNull { (key, fallbackName) ->
        val url = normalizeNativeEmbedUrl(config.optString(key))
        if (!validEmbed(url) || !seenUrls.add(url)) return@mapNotNull null
        val host = runCatching { URI(url).host?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
        Triple(priorityFor(host, key, fallbackName), fallbackName, url)
    }
    return (fromButtons + fromConfig)
        .sortedBy { it.first }
        .map { it.second to it.third }
        .distinctBy { it.first }
}

// ---------------------------------------------------------------------------
// Miruro (`www.miruro.tv`) sitemap parser (32-char alphanumeric IDs)
// ---------------------------------------------------------------------------

/**
 * Parses `/info/<32-char-id>/<slug>` entries from Miruro's `sitemaps/anime.xml` using linear
 * `indexOf` scanning (safe off-Main for the 2+ MB sitemap). Shared by Phone and TV.
 */
fun sharedParseMiruroSitemapEntries(xml: String): List<Pair<String, String>> {
    if (!xml.contains("/info/")) return emptyList()
    val seen = LinkedHashSet<String>()
    val out = ArrayList<Pair<String, String>>(1024)
    var idx = 0
    while (true) {
        val start = xml.indexOf("/info/", idx)
        if (start < 0) break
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
            val slug = afterInfo.substringAfter('/', "").substringBefore('/').trim()
            if (id.length == 32 && slug.isNotEmpty() &&
                id.all { it.isLetterOrDigit() || it == '_' || it == '-' } &&
                seen.add(candidate)
            ) {
                out += id to slug
            }
            idx = end
        } else {
            idx = start + 6
        }
    }
    return out
}

private val ramoflixGetPlayTvRegex = Regex("""['"](\.?/?getPlayTV\.php[^'"]+)['"]""")
private val ramoflixRedirectHrefRegex = Regex("""window\.location\.href\s*=\s*['"](https://[^'"]+)['"]""")

/** Extracts the `getPlayTV.php` hop-2 URL from a Ramoflix `?player_tv=` wrapper page. */
fun sharedExtractRamoflixGetPlayTvUrl(html: String, baseUrl: String): String? {
    val doc = org.jsoup.Jsoup.parse(html, baseUrl)
    doc.selectFirst("iframe[src*=getPlayTV.php]")?.absUrl("src")
        ?.takeIf { it.startsWith("https://") }
        ?.let { return it }
    val rel = ramoflixGetPlayTvRegex.find(html)?.groupValues?.get(1) ?: return null
    return runCatching { URI(baseUrl).resolve(rel).toString() }.getOrNull()
        ?.takeIf { it.startsWith("https://") }
}

/** Extracts the final third-party player embed URL from a Ramoflix `getPlayTV.php` response. */
fun sharedExtractRamoflixPlayTarget(html: String, baseUrl: String): String? {
    val target = ramoflixRedirectHrefRegex.find(html)?.groupValues?.get(1)
        ?: org.jsoup.Jsoup.parse(html, baseUrl).selectFirst("iframe[src^=https://]")?.attr("src")
        ?: return null
    val uri = runCatching { URI(target) }.getOrNull() ?: return null
    val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.").orEmpty()
    if (uri.scheme != "https" || host.isBlank() || uri.userInfo != null || host == "cinesrc.st") return null
    return normalizeNativeEmbedUrl(target)
}
