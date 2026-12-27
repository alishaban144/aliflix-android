@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import com.aliflix.app.player.CineJoyAudioPlaylistDataSource
import com.aliflix.app.player.CineJoyFragmentDataSource
import com.aliflix.app.player.CineJoyLoadErrorPolicy
import com.aliflix.app.player.CineJoyManifestDataSource
import com.aliflix.app.player.HlsPlaylistCompatDataSource
import com.aliflix.tv.playback.CachedResourceDataSource
import com.aliflix.tv.playback.TvManifestCache
import com.aliflix.tv.playback.TvPlaybackHttp
import com.aliflix.tvlink.TvPlayback
import com.aliflix.tvlink.TvStream
import org.json.JSONObject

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
    return DataSource.Factory {
        val source = HlsPlaylistCompatDataSource(upstream.createDataSource())
        if (cineJoy) CineJoyManifestDataSource(source, url, videoWidth, videoHeight, adaptive) else source
    }
}

private fun TvStream.createMediaSource(context: Context, item: MediaItem, adaptive: Boolean): MediaSource {
    val ds = dataSource(context, adaptive = adaptive)
    val policy = CineJoyLoadErrorPolicy { referer == "https://cinejoy.pk/" }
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
