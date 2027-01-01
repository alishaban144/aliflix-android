package com.aliflix.app.player

import com.aliflix.app.data.RamoflixConfig
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/** Ramoflix uses the Fmovie theme. Resolve the site's own catalogue over shared HTTP/2 OkHttp. */
internal class FmovieNativeCatalog {
    private suspend fun fetchDocument(url: String, referer: String? = null): Document {
        val config = NetworkPlaybackProfile.current()
        val timeoutMs = config.httpReadTimeoutMs.coerceAtLeast(10_000)
        val client = SharedCatalogueHttp.clientWithTimeouts(
            base = SharedCatalogueHttp.client,
            connectTimeoutMs = config.httpConnectTimeoutMs.coerceAtMost(8_000),
            readTimeoutMs = timeoutMs,
        )
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", SerienstreamNativeCatalog.USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,*/*")
        if (!referer.isNullOrBlank()) reqBuilder.header("Referer", referer)
        val response = SharedCatalogueHttp.execute(
            request = reqBuilder.build(),
            okHttpClient = client,
            maxBytes = 4 * 1024 * 1024,
            onRttMs = NetworkPlaybackProfile::recordRtt,
            onTransfer = NetworkPlaybackProfile::recordTransfer,
        )
        return Jsoup.parse(response.bytes.toString(Charsets.UTF_8), response.finalUrl.ifBlank { url })
    }

    suspend fun embeds(selection: PlaybackSelection): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val entry = fmovieSearchUrl(selection)
        val search = fetchDocument(entry)
        val candidates = fmovieTitleLinks(search, selection)
        // Race candidate pages 4 at a time instead of up to 20 sequential HTTP requests.
        candidates.chunked(4).forEach { batch ->
            ensureActive()
            val found = runCatching {
                firstSuccessful(batch.map { url ->
                    suspend {
                        val page = fetchDocument(url, referer = entry)
                        val embeds = fmoviePageEmbeds(page, selection)
                        check(embeds.isNotEmpty()) { "no_embeds" }
                        embeds
                    }
                }, parallelism = 4)
            }.getOrNull()
            if (!found.isNullOrEmpty()) {
                return@withContext unwrapTvEmbeds(found, selection.source.baseUrl.trimEnd('/') + "/")
            }
        }
        throw ProviderItemUnavailable(selection.source.identity)
    }

    /** Unwraps Ramoflix `?player_tv=` -> `getPlayTV.php` -> third-party embed URLs over HTTP to skip 2 WebView hops. */
    private suspend fun unwrapTvEmbeds(
        embeds: List<Pair<String, String>>,
        referer: String,
    ): List<Pair<String, String>> = coroutineScope {
        embeds.map { (name, url) ->
            if (!url.contains("?player_tv=")) {
                async { name to url }
            } else {
                async {
                    val unwrapped = runCatching {
                        withTimeoutOrNull(2_500L) {
                            val hop1 = fetchDocument(url, referer)
                            val getPlayUrl = sharedExtractRamoflixGetPlayTvUrl(hop1.outerHtml(), hop1.location())
                                ?: return@withTimeoutOrNull null
                            val hop2 = fetchDocument(getPlayUrl, hop1.location())
                            sharedExtractRamoflixPlayTarget(hop2.outerHtml(), hop2.location())
                                ?.takeIf(::isNativeStreamUrl)
                        }
                    }.getOrNull()
                    name to (unwrapped ?: url)
                }
            }
        }.awaitAll()
    }
}

internal fun fmovieSearchUrl(selection: PlaybackSelection): String =
    RamoflixConfig(selection.source.baseUrl).buildWatchUrl(selection.media.title)

internal fun fmovieTitleLinks(page: Document, selection: PlaybackSelection): List<String> =
    sharedRamoflixTitleLinks(page, selection.source.baseUrl)

internal fun fmoviePageEmbeds(page: Document, selection: PlaybackSelection): List<Pair<String, String>> =
    sharedRamoflixPageEmbeds(
        page = page,
        tmdbId = selection.media.id,
        isTv = selection.media.type == MediaType.TV,
        season = selection.seasonNumber ?: 1,
        episode = selection.episodeNumber ?: 1,
        fallbackBase = selection.source.baseUrl,
    ).filter { (_, url) -> isNativeStreamUrl(url) }
