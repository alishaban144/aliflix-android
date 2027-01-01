package com.aliflix.app.player

import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackProvider
import com.aliflix.app.model.PlaybackSelection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

internal class DirectAudioLanguageMismatchException(
    val provider: PlaybackProvider,
    val expectedLanguage: String,
) : Exception("${provider.displayName}: original audio track not confirmed for $expectedLanguage")

private object DirectCatalogHttp {
    private const val MAX_BYTES = 2 * 1024 * 1024

    suspend fun get(
        url: String,
        referer: String,
        origin: String? = null,
        accept: String = "*/*",
        timeoutOverrideMs: Int? = null,
    ): Pair<String, ByteArray> {
        val config = NetworkPlaybackProfile.current()
        val connectTimeout = timeoutOverrideMs ?: config.httpConnectTimeoutMs.coerceAtMost(6_000)
        val readTimeout = timeoutOverrideMs ?: config.httpReadTimeoutMs.coerceAtLeast(6_000)
        val client = SharedCatalogueHttp.clientWithTimeouts(
            base = SharedCatalogueHttp.client,
            connectTimeoutMs = connectTimeout,
            readTimeoutMs = readTimeout,
        )
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", DIRECT_BROWSER_UA)
            .header("Accept", accept)
        if (referer.isNotBlank()) reqBuilder.header("Referer", referer)
        if (!origin.isNullOrBlank()) reqBuilder.header("Origin", origin)
        return try {
            val res = SharedCatalogueHttp.execute(
                request = reqBuilder.build(),
                okHttpClient = client,
                maxBytes = MAX_BYTES,
                onRttMs = NetworkPlaybackProfile::recordRtt,
                onTransfer = NetworkPlaybackProfile::recordTransfer,
            )
            res.finalUrl.ifBlank { url } to res.bytes
        } catch (http: SharedHttpStatusException) {
            throw ProviderSiteHttpException(http.status, http.host)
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
        val audioLangs = extractHlsAudioLanguages(rewritten)
        val resolvedAudioLang = when {
            matchesOriginal && hasSeparateAudio -> originalLang
            !hasSeparateAudio -> "it"
            else -> audioLangs.firstOrNull().orEmpty()
        }
        val hlsRelease = VideoReleaseParser.parseHlsMasterManifest(
            manifest = rewritten,
            title = media.title,
            year = media.year.take(4).toIntOrNull(),
            season = if (media.type == MediaType.TV) selection.seasonNumber else null,
            episode = if (media.type == MediaType.TV) selection.episodeNumber else null,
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
            sourceAudioLanguage = resolvedAudioLang,
            releaseInfoJson = hlsRelease?.toJson().orEmpty(),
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
        val sourceLang = (hit.audioLanguages.firstOrNull { languageMatches(it, media.originalLanguage) }
            ?: hit.audioLanguages.firstOrNull { it != "und" })
            ?.let(::normalizedAudioLanguage).orEmpty()
        val releaseInfo = buildPunkflixReleaseInfo(selection, hit)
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
            detectedReleaseName = hit.releaseTitle.takeIf { VideoReleaseParser.looksInformativeReleaseName(it) }.orEmpty(),
            releaseInfoJson = releaseInfo?.toJson().orEmpty(),
        )
    }

    private fun buildPunkflixReleaseInfo(
        selection: PlaybackSelection,
        hit: DirectStreamResult,
    ): VideoReleaseInfo? {
        val media = selection.media
        val year = media.year.take(4).toIntOrNull()
        val season = if (media.type == MediaType.TV) selection.seasonNumber else null
        val episode = if (media.type == MediaType.TV) selection.episodeNumber else null
        val parsedRelease = hit.releaseTitle.takeIf { VideoReleaseParser.looksInformativeReleaseName(it) }?.let {
            VideoReleaseParser.parseReleaseString(
                raw = it,
                fallbackTitle = media.title,
                fallbackYear = year,
                season = season,
                episode = episode,
                confidence = ReleaseConfidence.EXACT_SOURCE,
                sourceSignal = "punkflix-release",
            )
        }
        val parsedAudioTitle = hit.audioTitle.takeIf { it.isNotBlank() }?.let {
            VideoReleaseParser.parseReleaseString(
                raw = it,
                fallbackTitle = media.title,
                fallbackYear = year,
                season = season,
                episode = episode,
                confidence = ReleaseConfidence.STREAM_DETECTED,
                sourceSignal = "punkflix-audio-title",
            )
        }
        val normalizedVideoCodec = when {
            hit.videoCodec.contains("hevc", true) || hit.videoCodec.contains("265", true) -> "HEVC"
            hit.videoCodec.contains("av1", true) -> "AV1"
            hit.videoCodec.contains("vp9", true) -> "VP9"
            hit.videoCodec.contains("264", true) || hit.videoCodec.contains("avc", true) -> "H264"
            else -> hit.videoCodec
        }
        val normalizedHdr = when {
            hit.hdr.contains("vision", true) || hit.hdr.equals("dv", true) || hit.hdr.equals("dovi", true) -> "DV"
            hit.hdr.contains("10+", true) -> "HDR10+"
            hit.hdr.contains("hdr10", true) -> "HDR10"
            hit.hdr.contains("hlg", true) -> "HLG"
            hit.hdr.contains("hdr", true) -> "HDR"
            else -> ""
        }
        val normalizedAudioCodec = when {
            hit.audioCodec.contains("truehd", true) -> "TrueHD"
            hit.audioCodec.contains("dts", true) -> if (hit.audioTitle.contains("master", true) || hit.audioCodec.contains("ma", true)) "DTS-HD.MA" else "DTS"
            hit.audioCodec.contains("eac3", true) || hit.audioCodec.contains("ec-3", true) || hit.audioCodec.contains("ddp", true) -> "DD+"
            hit.audioCodec.contains("ac3", true) || hit.audioCodec.contains("ac-3", true) -> "DD"
            hit.audioCodec.contains("aac", true) -> "AAC"
            hit.audioCodec.contains("opus", true) -> "Opus"
            hit.audioCodec.contains("flac", true) -> "FLAC"
            else -> parsedAudioTitle?.audioCodec.orEmpty()
        }
        val normalizedChannels = when {
            hit.audioChannels.contains("7.1") || hit.audioChannels == "8" -> "7.1"
            hit.audioChannels.contains("5.1") || hit.audioChannels == "6" -> "5.1"
            hit.audioChannels.contains("2.0") || hit.audioChannels == "2" -> "2.0"
            else -> parsedAudioTitle?.audioChannels.orEmpty()
        }
        val normalizedRes = when (hit.videoResolution.uppercase(java.util.Locale.ROOT)) {
            "4K", "UHD" -> "2160p"
            else -> hit.videoResolution.lowercase(java.util.Locale.ROOT)
        }
        val atmos = if (hit.audioTitle.contains("atmos", true) || hit.audioCodec.contains("atmos", true)) "Atmos" else parsedAudioTitle?.audioObjectTag.orEmpty()
        val structured = VideoReleaseInfo(
            title = media.title,
            year = year,
            season = season,
            episode = episode,
            resolution = normalizedRes,
            bitDepth = if (normalizedHdr.isNotBlank()) "10bit" else "",
            dynamicRange = normalizedHdr,
            sourceType = parsedAudioTitle?.sourceType?.takeIf { it.isNotBlank() } ?: if (normalizedRes.isNotBlank()) "WEB" else "",
            edition = parsedAudioTitle?.edition.orEmpty(),
            audioCodec = normalizedAudioCodec,
            audioChannels = normalizedChannels,
            audioObjectTag = atmos,
            videoCodec = normalizedVideoCodec,
            confidence = ReleaseConfidence.STREAM_DETECTED,
            sourceSignal = "punkflix-json",
        ).takeIf { it.hasTechnicalSignals() }
        return VideoReleaseParser.mergeReleaseInfo(parsedRelease, VideoReleaseParser.mergeReleaseInfo(parsedAudioTitle, structured))
    }
}
