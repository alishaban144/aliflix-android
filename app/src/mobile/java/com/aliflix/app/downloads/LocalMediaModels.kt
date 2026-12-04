package com.aliflix.app.downloads

import android.content.Context
import com.aliflix.app.data.playbackProgressKey
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.player.SubtitleTrack
import com.aliflix.app.player.subtitleContentKey
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

internal const val LOCAL_UPLOAD_TRACK_PREFIX = "local-upload:"
internal const val LOCAL_TARGET_KEY_PREFIX = "local:"

internal enum class LocalMediaSource {
    MEDIA_STORE,
    SAF_IMPORTED,
}

internal enum class LocalMatchState {
    PENDING,
    MATCHED,
    UNMATCHED,
}

internal enum class LocalMediaPermissionState {
    GRANTED,
    PARTIAL,
    DENIED,
}

internal enum class LocalMediaFilter(val label: String) {
    ALL("All"),
    MOVIES("Movies"),
    SERIES("Series"),
}

internal enum class LocalMediaSort(val label: String) {
    RECENT("Recent"),
    TITLE("A–Z"),
    SIZE("Size"),
}

internal data class LocalVideoProgress(
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtMs: Long,
    val completed: Boolean,
) {
    val progressFraction: Float
        get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

    val resumeEligible: Boolean
        get() = !completed && positionMs > 0L && (durationMs <= 0L || positionMs < durationMs)

    val remainingMinutes: Int
        get() = ((durationMs - positionMs).coerceAtLeast(0L) / 60_000L).toInt()

    fun toJson(): JSONObject = JSONObject()
        .put("positionMs", positionMs)
        .put("durationMs", durationMs)
        .put("updatedAtMs", updatedAtMs)
        .put("completed", completed)

    companion object {
        fun fromJson(json: JSONObject?): LocalVideoProgress? = json?.let {
            runCatching {
                val position = it.optLong("positionMs", 0L).coerceAtLeast(0L)
                val duration = it.optLong("durationMs", 0L).coerceAtLeast(0L)
                val updated = it.optLong("updatedAtMs", 0L).coerceAtLeast(0L)
                val completed = it.optBoolean("completed", false)
                if (duration <= 0L && position <= 0L && !completed) null
                else LocalVideoProgress(position, duration, updated, completed)
            }.getOrNull()
        }
    }
}

