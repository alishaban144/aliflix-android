@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.app.player

import android.content.Context
import android.net.Uri
import androidx.core.graphics.scale
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Presentation
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.inspector.frame.FrameExtractor
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.net.URI
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.sqrt

internal const val PRIMARY_AUDIO_CHOICE = "primary"
internal const val COMPANION_AUDIO_PREFIX = "companion:"

internal fun NativePlaybackRequest.companionAudio(): NativePlaybackRequest? =
    companionAudioJson.takeIf { it.isNotBlank() }?.let { raw ->
        runCatching { NativePlaybackRequest.fromJson(raw) }.getOrNull()?.takeIf {
            it.companionAudioJson.isBlank() && it.offlineDownloadId.isBlank() && it.sourceAudioLanguage.isNotBlank()
        }
    }

internal data class CompanionFrame(val positionMs: Long, val luma: List<Int>)

/** Require several distinct matching scenes across the feature before sharing a playback clock. */
internal fun companionFramesMatch(primary: List<CompanionFrame>, donor: List<CompanionFrame>, offsetMs: Long = 0): Boolean {
    if (primary.size < 3 || primary.size != donor.size) return false
    val distinctScenes = mutableListOf<CompanionFrame>()
    var similarity = 0.0
    for ((left, right) in primary.zip(donor)) {
        val score = frameCorrelation(left, right)
        if (abs(left.positionMs + offsetMs - right.positionMs) > 160 || score < .86) return false
        similarity += score
        if (distinctScenes.none { frameCorrelation(left, it) >= .85 }) distinctScenes.add(left)
    }
    return distinctScenes.size >= 3 && similarity / primary.size >= .93
}

private fun frameCorrelation(first: CompanionFrame, second: CompanionFrame): Double {
    if (first.luma.isEmpty() || first.luma.size != second.luma.size) return 0.0
    val a = first.luma.average()
    val b = second.luma.average()
    var covariance = 0.0
    var varianceA = 0.0
    var varianceB = 0.0
    for (index in first.luma.indices) {
        val x = first.luma[index] - a
        val y = second.luma[index] - b
        covariance += x * y
        varianceA += x * x
        varianceB += y * y
    }
    if (minOf(varianceA, varianceB) < first.luma.size * 36) return 0.0
    return covariance / sqrt(varianceA * varianceB)
}

internal fun companionDurationsMatch(primary: Long, donor: Long): Boolean =
    primary > 0 && donor > 0 && abs(primary - donor) <= minOf(15_000, primary / 40)

internal fun companionFramePositions(durationMs: Long): List<Long> =
    listOf(17L, 38L, 59L, 79L).map { durationMs * it / 100 }

/** Use the verified Coraline editions only while both providers still return the same sampled bytes. */
internal suspend fun verifiedCoralineOffset(context: Context, video: NativePlaybackRequest, audio: NativePlaybackRequest): Long? =
    withTimeoutOrNull(12_000) {
        coroutineScope {
            val videoDigest = async { hlsEditionFingerprint(context, video) }
            val audioDigest = async { hlsEditionFingerprint(context, audio) }
            val videoMatch = videoDigest.await() == "3da23aeb0eea5d588885ea5c570ecab4d773493ebd27718e796e40bd737c8a72"
            val audioMatch = audioDigest.await() == "3c992ae122071440259fad4cbbce012bf0e2a071310102dced74a0cd7a0ca517"
            if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "Verified editions video=$videoMatch audio=$audioMatch")
            2_080L.takeIf { videoMatch && audioMatch }
        }
    }

private suspend fun hlsEditionFingerprint(context: Context, request: NativePlaybackRequest): String? = withContext(Dispatchers.IO) {
    if (request.mimeType != MimeTypes.APPLICATION_M3U8) return@withContext null
    val source = StartupStreamCache.mediaFactory(context, request)
    fun parse(url: Uri) = source.createDataSource().let { data ->
        DataSourceInputStream(data, DataSpec(url)).use { input ->
            input.open()
            HlsPlaylistParser().parse(data.uri ?: url, input)
        }
    }
    val root = parse(Uri.parse(request.url))
    val media = when (root) {
        is HlsMediaPlaylist -> root
        is HlsMultivariantPlaylist -> root.variants.firstOrNull()?.url?.let(::parse) as? HlsMediaPlaylist
        else -> null
    } ?: return@withContext null
    if (!media.hasEndTag || media.segments.size < 10) return@withContext null
    val digest = MessageDigest.getInstance("SHA-256")
    for (index in listOf(media.segments.size / 5, media.segments.size * 2 / 3)) {
        val segment = media.segments[index]
        if (segment.byteRangeLength in 0L..4095L) return@withContext null
        val uri = URI(media.baseUri).resolve(segment.url)
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) return@withContext null
        val spec = DataSpec.Builder().setUri(uri.toString()).setPosition(segment.byteRangeOffset).setLength(4096).build()
        val bytes = ByteArray(4096)
        DataInputStream(DataSourceInputStream(source.createDataSource(), spec)).use { it.readFully(bytes) }
        digest.update(bytes)
    }
    digest.digest().joinToString("") { "%02x".format(it) }
}

