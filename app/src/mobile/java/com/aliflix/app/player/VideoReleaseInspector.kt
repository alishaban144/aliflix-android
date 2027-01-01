@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import com.aliflix.app.downloads.LocalMediaFilenameParser
import com.aliflix.app.downloads.SavedDownload
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import kotlin.math.abs

internal object VideoReleaseInspector {
    private const val MAX_PEEK_BYTES = 131_072
    private const val INSPECT_TIMEOUT_MS = 3_500L

    fun initialFromRequest(
        selection: PlaybackSelection?,
        request: NativePlaybackRequest?,
    ): VideoReleaseInfo? {
        if (request == null) return null
        val media = selection?.media
        val title = media?.title?.ifBlank { request.title } ?: request.title
        val year = media?.year?.take(4)?.toIntOrNull()
        val season = if (media?.type == MediaType.TV) selection.seasonNumber else null
        val episode = if (media?.type == MediaType.TV) selection.episodeNumber else null

        var acc = VideoReleaseInfo.fromJson(request.releaseInfoJson)
        if (request.isLocalMedia && request.localFileName.isNotBlank()) {
            val localParsed = LocalMediaFilenameParser.extractReleaseInfo(
                fileName = request.localFileName,
                fileSizeBytes = request.localFileSize,
                fallbackTitle = title,
                fallbackYear = year,
                season = season,
                episode = episode,
            )
            acc = VideoReleaseParser.mergeReleaseInfo(acc, localParsed)
        }
        if (request.detectedReleaseName.isNotBlank()) {
            val hintParsed = VideoReleaseParser.parseReleaseString(
                raw = request.detectedReleaseName,
                fallbackTitle = title,
                fallbackYear = year,
                season = season,
                episode = episode,
                confidence = ReleaseConfidence.EXACT_SOURCE,
                sourceSignal = "provider-title",
            )
            acc = VideoReleaseParser.mergeReleaseInfo(acc, hintParsed)
        }
        if (acc == null && request.preferredVideoHeight > 0) {
            acc = VideoReleaseInfo(
                title = title,
                year = year,
                season = season,
                episode = episode,
                resolution = VideoReleaseParser.resolutionFromDimensions(
                    request.preferredVideoWidth,
                    request.preferredVideoHeight,
                ),
                confidence = ReleaseConfidence.STREAM_DETECTED,
                sourceSignal = "request-bounds",
            ).takeIf { it.hasTechnicalSignals() }
        }
        return acc
    }

    fun fromMedia3Tracks(
        selection: PlaybackSelection?,
        request: NativePlaybackRequest?,
        tracks: Tracks,
        mediaMetadata: MediaMetadata,
        durationMs: Long = 0L,
        totalSizeBytes: Long? = null,
    ): VideoReleaseInfo? {
        val seed = initialFromRequest(selection, request)
        val media = selection?.media
        val title = media?.title?.ifBlank { request?.title.orEmpty() } ?: request?.title.orEmpty()
        val year = media?.year?.take(4)?.toIntOrNull()
        val season = if (media?.type == MediaType.TV) selection.seasonNumber else null
        val episode = if (media?.type == MediaType.TV) selection.episodeNumber else null

        var selectedVideo: Format? = null
        var selectedAudio: Format? = null
        var metadataTitleHint = mediaMetadata.title?.toString().orEmpty()

        for (group in tracks.groups) {
            if (group.type == C.TRACK_TYPE_VIDEO) {
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    if (group.isTrackSelected(i)) {
                        selectedVideo = fmt
                        break
                    } else if (selectedVideo == null && group.isTrackSupported(i)) {
                        selectedVideo = fmt
                    }
                }
            } else if (group.type == C.TRACK_TYPE_AUDIO) {
                for (i in 0 until group.length) {
                    val fmt = group.getTrackFormat(i)
                    if (group.isTrackSelected(i)) {
                        selectedAudio = fmt
                        break
                    } else if (selectedAudio == null && group.isTrackSupported(i)) {
                        selectedAudio = fmt
                    }
                }
            }
        }

