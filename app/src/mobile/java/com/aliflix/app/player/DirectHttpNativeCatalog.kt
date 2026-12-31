package com.aliflix.app.player

import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackProvider
import com.aliflix.app.model.PlaybackSelection
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class DirectAudioLanguageMismatchException(
    val provider: PlaybackProvider,
    val expectedLanguage: String,
) : Exception("${provider.displayName}: original audio track not confirmed for $expectedLanguage")

private object DirectCatalogHttp {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private val executor = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "direct-http-catalogue").apply { isDaemon = true }
    }

    suspend fun get(
        url: String,
        referer: String,
        origin: String? = null,
        accept: String = "*/*",
        timeoutOverrideMs: Int? = null,
    ): Pair<String, ByteArray> = suspendCancellableCoroutine { continuation ->
        val config = NetworkPlaybackProfile.current()
        val startedNs = System.nanoTime()
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = timeoutOverrideMs ?: config.httpConnectTimeoutMs.coerceAtMost(6_000)
            readTimeout = timeoutOverrideMs ?: config.httpReadTimeoutMs.coerceAtLeast(6_000)
            setRequestProperty("User-Agent", DIRECT_BROWSER_UA)
            setRequestProperty("Accept", accept)
            if (referer.isNotBlank()) setRequestProperty("Referer", referer)
            if (!origin.isNullOrBlank()) setRequestProperty("Origin", origin)
        }
        val task = executor.submit {
            try {
                if (!continuation.isActive) return@submit
                val code = connection.responseCode
                NetworkPlaybackProfile.recordRtt((System.nanoTime() - startedNs) / 1_000_000L)
                if (code !in 200..299) {
                    throw ProviderSiteHttpException(code, "HTTP $code")
                }
                val finalUrl = connection.url?.toString().orEmpty().ifBlank { url }
                val bodyStartNs = System.nanoTime()
                val bytes = connection.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (out.size() + n > MAX_BYTES) error("Response too large")
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
                NetworkPlaybackProfile.recordTransfer(bytes.size.toLong(), (System.nanoTime() - bodyStartNs) / 1_000_000L)
                continuation.resume(finalUrl to bytes)
            } catch (error: Exception) {
                continuation.resumeWithException(error)
            } finally {
                connection.disconnect()
            }
        }
        continuation.invokeOnCancellation {
            task.cancel(true)
            connection.disconnect()
        }
    }
}

/**
 * Pure-HTTP resolver for VixSrc (`vixsrc.to`). Rewrites original-language audio as DEFAULT=YES
 * inside the shared [InMemoryManifestCache] so Media3 plays the right language in 0 extra fetches.
 */
