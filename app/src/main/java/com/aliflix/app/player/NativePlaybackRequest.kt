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
            uri.toString(), hashMatched = true, referer = referer.takeIf { isNativeStreamUrl(it) })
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

internal fun nativePlaybackOriginRules(sourceHost: String): Set<String> =
    (PlaybackNavigationPolicy.defaultApprovedPlaybackHosts + PlaybackNavigationPolicy.moviepirePlayerDocumentHosts + sourceHost)
        .flatMap { host -> listOf("https://$host", "https://*.$host") }.toSet()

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

/** Observe the provider's own requests. Prefer its HLS multivariant master, retaining AUDIO renditions. */
internal fun nativeStreamDiscoveryScript(reportVariantsImmediately: Boolean = false): String = """
    (() => {
      if (window.__aliflixStreamDiscovery) return;
      window.__aliflixStreamDiscovery = true;
      let master = null, variant = null, variantAt = 0, reportedUrl = '', reportedRank = 0, releaseHint = '';
      const startedAt = Date.now();
      const isHls = url => /\.m3u8(?:[?#]|$)/i.test(String(url || ''));
      const hasReleaseTags = text => /(?:2160p|1440p|1080p|720p|480p|webrip|web-?dl|bluray|bdrip|remux|x264|x265|hevc|10bit|ddp|dd\+|dts|atmos|galaxy|tigx|tgx|psa|mgb|rem-)/i.test(String(text || ''));
      const pickReleaseHint = candidate => {
        const clean = String(candidate || '').trim();
        if (!clean || clean.length > 260) return;
        if (hasReleaseTags(clean) && (!releaseHint || clean.length > releaseHint.length)) releaseHint = clean;
      };
      const inspectDisposition = header => {
        if (!header) return;
        const m = /filename\*?=(?:UTF-8''|utf-8'')?"?([^";\r\n]+)"?/i.exec(String(header));
        if (m && m[1]) {
          try { pickReleaseHint(decodeURIComponent(m[1])); } catch (_) { pickReleaseHint(m[1]); }
        }
      };
      const inspectDocHints = () => {
        try {
          pickReleaseHint(document.title);
          const og = document.querySelector('meta[property="og:title"]');
          if (og) pickReleaseHint(og.getAttribute('content'));
        } catch (_) {}
      };
      inspectDocHints();
      const reportStream = (url, mimeType, rank) => {
        const clean = String(url || '');
        if (!/^https?:\/\//i.test(clean) || rank < reportedRank ||
            (rank === reportedRank && clean === reportedUrl)) return;
        inspectDocHints();
        reportedRank = rank;
        reportedUrl = clean;
        const stream = {
          url: clean,
          mimeType: mimeType || 'application/x-mpegURL',
          referer: location.href,
          manifestKind: rank === 3 ? 'master' : rank === 2 ? 'variant' : 'direct',
          variantWaited: rank === 2 && variantAt > 0 && Date.now() - variantAt >= 450,
          releaseHint: releaseHint || ''
        };
        const bridge = window.AliflixPlaybackProgress;
        if (bridge && typeof bridge.postMessage === 'function') {
          try { bridge.postMessage(JSON.stringify({event: 'aliflix-stream', nativeStream: stream})); } catch (_) {}
        }
      };
      const remember = (url, text) => {
        if (!/^https?:\/\//i.test(String(url || '')) ||
            typeof text !== 'string' || !text.trimStart().startsWith('#EXTM3U')) return;
        // A master carries variant streams or EXT-X-MEDIA audio groups. A child media playlist
        // frequently has only one preselected language; handing it off discards other tracks.
        const isMaster = /^#EXT-X-STREAM-INF:/m.test(text) ||
            /^#EXT-X-MEDIA\s*:\s*TYPE=AUDIO/im.test(text);
        if (isMaster) {
          master = url;
          reportStream(url, 'application/x-mpegURL', 3);
        } else if (!master && url !== variant) {
          variant = url;
          variantAt = Date.now();
        }
      };
      const inspectJsonHints = text => {
        if (typeof text !== 'string' || text.length > 262144) return;
        const trimmed = text.trimStart();
        if (!trimmed.startsWith('{') && !trimmed.startsWith('[')) return;
        const matches = text.match(/"(?:fileName|filename|releaseName|release_name|file_title|title)"\s*:\s*"([^"\\]{4,220})"/gi);
        if (!matches) return;
        for (let i = 0; i < Math.min(matches.length, 6); i++) {
          const inner = matches[i].replace(/^"[^"]+"\s*:\s*"/, '').replace(/"$/, '');
          pickReleaseHint(inner);
        }
      };
      const originalFetch = window.fetch;
      if (originalFetch) window.fetch = function(...args) {
        return originalFetch.apply(this, args).then(response => {
          inspectDisposition(response.headers.get('content-disposition'));
          const type = response.headers.get('content-type') || '';
          if (/mpegurl/i.test(type) || isHls(response.url)) {
            response.clone().text().then(text => remember(response.url, text)).catch(() => {});
          } else if (/json/i.test(type)) {
            response.clone().text().then(inspectJsonHints).catch(() => {});
          }
          return response;
        });
      };
      const originalOpen = XMLHttpRequest.prototype.open;
      XMLHttpRequest.prototype.open = function(...args) {
        this.addEventListener('load', () => {
          try {
            inspectDisposition(this.getResponseHeader && this.getResponseHeader('content-disposition'));
            if (this.responseType === '' || this.responseType === 'text') {
              remember(this.responseURL, this.responseText);
              inspectJsonHints(this.responseText);
            } else if (this.responseType === 'arraybuffer' && this.response?.byteLength < 2097152)
              remember(this.responseURL, new TextDecoder().decode(this.response));
          } catch (_) {}
        }, {once: true});
        return originalOpen.apply(this, args);
      };
      window.__aliflixNativeStream = video => {
        if (video?.mediaKeys) return null;
        inspectDocHints();
        if (master) return {url:master, mimeType:'application/x-mpegURL', referer:location.href, manifestKind:'master', releaseHint:releaseHint || ''};
        const src = video ? (video.currentSrc || video.src) : '';
        if (variant) return {url:variant, mimeType:'application/x-mpegURL', referer:location.href, manifestKind:'variant', releaseHint:releaseHint || ''};
        if (/^https?:\/\//i.test(src)) return {
          url:src, mimeType:isHls(src) ? 'application/x-mpegURL' : 'video/mp4',
          referer:location.href, manifestKind:isHls(src) ? 'variant' : 'direct', releaseHint:releaseHint || ''
        };
        return null;
      };
      const watcher = window.setInterval(() => {
        if (master) {
          reportStream(master, 'application/x-mpegURL', 3);
          window.clearInterval(watcher);
          return;
        }
        const candidate = window.__aliflixNativeStream(document.querySelector('video'));
        // A progressive file is complete. For HLS, allow a brief window for a multivariant
        // master with alternate audio renditions before accepting a single-variant playlist.
        const variantReady = variantAt > 0 && Date.now() - variantAt >= 450;
        if (candidate && (candidate.mimeType === 'video/mp4' || $reportVariantsImmediately || variantReady || Date.now() - startedAt >= 1600)) {
          reportStream(candidate.url, candidate.mimeType, candidate.manifestKind === 'variant' ? 2 : 1);
        }
        if (Date.now() - startedAt > 60000) window.clearInterval(watcher);
      }, 120);
      window.__aliflixNativeStreamUrl = () => {
        const stream = window.__aliflixNativeStream(document.querySelector('video'));
        return stream ? String(stream.url || '') : '';
      };
    })();
""".trimIndent()
