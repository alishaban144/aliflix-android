package com.aliflix.app.player

import com.aliflix.app.data.RamoflixConfig
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

/** Ramoflix uses the Fmovie theme. Resolve the site's own catalogue. */
internal class FmovieNativeCatalog {
    suspend fun embeds(selection: PlaybackSelection): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val timeoutMs = NetworkPlaybackProfile.current().httpReadTimeoutMs.coerceAtLeast(10_000)
        val entry = fmovieSearchUrl(selection)
        val search = Jsoup.connect(entry)
            .userAgent(SerienstreamNativeCatalog.USER_AGENT)
            .timeout(timeoutMs)
            .get()
        val candidates = fmovieTitleLinks(search, selection)
        // Race candidate pages 4 at a time instead of up to 20 sequential 10 s HTTP requests.
        candidates.chunked(4).forEach { batch ->
            ensureActive()
            val found = runCatching {
                firstSuccessful(batch.map { url ->
                    suspend {
                        val page = Jsoup.connect(url)
                            .userAgent(SerienstreamNativeCatalog.USER_AGENT)
                            .referrer(entry)
                            .timeout(timeoutMs)
                            .get()
                        val embeds = fmoviePageEmbeds(page, selection)
                        check(embeds.isNotEmpty()) { "no_embeds" }
                        embeds
                    }
                }, parallelism = 4)
            }.getOrNull()
            if (!found.isNullOrEmpty()) return@withContext found
        }
        error("${selection.source.identity.displayName} did not provide servers for the selected title")
    }
}

internal fun fmovieSearchUrl(selection: PlaybackSelection): String =
    RamoflixConfig(selection.source.baseUrl).buildWatchUrl(selection.media.title)

internal fun fmovieTitleLinks(page: Document, selection: PlaybackSelection): List<String> {
    val activeHost = runCatching { URI(page.location()).host }.getOrNull()?.takeIf { !it.isNullOrBlank() }
        ?: runCatching { URI(selection.source.baseUrl).host }.getOrNull()
    return page.select(".filmlist .item a[href]").map { it.absUrl("href") }
        .filter { url ->
            runCatching {
                val uri = URI(url)
                uri.scheme == "https" && uri.host != null && uri.host.equals(activeHost, ignoreCase = true) && uri.userInfo == null
            }.getOrDefault(false)
        }.distinct().take(20)
}

internal fun fmoviePageEmbeds(page: Document, selection: PlaybackSelection): List<Pair<String, String>> {
    val tv = selection.media.type == MediaType.TV
    val variable = if (tv) "Episodes" else "Servers"
    val script = page.getElementById(if (tv) "episodes-js-extra" else "servers-js-extra")?.data() ?: return emptyList()
    val raw = Regex("var\\s+$variable\\s*=\\s*(\\{.*?\\})\\s*;", RegexOption.DOT_MATCHES_ALL)
        .find(script)?.groupValues?.get(1) ?: return emptyList()
    val config = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
    // Never select a similarly named title, a remake, or a movie with the same numeric TV id.
    if (config.optString(if (tv) "tvid" else "id") != selection.media.id.toString()) return emptyList()
    val activeBase = runCatching {
        val loc = URI(page.location())
        if (loc.scheme == "https" && !loc.rawAuthority.isNullOrBlank()) "https://${loc.rawAuthority}" else null
    }.getOrNull() ?: selection.source.baseUrl.trimEnd('/')
    val seenUrls = mutableSetOf<String>()
    fun validEmbed(url: String): Boolean {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        val host = parsed.host?.lowercase()?.removePrefix("www.").orEmpty()
        return isNativeStreamUrl(url) && parsed.scheme == "https" && parsed.path != "/api/movie.php" &&
            host.isNotBlank() && host != "cinesrc.st"
    }
    fun priorityFor(host: String, key: String): Int = when {
        host.contains("vidfast") || key == "superembed" -> 0
        host.contains("vidy.st") || key == "vidlink" -> 1
        host.contains("vidrift") || key == "movieclub" -> 2
        host.contains("vidzee") || key == "vidsrc2" -> 3
        host.contains("furniturebeast") || key == "embedru" -> 5
        else -> 4
    }
    val fromButtons = page.select("#servers .server").mapNotNull { server ->
        val name = server.text().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val key: String
        val url = if (tv) {
            key = server.attr("data-load-embed-host").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val post = config.optString("post_id").takeIf { it.matches(Regex("[0-9]+")) } ?: return@mapNotNull null
            // The selected provider's own episode endpoint; no season-menu race or default S1E1.
            "$activeBase/?player_tv=$post&s=${selection.seasonNumber ?: 1}&e=${selection.episodeNumber ?: 1}&sv=${URLEncoder.encode(key, "UTF-8")}&tv=true"
        } else {
            key = Regex("loadServer\\(\\s*([A-Za-z0-9_]+)\\s*\\)")
                .find(server.attr("onclick"))?.groupValues?.get(1) ?: return@mapNotNull null
            config.optString(key)
        }
        val normalizedUrl = normalizeNativeEmbedUrl(url)
        if (!validEmbed(normalizedUrl) || !seenUrls.add(normalizedUrl)) return@mapNotNull null
        val host = runCatching { URI(normalizedUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        Triple(priorityFor(host, key.lowercase()), name, normalizedUrl)
    }
    // Ramoflix's `var Servers = {...}` also exposes working mirrors (superembed/vidfast, vidsrc2/vidzee)
    // that may not have visible button elements in the theme HTML.
    val fromConfig = if (tv) emptyList() else listOf(
        "superembed" to "VidFast",
        "vidsrc2" to "VidZee",
        "vidlink" to "Videasy",
        "embedru" to "Vidsrc",
        "movieclub" to "111movies",
    ).mapNotNull { (key, fallbackName) ->
        val url = normalizeNativeEmbedUrl(config.optString(key))
        if (!validEmbed(url) || !seenUrls.add(url)) return@mapNotNull null
        val host = runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")
        Triple(priorityFor(host, key), fallbackName, url)
    }
    return (fromButtons + fromConfig)
        .sortedBy { it.first }
        .map { it.second to it.third }
        .distinctBy { it.first }
}
