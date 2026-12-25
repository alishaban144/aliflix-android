package com.aliflix.tv.playback

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.aliflix.app.player.CineJoyHlsProbe
import com.aliflix.tv.TvDeviceProfile
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvMediaType
import com.aliflix.tvlink.TvPlayback
import com.aliflix.tvlink.TvStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit

data class TvProviderCandidate(val label: String, val embedUrl: String, val referer: String)

/**
 * Standalone TV multi-provider fast stream resolver.
 * 1. Launches a zero-WebView pure-HTTP CineJoy fast lane first (instant on slow/low-RAM TVs
 *    and immune to legacy API 30 Chromium WebView incompatibilities).
 * 2. Falls back to staggered WebView .m3u8 sniffing (1 concurrent WebView on constrained TVs,
 *    2 on fast boxes) across ArrowTV, Flixer, Atlantic, and Movy.
 */
class TvStreamResolver(private val context: Context) {
    private val profile by lazy { TvDeviceProfile.get(context) }
    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Volatile private var cachedCineJoyServers: Pair<Long, List<String>>? = null

    fun candidatesFor(media: TvMedia, season: Int, episode: Int): List<TvProviderCandidate> {
        val id = media.id
        return if (media.type == TvMediaType.MOVIE) {
            listOf(
                TvProviderCandidate("ArrowTV · VidCine", "https://player.vidcine.net/embed/movie/$id", "https://arrowtv.net/"),
                TvProviderCandidate("ArrowTV · Cinezo", "https://player.cinezo.live/embed/movie/$id", "https://arrowtv.net/"),
                TvProviderCandidate("Flixer", "https://flixer.gd/watch/movie/$id", "https://flixer.gd/"),
                TvProviderCandidate("Atlantic", "https://atlantic.bz/embed/movie/$id", "https://atlantic.bz/"),
                TvProviderCandidate("Movy", "https://www.movy.sx/movie/$id?play=true", "https://www.movy.sx/"),
            )
        } else {
            val s = season.coerceAtLeast(1)
            val e = episode.coerceAtLeast(1)
            listOf(
                TvProviderCandidate("ArrowTV · VidCine", "https://player.vidcine.net/embed/tv/$id/$s/$e", "https://arrowtv.net/"),
                TvProviderCandidate("ArrowTV · Cinezo", "https://player.cinezo.live/embed/tv/$id/$s/$e", "https://arrowtv.net/"),
                TvProviderCandidate("Flixer", "https://flixer.gd/watch/tv/$id/$s/$e", "https://flixer.gd/"),
                TvProviderCandidate("Atlantic", "https://atlantic.bz/embed/tv/$id/$s/$e", "https://atlantic.bz/"),
            )
        }
    }

    suspend fun resolve(
        media: TvMedia,
        season: Int,
        episode: Int,
        episodeTitle: String = "",
        positionMs: Long = 0L,
        preferredProvider: String? = null,
        lowQuality: Boolean = false,
        onStatus: (String) -> Unit = {},
    ): Pair<String, TvPlayback>? {
        val orderedWeb = candidatesFor(media, season, episode).sortedBy {
            if (!preferredProvider.isNullOrBlank() && it.label.contains(preferredProvider, true)) 0 else 1
        }
        val title = if (media.type == TvMediaType.TV) {
            listOfNotNull(media.title, episodeTitle.ifBlank { "S$season E$episode" }).joinToString(" · ")
        } else media.title

        val winner = coroutineScope {
            val result = CompletableDeferred<Pair<String, TvStream>?>()
            val webGate = Semaphore(profile.webViewConcurrency)

            // Lane 0: zero-WebView pure-HTTP CineJoy fast lane (runs immediately).
            val cineJoyJob = async(Dispatchers.IO) {
                onStatus("CineJoy")
                val found = resolveCineJoyHttp(media, season, episode, lowQuality)
                if (found != null) result.complete(found)
            }

            // Lanes 1..N: staggered WebView sniffing (longer head start on constrained TVs to avoid WebView RAM pressure).
            val headStartMs = if (profile.isConstrainedTv) 2_800L else 1_500L
            val webJobs = orderedWeb.mapIndexed { index, candidate ->
                async {
                    delay(headStartMs + (index * 1_100L).coerceAtMost(2_200L))
                    if (result.isCompleted) return@async
                    webGate.withPermit {
                        if (result.isCompleted) return@withPermit
                        onStatus(candidate.label)
                        val stream = sniffViaHeadlessWebView(candidate, timeoutMs = 10_000L)
                        if (stream != null) result.complete(candidate.label to stream)
                    }
                }
            }

            val monitor = async {
                cineJoyJob.join()
                webJobs.forEach { it.join() }
                if (!result.isCompleted) result.complete(null)
            }
            try {
                result.await()
            } finally {
                monitor.cancel()
                cineJoyJob.cancel()
                webJobs.forEach { it.cancel() }
            }
        }

        return winner?.let { (label, stream) ->
            label to TvPlayback(
                stream = stream,
                title = title.take(512),
                positionMs = positionMs.coerceAtLeast(0L),
                lowQuality = lowQuality,
                tmdbId = media.id,
                mediaType = media.type.route,
                season = if (media.type == TvMediaType.TV) season else 0,
                episode = if (media.type == TvMediaType.TV) episode else 0,
                originalLanguage = media.originalLanguage,
            )
        }
    }