internal data class LocalVideoEntry(
    val id: String,
    val uri: String,
    val displayName: String,
    val relativePath: String = "",
    val mimeType: String = "",
    val sizeBytes: Long = 0L,
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val dateModifiedSeconds: Long = 0L,
    val dateAddedSeconds: Long = 0L,
    val bitrateBps: Long = 0L,
    val addedAtMs: Long = 0L,
    val source: LocalMediaSource = LocalMediaSource.MEDIA_STORE,
    val cleanTitle: String = displayName,
    val mediaType: MediaType = MediaType.MOVIE,
    val year: String = "",
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val episodeTitleHint: String = "",
    val qualityTag: String = "",
    val matchedMedia: Media? = null,
    val matchState: LocalMatchState = LocalMatchState.PENDING,
    val thumbnailPath: String? = null,
    val metadataProbed: Boolean = false,
    val progress: LocalVideoProgress? = null,
    val available: Boolean = true,
) {
    val displayTitle: String
        get() = matchedMedia?.title?.takeIf(String::isNotBlank) ?: cleanTitle.ifBlank { displayName }

    val effectiveMediaType: MediaType
        get() = matchedMedia?.type ?: mediaType

    val effectiveYear: String
        get() = matchedMedia?.year?.takeIf(String::isNotBlank) ?: year

    val resolutionLabel: String
        get() = when {
            height >= 2000 || width >= 3800 -> "4K"
            height >= 1000 || width >= 1900 -> "1080p"
            height >= 700 || width >= 1260 -> "720p"
            height >= 460 -> "480p"
            height > 0 -> "${height}p"
            else -> qualityTag
        }

    val bestDateMs: Long
        get() = when {
            dateModifiedSeconds > 0L -> dateModifiedSeconds * 1000L
            dateAddedSeconds > 0L -> dateAddedSeconds * 1000L
            addedAtMs > 0L -> addedAtMs
            else -> 0L
        }

    val seriesGroupKey: String?
        get() = if (effectiveMediaType == MediaType.TV && seasonNumber != null && episodeNumber != null) {
            matchedMedia?.takeIf { it.id > 0 }?.let { "tmdb:${it.id}" }
                ?: "name:${LocalMediaFilenameParser.normalizedSeriesKey(displayTitle)}"
        } else {
            null
        }

    val syntheticMediaId: Int
        get() = deterministicSyntheticMediaId(id)

    fun resolvedMedia(): Media = matchedMedia?.takeIf { it.id > 0 } ?: Media(
        id = syntheticMediaId,
        type = mediaType,
        title = cleanTitle.ifBlank { displayName },
        year = year,
    )

    fun subtitleTargetKeys(): List<String> = buildList {
        add(localVideoTargetKey(id))
        matchedMedia?.takeIf { it.id > 0 }?.let { media ->
            add(subtitleContentKey(PlaybackSelection(media, seasonNumber, episodeNumber)))
        }
    }.distinct()

    fun matchedProgressKey(): String? = matchedMedia?.takeIf { it.id > 0 }?.let { media ->
        playbackProgressKey(PlaybackSelection(media, seasonNumber, episodeNumber))
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("uri", uri)
        put("displayName", displayName)
        put("relativePath", relativePath)
        put("mimeType", mimeType)
        put("sizeBytes", sizeBytes)
        put("durationMs", durationMs)
        put("width", width)
        put("height", height)
        put("dateModifiedSeconds", dateModifiedSeconds)
        put("dateAddedSeconds", dateAddedSeconds)
        put("bitrateBps", bitrateBps)
        put("addedAtMs", addedAtMs)
        put("source", source.name)
        put("cleanTitle", cleanTitle)
        put("mediaType", mediaType.routeName)
        put("year", year)
        seasonNumber?.let { put("seasonNumber", it) }
        episodeNumber?.let { put("episodeNumber", it) }
        put("episodeTitleHint", episodeTitleHint)
        put("qualityTag", qualityTag)
        matchedMedia?.let { put("matchedMedia", it.toJson()) }
        put("matchState", matchState.name)
        thumbnailPath?.let { put("thumbnailPath", it) }
        put("metadataProbed", metadataProbed)
        progress?.let { put("progress", it.toJson()) }
        put("available", available)
    }

    companion object {
        fun fromJson(json: JSONObject): LocalVideoEntry? = runCatching {
            val id = json.getString("id").takeIf(String::isNotBlank) ?: return null
            val uri = json.getString("uri").takeIf(String::isNotBlank) ?: return null
            val displayName = json.optString("displayName", "").ifBlank { "Video" }
            val source = runCatching { LocalMediaSource.valueOf(json.optString("source")) }
                .getOrDefault(LocalMediaSource.SAF_IMPORTED)
            val matchState = runCatching { LocalMatchState.valueOf(json.optString("matchState")) }
                .getOrDefault(LocalMatchState.PENDING)
            LocalVideoEntry(
                id = id,
                uri = uri,
                displayName = displayName,
                relativePath = json.optString("relativePath"),
                mimeType = json.optString("mimeType"),
                sizeBytes = json.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                durationMs = json.optLong("durationMs", 0L).coerceAtLeast(0L),
                width = json.optInt("width", 0).coerceAtLeast(0),
                height = json.optInt("height", 0).coerceAtLeast(0),
                dateModifiedSeconds = json.optLong("dateModifiedSeconds", 0L).coerceAtLeast(0L),
                dateAddedSeconds = json.optLong("dateAddedSeconds", 0L).coerceAtLeast(0L),
                bitrateBps = json.optLong("bitrateBps", 0L).coerceAtLeast(0L),
                addedAtMs = json.optLong("addedAtMs", 0L).coerceAtLeast(0L),
                source = source,
                cleanTitle = json.optString("cleanTitle").ifBlank { displayName },
                mediaType = MediaType.from(json.optString("mediaType")),
                year = json.optString("year"),
                seasonNumber = json.optInt("seasonNumber").takeIf { json.has("seasonNumber") && !json.isNull("seasonNumber") && it >= 0 },
                episodeNumber = json.optInt("episodeNumber").takeIf { json.has("episodeNumber") && !json.isNull("episodeNumber") && it > 0 },
                episodeTitleHint = json.optString("episodeTitleHint"),
                qualityTag = json.optString("qualityTag"),
                matchedMedia = json.optJSONObject("matchedMedia")?.let { runCatching { Media.fromJson(it) }.getOrNull() },
                matchState = matchState,
                thumbnailPath = json.optString("thumbnailPath").takeIf { it.isNotBlank() && it != "null" },
                metadataProbed = json.optBoolean("metadataProbed", false),
                progress = LocalVideoProgress.fromJson(json.optJSONObject("progress")),
                available = json.optBoolean("available", true),
            )
        }.getOrNull()
    }
}