internal object VixSrcNativeCatalog {
    suspend fun resolve(
        selection: PlaybackSelection,
        positionMs: Long,
        requireOriginalAudio: Boolean = true,
        embedUrlOverride: String? = null,
    ): NativePlaybackRequest = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val media = selection.media
        val embedUrl = embedUrlOverride ?: run {
            val apiUrl = if (media.type == MediaType.TV) {
                "$VIXSRC_BASE/api/tv/${media.id}/${selection.seasonNumber ?: 1}/${selection.episodeNumber ?: 1}"
            } else {
                "$VIXSRC_BASE/api/movie/${media.id}"
            }
            val (_, apiBytes) = try {
                DirectCatalogHttp.get(apiUrl, "$VIXSRC_BASE/", VIXSRC_BASE, "application/json,*/*")
            } catch (http: ProviderSiteHttpException) {
                if (http.status in setOf(404, 410)) throw ProviderItemUnavailable(selection.source.identity)
                throw http
            }
            val src = JSONObject(apiBytes.toString(Charsets.UTF_8)).optString("src")
                .takeIf { it.isNotBlank() } ?: throw ProviderItemUnavailable(selection.source.identity)
            val resolved = URI(VIXSRC_BASE).resolve(src)
            require(
                resolved.scheme == "https" &&
                    resolved.userInfo == null &&
                    resolved.host.orEmpty().lowercase(java.util.Locale.ROOT).removePrefix("www.") == "vixsrc.to",
            ) { "Invalid VixSrc embed URL" }
            resolved.toString()
        }
        currentCoroutineContext().ensureActive()
        val (finalEmbedUrl, embedBytes) = try {
            DirectCatalogHttp.get(embedUrl, "$VIXSRC_BASE/", accept = "text/html,*/*")
        } catch (http: ProviderSiteHttpException) {
            if (http.status in setOf(404, 410)) throw ProviderItemUnavailable(selection.source.identity)
            throw http
        }
        val masterUrl = parseVixSrcMasterUrl(embedBytes.toString(Charsets.UTF_8))
            ?: throw ProviderItemUnavailable(selection.source.identity)
        val (finalMasterUrl, masterBytes) = DirectCatalogHttp.get(masterUrl, finalEmbedUrl, VIXSRC_BASE)
        val masterText = masterBytes.toString(Charsets.UTF_8)
        check(masterText.trimStart().startsWith("#EXTM3U")) { "VixSrc did not return an HLS master playlist" }
        val originalLang = media.originalLanguage.trim().lowercase(java.util.Locale.ROOT)
        val hasSeparateAudio = hasVixSrcAudioTracks(masterText)
        val (rewritten, matchesOriginal) = rewriteVixSrcMasterAudio(masterText, originalLang)
        // Strict automatic pass refuses unverified non-Italian single-audio VixSrc copies
        // so verified English/native providers always win; relaxed/explicit passes allow them.
        if (requireOriginalAudio && originalLang.isNotBlank() && originalLang != "und" && !matchesOriginal) {
            if (hasSeparateAudio || !languageMatches("it", originalLang)) {
                throw DirectAudioLanguageMismatchException(selection.source.identity, originalLang)
            }
        }
        InMemoryManifestCache.shared.put(
            requestedUrl = masterUrl,
            finalUrl = finalMasterUrl,
            bytes = rewritten.toByteArray(Charsets.UTF_8),
            contentType = "application/vnd.apple.mpegurl",
        )
        NativePlaybackRequest(
            url = masterUrl,
            mimeType = "application/x-mpegURL",
            referer = finalEmbedUrl,
            userAgent = DIRECT_BROWSER_UA,
            cookie = "",
            title = media.title,
            positionMs = positionMs,
            playing = true,
            selectionJson = selection.nativeJson(),
            sourceAudioLanguage = if (matchesOriginal && hasSeparateAudio) originalLang else "",
        )
    }
}

/** Pure-HTTP resolver for Punkflix (`punkflix.net`) with duration verification and exact muxed captions. */
internal object PunkflixNativeCatalog {
    suspend fun resolve(
        selection: PlaybackSelection,
        positionMs: Long,
        requireOriginalAudio: Boolean = true,
    ): NativePlaybackRequest = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val media = selection.media
        val path = if (media.type == MediaType.TV) {
            "tv/${media.id}/${selection.seasonNumber ?: 1}/${selection.episodeNumber ?: 1}.json"
        } else {
            "movie/${media.id}.json"
        }
        val (_, bytes) = try {
            DirectCatalogHttp.get(
                url = "https://punkflix.net/$path",
                referer = PUNKFLIX_REFERER,
                origin = PUNKFLIX_ORIGIN,
                accept = "application/json,*/*",
            )
        } catch (http: ProviderSiteHttpException) {
            if (http.status in setOf(404, 410)) throw ProviderItemUnavailable(selection.source.identity)
            throw http
        }
        val hit = parsePunkflixJson(bytes.toString(Charsets.UTF_8), media.originalLanguage)
            ?: throw ProviderItemUnavailable(selection.source.identity)
        if (requireOriginalAudio && !hit.matchesOriginalAudio) {
            throw DirectAudioLanguageMismatchException(selection.source.identity, media.originalLanguage)
        }
        val expectedRange = nativeDurationRange(selection)
        if (expectedRange != null && hit.durationMs > 0L) {
            verifyNativeDuration(hit.durationMs, expectedRange)
        }
        val captionsJson = JSONArray().apply {
            hit.subtitles.forEach { sub ->
                val code = canonicalSubtitleLanguageCode(sub.rawLanguage)
                if (com.aliflix.app.model.SubtitleLanguage.entries.any { it.code == code }) {
                    put(JSONObject().put("language", code).put("label", sub.title.ifBlank { code }).put("file", sub.url))
                }
            }
        }.toString()
        val sourceLang = hit.audioLanguages.firstOrNull { languageMatches(it, media.originalLanguage) }
            ?.let(::normalizedAudioLanguage).orEmpty()
        NativePlaybackRequest(
            url = hit.url,
            mimeType = hit.mimeType,
            referer = hit.referer,
            userAgent = DIRECT_BROWSER_UA,
            cookie = "",
            title = media.title,
            positionMs = positionMs,
            playing = true,
            selectionJson = selection.nativeJson(),
            sourceSubtitleOptions = captionsJson,
            sourceAudioLanguage = sourceLang,
        )
    }
}
