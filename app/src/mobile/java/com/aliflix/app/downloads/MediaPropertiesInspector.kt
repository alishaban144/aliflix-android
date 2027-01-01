@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.downloads

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.offline.Download
import com.aliflix.app.model.MediaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.NumberFormat
import java.util.Locale

internal data class MediaPropertyRow(
    val label: String,
    val value: String,
    val selectable: Boolean = false,
)

internal data class MediaPropertySection(
    val title: String,
    val rows: List<MediaPropertyRow>,
)

internal data class MediaPropertiesModel(
    val title: String,
    val badge: String = "",
    val imageModel: Any? = null,
    val probing: Boolean = false,
    val sections: List<MediaPropertySection>,
)

internal object MediaPropertiesInspector {

    fun initialLocalProperties(entry: LocalVideoEntry, attachedSubtitles: List<UploadedSubtitleEntry>): MediaPropertiesModel {
        val thumb: Any? = entry.matchedMedia?.backdropUrl
            ?: entry.matchedMedia?.posterUrl
            ?: entry.thumbnailPath?.let(::File)?.takeIf(File::isFile)
        val badge = buildList {
            if (entry.effectiveMediaType == MediaType.TV && entry.seasonNumber != null && entry.episodeNumber != null) {
                add("S${entry.seasonNumber} E${entry.episodeNumber}")
            }
            if (entry.resolutionLabel.isNotBlank()) add(entry.resolutionLabel)
        }.joinToString(" · ")
        return MediaPropertiesModel(
            title = entry.displayTitle,
            badge = badge,
            imageModel = thumb,
            probing = true,
            sections = assembleLocalSections(entry, attachedSubtitles, ProbedDetails()),
        )
    }

    suspend fun inspectLocalVideo(
        context: Context,
        entry: LocalVideoEntry,
        attachedSubtitles: List<UploadedSubtitleEntry>,
    ): MediaPropertiesModel = withContext(Dispatchers.IO) {
        val probed = probeLocalUri(context, Uri.parse(entry.uri), entry.bitrateBps)
        val initial = initialLocalProperties(entry, attachedSubtitles)
        initial.copy(
            probing = false,
            sections = assembleLocalSections(entry, attachedSubtitles, probed),
        )
    }

    fun initialOfflineProperties(saved: SavedDownload): MediaPropertiesModel {
        val sel = saved.selection
        val badge = buildList {
            if (sel.media.type == MediaType.TV && sel.seasonNumber != null && sel.episodeNumber != null) {
                add("S${sel.seasonNumber} E${sel.episodeNumber}")
            }
            if (saved.quality.isNotBlank()) add(saved.quality)
        }.joinToString(" · ")
        return MediaPropertiesModel(
            title = sel.media.title.ifBlank { saved.playback.title },
            badge = badge,
            imageModel = sel.media.posterUrl,
            probing = true,
            sections = assembleOfflineSections(saved, null),
        )
    }

    suspend fun inspectOfflineDownload(
        downloads: OfflineDownloads,
        saved: SavedDownload,
    ): MediaPropertiesModel = withContext(Dispatchers.IO) {
        val streamProbe = runCatching { probeOfflineDownload(downloads.offlinePlaybackFactory(saved.playback), saved) }.getOrNull()
        initialOfflineProperties(saved).copy(
            probing = false,
            sections = assembleOfflineSections(saved, streamProbe),
        )
    }

    private data class TrackSummary(
        val mime: String,
        val width: Int = 0,
        val height: Int = 0,
        val fps: Float = 0f,
        val bitrateBps: Long = 0L,
        val sampleRate: Int = 0,
        val channels: Int = 0,
        val language: String = "",
        val durationUs: Long = 0L,
    )

    private data class ProbedDetails(
        val containerMime: String = "",
        val durationMs: Long = 0L,
        val width: Int = 0,
        val height: Int = 0,
        val rotation: Int = 0,
        val bitrateBps: Long = 0L,
        val frameRate: Float = 0f,
        val videoTracks: List<TrackSummary> = emptyList(),
        val audioTracks: List<TrackSummary> = emptyList(),
        val subtitleTracks: List<TrackSummary> = emptyList(),
    )