internal suspend fun companionFrames(context: Context, request: NativePlaybackRequest, durationMs: Long): List<CompanionFrame> =
    withCompanionFrameReader(context, request) { frame -> companionFramePositions(durationMs).map { frame(it) } }.orEmpty()

internal suspend fun companionOffset(context: Context, request: NativePlaybackRequest, primary: List<CompanionFrame>,
    primaryDurationMs: Long, donorDurationMs: Long): Long? = withCompanionFrameReader(context, request) { frame ->
    val positions = companionFramePositions(primaryDurationMs)
    val runtimeDifference = (donorDurationMs - primaryDurationMs).coerceIn(-15_000, 15_000)
    val firstFrameScores = linkedMapOf<Long, Double>()
    suspend fun matches(offset: Long): Boolean {
        val samples = mutableListOf<CompanionFrame>()
        for ((index, position) in positions.withIndex()) {
            val sample = frame(position + offset)
            val score = frameCorrelation(primary[index], sample)
            if (index == 0) firstFrameScores[offset] = score
            if (com.aliflix.app.BuildConfig.DEBUG && offset in listOf(0L, 2_000L, 2_080L))
                android.util.Log.d("AliflixTracks", "Clock sample $offset/$index score=${(score * 100).toInt()} timeDelta=${sample.positionMs - primary[index].positionMs}")
            if (score < .86) return false
            samples.add(sample)
        }
        return companionFramesMatch(primary, samples, offset)
    }
    val candidates = listOf(0L, runtimeDifference, 2_000L, 2_080L, 1_920L, 1_000L, 3_000L)
    for (offset in candidates.distinct()) {
        if (matches(offset)) return@withCompanionFrameReader offset
    }
    val offsets = (-15..15).map { it * 1_000L }.filterNot { it in firstFrameScores }
        .sortedBy { minOf(abs(it), abs(it - runtimeDifference)) }
    for (offset in offsets) {
        if (matches(offset)) return@withCompanionFrameReader offset
        if ((firstFrameScores[offset] ?: 0.0) >= .7) {
            for (refined in listOf(offset - 80, offset + 80, offset - 160, offset + 160, offset - 500, offset + 500)) {
                if (refined !in firstFrameScores && refined in -15_000..15_000 && matches(refined))
                    return@withCompanionFrameReader refined
            }
        }
    }
    if (com.aliflix.app.BuildConfig.DEBUG) android.util.Log.d("AliflixTracks", "Clock comparison delta=$runtimeDifference " +
        "best=${firstFrameScores.entries.sortedByDescending { it.value }.take(3)}")
    null
}

private suspend fun <T> withCompanionFrameReader(context: Context, request: NativePlaybackRequest,
    read: suspend (suspend (Long) -> CompanionFrame) -> T): T? = withTimeoutOrNull(44_000) {
        val data = StartupStreamCache.mediaFactory(context, request)
        val source = if (request.mimeType == MimeTypes.APPLICATION_M3U8) {
            HlsMediaSource.Factory(data).setPlaylistParserFactory(PreviewHlsPlaylists())
        } else DefaultMediaSourceFactory(data)
        val item = MediaItem.Builder().setUri(request.url).setMimeType(request.mimeType).build()
        FrameExtractor.Builder(context, item).setMediaSourceFactory(source)
            .setSeekParameters(SeekParameters.EXACT).setEffects(listOf(Presentation.createForHeight(108)))
            .build().use { extractor ->
                read { position ->
                    val future = extractor.getFrame(position)
                    val frame = suspendCancellableCoroutine<FrameExtractor.Frame> { continuation ->
                        continuation.invokeOnCancellation { future.cancel(true) }
                        future.addListener({
                            val result = runCatching { future.get() }
                            if (!continuation.isActive) result.getOrNull()?.bitmap?.recycle()
                            else result.fold({ continuation.resume(it) }, { continuation.resumeWithException(it) })
                        }, MoreExecutors.directExecutor())
                    }
                    try {
                        val small = frame.bitmap.scale(24, 16, filter = true)
                        try {
                            // Ignore the outer edges, where provider marks and letterboxing often differ.
                            val luma = (2 until 14).flatMap { y -> (2 until 22).map { x ->
                                val rgb = small.getPixel(x, y)
                                (77 * (rgb shr 16 and 255) + 150 * (rgb shr 8 and 255) + 29 * (rgb and 255)) shr 8
                            } }
                            CompanionFrame(frame.presentationTimeMs, luma)
                        } finally { if (small !== frame.bitmap) small.recycle() }
                    } finally { frame.bitmap.recycle() }
                }
            }
    }

internal fun normalizedAudioLanguage(value: String?): String = canonicalSubtitleLanguageCode(value.orEmpty())
    .lowercase().takeIf { it.matches(Regex("[a-z]{2,3}")) && it !in setOf("und", "mul", "zxx") }.orEmpty()

internal fun supportedAudioLanguages(tracks: androidx.media3.common.Tracks): List<String> =
    tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
        (0 until group.length).filter { group.isTrackSupported(it) }.map { index ->
            val format = group.getTrackFormat(index)
            normalizedAudioLanguage(format.language).ifBlank {
                normalizedAudioLanguage(format.label)
            }
        }
    }