internal data class LocalSeriesGroup(
    val groupKey: String,
    val title: String,
    val year: String,
    val posterUrl: String?,
    val backdropUrl: String?,
    val thumbnailPath: String?,
    val episodes: List<LocalVideoEntry>,
) {
    val seasonNumbers: List<Int>
        get() = episodes.mapNotNull { it.seasonNumber }.distinct().sorted()

    val nextResumeEpisode: LocalVideoEntry
        get() {
            val inProgress = episodes.filter { it.progress?.resumeEligible == true }
                .maxByOrNull { it.progress?.updatedAtMs ?: 0L }
            if (inProgress != null) return inProgress
            val lastWatched = episodes.filter { it.progress != null }
                .maxByOrNull { it.progress?.updatedAtMs ?: 0L }
            if (lastWatched != null && lastWatched.progress?.completed == true) {
                val idx = episodes.indexOfFirst { it.id == lastWatched.id }
                if (idx >= 0 && idx + 1 < episodes.size) return episodes[idx + 1]
            }
            return episodes.first()
        }

    val latestActivityMs: Long
        get() = episodes.maxOfOrNull { maxOf(it.progress?.updatedAtMs ?: 0L, it.dateModifiedSeconds * 1000L, it.addedAtMs) } ?: 0L

    val totalSizeBytes: Long
        get() = episodes.sumOf { it.sizeBytes }
}

internal sealed interface LocalCatalogDisplayItem {
    val stableKey: String

    data class Single(val entry: LocalVideoEntry) : LocalCatalogDisplayItem {
        override val stableKey: String get() = "single:${entry.id}"
    }

    data class Series(val group: LocalSeriesGroup) : LocalCatalogDisplayItem {
        override val stableKey: String get() = "series:${group.groupKey}"
    }
}

