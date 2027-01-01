package com.aliflix.app.player

import org.json.JSONObject
import java.net.URI

/** A playable resource reported by the currently playing, approved provider frame. */
internal data class NativePlaybackRequest(
    val url: String,
    val mimeType: String,
    val referer: String,
    val userAgent: String,
    val cookie: String,
    val title: String,
    val positionMs: Long,
    val playing: Boolean,
    val subtitlesVtt: String = "",
    val selectionJson: String = "",
    val subtitleLanguage: String = "en",
    val subtitleLabel: String = "Aliflix subtitles",
    val preferEmbeddedSubtitles: Boolean = false,
    val offlineDownloadId: String = "",
    val offlineAutoSubtitles: Boolean = true,
    val streamUrlRules: String = "",
    val preferredVideoWidth: Int = 0,
    val preferredVideoHeight: Int = 0,
    val sourceAudioLanguage: String = "",
    val sourceAudioOptions: String = "",
    val sourceSubtitleOptions: String = "",
    val startupAudioLanguage: String = "",
    val companionAudioJson: String = "",
    val companionAudioOffsetMs: Long = 0,
    val localMediaId: String = "",
    val localThumbnailPath: String = "",
    val localFileName: String = "",
    val localFileSize: Long = 0L,
    val detectedReleaseName: String = "",
    val releaseInfoJson: String = "",
) {
    val isLocalMedia: Boolean get() = localMediaId.isNotBlank()

    fun toJson(): String = JSONObject().apply {
        put("sourceAudioLanguage", sourceAudioLanguage); put("sourceAudioOptions", sourceAudioOptions)
        put("sourceSubtitleOptions", sourceSubtitleOptions)
        put("startupAudioLanguage", startupAudioLanguage); put("companionAudioJson", companionAudioJson)
        put("companionAudioOffsetMs", companionAudioOffsetMs)
        put("streamUrlRules", streamUrlRules)
        put("preferredVideoWidth", preferredVideoWidth); put("preferredVideoHeight", preferredVideoHeight)
        put("offlineDownloadId", offlineDownloadId); put("offlineAutoSubtitles", offlineAutoSubtitles)
        put("url", url); put("mimeType", mimeType); put("referer", referer)
        put("userAgent", userAgent); put("cookie", cookie); put("title", title)
        put("positionMs", positionMs); put("playing", playing); put("subtitlesVtt", subtitlesVtt)
        put("selectionJson", selectionJson)
        put("preferEmbeddedSubtitles", preferEmbeddedSubtitles)
        put("subtitleLanguage", subtitleLanguage); put("subtitleLabel", subtitleLabel)
        if (localMediaId.isNotBlank()) put("localMediaId", localMediaId)
        if (localThumbnailPath.isNotBlank()) put("localThumbnailPath", localThumbnailPath)
        if (localFileName.isNotBlank()) put("localFileName", localFileName)
        if (localFileSize > 0L) put("localFileSize", localFileSize)
        if (detectedReleaseName.isNotBlank()) put("detectedReleaseName", detectedReleaseName)
        if (releaseInfoJson.isNotBlank()) put("releaseInfoJson", releaseInfoJson)
    }.toString()

    companion object {
        fun fromJson(raw: String): NativePlaybackRequest {
            val json = JSONObject(raw)
            val url = json.getString("url")
            val localMediaId = json.optString("localMediaId")
            require(if (localMediaId.isNotBlank()) isLocalMediaUri(url) else isNativeStreamUrl(url)) {
                "The provider has not exposed a playable video stream"
            }
            return NativePlaybackRequest(
                url, json.getString("mimeType"), json.getString("referer"),
                json.getString("userAgent"), json.optString("cookie"), json.getString("title"),
                json.optLong("positionMs").coerceAtLeast(0), json.optBoolean("playing", true),
                json.optString("subtitlesVtt"),
                json.optString("selectionJson"),
                json.optString("subtitleLanguage", "en"),
                json.optString("subtitleLabel", "Aliflix subtitles"),
                json.optBoolean("preferEmbeddedSubtitles", false),
                json.optString("offlineDownloadId"),
                json.optBoolean("offlineAutoSubtitles", true),
                json.optString("streamUrlRules"),
                json.optInt("preferredVideoWidth"),
                json.optInt("preferredVideoHeight"),
                json.optString("sourceAudioLanguage"), json.optString("sourceAudioOptions"), json.optString("sourceSubtitleOptions"),
                json.optString("startupAudioLanguage"), json.optString("companionAudioJson"),
                json.optLong("companionAudioOffsetMs").coerceIn(0, 15_000),
                localMediaId,
                json.optString("localThumbnailPath"),
                json.optString("localFileName"),
                json.optLong("localFileSize").coerceAtLeast(0L),
                json.optString("detectedReleaseName"),
                json.optString("releaseInfoJson"),
            )
        }
    }
}