        val trackMetaHint = selectedVideo?.metadata?.let { meta ->
            (0 until meta.length()).mapNotNull { idx ->
                meta.get(idx).toString().takeIf { VideoReleaseParser.looksInformativeReleaseName(it) }
            }.firstOrNull()
        }.orEmpty()

        val chosenRawHint = listOf(metadataTitleHint, trackMetaHint)
            .firstOrNull { VideoReleaseParser.looksInformativeReleaseName(it) }
            .orEmpty()
        val parsedMetaTitle = if (chosenRawHint.isNotBlank()) {
            VideoReleaseParser.parseReleaseString(
                raw = chosenRawHint,
                fallbackTitle = title,
                fallbackYear = year,
                season = season,
                episode = episode,
                confidence = ReleaseConfidence.EXACT_SOURCE,
                sourceSignal = "media3-metadata",
            )
        } else null

        val resolution = selectedVideo?.let {
            VideoReleaseParser.resolutionFromDimensions(it.width, it.height)
        }.orEmpty()
        var videoCodec = ""
        var bitDepth = ""
        var dynamicRange = ""
        selectedVideo?.let { vf ->
            val codecs = vf.codecs.orEmpty().lowercase(Locale.ROOT)
            val mime = vf.sampleMimeType.orEmpty().lowercase(Locale.ROOT)
            videoCodec = when {
                codecs.startsWith("hvc1") || codecs.startsWith("hev1") || codecs.startsWith("dvh1") ||
                    codecs.startsWith("dvhe") || mime == MimeTypes.VIDEO_H265 -> "HEVC"
                codecs.startsWith("av01") || mime == MimeTypes.VIDEO_AV1 -> "AV1"
                codecs.startsWith("vp09") || mime == MimeTypes.VIDEO_VP9 -> "VP9"
                codecs.startsWith("avc1") || mime == MimeTypes.VIDEO_H264 -> "H264"
                else -> ""
            }
            if (vf.colorInfo?.lumaBitdepth == 10 || codecs.startsWith("hvc1.2") || codecs.startsWith("hev1.2") || codecs.startsWith("avc1.6e")) {
                bitDepth = "10bit"
            }
            dynamicRange = when {
                codecs.startsWith("dvh1") || codecs.startsWith("dvhe") || codecs.startsWith("dav1") || mime == MimeTypes.VIDEO_DOLBY_VISION -> {
                    bitDepth = "10bit"
                    "DV"
                }
                vf.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> {
                    if (bitDepth.isBlank()) bitDepth = "10bit"
                    "HDR10"
                }
                vf.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> {
                    if (bitDepth.isBlank()) bitDepth = "10bit"
                    "HLG"
                }
                else -> ""
            }
        }

        var audioCodec = ""
        var audioChannels = ""
        var audioObject = ""
        selectedAudio?.let { af ->
            val codecs = af.codecs.orEmpty().lowercase(Locale.ROOT)
            val mime = af.sampleMimeType.orEmpty().lowercase(Locale.ROOT)
            val label = af.label.orEmpty()
            audioCodec = when {
                mime == MimeTypes.AUDIO_E_AC3_JOC || mime == MimeTypes.AUDIO_E_AC3 || codecs.startsWith("ec-3") -> "DD+"
                mime == MimeTypes.AUDIO_AC3 || codecs.startsWith("ac-3") -> "DD"
                mime == MimeTypes.AUDIO_DTS || mime == MimeTypes.AUDIO_DTS_HD || mime == "audio/vnd.dts.uhd" ||
                    codecs.startsWith("dtsc") || codecs.startsWith("dtse") || codecs.startsWith("dtsh") -> "DTS"
                mime == MimeTypes.AUDIO_TRUEHD -> "TrueHD"
                mime == MimeTypes.AUDIO_AAC || codecs.startsWith("mp4a") -> "AAC"
                mime == MimeTypes.AUDIO_OPUS -> "Opus"
                mime == MimeTypes.AUDIO_FLAC -> "FLAC"
                else -> ""
            }
            if (mime == MimeTypes.AUDIO_E_AC3_JOC || label.contains("Atmos", ignoreCase = true)) {
                audioObject = "Atmos"
            }
            audioChannels = when {
                af.channelCount >= 8 || label.contains("7.1") -> "7.1"
                af.channelCount == 6 || label.contains("5.1") -> "5.1"
                af.channelCount == 2 -> "2.0"
                else -> ""
            }
        }

