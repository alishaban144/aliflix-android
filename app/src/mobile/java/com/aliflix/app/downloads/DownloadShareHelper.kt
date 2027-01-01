@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.downloads

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.StreamKey
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.offline.Download
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale

internal object DownloadShareHelper {
    private const val SHARED_DIR = "shared"

    fun sharedDirectory(context: Context): File =
        File(context.cacheDir, SHARED_DIR).apply { mkdirs() }

    fun cleanupStaleExports(context: Context, maxAgeMs: Long = 24 * 60 * 60_000L, keepNewest: Int = 4) {
        val dir = File(context.cacheDir, SHARED_DIR)
        if (!dir.isDirectory) return
        val cutoff = System.currentTimeMillis() - maxAgeMs
        val videos = dir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".apk") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        videos.forEachIndexed { index, file ->
            if (index >= keepNewest && file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
        dir.listFiles()?.filter { it.isFile && it.name.endsWith(".part") && it.lastModified() < cutoff }
            ?.forEach { runCatching { it.delete() } }
    }

    fun sanitizedOfflineFileName(saved: SavedDownload): String {
        val detected = saved.releaseInfo
            ?: com.aliflix.app.player.VideoReleaseInfo.fromJson(saved.playback.releaseInfoJson)
            ?: saved.playback.detectedReleaseName.takeIf {
                com.aliflix.app.player.VideoReleaseParser.looksInformativeReleaseName(it)
            }?.let {
                com.aliflix.app.player.VideoReleaseParser.parseReleaseString(
                    raw = it,
                    fallbackTitle = saved.selection.media.title.ifBlank { saved.playback.title },
                    fallbackYear = saved.selection.media.year.take(4).toIntOrNull(),
                    season = saved.selection.seasonNumber,
                    episode = saved.selection.episodeNumber,
                    confidence = com.aliflix.app.player.ReleaseConfidence.EXACT_SOURCE,
                    sourceSignal = "provider-title",
                )
            }
        if (detected != null && detected.hasTechnicalSignals()) {
            val totalBytes = saved.downloadedBytes.coerceAtLeast(saved.download.contentLength)
            val sizeTag = detected.sizeTag.ifBlank {
                com.aliflix.app.player.VideoReleaseParser.formatSizeTag(totalBytes)
            }
            val enriched = if (sizeTag != detected.sizeTag) detected.copy(sizeTag = sizeTag) else detected
            return enriched.sanitizedFileName("mp4")
        }
        val sel = saved.selection
        val title = sel.media.title.ifBlank { saved.playback.title }.ifBlank { "Aliflix" }
        val base = if (sel.media.type == com.aliflix.app.model.MediaType.TV && sel.seasonNumber != null && sel.episodeNumber != null) {
            "%s - S%02dE%02d".format(Locale.ROOT, title, sel.seasonNumber, sel.episodeNumber)
        } else {
            title
        }
        val clean = base.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), " ").replace(Regex("\\s+"), " ").trim()
            .take(80).ifBlank { "Aliflix-video" }
        return "$clean.mp4"
    }

    suspend fun shareLocalVideo(context: Context, entry: LocalVideoEntry): Result<Unit> {
        if (!entry.available) return Result.failure(IllegalStateException("File unavailable"))
        val rawUri = Uri.parse(entry.uri)
        val mime = entry.mimeType.ifBlank { mimeFromName(entry.displayName) }.ifBlank { "video/*" }
        val shareUri = withContext(Dispatchers.IO) {
            runCatching {
                when (rawUri.scheme?.lowercase(Locale.ROOT)) {
                    "file" -> {
                        val file = File(requireNotNull(rawUri.path))
                        check(file.isFile) { "File unavailable" }
                        val target = File(sharedDirectory(context), entry.displayName.ifBlank { file.name })
                        if (target.canonicalFile != file.canonicalFile &&
                            (!target.isFile || target.length() != file.length() || target.lastModified() < file.lastModified())
                        ) {
                            file.inputStream().buffered(64 * 1024).use { input ->
                                target.outputStream().buffered(64 * 1024).use { output -> input.copyTo(output) }
                            }
                            target.setLastModified(file.lastModified())
                        }
                        FileProvider.getUriForFile(context, "${context.packageName}.update-files", target)
                    }
                    "content" -> {
                        check(context.contentResolver.openAssetFileDescriptor(rawUri, "r")?.use { true } == true) {
                            "File unavailable"
                        }
                        rawUri
                    }
                    else -> error("Unsupported URI")
                }
            }
        }.getOrElse { return Result.failure(it) }

        return launchVideoShareChooser(context, shareUri, entry.displayTitle, entry.displayName, mime)
    }

    suspend fun exportAndShareOfflineDownload(
        context: Context,
        downloads: OfflineDownloads,
        saved: SavedDownload,
        onProgress: (Float?) -> Unit = {},
    ): Result<Unit> {
        if (saved.download.state != Download.STATE_COMPLETED) {
            return Result.failure(IllegalStateException("Download incomplete"))
        }
        val exportedFile = withContext(Dispatchers.IO) {
            runCatching {
                cleanupStaleExports(context)
                val targetName = sanitizedOfflineFileName(saved)
                val targetFile = File(sharedDirectory(context), targetName)
                if (targetFile.isFile && targetFile.length() > 0L &&
                    targetFile.lastModified() >= saved.download.updateTimeMs
                ) {
                    return@runCatching targetFile
                }
                val tempFile = File(sharedDirectory(context), "$targetName.${System.nanoTime()}.part")
                try {
                    onProgress(0.02f)
                    OfflineDownloadExporter.exportToMp4(downloads.offlinePlaybackFactory(saved.playback), saved, tempFile, onProgress)
                    if (targetFile.exists()) targetFile.delete()
                    check(tempFile.isFile && tempFile.length() > 0L && tempFile.renameTo(targetFile)) {
                        "Export failed"
                    }
                    targetFile
                } catch (cancelled: CancellationException) {
                    tempFile.delete()
                    throw cancelled
                } catch (error: Throwable) {
                    tempFile.delete()
                    throw error
                }
            }
        }.getOrElse {
            if (it is CancellationException) throw it
            return Result.failure(it)
        }

        val shareUri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.update-files", exportedFile)
        }.getOrElse { return Result.failure(it) }

        return launchVideoShareChooser(context, shareUri, saved.selection.media.title, exportedFile.name, "video/mp4")
    }

    private suspend fun launchVideoShareChooser(
        context: Context,
        uri: Uri,
        title: String,
        fileName: String,
        mime: String,
    ): Result<Unit> = withContext(Dispatchers.Main.immediate) {
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TITLE, fileName)
                clipData = ClipData.newRawUri(fileName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(send, title.ifBlank { fileName }).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            Unit
        }
    }

    internal fun mimeFromName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isBlank()) return ""
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "ts" -> "video/mp2t"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext).orEmpty()
        }
    }
}

