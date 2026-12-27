@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.aliflix.app.player.CineJoyAudioPlaylistDataSource
import com.aliflix.app.player.CineJoyFragmentDataSource
import com.aliflix.app.player.CineJoyManifestDataSource
import com.aliflix.app.player.HlsPlaylistCompatDataSource
import com.aliflix.tv.playback.CachedResourceDataSource
import com.aliflix.tv.playback.TvManifestCache
import com.aliflix.tv.playback.TvPlaybackHttp
import com.aliflix.tvlink.TvPlayback
import com.aliflix.tvlink.TvStream
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Strip broken relative #EXT-X-MEDIA:TYPE=SUBTITLES entries and dangling SUBTITLES= attrs from Punkflix masters. */
internal fun stripPunkflixBrokenSubtitles(playlist: String): String {
    if (!playlist.contains("SUBTITLES", ignoreCase = true)) return playlist
    val lines = playlist.lines()
    var changed = false
    val filtered = ArrayList<String>(lines.size)
    for (line in lines) {
        val clean = line.trimStart()
        if (clean.startsWith("#EXT-X-MEDIA:", ignoreCase = true) &&
            clean.contains("TYPE=SUBTITLES", ignoreCase = true)
        ) {
            changed = true
            continue
        }
        if (clean.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true) &&
            clean.contains("SUBTITLES=", ignoreCase = true)
        ) {
            val updated = line
                .replace(Regex(""",?\s*SUBTITLES="[^"]*"""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""#EXT-X-STREAM-INF:\s*,\s*""", RegexOption.IGNORE_CASE), "#EXT-X-STREAM-INF:")
            if (updated != line) changed = true
            filtered += updated
        } else {
            filtered += line
        }
    }
    return if (!changed) playlist else filtered.joinToString("\n")
}

private class PunkflixPlaylistSanitizerDataSource(
    private val upstream: DataSource,
) : DataSource {
    private var buffered: ByteArrayInputStream? = null
    private var resolvedUri: Uri? = null
    private var resolvedHeaders: Map<String, List<String>> = emptyMap()
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        upstreamOpen = true
        val len = upstream.open(dataSpec)
        resolvedUri = upstream.uri ?: dataSpec.uri
        resolvedHeaders = upstream.responseHeaders
        val uriText = (resolvedUri ?: dataSpec.uri).toString()
        val isMaster = dataSpec.position == 0L &&
            (len <= 1_000_000L || len == C.LENGTH_UNSET.toLong()) &&
            (uriText.contains(".m3u8", ignoreCase = true) || resolvedHeaders.entries.any { (k, v) ->
                k.equals("Content-Type", true) && v.any { it.contains("mpegurl", true) }
            })
        if (!isMaster) return len
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = upstream.read(buf, 0, buf.size)
            if (n < 0) break
            if (n > 0) out.write(buf, 0, n)
        }
        upstreamOpen = false
        runCatching { upstream.close() }
        val raw = out.toByteArray()
        val text = raw.toString(Charsets.UTF_8)
        val clean = stripPunkflixBrokenSubtitles(text)
        val finalBytes = if (clean == text) raw else clean.toByteArray(Charsets.UTF_8)
        buffered = ByteArrayInputStream(finalBytes)
        return finalBytes.size.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        return buffered?.read(buffer, offset, length) ?: upstream.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = resolvedUri ?: upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> =
        if (buffered != null) resolvedHeaders else upstream.responseHeaders

    override fun close() {
        buffered?.close()
        buffered = null
        resolvedUri = null
        resolvedHeaders = emptyMap()
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
    }
}

/**
 * Universal retry policy across ALL TV streaming providers:
 * - Retries transient HTTP (408, 429, 500, 502, 503, 504) and socket/IO drops up to 6x (250ms..3s).
 * - Fails fast on expired signed URLs (401, 403, 410) so TvActivity immediately refreshes the URL.
 * - Never lets a subtitle/text segment error abort playback.
 */