    private data class OfflineStreamProbe(
        val containerLabel: String = "",
        val durationUs: Long = 0L,
        val segmentsCount: Int = 0,
        val resolution: String = "",
        val codecs: String = "",
        val frameRate: Float = 0f,
        val bitrateBps: Long = 0L,
        val audioLanguages: List<String> = emptyList(),
        val subtitleLanguages: List<String> = emptyList(),
    )

    private fun probeLocalUri(context: Context, uri: Uri, knownBitrate: Long): ProbedDetails {
        var containerMime = ""
        var durationMs = 0L
        var width = 0
        var height = 0
        var rotation = 0
        var bitrate = knownBitrate
        var frameRate = 0f

        val retriever = MediaMetadataRetriever()
        runCatching {
            if (uri.scheme == "file") retriever.setDataSource(uri.path) else retriever.setDataSource(context, uri)
            containerMime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).orEmpty()
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (bitrate <= 0L) {
                bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            }
            frameRate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull() ?: 0f
            if (frameRate <= 0f && durationMs > 0L) {
                val frames = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull() ?: 0L
                if (frames > 0L) frameRate = (frames * 1000f) / durationMs.toFloat()
            }
        }
        runCatching { retriever.release() }

        val videos = mutableListOf<TrackSummary>()
        val audios = mutableListOf<TrackSummary>()
        val subs = mutableListOf<TrackSummary>()
        val extractor = MediaExtractor()
        runCatching {
            if (uri.scheme == "file") extractor.setDataSource(requireNotNull(uri.path)) else extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
                val br = if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) fmt.getInteger(MediaFormat.KEY_BIT_RATE).toLong() else 0L
                val lang = if (fmt.containsKey(MediaFormat.KEY_LANGUAGE)) fmt.getString(MediaFormat.KEY_LANGUAGE).orEmpty() else ""
                when {
                    mime.startsWith("video/") -> {
                        val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                        val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                        val fps = runCatching {
                            if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) fmt.getFloat(MediaFormat.KEY_FRAME_RATE) else 0f
                        }.getOrElse {
                            runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }.getOrDefault(0f)
                        }
                        if (w > 0 && width <= 0) width = w
                        if (h > 0 && height <= 0) height = h
                        if (fps > 0f && frameRate <= 0f) frameRate = fps
                        if (durationMs <= 0L && durUs > 0L) durationMs = durUs / 1000L
                        videos += TrackSummary(mime = mime, width = w, height = h, fps = fps, bitrateBps = br, language = lang, durationUs = durUs)
                    }
                    mime.startsWith("audio/") -> {
                        val sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                        val ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                        audios += TrackSummary(mime = mime, bitrateBps = br, sampleRate = sr, channels = ch, language = lang, durationUs = durUs)
                    }
                    mime.startsWith("text/") || mime.startsWith("application/") -> {
                        subs += TrackSummary(mime = mime, language = lang)
                    }
                }
            }
        }
        runCatching { extractor.release() }

        return ProbedDetails(
            containerMime = containerMime,
            durationMs = durationMs,
            width = width,
            height = height,
            rotation = rotation,
            bitrateBps = bitrate,
            frameRate = frameRate,
            videoTracks = videos,
            audioTracks = audios,
            subtitleTracks = subs,
        )
    }

    private fun probeOfflineDownload(factory: DataSource.Factory, saved: SavedDownload): OfflineStreamProbe {
        val uri = saved.download.request.uri
        val isHls = saved.playback.mimeType.contains("mpegurl", ignoreCase = true) ||
            uri.toString().substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        if (!isHls) {
            val headBytes = runCatching {
                val ds = factory.createDataSource()
                DataSourceInputStream(ds, DataSpec.Builder().setUri(uri).setPosition(0L).setLength(65_536L).build()).use { input ->
                    val buf = ByteArray(65_536)
                    var readTotal = 0
                    while (readTotal < buf.size) {
                        val n = input.read(buf, readTotal, buf.size - readTotal)
                        if (n <= 0) break
                        readTotal += n
                    }
                    buf.copyOf(readTotal)
                }
            }.getOrNull()
            val binInfo = headBytes?.let { com.aliflix.app.player.VideoReleaseParser.parseBinaryStreamBytes(it) }
            val releaseCodecs = listOfNotNull(
                binInfo?.videoCodec?.takeIf(String::isNotBlank),
                binInfo?.audioCodec?.takeIf(String::isNotBlank),
            ).joinToString(", ")
            return OfflineStreamProbe(
                containerLabel = "MP4",
                resolution = saved.releaseInfo?.resolution.orEmpty(),
                codecs = releaseCodecs,
            )
        }
        val ds = factory.createDataSource()
        val playlist = DataSourceInputStream(ds, DataSpec(uri)).use { HlsPlaylistParser().parse(uri, it) }
        return when (playlist) {
            is HlsMultivariantPlaylist -> {
                val variantIdx = (saved.download.request.streamKeys.firstOrNull { it.groupIndex == 0 }?.streamIndex ?: 0)
                    .coerceIn(0, playlist.variants.lastIndex.coerceAtLeast(0))
                val variant = playlist.variants.getOrNull(variantIdx)
                val mediaUri = variant?.url
                val mediaPl = if (mediaUri != null) {
                    runCatching {
                        val mds = factory.createDataSource()
                        DataSourceInputStream(mds, DataSpec(mediaUri)).use { HlsPlaylistParser().parse(mediaUri, it) as? HlsMediaPlaylist }
                    }.getOrNull()
                } else null
                val fmt = variant?.format
                val res = if (fmt != null && fmt.width > 0 && fmt.height > 0) "${fmt.width} × ${fmt.height}" else ""
                val fps = fmt?.frameRate?.takeIf { it > 0f } ?: 0f
                val br = fmt?.averageBitrate?.takeIf { it > 0 }?.toLong() ?: fmt?.peakBitrate?.takeIf { it > 0 }?.toLong() ?: 0L
                val codecs = fmt?.codecs.orEmpty()
                val audioLangs = saved.download.request.streamKeys.filter { it.groupIndex == 1 }
                    .mapNotNull { playlist.audios.getOrNull(it.streamIndex)?.let { r -> formatLangLabel(r.format.language, r.format.label) } }
                    .ifEmpty {
                        variant?.audioGroupId?.let { gid ->
                            playlist.audios.filter { it.groupId == gid }
                                .mapNotNull { formatLangLabel(it.format.language, it.format.label) }
                        }.orEmpty()
                    }.distinct()
                val subKeys = saved.download.request.streamKeys.filter { it.groupIndex == 2 }
                val subLangs = subKeys.mapNotNull {
                    playlist.subtitles.getOrNull(it.streamIndex)?.let { r -> formatLangLabel(r.format.language, r.format.label) }
                }.distinct()
                val container = if (mediaPl?.segments?.firstOrNull()?.initializationSegment != null) "HLS · fMP4" else "HLS · MPEG-TS"
                OfflineStreamProbe(
                    containerLabel = container,
                    durationUs = mediaPl?.durationUs ?: 0L,
                    segmentsCount = mediaPl?.segments?.size ?: 0,
                    resolution = res,
                    codecs = codecs,
                    frameRate = fps,
                    bitrateBps = br,
                    audioLanguages = audioLangs,
                    subtitleLanguages = subLangs,
                )
            }
            is HlsMediaPlaylist -> OfflineStreamProbe(
                containerLabel = if (playlist.segments.firstOrNull()?.initializationSegment != null) "HLS · fMP4" else "HLS · MPEG-TS",
                durationUs = playlist.durationUs,
                segmentsCount = playlist.segments.size,
            )
            else -> OfflineStreamProbe(containerLabel = "HLS")
        }
    }

    private fun assembleLocalSections(
        entry: LocalVideoEntry,
        attachedSubtitles: List<UploadedSubtitleEntry>,
        probed: ProbedDetails,
    ): List<MediaPropertySection> {
        val sections = mutableListOf<MediaPropertySection>()

        val ext = entry.displayName.substringAfterLast('.', "").uppercase(Locale.ROOT)
        val mime = probed.containerMime.ifBlank { entry.mimeType }.ifBlank { DownloadShareHelper.mimeFromName(entry.displayName) }
        val typeValue = listOf(ext.takeIf(String::isNotBlank), mime.takeIf(String::isNotBlank)).filterNotNull().joinToString(" · ")
        val modified = formatFullFileTimestamp(entry.dateModifiedSeconds * 1000L)
        val added = formatFullFileTimestamp(maxOf(entry.dateAddedSeconds * 1000L, entry.addedAtMs))
        val location = entry.relativePath.trimEnd('/').takeIf(String::isNotBlank)
            ?: if (entry.source == LocalMediaSource.SAF_IMPORTED) "Document" else "Device"

        val fileRows = buildList {
            add(MediaPropertyRow("Name", entry.displayName, selectable = true))
            if (entry.sizeBytes > 0L) add(MediaPropertyRow("Size", formatSizeWithBytes(entry.sizeBytes)))
            if (typeValue.isNotBlank()) add(MediaPropertyRow("Type", typeValue))
            add(MediaPropertyRow("Folder", location, selectable = true))
            if (modified.isNotBlank()) add(MediaPropertyRow("Modified", modified))
            if (added.isNotBlank() && added != modified) add(MediaPropertyRow("Added", added))
            add(MediaPropertyRow("Source", if (entry.source == LocalMediaSource.MEDIA_STORE) "MediaStore" else "Files"))
            if (!entry.available) add(MediaPropertyRow("Status", "Unavailable"))
        }
        sections += MediaPropertySection("FILE", fileRows)

        val w = probed.width.takeIf { it > 0 } ?: entry.width
        val h = probed.height.takeIf { it > 0 } ?: entry.height
        val dur = probed.durationMs.takeIf { it > 0L } ?: entry.durationMs
        val fps = probed.frameRate.takeIf { it > 0f } ?: (probed.videoTracks.firstOrNull()?.fps ?: 0f)
        val br = probed.bitrateBps.takeIf { it > 0L }
            ?: entry.bitrateBps.takeIf { it > 0L }
            ?: probed.videoTracks.firstOrNull()?.bitrateBps?.takeIf { it > 0L }
            ?: if (entry.sizeBytes > 0L && dur > 0L) (entry.sizeBytes * 8_000L) / dur else 0L
        val videoCodec = probed.videoTracks.firstOrNull()?.mime?.let(::friendlyCodecName).orEmpty()

        val videoRows = buildList {
            if (w > 0 && h > 0) add(MediaPropertyRow("Resolution", "$w × $h (${resolutionTier(w, h)})"))
            formatLocalDuration(dur).takeIf(String::isNotBlank)?.let { add(MediaPropertyRow("Duration", it)) }
            if (videoCodec.isNotBlank()) add(MediaPropertyRow("Codec", videoCodec))
            if (fps > 0f) add(MediaPropertyRow("Frame rate", formatFps(fps)))
            if (br > 0L) add(MediaPropertyRow("Bitrate", formatBitrate(br)))
            if (probed.rotation != 0) add(MediaPropertyRow("Rotation", "${probed.rotation}°"))
        }
        if (videoRows.isNotEmpty()) sections += MediaPropertySection("VIDEO", videoRows)

        if (probed.audioTracks.isNotEmpty()) {
            val audioRows = probed.audioTracks.mapIndexed { index, track ->
                val prefix = if (probed.audioTracks.size > 1) "Track ${index + 1}" else "Stream"
                val parts = buildList {
                    friendlyCodecName(track.mime).takeIf(String::isNotBlank)?.let(::add)
                    formatChannels(track.channels).takeIf(String::isNotBlank)?.let(::add)
                    if (track.sampleRate > 0) add("${track.sampleRate / 1000.0}".removeSuffix(".0") + " kHz")
                    if (track.bitrateBps > 0L) add(formatBitrate(track.bitrateBps))
                    formatLangLabel(track.language, "")?.let(::add)
                }
                MediaPropertyRow(prefix, parts.joinToString(" · "))
            }.filter { it.value.isNotBlank() }
            if (audioRows.isNotEmpty()) sections += MediaPropertySection("AUDIO", audioRows)
        }

        val subtitleRows = buildList {
            probed.subtitleTracks.forEachIndexed { idx, sub ->
                val lang = formatLangLabel(sub.language, "") ?: "Track ${idx + 1}"
                val codec = friendlyCodecName(sub.mime)
                add(MediaPropertyRow("Embedded ${idx + 1}", listOf(lang, codec).filter(String::isNotBlank).joinToString(" · ")))
            }
            attachedSubtitles.forEachIndexed { idx, sub ->
                add(MediaPropertyRow("External ${idx + 1}", "${sub.displayName} (${sub.languageName})", selectable = true))
            }
        }
        if (subtitleRows.isNotEmpty()) sections += MediaPropertySection("SUBTITLES", subtitleRows)

        entry.matchedMedia?.takeIf { it.id > 0 }?.let { media ->
            val libRows = buildList {
                add(MediaPropertyRow("Title", media.title))
                if (entry.effectiveMediaType == MediaType.TV && entry.seasonNumber != null && entry.episodeNumber != null) {
                    add(MediaPropertyRow("Episode", "S${entry.seasonNumber} E${entry.episodeNumber}"))
                }
                if (media.year.isNotBlank()) add(MediaPropertyRow("Year", media.year))
                if (media.rating > 0.0) add(MediaPropertyRow("TMDB", String.format(Locale.US, "%.1f", media.rating)))
            }
            sections += MediaPropertySection("CATALOGUE", libRows)
        }

        return sections
    }

    private fun assembleOfflineSections(saved: SavedDownload, probe: OfflineStreamProbe?): List<MediaPropertySection> {
        val d = saved.download
        val sel = saved.selection
        val fileName = DownloadShareHelper.sanitizedOfflineFileName(saved)
        val ts = (d.updateTimeMs.takeIf { it > 0L } ?: d.startTimeMs)
        val dateText = formatFullFileTimestamp(ts)
        val totalSize = saved.downloadedBytes.coerceAtLeast(d.contentLength.takeIf { it > 0L } ?: 0L)
        val statusText = when (d.state) {
            Download.STATE_COMPLETED -> "Completed"
            Download.STATE_DOWNLOADING -> "Downloading"
            Download.STATE_STOPPED -> if (d.stopReason == 2) "Storage full" else "Paused"
            Download.STATE_QUEUED -> "Queued"
            Download.STATE_FAILED -> "Failed"
            Download.STATE_REMOVING -> "Deleting"
            else -> "Pending"
        }
        val providerName = sel.source.identity.displayName.ifBlank {
            runCatching { Uri.parse(saved.playback.referer).host.orEmpty() }.getOrDefault("")
        }
        val sourceDisplay = saved.server.removePrefix("$providerName / ").removePrefix("$providerName · ").trim()
            .takeUnless { it.isBlank() || it.equals(providerName, ignoreCase = true) }
            ?.let { "$providerName · $it" } ?: providerName
        val container = probe?.containerLabel?.takeIf(String::isNotBlank)
            ?: if (saved.playback.mimeType.contains("mpegurl", true) || d.request.uri.toString().contains(".m3u8", true)) "HLS" else "MP4"

        val fileRows = buildList {
            add(MediaPropertyRow("File name", fileName, selectable = true))
            if (totalSize > 0L) add(MediaPropertyRow("Size", formatSizeWithBytes(totalSize)))
            add(MediaPropertyRow("Type", "$container (MP4 export)"))
            add(MediaPropertyRow("Status", statusText))
            if (dateText.isNotBlank()) add(MediaPropertyRow("Date", dateText))
            add(MediaPropertyRow("Storage", "Offline cache"))
        }

        val streamRows = buildList {
            if (sel.media.type == MediaType.TV && sel.seasonNumber != null && sel.episodeNumber != null) {
                add(MediaPropertyRow("Episode", "S${sel.seasonNumber} E${sel.episodeNumber}"))
            }
            if (saved.quality.isNotBlank()) add(MediaPropertyRow("Quality", saved.quality))
            if (sourceDisplay.isNotBlank()) add(MediaPropertyRow("Source", sourceDisplay))
            saved.releaseInfo?.let { rel ->
                if (rel.sourceType.isNotBlank()) add(MediaPropertyRow("Release source", rel.sourceType))
                if (rel.bitDepth.isNotBlank()) add(MediaPropertyRow("Bit depth", rel.bitDepth))
                if (rel.dynamicRange.isNotBlank()) add(MediaPropertyRow("Dynamic range", rel.dynamicRange))
                if (rel.edition.isNotBlank()) add(MediaPropertyRow("Edition", rel.edition))
                if (rel.releaseGroup.isNotBlank()) add(MediaPropertyRow("Release group", rel.releaseGroup))
            }
            if (probe != null) {
                if (probe.durationUs > 0L) formatLocalDuration(probe.durationUs / 1000L).takeIf(String::isNotBlank)?.let {
                    add(MediaPropertyRow("Duration", it))
                }
                if (probe.resolution.isNotBlank()) add(MediaPropertyRow("Resolution", probe.resolution))
                if (probe.codecs.isNotBlank()) add(MediaPropertyRow("Codecs", probe.codecs))
                if (probe.frameRate > 0f) add(MediaPropertyRow("Frame rate", formatFps(probe.frameRate)))
                if (probe.bitrateBps > 0L) add(MediaPropertyRow("Bitrate", formatBitrate(probe.bitrateBps)))
                if (probe.segmentsCount > 0) add(MediaPropertyRow("Segments", "${probe.segmentsCount}"))
            }
        }

        val trackRows = buildList {
            val audioLabel = probe?.audioLanguages?.takeIf { it.isNotEmpty() }?.joinToString(", ")
                ?: saved.playback.sourceAudioLanguage.takeIf(String::isNotBlank)?.let { formatLangLabel(it, "") }
            if (!audioLabel.isNullOrBlank()) add(MediaPropertyRow("Audio", audioLabel))
            val subParts = buildList {
                probe?.subtitleLanguages?.forEach { if (it.isNotBlank() && it !in this) add(it) }
                if (saved.playback.subtitlesVtt.isNotBlank()) {
                    val external = saved.playback.subtitleLabel.ifBlank {
                        formatLangLabel(saved.playback.subtitleLanguage, "") ?: saved.playback.subtitleLanguage
                    }
                    if (external.isNotBlank() && external !in this) add(external)
                }
            }
            if (subParts.isNotEmpty()) {
                add(MediaPropertyRow("Subtitles", subParts.joinToString(" · "), selectable = saved.playback.subtitleLabel.isNotBlank()))
            }
        }

        return buildList {
            add(MediaPropertySection("FILE", fileRows))
            if (streamRows.isNotEmpty()) add(MediaPropertySection("STREAM", streamRows))
            if (trackRows.isNotEmpty()) add(MediaPropertySection("TRACKS", trackRows))
        }
    }

    internal fun formatSizeWithBytes(bytes: Long): String {
        val exact = NumberFormat.getIntegerInstance(Locale.getDefault()).format(bytes)
        return "${downloadSize(bytes)} ($exact B)"
    }

    private fun friendlyCodecName(mime: String): String = when (mime.lowercase(Locale.ROOT)) {
        "video/avc", "video/h264" -> "H.264 / AVC"
        "video/hevc", "video/h265" -> "H.265 / HEVC"
        "video/av01" -> "AV1"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/mp4v-es" -> "MPEG-4"
        "audio/mp4a-latm" -> "AAC"
        "audio/ac3" -> "AC-3"
        "audio/eac3" -> "E-AC-3"
        "audio/opus" -> "Opus"
        "audio/vorbis" -> "Vorbis"
        "audio/flac" -> "FLAC"
        "audio/mpeg" -> "MP3"
        "application/x-subrip" -> "SRT"
        "text/vtt" -> "WebVTT"
        "text/x-ssa", "text/x-ass" -> "ASS / SSA"
        else -> mime.substringAfter('/').uppercase(Locale.ROOT)
    }

    private fun resolutionTier(width: Int, height: Int): String = when {
        height >= 2000 || width >= 3800 -> "4K"
        height >= 1000 || width >= 1900 -> "1080p"
        height >= 700 || width >= 1260 -> "720p"
        height >= 460 -> "480p"
        else -> "${height}p"
    }

    private fun formatFps(fps: Float): String {
        val rounded = "%.2f".format(Locale.ROOT, fps).removeSuffix(".00").removeSuffix("0").removeSuffix(".")
        return "$rounded fps"
    }

    private fun formatBitrate(bps: Long): String = when {
        bps >= 1_000_000L -> String.format(Locale.US, "%.1f Mbps", bps / 1_000_000.0)
        bps >= 1_000L -> "${bps / 1_000L} kbps"
        else -> "$bps bps"
    }

    private fun formatChannels(channels: Int): String = when (channels) {
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> if (channels > 0) "${channels}ch" else ""
    }

    private fun formatLangLabel(code: String?, label: String?): String? {
        val cleanLabel = label?.trim()?.takeIf(String::isNotBlank)
        val cleanCode = code?.trim()?.takeIf { it.isNotBlank() && !it.equals("und", true) }
        return cleanLabel ?: cleanCode?.let { Locale.forLanguageTag(it).displayLanguage.ifBlank { it.uppercase(Locale.ROOT) } }
    }
}
