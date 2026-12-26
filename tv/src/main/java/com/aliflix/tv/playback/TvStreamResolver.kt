package com.aliflix.tv.playback

import android.app.Activity
import android.os.SystemClock
import com.aliflix.app.player.CineJoyHlsProbe
import com.aliflix.app.player.EmbedFamily
import com.aliflix.app.player.nativeEmbedRoutes
import com.aliflix.tv.TvDeviceProfile
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvMediaType
import com.aliflix.tv.data.fetch
import com.aliflix.tvlink.TvStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit

internal data class TvProviderCandidate(
    val label: String,
    val embedUrl: String,
    val referer: String,
    val parentUrl: String? = null,
)

internal fun tvRoutes(media: TvMedia, season: Int, episode: Int): List<TvProviderCandidate> {
    val series = media.type == TvMediaType.TV
    val id = media.id
    val s = season.coerceAtLeast(1)
    val e = episode.coerceAtLeast(1)
    val route = if (series) "tv/$id/$s/$e" else "movie/$id"
    val arrow = "https://arrowtv.net/"
    val seven = "https://7movies.la/"
    val watch = if (series) "tv/$id?season=$s&episode=$e" else route
    val direct = if (series) "tv/$id/watch?season=$s&episode=$e" else "movie/$id/watch"
    fun routes(family: EmbedFamily, name: String, ref: String, entry: String?) =
        nativeEmbedRoutes(family, route, entry).map { (mirror, url) ->
            TvProviderCandidate("$name / $mirror", url, ref, entry?.takeUnless { it == url })
        }
    val arrowRoutes = routes(EmbedFamily.ARROW, "ArrowTV", arrow, "${arrow}watch/$watch")
    val moviepire = routes(EmbedFamily.MOVIEPIRE, "Moviepire", "https://moviepire.ru/",
        "https://moviepire.ru/watch/$id" + if (series) "?s=$s&e=$e" else "")
    val sevenRoutes = routes(EmbedFamily.SEVEN, "7Movies", seven, seven + direct)
    return listOfNotNull(
        arrowRoutes.firstOrNull { it.label.endsWith("VidCine") },
        arrowRoutes.firstOrNull { it.label.endsWith("VidQueen") },
        sevenRoutes.firstOrNull { it.label.endsWith("Cinezo") },
        sevenRoutes.firstOrNull { it.label.endsWith("VidQueen") },
        moviepire.firstOrNull(),
        TvProviderCandidate("Flixer", "https://flixer.gd/watch/$route", "https://flixer.gd/"),
        TvProviderCandidate("Atlantic", "https://atlantic.bz/embed/$route", "https://atlantic.bz/"),
        arrowRoutes.firstOrNull(),
        TvProviderCandidate("Movy", "https://www.movy.sx/$route?play=true", "https://www.movy.sx/"),
    ).plus(arrowRoutes).plus(sevenRoutes).plus(moviepire).distinctBy { it.embedUrl }
}

internal fun isVideoPlaylist(raw: String): Boolean {
    val uri = runCatching { URI(raw) }.getOrNull() ?: return false
    if (uri.scheme !in setOf("https", "http") || uri.host == null || uri.userInfo != null) return false
    val path = uri.path.orEmpty().lowercase()
    if (listOf("/sub/", "/subs/", "/subtitle", "/captions", "audio_only", "audio-only", "video_only",
            "iframe", "storyboard", "preview", "trickplay").any { it in path }) return false
    return path.endsWith(".m3u8") || path.endsWith("/master") ||
        uri.query.orEmpty().split('&').any { it.equals("format=m3u8", true) }
}

internal suspend fun <T> attemptOrNull(block: suspend () -> T): T? = try {
    block()
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    null
}