private object OfflineDownloadExporter {
    private data class Aes128Info(
        val keyUri: Uri,
        val iv: ByteArray,
    )

    private data class SegmentSlice(
        val uri: Uri,
        val initUri: Uri?,
        val initOffset: Long,
        val initLength: Long,
        val offset: Long,
        val length: Long,
        val initEncryption: Aes128Info? = null,
        val encryption: Aes128Info? = null,
    )

    private data class StreamSpec(
        val playlistUri: Uri,
        val formatHint: Format,
        val muxedCaptions: List<Format>,
        val slices: List<SegmentSlice>,
    )

    private data class TrackHeader(
        val streamIndex: Int,
        val extractorTrackId: Int,
        val trackType: Int,
        val mediaFormat: MediaFormat,
    )

    suspend fun exportToMp4(
        factory: DataSource.Factory,
        saved: SavedDownload,
        outputFile: File,
        onProgress: (Float?) -> Unit,
    ) {
        val isHls = saved.playback.mimeType.contains("mpegurl", ignoreCase = true) ||
            saved.download.request.uri.toString().substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        if (!isHls) {
            exportProgressive(factory, saved, outputFile, onProgress)
            return
        }
        exportHls(factory, saved, outputFile, onProgress)
    }

    private suspend fun exportProgressive(
        factory: DataSource.Factory,
        saved: SavedDownload,
        outputFile: File,
        onProgress: (Float?) -> Unit,
    ) {
        val dataSource = factory.createDataSource()
        val total = saved.downloadedBytes.coerceAtLeast(saved.estimate)
        var written = 0L
        var lastReport = 0L
        try {
            val length = dataSource.open(DataSpec(saved.download.request.uri))
            val expected = if (length > 0L) length else total
            FileOutputStream(outputFile).buffered(128 * 1024).use { out ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = dataSource.read(buf, 0, buf.size)
                    if (n < 0) break
                    if (n > 0) {
                        out.write(buf, 0, n)
                        written += n
                        if (expected > 0L && written - lastReport >= 512 * 1024L) {
                            lastReport = written
                            onProgress((written.toFloat() / expected.toFloat()).coerceIn(0.05f, 0.98f))
                        }
                    }
                }
            }
            onProgress(1f)
        } finally {
            runCatching { dataSource.close() }
        }
    }

    private suspend fun exportHls(
        factory: DataSource.Factory,
        saved: SavedDownload,
        outputFile: File,
        onProgress: (Float?) -> Unit,
    ) {
        val rootUri = saved.download.request.uri
        val streamKeys = saved.download.request.streamKeys
        val streams = resolveHlsStreams(factory, rootUri, streamKeys)
        check(streams.isNotEmpty() && streams.all { it.slices.isNotEmpty() }) { "Offline stream missing" }

        val keyCache = HashMap<Uri, ByteArray>()
        // Probe segment 0 of each selected playlist to gather exact MediaFormat + initial PTS.
        val discoveredTracks = mutableListOf<TrackHeader>()
        val firstPtsByStream = LongArray(streams.size) { Long.MAX_VALUE }
        for ((streamIdx, stream) in streams.withIndex()) {
            currentCoroutineContext().ensureActive()
            val (tracks, firstPts) = probeStreamHeader(factory, streamIdx, stream, keyCache)
            discoveredTracks += tracks
            firstPtsByStream[streamIdx] = firstPts
        }
        check(discoveredTracks.isNotEmpty()) { "Unsupported stream format" }

        val validPts = firstPtsByStream.filter { it != Long.MAX_VALUE }
        val sharedOrigin = if (validPts.size >= 2) {
            val minPts = validPts.min()
            val maxPts = validPts.max()
            if (maxPts - minPts <= 5_000_000L) minPts else null
        } else {
            validPts.firstOrNull()
        }

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        try {
            val muxerTrackMap = HashMap<Pair<Int, Int>, Int>()
            var addedAudioTracks = 0
            for (header in discoveredTracks) {
                if (header.trackType == C.TRACK_TYPE_AUDIO && addedAudioTracks > 0) {
                    runCatching { muxer.addTrack(header.mediaFormat) }.onSuccess { trackIndex ->
                        muxerTrackMap[header.streamIndex to header.extractorTrackId] = trackIndex
                        addedAudioTracks++
                    }
                } else {
                    val trackIndex = muxer.addTrack(header.mediaFormat)
                    muxerTrackMap[header.streamIndex to header.extractorTrackId] = trackIndex
                    if (header.trackType == C.TRACK_TYPE_AUDIO) addedAudioTracks++
                }
            }
            muxer.start()
            muxerStarted = true

            val totalSlices = streams.sumOf { it.slices.size }.coerceAtLeast(1)
            var completedSlices = 0
            for ((streamIdx, stream) in streams.withIndex()) {
                val streamOrigin = sharedOrigin ?: firstPtsByStream[streamIdx].takeIf { it != Long.MAX_VALUE } ?: 0L
                val lastPtsByTrack = HashMap<Int, Long>()
                val extractorFactory = DefaultHlsExtractorFactory()
                val adjuster = TimestampAdjuster(0L)
                var currentInitKey: String? = null
                var chunkExtractor: HlsMediaChunkExtractor? = null
                val trackOutput = object : ExtractorOutput {
                    override fun track(id: Int, type: Int): TrackOutput {
                        if (type != C.TRACK_TYPE_VIDEO && type != C.TRACK_TYPE_AUDIO) return DiscardTrackOutput
                        val targetIndex = muxerTrackMap[streamIdx to id] ?: return DiscardTrackOutput
                        return MuxerTrackOutput { ptsUs, flags, data, size ->
                            val normalized = (ptsUs - streamOrigin).coerceAtLeast(0L)
                            val safePts = maxOf(normalized, (lastPtsByTrack[targetIndex] ?: -1L) + 1L)
                            lastPtsByTrack[targetIndex] = safePts
                            val sampleFlags = if ((flags and C.BUFFER_FLAG_KEY_FRAME) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            val info = MediaCodec.BufferInfo().apply { set(0, size, safePts, sampleFlags) }
                            muxer.writeSampleData(targetIndex, data, info)
                        }
                    }

                    override fun endTracks() = Unit
                    override fun seekMap(seekMap: SeekMap) = Unit
                }

                for (slice in stream.slices) {
                    currentCoroutineContext().ensureActive()
                    val initKey = slice.initUri?.let { "$it@${slice.initOffset}:${slice.initLength}" }
                    val initUri = slice.initUri
                    if (chunkExtractor?.isReusable != true || initKey != currentInitKey) {
                        chunkExtractor = null
                    }
                    currentInitKey = initKey

                    val segmentSpecs = buildList {
                        if (chunkExtractor == null && initUri != null) {
                            add(
                                CachedSegmentSpec(
                                    dataSpec = DataSpec.Builder()
                                        .setUri(initUri)
                                        .setPosition(slice.initOffset.coerceAtLeast(0L))
                                        .setLength(if (slice.initLength > 0L) slice.initLength else C.LENGTH_UNSET.toLong())
                                        .build(),
                                    encryption = slice.initEncryption,
                                ),
                            )
                        }
                        add(
                            CachedSegmentSpec(
                                dataSpec = DataSpec.Builder()
                                    .setUri(slice.uri)
                                    .setPosition(slice.offset.coerceAtLeast(0L))
                                    .setLength(if (slice.length > 0L) slice.length else C.LENGTH_UNSET.toLong())
                                    .build(),
                                encryption = slice.encryption,
                            ),
                        )
                    }

                    val reader = SequentialCacheDataReader(factory, segmentSpecs, keyCache)
                    try {
                        val input = DefaultExtractorInput(reader, 0L, C.LENGTH_UNSET.toLong())
                        val extractor = chunkExtractor ?: extractorFactory.createExtractor(
                            slice.uri,
                            stream.formatHint,
                            stream.muxedCaptions,
                            adjuster,
                            emptyMap(),
                            input,
                            PlayerId.UNSET,
                        ).also { created ->
                            chunkExtractor = created
                            created.init(trackOutput)
                        }

                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (!extractor.read(input)) break
                        }
                    } finally {
                        reader.close()
                    }
                    completedSlices++
                    onProgress((0.05f + 0.92f * completedSlices.toFloat() / totalSlices).coerceIn(0.05f, 0.97f))
                }
            }
            muxerStarted = false
            muxer.stop()
            onProgress(1f)
        } finally {
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun resolveHlsStreams(
        factory: DataSource.Factory,
        rootUri: Uri,
        streamKeys: List<StreamKey>,
    ): List<StreamSpec> {
        val rootPlaylist = readPlaylist(factory, rootUri)
        return when (rootPlaylist) {
            is HlsMultivariantPlaylist -> {
                val variantIdx = (streamKeys.firstOrNull { it.groupIndex == 0 }?.streamIndex ?: 0)
                    .coerceIn(0, rootPlaylist.variants.lastIndex.coerceAtLeast(0))
                val variant = rootPlaylist.variants.getOrNull(variantIdx) ?: return emptyList()
                val result = mutableListOf<StreamSpec>()
                val videoPlaylist = readPlaylist(factory, variant.url) as? HlsMediaPlaylist
                if (videoPlaylist != null) {
                    result += StreamSpec(
                        playlistUri = variant.url,
                        formatHint = variant.format,
                        muxedCaptions = rootPlaylist.muxedCaptionFormats.orEmpty(),
                        slices = toSegmentSlices(videoPlaylist),
                    )
                }
                val audioKeys = streamKeys.filter { it.groupIndex == 1 }
                val audioRenditions = if (audioKeys.isNotEmpty()) {
                    audioKeys.mapNotNull { rootPlaylist.audios.getOrNull(it.streamIndex) }
                } else if (variant.audioGroupId != null) {
                    listOfNotNull(
                        rootPlaylist.audios.firstOrNull {
                            it.groupId == variant.audioGroupId && it.url != null && (it.format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0
                        } ?: rootPlaylist.audios.firstOrNull { it.groupId == variant.audioGroupId && it.url != null },
                    )
                } else emptyList()
                val addedAudioUris = mutableSetOf<Uri>()
                for (audioRendition in audioRenditions) {
                    val audioUri = audioRendition.url ?: continue
                    if (audioUri == variant.url || !addedAudioUris.add(audioUri)) continue
                    val audioPlaylist = runCatching { readPlaylist(factory, audioUri) as? HlsMediaPlaylist }.getOrNull()
                    if (audioPlaylist != null) {
                        result += StreamSpec(
                            playlistUri = audioUri,
                            formatHint = audioRendition.format,
                            muxedCaptions = emptyList(),
                            slices = toSegmentSlices(audioPlaylist),
                        )
                    }
                }
                result
            }
            is HlsMediaPlaylist -> listOf(
                StreamSpec(
                    playlistUri = rootUri,
                    formatHint = Format.Builder().build(),
                    muxedCaptions = emptyList(),
                    slices = toSegmentSlices(rootPlaylist),
                ),
            )
            else -> emptyList()
        }
    }

    private fun readPlaylist(factory: DataSource.Factory, uri: Uri): androidx.media3.exoplayer.hls.playlist.HlsPlaylist {
        val ds = factory.createDataSource()
        return DataSourceInputStream(ds, DataSpec(uri)).use { input ->
            HlsPlaylistParser().parse(uri, input)
        }
    }

    private fun parseEncryptionIv(rawIv: String?, sequenceNumber: Long): ByteArray {
        val out = ByteArray(16)
        val hex = rawIv?.trim()?.removePrefix("0x")?.removePrefix("0X").orEmpty()
        if (hex.isNotBlank()) {
            val padded = hex.padStart(32, '0').takeLast(32)
            for (i in 0 until 16) {
                out[i] = padded.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: 0
            }
            return out
        }
        var seq = sequenceNumber
        for (i in 15 downTo 8) {
            out[i] = (seq and 0xFFL).toByte()
            seq = seq ushr 8
        }
        return out
    }

    private fun toSegmentSlices(playlist: HlsMediaPlaylist): List<SegmentSlice> =
        playlist.segments.mapIndexed { idx, seg ->
            val segUri = UriUtil.resolveToUri(playlist.baseUri, seg.url)
            val init = seg.initializationSegment
            val seqNum = playlist.mediaSequence + idx.toLong()
            val segEnc = seg.fullSegmentEncryptionKeyUri?.takeIf { it.isNotBlank() }?.let { keyUri ->
                Aes128Info(
                    keyUri = UriUtil.resolveToUri(playlist.baseUri, keyUri),
                    iv = parseEncryptionIv(seg.encryptionIV, seqNum),
                )
            }
            val initEnc = init?.fullSegmentEncryptionKeyUri?.takeIf { it.isNotBlank() }?.let { keyUri ->
                Aes128Info(
                    keyUri = UriUtil.resolveToUri(playlist.baseUri, keyUri),
                    iv = parseEncryptionIv(init.encryptionIV, playlist.mediaSequence),
                )
            }
            SegmentSlice(
                uri = segUri,
                initUri = init?.let { UriUtil.resolveToUri(playlist.baseUri, it.url) },
                initOffset = init?.byteRangeOffset?.coerceAtLeast(0L) ?: 0L,
                initLength = init?.byteRangeLength ?: C.LENGTH_UNSET.toLong(),
                offset = seg.byteRangeOffset.coerceAtLeast(0L),
                length = seg.byteRangeLength,
                initEncryption = initEnc,
                encryption = segEnc,
            )
        }

    private fun probeStreamHeader(
        factory: DataSource.Factory,
        streamIdx: Int,
        stream: StreamSpec,
        keyCache: MutableMap<Uri, ByteArray>,
    ): Pair<List<TrackHeader>, Long> {
        val slice = stream.slices.firstOrNull() ?: return emptyList<TrackHeader>() to Long.MAX_VALUE
        val specs = buildList {
            slice.initUri?.let {
                add(
                    CachedSegmentSpec(
                        dataSpec = DataSpec.Builder().setUri(it).setPosition(slice.initOffset.coerceAtLeast(0L))
                            .setLength(if (slice.initLength > 0L) slice.initLength else C.LENGTH_UNSET.toLong()).build(),
                        encryption = slice.initEncryption,
                    ),
                )
            }
            add(
                CachedSegmentSpec(
                    dataSpec = DataSpec.Builder().setUri(slice.uri).setPosition(slice.offset.coerceAtLeast(0L))
                        .setLength(if (slice.length > 0L) slice.length else C.LENGTH_UNSET.toLong()).build(),
                    encryption = slice.encryption,
                ),
            )
        }
        val headers = LinkedHashMap<Int, TrackHeader>()
        var minPts = Long.MAX_VALUE
        var tracksEnded = false
        val reader = SequentialCacheDataReader(factory, specs, keyCache)
        try {
            val input = DefaultExtractorInput(reader, 0L, C.LENGTH_UNSET.toLong())
            val extractor = DefaultHlsExtractorFactory().createExtractor(
                slice.uri,
                stream.formatHint,
                stream.muxedCaptions,
                TimestampAdjuster(0L),
                emptyMap(),
                input,
                PlayerId.UNSET,
            )
            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    if (type != C.TRACK_TYPE_VIDEO && type != C.TRACK_TYPE_AUDIO) return DiscardTrackOutput
                    return object : TrackOutput {
                        override fun format(format: Format) {
                            toAndroidMediaFormat(type, format)?.let { mf ->
                                headers[id] = TrackHeader(streamIdx, id, type, mf)
                            }
                        }

                        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                            val scratch = ByteArray(minOf(length, 8192))
                            var remaining = length
                            while (remaining > 0) {
                                val read = input.read(scratch, 0, minOf(remaining, scratch.size))
                                if (read <= 0) return if (read < 0 && allowEndOfInput) C.RESULT_END_OF_INPUT else read
                                remaining -= read
                            }
                            return length
                        }

                        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                            data.skipBytes(length)
                        }

                        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                            if (timeUs != C.TIME_UNSET && timeUs >= 0L && timeUs < minPts) minPts = timeUs
                        }
                    }
                }

                override fun endTracks() {
                    tracksEnded = true
                }

                override fun seekMap(seekMap: SeekMap) = Unit
            })
            while (!(tracksEnded && headers.isNotEmpty() && minPts != Long.MAX_VALUE)) {
                if (!extractor.read(input)) break
            }
        } finally {
            reader.close()
        }
        return headers.values.toList() to minPts
    }

    private fun toAndroidMediaFormat(trackType: Int, format: Format): MediaFormat? {
        val mime = format.sampleMimeType?.takeIf(String::isNotBlank) ?: return null
        val mf = when (trackType) {
            C.TRACK_TYPE_VIDEO -> {
                if (format.width <= 0 || format.height <= 0) return null
                MediaFormat.createVideoFormat(mime, format.width, format.height).apply {
                    if (format.frameRate > 0f) setFloat(MediaFormat.KEY_FRAME_RATE, format.frameRate)
                    if (format.rotationDegrees != 0) setInteger(MediaFormat.KEY_ROTATION, format.rotationDegrees)
                }
            }
            C.TRACK_TYPE_AUDIO -> {
                if (format.sampleRate <= 0 || format.channelCount <= 0) return null
                MediaFormat.createAudioFormat(mime, format.sampleRate, format.channelCount)
            }
            else -> return null
        }
        format.initializationData.forEachIndexed { index, csd ->
            if (csd.isNotEmpty()) mf.setByteBuffer("csd-$index", ByteBuffer.wrap(csd))
        }
        if (format.bitrate > 0) mf.setInteger(MediaFormat.KEY_BIT_RATE, format.bitrate)
        return mf
    }
    private data class CachedSegmentSpec(
        val dataSpec: DataSpec,
        val encryption: Aes128Info? = null,
    )

    private class SequentialCacheDataReader(
        private val factory: DataSource.Factory,
        private val specs: List<CachedSegmentSpec>,
        private val keyCache: MutableMap<Uri, ByteArray>,
    ) : DataReader {
        private var currentIndex = -1
        private var activeSource: DataSource? = null
        private var activeStream: java.io.InputStream? = null

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            while (true) {
                if (activeSource == null && activeStream == null) {
                    currentIndex++
                    if (currentIndex >= specs.size) return C.RESULT_END_OF_INPUT
                    val spec = specs[currentIndex]
                    val enc = spec.encryption
                    if (enc != null) {
                        val keyBytes = keyCache.getOrPut(enc.keyUri) {
                            val keyDs = if ("data".equals(enc.keyUri.scheme, ignoreCase = true)) {
                                androidx.media3.datasource.DataSchemeDataSource()
                            } else {
                                factory.createDataSource()
                            }
                            DataSourceInputStream(keyDs, DataSpec(enc.keyUri)).use { it.readBytes() }
                        }
                        val ds = factory.createDataSource()
                        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                            init(
                                javax.crypto.Cipher.DECRYPT_MODE,
                                javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                                javax.crypto.spec.IvParameterSpec(enc.iv),
                            )
                        }
                        activeStream = javax.crypto.CipherInputStream(DataSourceInputStream(ds, spec.dataSpec), cipher)
                    } else {
                        val ds = factory.createDataSource()
                        ds.open(spec.dataSpec)
                        activeSource = ds
                    }
                }
                val cipherStream = activeStream
                if (cipherStream != null) {
                    val n = cipherStream.read(buffer, offset, length)
                    if (n >= 0) return n
                    runCatching { cipherStream.close() }
                    activeStream = null
                    continue
                }
                val ds = activeSource!!
                val n = ds.read(buffer, offset, length)
                if (n != C.RESULT_END_OF_INPUT && n >= 0) return n
                runCatching { ds.close() }
                activeSource = null
            }
        }

        fun close() {
            activeStream?.let { runCatching { it.close() } }
            activeStream = null
            activeSource?.let { runCatching { it.close() } }
            activeSource = null
        }
    }
}