        val fps = selectedVideo?.frameRate?.takeIf { it > 1f }?.let {
            String.format(Locale.ROOT, "%.3f", it).trimEnd('0').trimEnd('.')
        }.orEmpty()

        val sizeBytes = totalSizeBytes
            ?: request?.localFileSize?.takeIf { it > 0L }
            ?: selectedVideo?.bitrate?.takeIf { it > 0 && durationMs > 30_000L }?.let { br ->
                val audioBr = selectedAudio?.bitrate?.takeIf { it > 0 } ?: 0
                ((br.toLong() + audioBr.toLong()) * durationMs) / 8_000L
            }
        val sizeTag = sizeBytes?.let(VideoReleaseParser::formatSizeTag).orEmpty()

        val isHls = request?.mimeType?.contains("mpegurl", ignoreCase = true) == true ||
            request?.url?.substringBefore('?')?.endsWith(".m3u8", ignoreCase = true) == true
        val trackDerived = VideoReleaseInfo(
            title = title,
            year = year,
            season = season,
            episode = episode,
            resolution = resolution,
            bitDepth = bitDepth,
            dynamicRange = dynamicRange,
            sourceType = if (isHls && resolution.isNotBlank()) "WEB" else "",
            sizeTag = sizeTag,
            audioCodec = audioCodec,
            audioChannels = audioChannels,
            audioObjectTag = audioObject,
            videoCodec = videoCodec,
            frameRate = fps,
            confidence = ReleaseConfidence.STREAM_DETECTED,
            sourceSignal = "media3-tracks",
        ).takeIf { it.hasTechnicalSignals() }