internal fun firstHlsVariantUrl(masterUrl: String, playlistBody: String): String? {
    val base = runCatching { URI(masterUrl) }.getOrNull() ?: return null
    val lines = playlistBody.lineSequence().map { it.trim() }.toList()
    var expectUri = false
    for (line in lines) {
        if (line.isEmpty()) continue
        if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
            expectUri = true
            continue
        }
        if (expectUri && !line.startsWith("#")) {
            val resolved = runCatching { base.resolve(line).toString() }.getOrNull()
            if (resolved != null && (resolved.startsWith("https://") || resolved.startsWith("http://"))) {
                return resolved
            }
            expectUri = false
        }
    }
    return null
}

internal suspend fun preProbeStreamWithClient(http: OkHttpClient, stream: TvStream): Boolean =
    withContext(Dispatchers.IO) {
        attemptOrNull {
            val isMp4 = stream.mime == "video/mp4" || stream.url.substringBefore('?').endsWith(".mp4", true)
            fun buildReq(url: String): Request {
                val builder = Request.Builder().url(url)
                    .header("User-Agent", stream.userAgent.ifBlank {
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
                    })
                if (stream.referer.isNotBlank()) {
                    builder.header("Referer", stream.referer)
                    runCatching { URI(stream.referer) }.getOrNull()?.let { ref ->
                        if (ref.scheme != null && ref.rawAuthority != null) {
                            builder.header("Origin", "${ref.scheme}://${ref.rawAuthority}")
                        }
                    }
                }
                if (stream.cookie.isNotBlank()) builder.header("Cookie", stream.cookie)
                if (isMp4) builder.header("Range", "bytes=0-1023")
                return builder.build()
            }
            if (isMp4) {
                http.newCall(buildReq(stream.url)).execute().use { resp ->
                    val type = resp.header("Content-Type").orEmpty().lowercase()
                    resp.code in 200..299 && !type.contains("text/html")
                }
            } else {
                val body = http.fetch(buildReq(stream.url), limit = 512 * 1024).toString(Charsets.UTF_8)
                val trimmed = body.trimStart()
                if (!trimmed.startsWith("#EXTM3U")) return@attemptOrNull false
                if (trimmed.contains("#EXTINF:")) return@attemptOrNull true
                if (!trimmed.contains("#EXT-X-STREAM-INF:")) return@attemptOrNull false
                val variantUrl = firstHlsVariantUrl(stream.url, trimmed) ?: return@attemptOrNull false
                val variantBody = http.fetch(buildReq(variantUrl), limit = 256 * 1024).toString(Charsets.UTF_8)
                val variantTrimmed = variantBody.trimStart()
                variantTrimmed.startsWith("#EXTM3U") && variantTrimmed.contains("#EXTINF:")
            }
        } == true
    }

class TvStreamResolver(private val context: Activity) {
    private val web = TvWebResolver(context)
    private val profile by lazy { TvDeviceProfile.get(context) }
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
    private val directCatalogs = TvDirectCatalogs(http)
    private val webGate by lazy { Semaphore(profile.webViewConcurrency) }
    @Volatile private var lastSuccess = ""
    @Volatile private var cachedCineJoyServers: Pair<Long, List<String>>? = null

    init {
        TvProviderHealth.initialize(context)
    }

    fun record(label: String, success: Boolean, elapsedMs: Long = 1_500L, embedUrl: String = "", titleKey: String = "") {
        if (success) {
            TvProviderHealth.store.recordSuccess(label, elapsedMs, embedUrl, titleKey)
            lastSuccess = label
        } else {
            TvProviderHealth.store.recordFailure(label, embedUrl = embedUrl, titleKey = titleKey)
        }
    }

    private fun rank(label: String, preferred: String?, embedUrl: String = "", titleKey: String = ""): Long =
        TvProviderHealth.store.rankScore(label, preferred, lastSuccess, embedUrl, titleKey)

    /** Fast HTTP pre-probe verifying a candidate stream (and HLS variant playlist) is live before ExoPlayer touches it. */
    internal suspend fun preProbeStream(stream: TvStream): Boolean = preProbeStreamWithClient(http, stream)