private object DiscardTrackOutput : TrackOutput {
    override fun format(format: Format) = Unit
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        val scratch = ByteArray(minOf(length, 8192))
        var remaining = length
        while (remaining > 0) {
            val read = input.read(scratch, 0, minOf(remaining, scratch.size))
            if (read <= 0) return if (read < 0 && allowEndOfInput) C.RESULT_END_OF_INPUT else read
            remaining -= read
        }
        return length
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        data.skipBytes(length)
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) = Unit
}

private class MuxerTrackOutput(
    private val onSample: (ptsUs: Long, flags: Int, data: ByteBuffer, size: Int) -> Unit,
) : TrackOutput {
    private val buffer = ByteArrayOutputStream(64 * 1024)

    override fun format(format: Format) = Unit

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        val scratch = ByteArray(minOf(length, 32 * 1024))
        var remaining = length
        var total = 0
        while (remaining > 0) {
            val read = input.read(scratch, 0, minOf(remaining, scratch.size))
            if (read < 0) return if (total > 0) total else if (allowEndOfInput) C.RESULT_END_OF_INPUT else read
            if (read == 0) break
            if (sampleDataPart == TrackOutput.SAMPLE_DATA_PART_MAIN) {
                buffer.write(scratch, 0, read)
            }
            total += read
            remaining -= read
        }
        return total
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (sampleDataPart == TrackOutput.SAMPLE_DATA_PART_MAIN) {
            buffer.write(data.data, data.position, length)
        }
        data.skipBytes(length)
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        val raw = buffer.toByteArray()
        buffer.reset()
        val end = raw.size - offset
        // Media3 may write bytes from the next sample before committing this one.
        if (offset > 0 && end >= 0) buffer.write(raw, end, offset)
        val start = end - size
        if (start >= 0 && size > 0 && timeUs != C.TIME_UNSET && cryptoData == null) {
            onSample(timeUs, flags, ByteBuffer.wrap(raw, start, size).slice(), size)
        }
    }
}
