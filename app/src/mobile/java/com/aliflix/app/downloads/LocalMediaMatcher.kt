package com.aliflix.app.downloads

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.aliflix.app.data.AndroidCatalogCacheStore
import com.aliflix.app.data.CatalogClient
import com.aliflix.app.data.hasInternetConnection
import com.aliflix.app.model.Media
import com.aliflix.app.toMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

internal data class ProbedVideoMetadata(
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val thumbnailPath: String?,
)

internal fun interface LocalCatalogSearchGateway {
    suspend fun search(query: String): List<Media>
}

internal fun interface LocalVideoProbeGateway {
    suspend fun probe(uri: Uri, thumbFile: File, extractThumbnail: Boolean): ProbedVideoMetadata?
}

internal class LocalMediaMatcher(
    private val context: Context?,
    private val searchGateway: LocalCatalogSearchGateway,
    private val probeGateway: LocalVideoProbeGateway,
    private val isOnline: () -> Boolean,
) {
    private val gate = Semaphore(2)

    constructor(context: Context) : this(
        context = context.applicationContext,
        searchGateway = DefaultCatalogSearchGateway(context.applicationContext),
        probeGateway = AndroidVideoProbeGateway(context.applicationContext),
        isOnline = { context.applicationContext.hasInternetConnection() },
    )

    suspend fun enrich(entry: LocalVideoEntry, forceRematch: Boolean = false): LocalVideoEnrichmentResult =
        gate.withPermit {
            val parsed = LocalMediaFilenameParser.parse(entry.displayName, entry.relativePath)

            val shouldMatch = forceRematch || entry.matchState == LocalMatchState.PENDING
            var matchedMedia = entry.matchedMedia
            var matchState = entry.matchState

            if (shouldMatch) {
                if (LocalMediaFilenameParser.isLikelyPersonalRecording(entry.displayName, parsed.cleanTitle)) {
                    matchedMedia = null
                    matchState = LocalMatchState.UNMATCHED
                } else if (isOnline()) {
                    val candidates = try {
                        searchGateway.search(parsed.cleanTitle)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (candidates != null) {
                        val best = selectBestTmdbMatch(parsed, candidates)
                        matchedMedia = best
                        matchState = if (best != null) LocalMatchState.MATCHED else LocalMatchState.UNMATCHED
                    }
                }
            }

            val needsProbe = !entry.metadataProbed || entry.durationMs <= 0L || entry.height <= 0 ||
                (matchedMedia?.backdropUrl == null && matchedMedia?.posterUrl == null &&
                    (entry.thumbnailPath == null || !File(entry.thumbnailPath).isFile))

            var durationMs = entry.durationMs
            var width = entry.width
            var height = entry.height
            var thumbnailPath = entry.thumbnailPath
            var metadataProbed = entry.metadataProbed

            if (needsProbe) {
                val thumbFile = context?.let { File(localThumbsDirectory(it), "${entry.id}.jpg") }
                    ?: File(System.getProperty("java.io.tmpdir", "."), "aliflix-local-thumb-${entry.id}.jpg")
                val extractThumb = matchedMedia?.backdropUrl == null && matchedMedia?.posterUrl == null
                val probed = try {
                    probeGateway.probe(Uri.parse(entry.uri), thumbFile, extractThumb)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (probed != null) {
                    if (probed.durationMs > 0L) durationMs = probed.durationMs
                    if (probed.width > 0) width = probed.width
                    if (probed.height > 0) height = probed.height
                    if (probed.thumbnailPath != null) thumbnailPath = probed.thumbnailPath
                    metadataProbed = true
                }
            }

            LocalVideoEnrichmentResult(
                durationMs = durationMs,
                width = width,
                height = height,
                thumbnailPath = thumbnailPath,
                matchedMedia = matchedMedia,
                matchState = matchState,
                metadataProbed = metadataProbed,
            )
        }

    companion object {
        fun selectBestTmdbMatch(parsed: ParsedLocalFilename, candidates: List<Media>): Media? {
            if (candidates.isEmpty()) return null
            if (LocalMediaFilenameParser.isLikelyPersonalRecording(parsed.rawFileName, parsed.cleanTitle)) return null

            val targetTitle = normalizeForMatch(parsed.cleanTitle)
            if (targetTitle.length < 2) return null
            val targetNoArticle = stripLeadingArticle(targetTitle)
            val targetTokens = targetTitle.split(' ').filter(String::isNotBlank).toSet()
            val targetYear = parsed.year.take(4).toIntOrNull()

            val sameType = candidates.filter { it.id > 0 && it.type == parsed.mediaType }
            val pool = sameType.ifEmpty { return null }

            var bestCandidate: Media? = null
            var bestScore = Double.NEGATIVE_INFINITY

            for (candidate in pool) {
                val candidateYear = candidate.year.take(4).toIntOrNull()
                if (targetYear != null && candidateYear != null && abs(targetYear - candidateYear) >= 2) {
                    continue
                }
                val titles = listOf(candidate.title, candidate.originalTitle)
                    .map(::normalizeForMatch)
                    .filter(String::isNotBlank)
                if (titles.isEmpty()) continue

                val exactMatch = titles.any { it == targetTitle }
                val articleMatch = titles.any { stripLeadingArticle(it) == targetNoArticle && targetNoArticle.length >= 2 }
                val tokenScore = titles.maxOf { title ->
                    val tokens = title.split(' ').filter(String::isNotBlank).toSet()
                    if (tokens.isEmpty() || targetTokens.isEmpty()) 0.0
                    else {
                        val intersection = tokens.intersect(targetTokens).size.toDouble()
                        val union = tokens.union(targetTokens).size.toDouble()
                        intersection / union
                    }
                }

                val titleScore = when {
                    exactMatch -> 100.0
                    articleMatch -> 92.0
                    tokenScore >= 0.85 -> 78.0 * tokenScore
                    tokenScore >= 0.72 && targetYear != null && candidateYear == targetYear -> 72.0 * tokenScore
                    else -> continue
                }

                val yearBonus = when {
                    targetYear != null && candidateYear == targetYear -> 25.0
                    targetYear != null && candidateYear != null && abs(targetYear - candidateYear) == 1 -> 8.0
                    else -> 0.0
                }
                val artworkBonus = (if (candidate.posterPath != null) 3.0 else 0.0) +
                    (if (candidate.backdropPath != null) 2.0 else 0.0)
                val popularityBonus = ((candidate.tmdbVoteCount ?: 0).coerceAtMost(5000) / 5000.0) * 5.0 +
                    (candidate.rating.coerceIn(0.0, 10.0) * 0.3)

                val total = titleScore + yearBonus + artworkBonus + popularityBonus
                if (total > bestScore) {
                    bestScore = total
                    bestCandidate = candidate
                }
            }
            return bestCandidate
        }

        private fun normalizeForMatch(value: String): String = Normalizer
            .normalize(value, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)
            .replace("&", " and ")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()

        private fun stripLeadingArticle(value: String): String =
            value.replaceFirst(Regex("^(?:the|a|an)\\s+"), "").trim()
    }
}

internal data class LocalVideoEnrichmentResult(
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val thumbnailPath: String?,
    val matchedMedia: Media?,
    val matchState: LocalMatchState,
    val metadataProbed: Boolean,
)

private class DefaultCatalogSearchGateway(context: Context) : LocalCatalogSearchGateway {
    private val aiClient by lazy {
        com.aliflix.app.recommendation.RecommendationAiClient(
            com.aliflix.app.BuildConfig.RECOMMENDATION_AI_BASE_URL,
        )
    }
    private val client by lazy { CatalogClient(AndroidCatalogCacheStore(context)) }
    override suspend fun search(query: String): List<Media> {
        val worker = runCatching {
            aiClient.searchTitles(query).map { it.toMedia() }
        }.getOrDefault(emptyList())
        return worker.ifEmpty { client.search(query) }
    }
}

private class AndroidVideoProbeGateway(private val context: Context) : LocalVideoProbeGateway {
    override suspend fun probe(uri: Uri, thumbFile: File, extractThumbnail: Boolean): ProbedVideoMetadata? =
        withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                val rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
                val swapped = rotation == 90 || rotation == 270
                val width = if (swapped) rawHeight else rawWidth
                val height = if (swapped) rawWidth else rawHeight

                var savedThumb: String? = thumbFile.takeIf { it.isFile }?.absolutePath
                if (extractThumbnail && savedThumb == null) {
                    val sampleUs = if (durationMs > 0L) minOf(durationMs / 5L, 30_000L) * 1000L else 0L
                    val bitmap = runCatching {
                        retriever.getScaledFrameAtTime(
                            sampleUs,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            480,
                            270,
                        ) ?: retriever.getFrameAtTime(sampleUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }.getOrNull()
                    if (bitmap != null) {
                        try {
                            thumbFile.parentFile?.mkdirs()
                            val temp = File(thumbFile.parentFile, "${thumbFile.name}.tmp")
                            FileOutputStream(temp).use { out ->
                                bitmap.compress(Bitmap.CompressFormat.JPEG, 78, out)
                            }
                            if (temp.renameTo(thumbFile) || thumbFile.isFile) {
                                savedThumb = thumbFile.absolutePath
                            } else {
                                temp.delete()
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
                ProbedVideoMetadata(durationMs, width, height, savedThumb)
            } catch (_: Exception) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
}