    // Race pure-HTTP catalogs immediately alongside bounded WebView embeds.
    // Every emitted stream has already passed live HTTP pre-probing.
    fun candidates(
        media: TvMedia,
        season: Int,
        episode: Int,
        preferredProvider: String?,
        lowQuality: Boolean,
        excluded: Set<String>,
        enrichMedia: (suspend (TvMedia) -> TvMedia)? = null,
    ): Flow<Pair<String, TvStream>> = channelFlow {
        val resolvedMedia = if ((media.year.isBlank() || media.imdbId.isBlank()) && enrichMedia != null) {
            attemptOrNull { withTimeoutOrNull(1_500L) { enrichMedia(media) } } ?: media
        } else media
        val titleKey = resolvedMedia.key
        val extraWebEmbeds = ChannelEmbedsQueue()

        // 1. Filmo direct HTTP (Movies — zero WebView, fast VOE HLS/MP4!)
        if (resolvedMedia.type == TvMediaType.MOVIE && "Filmo" !in excluded) {
            launch(Dispatchers.IO) {
                val started = SystemClock.elapsedRealtime()
                val stream = attemptOrNull { withTimeoutOrNull(9_000L) { directCatalogs.resolveFilmo(resolvedMedia) } }
                val elapsed = SystemClock.elapsedRealtime() - started
                if (stream != null && preProbeStream(stream)) {
                    android.util.Log.i("AliflixTvResolve", "Filmo OK ${elapsed}ms")
                    record("Filmo", true, elapsed, titleKey = titleKey)
                    send("Filmo" to stream)
                } else {
                    android.util.Log.i("AliflixTvResolve", "Filmo MISS ${elapsed}ms")
                    record("Filmo", false, titleKey = titleKey)
                }
            }
        }

        // 2. AniWorld & Miruro direct HTTP (Japanese Anime TV)
        if (resolvedMedia.isJapaneseAnimeTv()) {
            if ("AniWorld" !in excluded) {
                launch(Dispatchers.IO) {
                    val started = SystemClock.elapsedRealtime()
                    val (directStream, fallbackEmbed) = attemptOrNull {
                        withTimeoutOrNull(10_000L) { directCatalogs.resolveAniWorld(resolvedMedia, season, episode) }
                    } ?: (null to null)
                    val elapsed = SystemClock.elapsedRealtime() - started
                    if (directStream != null && preProbeStream(directStream)) {
                        android.util.Log.i("AliflixTvResolve", "AniWorld OK ${elapsed}ms")
                        record("AniWorld", true, elapsed, titleKey = titleKey)
                        send("AniWorld" to directStream)
                    } else if (fallbackEmbed != null && fallbackEmbed.label !in excluded) {
                        android.util.Log.i("AliflixTvResolve", "AniWorld EMBED ${elapsed}ms")
                        extraWebEmbeds.enqueue(fallbackEmbed)
                    } else {
                        android.util.Log.i("AliflixTvResolve", "AniWorld MISS ${elapsed}ms")
                        record("AniWorld", false, titleKey = titleKey)
                    }
                }
            }
            if ("Miruro" !in excluded) {
                launch(Dispatchers.IO) {
                    val miruro = attemptOrNull { withTimeoutOrNull(7_000L) { directCatalogs.resolveMiruroEmbed(resolvedMedia, episode) } }
                    if (miruro != null && miruro.label !in excluded) {
                        webGate.withPermit {
                            val started = SystemClock.elapsedRealtime()
                            val hit = attemptOrNull { web.resolve(listOf(miruro), 8_500L, ::preProbeStream) }
                            val elapsed = SystemClock.elapsedRealtime() - started
                            if (hit != null) {
                                android.util.Log.i("AliflixTvResolve", "${hit.first} OK ${elapsed}ms")
                                record(hit.first, true, elapsed, miruro.embedUrl, titleKey)
                                send(hit)
                            } else {
                                android.util.Log.i("AliflixTvResolve", "Miruro MISS ${elapsed}ms")
                                record("Miruro", false, embedUrl = miruro.embedUrl, titleKey = titleKey)
                            }
                        }
                    }
                }
            }
        }

        // 3. HiMovies / CineGo direct HTTP lookup (Indian titles)
        if (resolvedMedia.isIndianTitle()) {
            launch(Dispatchers.IO) {
                val indian = attemptOrNull { withTimeoutOrNull(9_000L) { directCatalogs.resolveIndianEmbeds(resolvedMedia, season, episode) } }
                    .orEmpty().filterNot { it.label in excluded }
                for (cand in indian.take(3)) {
                    launch {
                        webGate.withPermit {
                            val started = SystemClock.elapsedRealtime()
                            val hit = attemptOrNull { web.resolve(listOf(cand), 7_000L, ::preProbeStream) }
                            val elapsed = SystemClock.elapsedRealtime() - started
                            if (hit != null) {
                                android.util.Log.i("AliflixTvResolve", "${hit.first} OK ${elapsed}ms")
                                record(hit.first, true, elapsed, cand.embedUrl, titleKey)
                                send(hit)
                            } else {
                                android.util.Log.i("AliflixTvResolve", "${cand.label} MISS ${elapsed}ms")
                                record(cand.label, false, embedUrl = cand.embedUrl, titleKey = titleKey)
                            }
                        }
                    }
                }
            }
        }

        // 4. CineJoy pure-HTTP encrypted API (top 6 ranked servers, zero WebView!)
        launch(Dispatchers.IO) {
            val capacity = if (profile.isConstrainedTv) 2 else 3
            val gate = Semaphore(capacity)
            val requested = mutableSetOf<String>()
            fun orderedServers(names: List<String>) = names.distinct()
                .filterNot { "CineJoy / $it" in excluded }
                .sortedWith(
                    compareBy<String>(
                        { rank("CineJoy / $it", preferredProvider, titleKey = titleKey) },
                        { if (it == "Lisbon" || it == "Light") 0 else 1 },
                    ),
                )
            fun enqueue(servers: List<String>) {
                for (server in servers.take(6)) {
                    if (!requested.add(server)) continue
                    val label = "CineJoy / $server"
                    launch {
                        gate.withPermit {
                            val started = SystemClock.elapsedRealtime()
                            val stream = attemptOrNull {
                                withTimeoutOrNull(8_500L) { resolveCineJoyServer(resolvedMedia, season, episode, server, lowQuality) }
                            }
                            val elapsed = SystemClock.elapsedRealtime() - started
                            if (stream == null) {
                                android.util.Log.i("AliflixTvResolve", "$label MISS ${elapsed}ms")
                                record(label, false, titleKey = titleKey)
                            } else {
                                android.util.Log.i("AliflixTvResolve", "$label OK ${elapsed}ms")
                                record(label, true, elapsed, titleKey = titleKey)
                                send(label to stream)
                            }
                        }
                    }
                }
            }
            val known = cachedCineJoyServers?.second.orEmpty() + CINEJOY_FALLBACK_SERVERS
            enqueue(orderedServers(known))
            val live = withTimeoutOrNull(1_600L) { fetchCineJoyServers() }.orEmpty()
            if (live.isNotEmpty()) enqueue(orderedServers(live + known))
        }

        // 5. Bounded WebView embeds (2 same-parent iframes share 1 WebView process; 1 active WebView on constrained TVs)
        val ordered = tvRoutes(resolvedMedia, season, episode)
            .filterNot { it.label in excluded }
            .sortedBy { rank(it.label, preferredProvider, it.embedUrl, titleKey) }
        val queue = ordered.toMutableList()
        val maxBatch = 2
        var index = 0
        while (queue.isNotEmpty()) {
            val first = queue.removeAt(0)
            val pair = if (maxBatch >= 2) {
                first.parentUrl?.let { parent -> queue.firstOrNull { it.parentUrl == parent } }
            } else null
            if (pair != null) queue.remove(pair)
            val batch = listOfNotNull(first, pair)
            val slot = index++
            launch {
                // Tiny staggered head start for pure-HTTP sources while preserving FIFO priority order.
                delay(150L + slot * 45L)
                webGate.withPermit {
                    val started = SystemClock.elapsedRealtime()
                    val stream = attemptOrNull {
                        web.resolve(batch, if (slot < 3) 6_000L else 5_000L, ::preProbeStream)
                    }
                    val elapsed = SystemClock.elapsedRealtime() - started
                    if (stream == null) {
                        android.util.Log.i("AliflixTvResolve", "${batch.joinToString("+") { it.label }} MISS ${elapsed}ms")
                        batch.forEach { record(it.label, false, embedUrl = it.embedUrl, titleKey = titleKey) }
                    } else {
                        android.util.Log.i("AliflixTvResolve", "${stream.first} OK ${elapsed}ms")
                        val winnerCand = batch.firstOrNull { it.label == stream.first } ?: first
                        record(stream.first, true, elapsed, winnerCand.embedUrl, titleKey)
                        send(stream)
                    }
                }
            }
        }

        // Drain any late AniWorld embed fallback.
        launch {
            for (cand in extraWebEmbeds.receiveAll()) {
                webGate.withPermit {
                    val started = SystemClock.elapsedRealtime()
                    val hit = attemptOrNull { web.resolve(listOf(cand), 8_500L, ::preProbeStream) }
                    val elapsed = SystemClock.elapsedRealtime() - started
                    if (hit != null) {
                        android.util.Log.i("AliflixTvResolve", "${hit.first} OK ${elapsed}ms")
                        record(hit.first, true, elapsed, cand.embedUrl, titleKey)
                        send(hit)
                    } else {
                        android.util.Log.i("AliflixTvResolve", "${cand.label} MISS ${elapsed}ms")
                        record(cand.label, false, embedUrl = cand.embedUrl, titleKey = titleKey)
                    }
                }
            }
        }
    }.buffer(2)