        return VideoReleaseParser.mergeReleaseInfo(
            seed,
            VideoReleaseParser.mergeReleaseInfo(parsedMetaTitle, trackDerived),
        )
    }

    suspend fun inspectStreamBackground(
        context: Context,
        selection: PlaybackSelection?,
        request: NativePlaybackRequest?,
        current: VideoReleaseInfo?,
        durationMs: Long = 0L,
        timeoutMs: Long = INSPECT_TIMEOUT_MS,
    ): VideoReleaseInfo? = withContext(Dispatchers.IO) {
        if (request == null) return@withContext current
        val media = selection?.media
        val title = media?.title?.ifBlank { request.title } ?: request.title
        val year = media?.year?.take(4)?.toIntOrNull()
        val season = if (media?.type == MediaType.TV) selection.seasonNumber else null
        val episode = if (media?.type == MediaType.TV) selection.episodeNumber else null

        var merged = VideoReleaseParser.mergeReleaseInfo(current, initialFromRequest(selection, request))
        try {
            withTimeoutOrNull(timeoutMs) {
                if (request.isLocalMedia) {
                    merged = VideoReleaseParser.mergeReleaseInfo(
                        merged,
                        inspectLocalBytes(context, request, title, year, season, episode),
                    )
                    if (selection != null && selection.media.id > 0) {
                        val fp = subtitleVideoFingerprint(context, request)
                        if (fp != null) {
                            merged = VideoReleaseParser.mergeReleaseInfo(
                                merged,
                                lookupHashMatchedSubtitle(selection, fp, title, year, season, episode),
                            )
                        }
                    }
                    return@withTimeoutOrNull
                }

                val streamUrl = request.resolveStreamUrl(request.url)
                if (!isNativeStreamUrl(streamUrl)) return@withTimeoutOrNull

                val isHls = request.mimeType.contains("mpegurl", ignoreCase = true) ||
                    streamUrl.substringBefore('?').substringBefore('#').endsWith(".m3u8", ignoreCase = true)

                if (isHls) {
                    val masterPeek = httpPeek(streamUrl, request, maxBytes = MAX_PEEK_BYTES)
                    if (masterPeek != null) {
                        extractFileHint(streamUrl, masterPeek.contentDisposition, title, year, season, episode)?.let {
                            merged = VideoReleaseParser.mergeReleaseInfo(merged, it)
                        }
                        val manifestText = String(masterPeek.bytes, Charsets.UTF_8)
                        val prefHeight = request.preferredVideoHeight.takeIf { it > 0 }
                        VideoReleaseParser.parseHlsMasterManifest(
                            manifest = manifestText,
                            preferredHeight = prefHeight,
                            title = title,
                            year = year,
                            season = season,
                            episode = episode,
                            durationMs = durationMs,
                        )?.let { hlsInfo ->
                            merged = VideoReleaseParser.mergeReleaseInfo(merged, hlsInfo)
                        }
                        val probeUrls = extractHlsBinaryProbeTargets(streamUrl, manifestText, prefHeight)
                        for (variantUrl in probeUrls.take(1)) {
                            val resolvedVariant = request.resolveStreamUrl(variantUrl)
                            val variantBytes = httpPeek(resolvedVariant, request, maxBytes = MAX_PEEK_BYTES)?.bytes
                                ?: continue
                            val variantText = String(variantBytes, Charsets.UTF_8)
                            if (variantText.trimStart().startsWith("#EXTM3U")) {
                                val segmentTargets = extractMediaSegmentTargets(resolvedVariant, variantText)
                                for (segUrl in segmentTargets.take(2)) {
                                    val segPeek = httpPeek(request.resolveStreamUrl(segUrl), request, maxBytes = MAX_PEEK_BYTES)
                                        ?: continue
                                    VideoReleaseParser.parseBinaryStreamBytes(
                                        bytes = segPeek.bytes,
                                        title = title,
                                        year = year,
                                        season = season,
                                        episode = episode,
                                    )?.let { bin ->
                                        merged = VideoReleaseParser.mergeReleaseInfo(merged, bin)
                                    }
                                }
                            } else {
                                VideoReleaseParser.parseBinaryStreamBytes(
                                    bytes = variantBytes,
                                    title = title,
                                    year = year,
                                    season = season,
                                    episode = episode,
                                )?.let { bin ->
                                    merged = VideoReleaseParser.mergeReleaseInfo(merged, bin)
                                }
                            }
                        }
                    }
                } else {
                    val headPeek = httpPeek(streamUrl, request, maxBytes = MAX_PEEK_BYTES)
                    if (headPeek != null) {
                        extractFileHint(streamUrl, headPeek.contentDisposition, title, year, season, episode)?.let {
                            merged = VideoReleaseParser.mergeReleaseInfo(merged, it)
                        }
                        if (headPeek.totalLength > 0L) {
                            val sizeTag = VideoReleaseParser.formatSizeTag(headPeek.totalLength)
                            if (sizeTag.isNotBlank()) {
                                merged = VideoReleaseParser.mergeReleaseInfo(
                                    merged,
                                    VideoReleaseInfo(
                                        title = title, year = year, season = season, episode = episode,
                                        sizeTag = sizeTag, sourceType = "WEB",
                                        confidence = ReleaseConfidence.STREAM_DETECTED,
                                        sourceSignal = "http-content-range",
                                    ),
                                )
                            }
                        }
                        VideoReleaseParser.parseBinaryStreamBytes(
                            bytes = headPeek.bytes,
                            title = title,
                            year = year,
                            season = season,
                            episode = episode,
                        )?.let { bin ->
                            merged = VideoReleaseParser.mergeReleaseInfo(merged, bin)
                        }
                    }
                    if (selection != null && selection.media.id > 0 && merged?.confidence != ReleaseConfidence.EXACT_SOURCE) {
                        val fp = subtitleVideoFingerprint(request)
                        if (fp != null) {
                            merged = VideoReleaseParser.mergeReleaseInfo(
                                merged,
                                lookupHashMatchedSubtitle(selection, fp, title, year, season, episode),
                            )
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Silent background inspection must never surface errors.
        }
        merged
    }

    suspend fun inspectOfflineDownload(
        saved: SavedDownload,
        offlineFactory: DataSource.Factory?,
    ): VideoReleaseInfo? = withContext(Dispatchers.IO) {
        val sel = saved.selection
        val title = sel.media.title.ifBlank { saved.playback.title }
        val year = sel.media.year.take(4).toIntOrNull()
        val season = if (sel.media.type == MediaType.TV) sel.seasonNumber else null
        val episode = if (sel.media.type == MediaType.TV) sel.episodeNumber else null

        var merged = VideoReleaseParser.mergeReleaseInfo(
            VideoReleaseInfo.fromJson(saved.playback.releaseInfoJson),
            saved.playback.detectedReleaseName.takeIf { it.isNotBlank() }?.let {
                VideoReleaseParser.parseReleaseString(
                    raw = it,
                    fallbackTitle = title,
                    fallbackYear = year,
                    season = season,
                    episode = episode,
                    confidence = ReleaseConfidence.EXACT_SOURCE,
                    sourceSignal = "offline-provider-name",
                )
            },
        )
        val totalBytes = saved.downloadedBytes.coerceAtLeast(saved.download.contentLength)
        val sizeTag = VideoReleaseParser.formatSizeTag(totalBytes)
        val qualityRes = VideoReleaseParser.parseReleaseString(
            saved.quality,
            fallbackTitle = title,
            fallbackYear = year,
            season = season,
            episode = episode,
            confidence = ReleaseConfidence.STREAM_DETECTED,
            sourceSignal = "offline-quality",
        )
        merged = VideoReleaseParser.mergeReleaseInfo(merged, qualityRes)
        if (sizeTag.isNotBlank()) {
            merged = VideoReleaseParser.mergeReleaseInfo(
                merged,
                VideoReleaseInfo(
                    title = title, year = year, season = season, episode = episode,
                    sizeTag = sizeTag,
                    confidence = ReleaseConfidence.STREAM_DETECTED,
                    sourceSignal = "offline-bytes",
                ),
            )
        }

        if (offlineFactory != null) {
            runCatching {
                val uri = saved.download.request.uri
                val ds = offlineFactory.createDataSource()
                val rawBytes = DataSourceInputStream(ds, DataSpec.Builder().setUri(uri).setPosition(0L).setLength(MAX_PEEK_BYTES.toLong()).build()).use { input ->
                    readBoundedBytes(input, MAX_PEEK_BYTES)
                }
                val asText = String(rawBytes, Charsets.UTF_8)
                if (asText.trimStart().startsWith("#EXTM3U")) {
                    val prefHeight = VideoReleaseParser.parseReleaseString(saved.quality)?.resolution?.removeSuffix("p")?.toIntOrNull()
                    VideoReleaseParser.parseHlsMasterManifest(
                        manifest = asText,
                        preferredHeight = prefHeight,
                        title = title,
                        year = year,
                        season = season,
                        episode = episode,
                    )?.let { hls ->
                        merged = VideoReleaseParser.mergeReleaseInfo(merged, hls)
                    }
                } else {
                    VideoReleaseParser.parseBinaryStreamBytes(rawBytes, title, year, season, episode)?.let { bin ->
                        merged = VideoReleaseParser.mergeReleaseInfo(merged, bin)
                    }
                }
            }
        }
        merged
    }

    fun corroborateFromVerifiedSubtitle(
        current: VideoReleaseInfo?,
        selection: PlaybackSelection?,
        track: SubtitleTrack,
        offsetSeconds: Double = 0.0,
        rate: Double = 1.0,
    ): VideoReleaseInfo? {
        if (track.releaseName.isBlank()) return current
        val media = selection?.media
        val title = media?.title.orEmpty()
        val year = media?.year?.take(4)?.toIntOrNull()
        val season = if (media?.type == MediaType.TV) selection.seasonNumber else null
        val episode = if (media?.type == MediaType.TV) selection.episodeNumber else null

        if (track.hashMatched) {
            val exact = VideoReleaseParser.parseReleaseString(
                raw = track.releaseName,
                fallbackTitle = title,
                fallbackYear = year,
                season = season,
                episode = episode,
                confidence = ReleaseConfidence.EXACT_SOURCE,
                sourceSignal = "subtitle-moviehash",
            )
            return VideoReleaseParser.mergeReleaseInfo(current, exact)
        }

        // Only corroborate non-conflicting edition/source tags when audio sync verified tight timing match.
        if (abs(offsetSeconds) <= 0.35 && rate in 0.999..1.001 && current != null) {
            val subInfo = VideoReleaseParser.parseReleaseString(
                raw = track.releaseName,
                fallbackTitle = title,
                fallbackYear = year,
                season = season,
                episode = episode,
                confidence = ReleaseConfidence.EDITION_MATCHED,
                sourceSignal = "sync-edition-corroboration",
            ) ?: return current
            val compatibleRes = current.resolution.isBlank() || subInfo.resolution.isBlank() ||
                current.resolution.equals(subInfo.resolution, ignoreCase = true)
            if (!compatibleRes) return current
            return current.copy(
                edition = current.edition.ifBlank { subInfo.edition },
                sourceType = if (current.sourceType == "WEB" && subInfo.sourceType.isNotBlank()) subInfo.sourceType else current.sourceType.ifBlank { subInfo.sourceType },
                confidence = if (current.confidence.weight < ReleaseConfidence.EDITION_MATCHED.weight) ReleaseConfidence.EDITION_MATCHED else current.confidence,
            )
        }
        return current
    }

    private suspend fun lookupHashMatchedSubtitle(
        selection: PlaybackSelection,
        fingerprint: SubtitleVideoFingerprint,
        title: String,
        year: Int?,
        season: Int?,
        episode: Int?,
    ): VideoReleaseInfo? {
        val tracks = SubtitleRepository().search(selection, fingerprint = fingerprint).getOrNull().orEmpty()
        val matched = tracks.firstOrNull { it.hashMatched && it.releaseName.isNotBlank() } ?: return null
        return VideoReleaseParser.parseReleaseString(
            raw = matched.releaseName,
            fallbackTitle = title,
            fallbackYear = year,
            season = season,
            episode = episode,
            confidence = ReleaseConfidence.EXACT_SOURCE,
            sourceSignal = "subtitle-moviehash",
        )
    }

    private fun inspectLocalBytes(
        context: Context,
        request: NativePlaybackRequest,
        title: String,
        year: Int?,
        season: Int?,
        episode: Int?,
    ): VideoReleaseInfo? = runCatching {
        val uri = Uri.parse(request.url)
        val bytes = when (uri.scheme?.lowercase(Locale.ROOT)) {
            "file" -> FileInputStream(uri.path?.let(::File) ?: return null).use { readBoundedBytes(it, MAX_PEEK_BYTES) }
            "content" -> context.contentResolver.openInputStream(uri)?.use { readBoundedBytes(it, MAX_PEEK_BYTES) }
            else -> null
        } ?: return null
        VideoReleaseParser.parseBinaryStreamBytes(bytes, title, year, season, episode)
    }.getOrNull()

    private fun extractFileHint(
        streamUrl: String,
        contentDisposition: String?,
        title: String,
        year: Int?,
        season: Int?,
        episode: Int?,
    ): VideoReleaseInfo? {
        val dispName = VideoReleaseParser.parseContentDispositionFileName(contentDisposition)
        val urlSegment = runCatching {
            URI(streamUrl).path?.substringAfterLast('/').orEmpty()
        }.getOrDefault("")
        val candidate = listOf(dispName, urlSegment).firstOrNull { VideoReleaseParser.looksInformativeReleaseName(it) }
            ?: return null
        return VideoReleaseParser.parseReleaseString(
            raw = candidate,
            fallbackTitle = title,
            fallbackYear = year,
            season = season,
            episode = episode,
            confidence = ReleaseConfidence.EXACT_SOURCE,
            sourceSignal = if (dispName == candidate) "content-disposition" else "url-filename",
        )
    }

    private fun extractHlsBinaryProbeTargets(
        masterUrl: String,
        manifest: String,
        preferredHeight: Int?,
    ): List<String> {
        val lines = manifest.lines()
        val candidates = mutableListOf<Pair<Int, String>>()
        for (i in lines.indices) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val height = Regex("RESOLUTION=\\d+x(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val nextUri = lines.drop(i + 1).firstOrNull { it.trim().isNotBlank() && !it.trim().startsWith("#") }?.trim()
                if (!nextUri.isNullOrBlank()) {
                    val resolved = runCatching { URI(masterUrl).resolve(nextUri).toString() }.getOrNull()
                    if (resolved != null) candidates += height to resolved
                }
            }
        }
        val sorted = if (preferredHeight != null && preferredHeight > 0) {
            candidates.sortedBy { abs(it.first - preferredHeight) }
        } else {
            candidates.sortedByDescending { it.first }
        }
        if (sorted.isNotEmpty()) return sorted.map { it.second }
        // Already a media playlist: extract init segment and/or first segment directly.
        return extractMediaSegmentTargets(masterUrl, manifest)
    }

    private fun extractMediaSegmentTargets(playlistUrl: String, manifest: String): List<String> {
        val targets = mutableListOf<String>()
        Regex("#EXT-X-MAP:[^\\r\\n]*URI=\"([^\"]+)\"").find(manifest)?.groupValues?.getOrNull(1)?.let { initUri ->
            runCatching { URI(playlistUrl).resolve(initUri).toString() }.getOrNull()?.let { targets += it }
        }
        manifest.lineSequence()
            .map(String::trim)
            .firstOrNull { it.isNotEmpty() && !it.startsWith('#') }
            ?.let { seg -> runCatching { URI(playlistUrl).resolve(seg).toString() }.getOrNull()?.let { targets += it } }
        return targets.distinct()
    }

    private data class HttpPeekResult(
        val bytes: ByteArray,
        val contentDisposition: String?,
        val totalLength: Long,
    )

    private fun httpPeek(url: String, request: NativePlaybackRequest, maxBytes: Int): HttpPeekResult? = runCatching {
        val client = SharedCatalogueHttp.clientWithTimeouts(
            base = SharedCatalogueHttp.streamingClient,
            connectTimeoutMs = 2_000,
            readTimeoutMs = 2_500,
        ).newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val initialHost = runCatching { URI(request.url).host?.lowercase(Locale.ROOT) }.getOrNull()
        var currentUrl = url
        for (hop in 0..4) {
            val currentUri = runCatching { URI(currentUrl) }.getOrNull() ?: return@runCatching null
            val scheme = currentUri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return@runCatching null
            val reqBuilder = okhttp3.Request.Builder()
                .url(currentUrl)
                .header("Range", "bytes=0-${maxBytes - 1}")
                .header("Accept-Encoding", "identity")
            if (request.userAgent.isNotBlank()) reqBuilder.header("User-Agent", request.userAgent)
            PlaybackNavigationPolicy.streamRequestHeaders(currentUrl, request.referer).forEach { (k, v) ->
                reqBuilder.header(k, v)
            }
            val curHost = currentUri.host?.lowercase(Locale.ROOT)
            if (request.cookie.isNotBlank() && curHost != null && curHost == initialHost) {
                reqBuilder.header("Cookie", request.cookie)
            }
            client.newCall(reqBuilder.build()).execute().use { response ->
                if (response.code in 300..399) {
                    val loc = response.header("Location")?.trim().orEmpty()
                    if (loc.isBlank() || hop == 4) return@runCatching null
                    currentUrl = currentUri.resolve(loc).toString()
                    return@use
                }
                if (response.code !in 200..299) return@runCatching null
                val totalLength = response.header("Content-Range")
                    ?.substringAfter('/', "")
                    ?.trim()
                    ?.toLongOrNull()
                    ?: response.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it > 0L && response.code == 200 }
                    ?: 0L
                val bytes = response.body?.byteStream()?.use { readBoundedBytes(it, maxBytes) } ?: return@runCatching null
                return@runCatching HttpPeekResult(bytes, response.header("Content-Disposition"), totalLength)
            }
        }
        null
    }.getOrNull()

    private fun readBoundedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 16_384))
        val buf = ByteArray(8_192)
        var total = 0
        while (total < maxBytes) {
            val read = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (read <= 0) break
            out.write(buf, 0, read)
            total += read
        }
        return out.toByteArray()
    }
}