internal data class UploadedSubtitleEntry(
    val id: String,
    val targetKey: String,
    val fileName: String,
    val displayName: String,
    val languageCode: String,
    val languageName: String,
    val format: String,
    val vttFilePath: String,
    val contentHash: String,
    val cueCount: Int,
    val addedAtMs: Long,
) {
    fun toSubtitleTrack(): SubtitleTrack = SubtitleTrack(
        id = "$LOCAL_UPLOAD_TRACK_PREFIX$id",
        languageCode = languageCode,
        languageName = languageName,
        releaseName = displayName,
        fileName = fileName,
        hearingImpaired = false,
        format = "vtt",
        fps = null,
        downloadToken = "$LOCAL_UPLOAD_TRACK_PREFIX$id",
        hashMatched = true,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("targetKey", targetKey)
        .put("fileName", fileName)
        .put("displayName", displayName)
        .put("languageCode", languageCode)
        .put("languageName", languageName)
        .put("format", format)
        .put("vttFilePath", vttFilePath)
        .put("contentHash", contentHash)
        .put("cueCount", cueCount)
        .put("addedAtMs", addedAtMs)

    companion object {
        fun fromJson(json: JSONObject): UploadedSubtitleEntry? = runCatching {
            val id = json.getString("id").takeIf(String::isNotBlank) ?: return null
            val targetKey = json.getString("targetKey").takeIf(String::isNotBlank) ?: return null
            val vttFilePath = json.getString("vttFilePath").takeIf(String::isNotBlank) ?: return null
            UploadedSubtitleEntry(
                id = id,
                targetKey = targetKey,
                fileName = json.optString("fileName", "subtitle.srt"),
                displayName = json.optString("displayName", "Subtitle"),
                languageCode = json.optString("languageCode", "UND"),
                languageName = json.optString("languageName", "Custom"),
                format = json.optString("format", "srt"),
                vttFilePath = vttFilePath,
                contentHash = json.optString("contentHash"),
                cueCount = json.optInt("cueCount", 0),
                addedAtMs = json.optLong("addedAtMs", 0L),
            )
        }.getOrNull()
    }
}

internal fun localVideoTargetKey(localMediaId: String): String = "$LOCAL_TARGET_KEY_PREFIX$localMediaId"

internal fun computeLocalMediaId(displayName: String, sizeBytes: Long, uri: String): String {
    val seed = if (sizeBytes > 0L) {
        "${displayName.trim().lowercase(Locale.ROOT)}|$sizeBytes"
    } else {
        uri.trim()
    }
    return sha256Hex(seed).take(16)
}

internal fun deterministicSyntheticMediaId(localMediaId: String): Int {
    val digest = MessageDigest.getInstance("SHA-256").digest("aliflix-local:$localMediaId".toByteArray(Charsets.UTF_8))
    val positive = (
        ((digest[0].toInt() and 0x7F) shl 24) or
            ((digest[1].toInt() and 0xFF) shl 16) or
            ((digest[2].toInt() and 0xFF) shl 8) or
            (digest[3].toInt() and 0xFF)
        ).coerceAtLeast(1)
    return -positive
}

internal fun sha256Hex(input: String): String = sha256Hex(input.toByteArray(Charsets.UTF_8))

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun localThumbsDirectory(context: Context): File =
    File(context.noBackupFilesDir, "local-media-thumbs").apply { mkdirs() }

internal fun isSafeLocalThumbnailPath(context: Context, path: String?): Boolean {
    if (path.isNullOrBlank()) return false
    return runCatching {
        val dir = localThumbsDirectory(context).canonicalFile
        val file = File(path).canonicalFile
        file.parentFile == dir && file.isFile
    }.getOrDefault(false)
}

internal fun formatLocalDuration(durationMs: Long): String {
    if (durationMs <= 0L) return ""
    val totalSeconds = durationMs / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds / 60L) % 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        "%d:%02d:%02d".format(Locale.ROOT, hours, minutes, seconds)
    } else {
        "%d:%02d".format(Locale.ROOT, minutes, seconds)
    }
}

internal fun formatCompactFileDate(epochMs: Long): String {
    if (epochMs <= 0L) return ""
    return runCatching {
        java.text.SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(java.util.Date(epochMs))
    }.getOrDefault("")
}

internal fun formatFullFileTimestamp(epochMs: Long): String {
    if (epochMs <= 0L) return ""
    return runCatching {
        java.text.SimpleDateFormat("MMM d, yyyy · HH:mm", Locale.getDefault()).format(java.util.Date(epochMs))
    }.getOrDefault("")
}

internal fun writeTextAtomically(target: File, text: String) {
    target.parentFile?.mkdirs()
    val temp = File(target.parentFile, "${target.name}.tmp.${System.nanoTime()}")
    try {
        FileOutputStream(temp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            runCatching { out.fd.sync() }
        }
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    } catch (error: Throwable) {
        temp.delete()
        throw error
    }
}
