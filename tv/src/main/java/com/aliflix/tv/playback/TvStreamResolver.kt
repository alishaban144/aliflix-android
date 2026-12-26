package com.aliflix.tv.playback

import android.app.Activity
import com.aliflix.app.player.CineJoyHlsProbe
import com.aliflix.tv.TvDeviceProfile
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvMediaType
import com.aliflix.tvlink.TvStream
import com.aliflix.app.player.EmbedFamily
import com.aliflix.app.player.nativeEmbedRoutes
import com.aliflix.tv.data.fetch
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
    return listOf(
        arrowRoutes.first { it.label.endsWith("VidCine") },
        TvProviderCandidate("Flixer", "https://flixer.gd/watch/$route", "https://flixer.gd/"),
        moviepire.first(),
        TvProviderCandidate("Atlantic", "https://atlantic.bz/embed/$route", "https://atlantic.bz/"),
        arrowRoutes.first(),
        sevenRoutes.first(),
        TvProviderCandidate("Movy", "https://www.movy.sx/$route?play=true", "https://www.movy.sx/"),
    ).plus(arrowRoutes).plus(moviepire).plus(sevenRoutes).distinctBy { it.embedUrl }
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

class TvStreamResolver(private val context: Activity) {
    private val web = TvWebResolver(context)
    private val profile by lazy { TvDeviceProfile.get(context) }
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    private val webGate by lazy { Semaphore(profile.webViewConcurrency) }
    private val failures = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var lastSuccess = ""
    @Volatile private var cachedCineJoyServers: Pair<Long, List<String>>? = null

    fun record(label: String, success: Boolean) {
        if (success) {
            failures.remove(label)
            lastSuccess = label
        } else failures[label] = System.nanoTime()
    }

    private fun rank(label: String, preferred: String?): Int = when {
        failures[label]?.let { System.nanoTime() - it < 120_000_000_000L } == true -> 3
        lastSuccess == label -> 0
        !preferred.isNullOrBlank() && label.startsWith(preferred, true) -> 1
        else -> 2
    }

    // Keep a small queue of backups until Media3 actually renders video.
    fun candidates(
        media: TvMedia, season: Int, episode: Int, preferredProvider: String?, lowQuality: Boolean,
        excluded: Set<String>,
    ): Flow<Pair<String, TvStream>> = channelFlow {
        launch(Dispatchers.IO) {
            // Do not put a server-list round trip in front of the first playable request.
            val capacity = if (profile.isConstrainedTv) 2 else 3
            val gate = Semaphore(capacity)
            val requested = mutableSetOf<String>()
            fun orderedServers(names: List<String>) = names.distinct()
                .filterNot { "CineJoy / $it" in excluded }
                .sortedBy { if (it == "Lisbon" || it == "Light") 0 else 1 }
                .sortedBy { rank("CineJoy / $it", preferredProvider) }
            fun enqueue(servers: List<String>) {
                for (server in servers) {
                    if (!requested.add(server)) continue
                    val label = "CineJoy / $server"
                    launch {
                        gate.withPermit {
                            val stream = attemptOrNull {
                                withTimeoutOrNull(10_000L) { resolveCineJoyServer(media, season, episode, server, lowQuality) }
                            }
                            if (stream == null) record(label, false) else send(label to stream)
                        }
                    }
                }
            }
            val known = cachedCineJoyServers?.second.orEmpty() + CINEJOY_FALLBACK_SERVERS
            enqueue(orderedServers(known).take(capacity))
            val live = withTimeoutOrNull(1_800) { fetchCineJoyServers() }.orEmpty()
            enqueue(orderedServers(live + known))
        }
        val ordered = tvRoutes(media, season, episode).filterNot { it.label in excluded }
            .sortedBy { rank(it.label, preferredProvider) }
        // Related mirrors use the same parent document, with a maximum of two frames per TV WebView.
        val queue = ordered.toMutableList()
        var index = 0
        while (queue.isNotEmpty()) {
            val first = queue.removeAt(0)
            val pair = first.parentUrl?.let { parent -> queue.firstOrNull { it.parentUrl == parent } }
            if (pair != null) queue.remove(pair)
            val batch = listOfNotNull(first, pair)
            val slot = index++
            launch {
                delay(if (slot == 0) 300L else 650L)
                webGate.withPermit {
                    val stream = attemptOrNull { web.resolve(batch, if (slot < 3) 5_000L else 3_800L) }
                    if (stream == null) batch.forEach { record(it.label, false) }
                    else send(stream)
                }
            }
        }
    }.buffer(1)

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