    private class ChannelEmbedsQueue {
        private val ch = kotlinx.coroutines.channels.Channel<TvProviderCandidate>(capacity = 4)
        fun enqueue(c: TvProviderCandidate) { ch.trySend(c) }
        suspend fun receiveAll(): List<TvProviderCandidate> {
            delay(4_500L)
            val list = mutableListOf<TvProviderCandidate>()
            while (true) {
                val item = ch.tryReceive().getOrNull() ?: break
                list += item
            }
            return list
        }
    }

    private suspend fun fetchCineJoyServers(): List<String> {
        cachedCineJoyServers?.takeIf { System.nanoTime() - it.first < 300_000_000_000L }?.let { return it.second }
        val live = attemptOrNull {
            val arr = JSONObject(httpGetText("$CINEJOY_API/servers") ?: return@attemptOrNull null)
                .optJSONArray("servers") ?: return@attemptOrNull null
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("name")?.trim()?.takeIf { it.length in 1..64 }
            }.distinct().take(32)
        }.orEmpty()
        if (live.isNotEmpty()) cachedCineJoyServers = System.nanoTime() to live
        return live.ifEmpty { CINEJOY_FALLBACK_SERVERS }
    }

    private suspend fun resolveCineJoyServer(
        media: TvMedia,
        season: Int,
        episode: Int,
        server: String,
        lowQuality: Boolean,
    ): TvStream? {
        fun enc(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
        val type = if (media.type == TvMediaType.TV) "series" else "movie"
        val inner = buildString {
            append("$CINEJOY_API/?title=${enc(media.title)}&type=$type")
            media.year.trim().take(4).takeIf { it.length == 4 && it.all(Char::isDigit) }?.let { append("&year=$it") }
            media.imdbId.takeIf { it.matches(Regex("tt[0-9]+")) }?.let { append("&imdb=$it") }
            append("&tmdb=${media.id}&server=${enc(server)}")
            if (media.type == TvMediaType.TV) append("&season=${season.coerceAtLeast(1)}&episode=${episode.coerceAtLeast(1)}")
        }
        val encPayload = httpGetText("$CINEJOY_ENC?url=${enc(inner)}") ?: return null
        val encJson = JSONObject(encPayload)
        if (encJson.optInt("status") != 200) return null
        val encResult = encJson.getJSONObject("result")
        val rawBytes = base64UrlDecode(encResult.getString("data"))
        val stateObj = encResult.getJSONObject("state")

        val gReq = Request.Builder().url("$CINEJOY_API/g")
            .post(rawBytes.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .header("Referer", CINEJOY_REFERER)
            .header("Origin", CINEJOY_REFERER.trimEnd('/'))
            .header("User-Agent", CINEJOY_UA)
            .build()
        val encrypted = http.fetch(gReq)
        val decBody = JSONObject().put("text", Base64.getUrlEncoder().withoutPadding().encodeToString(encrypted))
            .put("state", stateObj).toString()
        val decReq = Request.Builder().url(CINEJOY_DEC)
            .post(decBody.toRequestBody("application/json".toMediaType()))
            .header("Referer", CINEJOY_REFERER)
            .header("Origin", CINEJOY_REFERER.trimEnd('/'))
            .header("User-Agent", CINEJOY_UA)
            .build()
        val decJson = JSONObject(http.fetch(decReq).toString(Charsets.UTF_8))
        if (decJson.optInt("status") != 200) return null
        val streams = decJson.optJSONObject("result")?.optJSONObject("data")?.optJSONArray("stream") ?: return null
        for (i in 0 until streams.length()) {
            val item = streams.optJSONObject(i) ?: continue
            val stType = item.optString("type").lowercase()
            if (stType.isNotBlank() && stType != "hls" && stType != "m3u8") continue
            val playlistUrl = item.optString("playlist").ifBlank { item.optString("url") }
            if (!playlistUrl.startsWith("https://") && !playlistUrl.startsWith("http://")) continue
            val body = httpGetText(playlistUrl) ?: continue
            if (!body.trimStart().startsWith("#EXTM3U")) continue
            val manifest = runCatching { CineJoyHlsProbe.master(playlistUrl, body) }.getOrNull()
            val hasVariants = manifest != null && manifest.video.isNotEmpty()
            val hasSegments = body.lineSequence().any { it.startsWith("#EXTINF:") }
            if (!hasVariants && !hasSegments) continue
            val video = manifest?.let { CineJoyHlsProbe.preferredVideos(it.video, lowQuality).firstOrNull() }
            return TvStream(
                url = playlistUrl,
                mime = "application/x-mpegURL",
                referer = CINEJOY_REFERER,
                userAgent = CINEJOY_UA,
                videoWidth = video?.width ?: 0,
                videoHeight = video?.height ?: 0,
            )
        }
        return null
    }

    private suspend fun httpGetText(url: String): String? = attemptOrNull {
        val req = Request.Builder().url(url)
            .header("Referer", CINEJOY_REFERER)
            .header("Origin", CINEJOY_REFERER.trimEnd('/'))
            .header("User-Agent", CINEJOY_UA)
            .build()
        http.fetch(req).toString(Charsets.UTF_8)
    }

    private fun base64UrlDecode(raw: String): ByteArray {
        var padded = raw.trim()
        val rem = padded.length % 4
        if (rem > 0) padded += "=".repeat(4 - rem)
        return Base64.getUrlDecoder().decode(padded)
    }

    private companion object {
        const val CINEJOY_REFERER = "https://cinejoy.pk/"
        const val CINEJOY_API = "https://api.wing.st"
        const val CINEJOY_ENC = "https://enc-dec.app/api/enc-cinejoy"
        const val CINEJOY_DEC = "https://enc-dec.app/api/dec-cinejoy"
        const val CINEJOY_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        val CINEJOY_FALLBACK_SERVERS = listOf("Light", "Lisbon", "Nebula", "Sirius", "Polaris")
    }
}