    private suspend fun resolveCineJoyHttp(
        media: TvMedia,
        season: Int,
        episode: Int,
        lowQuality: Boolean,
    ): Pair<String, TvStream>? = withContext(Dispatchers.IO) {
        val servers = fetchCineJoyServers()
        val ordered = servers.sortedBy { if (it == "Lisbon" || it == "Light") 0 else 1 }.take(4)
        coroutineScope {
            val found = CompletableDeferred<Pair<String, TvStream>?>()
            val jobs = ordered.map { server ->
                async {
                    if (found.isCompleted) return@async
                    val stream = runCatching {
                        resolveCineJoyServer(media, season, episode, server, lowQuality)
                    }.getOrNull()
                    if (stream != null) found.complete("CineJoy / $server" to stream)
                }
            }
            val done = async {
                jobs.forEach { it.join() }
                if (!found.isCompleted) found.complete(null)
            }
            try {
                withTimeoutOrNull(8_000L) { found.await() }
            } finally {
                done.cancel()
                jobs.forEach { it.cancel() }
            }
        }
    }

    private fun fetchCineJoyServers(): List<String> {
        cachedCineJoyServers?.takeIf { System.nanoTime() - it.first < 300_000_000_000L }?.let { return it.second }
        val live = runCatching {
            val req = Request.Builder().url("$CINEJOY_API/servers")
                .header("Referer", CINEJOY_REFERER)
                .header("Origin", CINEJOY_REFERER.trimEnd('/'))
                .header("User-Agent", CINEJOY_UA)
                .build()
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use emptyList()
                val arr = JSONObject(res.body?.string().orEmpty()).optJSONArray("servers") ?: return@use emptyList()
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
                }.distinct()
            }
        }.getOrDefault(emptyList())
        if (live.isNotEmpty()) cachedCineJoyServers = System.nanoTime() to live
        return live.ifEmpty { CINEJOY_FALLBACK_SERVERS }
    }

    private fun resolveCineJoyServer(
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
            .post(rawBytes.toRequestBody("application/octet-stream".toMediaType()))
            .header("Referer", CINEJOY_REFERER)
            .header("Origin", CINEJOY_REFERER.trimEnd('/'))
            .header("User-Agent", CINEJOY_UA)
            .build()
        val encrypted = http.newCall(gReq).execute().use { res ->
            if (!res.isSuccessful) return null
            res.body?.bytes() ?: return null
        }

        val decBody = JSONObject().put("text", Base64.getUrlEncoder().withoutPadding().encodeToString(encrypted))
            .put("state", stateObj).toString()
        val decReq = Request.Builder().url(CINEJOY_DEC)
            .post(decBody.toRequestBody("application/json".toMediaType()))
            .header("Referer", CINEJOY_REFERER)
            .header("Origin", CINEJOY_REFERER.trimEnd('/'))
            .header("User-Agent", CINEJOY_UA)
            .build()
        val decJson = http.newCall(decReq).execute().use { res ->
            if (!res.isSuccessful) return null
            JSONObject(res.body?.string().orEmpty())
        }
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

    private fun httpGetText(url: String): String? = runCatching {
        val req = Request.Builder().url(url)
            .header("Referer", CINEJOY_REFERER)
            .header("Origin", CINEJOY_REFERER.trimEnd('/'))
            .header("User-Agent", CINEJOY_UA)
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) null else res.body?.string()
        }
    }.getOrNull()

    private fun base64UrlDecode(raw: String): ByteArray {
        var padded = raw.trim()
        val rem = padded.length % 4
        if (rem > 0) padded += "=".repeat(4 - rem)
        return Base64.getUrlDecoder().decode(padded)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffViaHeadlessWebView(
        candidate: TvProviderCandidate,
        timeoutMs: Long,
    ): TvStream? {
        val found = CompletableDeferred<TvStream?>()
        var webView: WebView? = null
        withContext(Dispatchers.Main) {
            runCatching {
                val view = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.loadsImagesAutomatically = false
                    settings.blockNetworkImage = true
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    settings.setSupportMultipleWindows(false)
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.userAgentString =
                        "Mozilla/5.0 (Linux; Android 13; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val req = request ?: return null
                            val url = req.url.toString()
                            if (isAdHost(url)) {
                                return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                            }
                            if (isHlsUrl(url) && !found.isCompleted) {
                                val rawRef = req.requestHeaders?.entries
                                    ?.firstOrNull { it.key.equals("Referer", true) }?.value
                                    ?: candidate.referer
                                val ref = if (candidate.referer.contains("flixer.gd")) "https://flixer.gd/" else rawRef
                                val ua = view?.settings?.userAgentString.orEmpty()
                                val cookie = runCatching { CookieManager.getInstance().getCookie(url).orEmpty() }.getOrDefault("")
                                found.complete(
                                    TvStream(
                                        url = url,
                                        mime = "application/x-mpegURL",
                                        referer = ref,
                                        userAgent = ua,
                                        cookie = cookie,
                                    ),
                                )
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            view?.evaluateJavascript(
                                "document.querySelectorAll('video').forEach(v=>{v.muted=true;v.play?.().catch(()=>{});});" +
                                    "document.querySelector('.vjs-big-play-button,.jw-icon-display,.plyr__control--overlaid,#play,.play-btn')?.click?.();",
                                null,
                            )
                        }
                    }
                    loadUrl(candidate.embedUrl, mapOf("Referer" to candidate.referer))
                }
                webView = view
            }.onFailure {
                found.complete(null)
            }
        }
        return try {
            withTimeoutOrNull(timeoutMs) { found.await() }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                runCatching {
                    webView?.stopLoading()
                    webView?.loadUrl("about:blank")
                    webView?.destroy()
                }
            }
        }
    }

    private fun isHlsUrl(raw: String): Boolean {
        val lower = raw.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return false
        val path = lower.substringBefore('?').substringBefore('#')
        if (listOf(".ts", ".m4s", ".mp4", ".js", ".css", ".vtt", ".srt", ".ass", ".png", ".jpg", ".webp").any { path.endsWith(it) }) return false
        if (listOf("/sub/", "/subs/", "/subtitle", "/captions", "audio_only", "audio-only", "video_only", "iframe").any { it in lower }) return false
        return path.endsWith(".m3u8") ||
            path.endsWith("/master") ||
            lower.contains(".m3u8?") ||
            lower.contains("format=m3u8")
    }

    private fun isAdHost(raw: String): Boolean {
        val host = runCatching { URI(raw).host?.lowercase().orEmpty() }.getOrDefault("")
        return host.contains("doubleclick") || host.contains("googlesyndication") ||
            host.contains("popads") || host.contains("popcash") || host.contains("propellerads") ||
            host.contains("adsterra") || host.contains("exoclick") || host.contains("yandex")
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