internal class TvLoadErrorPolicy : DefaultLoadErrorHandlingPolicy() {
    private fun isTransientSocketOrPlaylistError(error: Throwable?): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is java.io.EOFException ||
                cur is java.net.SocketException ||
                cur is java.net.SocketTimeoutException ||
                cur is java.io.InterruptedIOException ||
                cur is HlsPlaylistTracker.PlaylistStuckException
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    override fun isEligibleForFallback(exception: IOException): Boolean {
        val code = (exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        return code in setOf(502, 504) || isTransientSocketOrPlaylistError(exception) || super.isEligibleForFallback(exception)
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        if (dataType == C.DATA_TYPE_MEDIA) 6 else 4

    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val code = (info.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        if (code in setOf(401, 403, 410)) return C.TIME_UNSET
        if (info.errorCount > 6) return C.TIME_UNSET
        if (isTransientSocketOrPlaylistError(info.exception)) {
            return (300L shl (info.errorCount - 1).coerceIn(0, 3)).coerceAtMost(2_500L)
        }
        if (code != null && code !in setOf(408, 429, 500, 502, 503, 504)) {
            return super.getRetryDelayMsFor(info)
        }
        return (300L shl (info.errorCount - 1).coerceIn(0, 3)).coerceAtMost(2_500L)
    }
}

internal fun TvStream.dataSource(context: Context, adaptive: Boolean = true): DataSource.Factory {
    val headers = buildMap {
        if (referer.isNotBlank()) {
            put("Referer", referer)
            val ref = runCatching { Uri.parse(referer) }.getOrNull()
            if (ref?.scheme != null && ref.encodedAuthority != null) {
                put("Origin", "${ref.scheme}://${ref.encodedAuthority}")
            }
        }
    }
    val factory = OkHttpDataSource.Factory(TvPlaybackHttp.streamingClient)
        .setUserAgent(userAgent.ifBlank { "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36" })
        .setDefaultRequestProperties(headers)
    val rules = if (urlRules.isBlank()) JSONObject() else runCatching { JSONObject(urlRules) }.getOrDefault(JSONObject())
    val scoped = ResolvingDataSource.Factory(factory) { spec ->
        val raw = spec.uri
        if (rules.length() == 0 && cookie.isBlank()) return@Factory spec
        val builder = raw.buildUpon()
        rules.optJSONObject("origin")?.takeIf { it.optBoolean("enabled") }?.let {
            val origin = Uri.parse(it.getString("url"))
            require(origin.scheme == "https" && !origin.host.isNullOrBlank() && origin.userInfo == null)
            builder.scheme(origin.scheme).encodedAuthority(origin.encodedAuthority)
        }
        rules.optJSONObject("query")?.takeIf { it.optBoolean("enabled") &&
            (raw.toString() == url || raw.path.orEmpty().endsWith(".m3u8", true)) }
            ?.optJSONObject("params")?.let { params ->
                builder.clearQuery()
                raw.queryParameterNames.filterNot { params.has(it) }.forEach { name ->
                    raw.getQueryParameters(name).forEach { builder.appendQueryParameter(name, it) }
                }
                params.keys().forEach { builder.appendQueryParameter(it, params.getString(it)) }
            }
        val resolved = spec.withUri(builder.build())
        if (cookie.isNotBlank() && resolved.uri.host == Uri.parse(url).host)
            resolved.withRequestHeaders(resolved.httpRequestHeaders + ("Cookie" to cookie)) else resolved
    }
    val cached = DataSource.Factory {
        CachedResourceDataSource(scoped.createDataSource(), TvManifestCache.shared)
    }
    val cineJoy = referer == "https://cinejoy.pk/"
    val fragments = DataSource.Factory {
        val source = cached.createDataSource()
        if (cineJoy) CineJoyFragmentDataSource(source, url) else source
    }
    val playlists = DataSource.Factory {
        val source = fragments.createDataSource()
        if (cineJoy) CineJoyAudioPlaylistDataSource(source, url, fragments) else source
    }
    val upstream = DefaultDataSource.Factory(context, playlists)
    val isPunkflix = referer == "https://player.vidcine.net/" || url.contains("punkflix.net", ignoreCase = true)
    return DataSource.Factory {
        val rawCompat = HlsPlaylistCompatDataSource(upstream.createDataSource())
        val source = if (isPunkflix) PunkflixPlaylistSanitizerDataSource(rawCompat) else rawCompat
        if (cineJoy) CineJoyManifestDataSource(source, url, videoWidth, videoHeight, adaptive) else source
    }
}

private fun TvStream.createMediaSource(context: Context, item: MediaItem, adaptive: Boolean): MediaSource {
    val ds = dataSource(context, adaptive = adaptive)
    val policy = TvLoadErrorPolicy()
    val isHls = mime.contains("mpegurl", ignoreCase = true) ||
        url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
    return if (isHls) {
        HlsMediaSource.Factory(ds)
            .setAllowChunklessPreparation(true)
            .setLoadErrorHandlingPolicy(policy)
            .createMediaSource(item)
    } else {
        DefaultMediaSourceFactory(ds)
            .setLoadErrorHandlingPolicy(policy)
            .createMediaSource(item)
    }
}

internal fun TvPlayback.mediaSource(context: Context): MediaSource {
    val item = MediaItem.Builder().setUri(stream.url).setMimeType(stream.mime.ifBlank { null })
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
        .build()
    val primary = stream.createMediaSource(context, item, adaptive = !lowQuality)
    val donor = companion ?: return primary
    val audio = MediaItem.Builder().setUri(donor.url).setMimeType(donor.mime.ifBlank { null })
    if (companionOffsetMs > 0) audio.setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
        .setStartPositionMs(companionOffsetMs).build())
    val companionSource = donor.createMediaSource(context, audio.build(), adaptive = true)
    return MergingMediaSource(true, false,
        FilteringMediaSource(primary, setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_TEXT)),
        FilteringMediaSource(companionSource, setOf(C.TRACK_TYPE_AUDIO)))
}