internal data class SourceAudioOption(val language: String, val label: String, val id: String = language)
internal fun NativePlaybackRequest.sourceAudioChoices(): List<SourceAudioOption> = runCatching {
    val options = org.json.JSONArray(sourceAudioOptions)
    (0 until options.length()).map { options.getJSONObject(it) }.map {
        SourceAudioOption(it.getString("language"), it.getString("label"))
    }.distinctBy { it.language }.filter { offlineDownloadId.isBlank() || it.language == sourceAudioLanguage }
}.getOrDefault(emptyList())

internal fun NativePlaybackRequest.sourceCaptionTracks(provider: String = ""): List<SubtitleTrack> = runCatching {
    val captions = org.json.JSONArray(sourceSubtitleOptions)
    (0 until captions.length()).mapNotNull { index ->
        val caption = captions.getJSONObject(index)
        val code = canonicalSubtitleLanguageCode(caption.optString("language").ifBlank { caption.optString("label") })
        val language = com.aliflix.app.model.SubtitleLanguage.entries.firstOrNull { it.code == code } ?: return@mapNotNull null
        val file = caption.optString("file").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val uri = runCatching { URI(referer).resolve(file) }.getOrNull() ?: return@mapNotNull null
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) return@mapNotNull null
        SubtitleTrack("source:$index:${uri.host}:${uri.path}", language.code, language.displayName, provider.ifBlank { title },
            uri.path.substringAfterLast('/'), false, if (uri.path.endsWith(".srt", ignoreCase = true)) "srt" else "vtt", null,
            uri.toString(), hashMatched = false, referer = referer.takeIf { isNativeStreamUrl(it) })
    }
}.getOrDefault(emptyList())

/** A variant/media playlist is playable but can omit every alternate audio rendition in its master. */
internal fun shouldAwaitHlsMaster(stream: JSONObject, ageMs: Long): Boolean =
    !stream.optBoolean("variantWaited", false) &&
        (stream.optString("mimeType").contains("mpegurl", ignoreCase = true) ||
            stream.optString("url").contains(".m3u8", ignoreCase = true)) &&
        !stream.optString("manifestKind").equals("master", ignoreCase = true) &&
        ageMs in 0 until 350L

/** Never let later video/progress reports demote an already-discovered master playlist. */
internal fun shouldReplaceNativeStream(previous: JSONObject?, candidate: JSONObject): Boolean {
    fun rank(stream: JSONObject): Int = when (stream.optString("manifestKind")) {
        "master" -> 3
        "variant" -> 2
        else -> 1
    }
    return previous == null || rank(candidate) > rank(previous) ||
        (rank(candidate) == rank(previous) && candidate.optString("url") != previous.optString("url"))
}

internal fun isNativeStreamUrl(raw: String): Boolean = runCatching {
    val uri = URI(raw)
    uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null
}.getOrDefault(false)

internal fun isLocalMediaUri(raw: String): Boolean {
    val value = raw.trim()
    if (value.isBlank() || value.any { it == '\r' || it == '\n' || it == '\u0000' }) return false
    return when {
        value.startsWith("content://", ignoreCase = true) -> {
            val rest = value.substring("content://".length)
            val authority = rest.substringBefore('/')
            authority.isNotBlank() && '@' !in authority && !authority.contains("..")
        }
        value.startsWith("file://", ignoreCase = true) -> {
            val path = value.substring("file://".length)
            path.startsWith("/") && path.length > 1 && path.split('/').none { it == ".." }
        }
        else -> false
    }
}

/** A resolver may follow the provider's explicit external-player action. Grant
 * that one HTTPS origin the temporary stream-discovery bridge, never all frames. */
internal fun trustedNativeEmbedOrigin(url: String?, preparing: Boolean): String? {
    if (!preparing || url == null) return null
    return try {
        val uri=URI(url)
        if(uri.scheme!="https" || uri.host==null || uri.userInfo!=null || uri.port !in setOf(-1,443)) null
        else "https://${uri.host.lowercase(java.util.Locale.ROOT)}"
    } catch(_:Exception) { null }
}

internal fun nativeSubtitlesVtt(raw: String?, delaySeconds: Double): String {
    if (raw == null) return ""
    val cues = org.json.JSONArray(raw)
    fun timestamp(seconds: Double): String {
        val ms = (seconds.coerceAtLeast(0.0) * 1000).toLong()
        return "%02d:%02d:%02d.%03d".format(java.util.Locale.ROOT, ms / 3600000, (ms / 60000) % 60, (ms / 1000) % 60, ms % 1000)
    }
    return buildString {
        append("WEBVTT\n\n")
        for (i in 0 until cues.length()) {
            val cue = cues.getJSONArray(i)
            val end = cue.getDouble(1) + delaySeconds
            if (end <= 0) continue
            append(timestamp(cue.getDouble(0) + delaySeconds)); append(" --> "); append(timestamp(end)); append('\n')
            append(cue.getString(2).replace("\r", "").replace("\n\n", "\n")); append("\n\n")
        }
    }
}
