package com.aliflix.tv.playback

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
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
import java.io.ByteArrayInputStream
import java.net.URI

data class TvProviderCandidate(val label: String, val embedUrl: String, val referer: String)

/**
 * Standalone TV multi-provider fast stream resolver.
 * Uses staggered 2-lane hedged headless WebView .m3u8 sniffing across Atlantic,
 * Flixer, ArrowTV, and Movy so TV plays independently with zero phone involvement.
 */
class TvStreamResolver(private val context: Context) {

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
        val ordered = candidatesFor(media, season, episode).sortedBy {
            if (preferredProvider != null && it.label.equals(preferredProvider, true)) 0 else 1
        }
        val title = if (media.type == TvMediaType.TV) {
            listOfNotNull(media.title, episodeTitle.ifBlank { "S$season E$episode" }).joinToString(" · ")
        } else media.title

        val winner = coroutineScope {
            val gate = Semaphore(2)
            val result = CompletableDeferred<Pair<TvProviderCandidate, TvStream>?>()
            val jobs = ordered.mapIndexed { index, candidate ->
                async {
                    if (index > 0) delay((index * 1_200L).coerceAtMost(2_400L))
                    if (result.isCompleted) return@async
                    gate.withPermit {
                        if (result.isCompleted) return@withPermit
                        onStatus(candidate.label)
                        val stream = sniffViaHeadlessWebView(candidate, timeoutMs = 10_000L)
                        if (stream != null) {
                            result.complete(candidate to stream)
                        }
                    }
                }
            }
            val monitor = async {
                jobs.forEach { it.join() }
                if (!result.isCompleted) result.complete(null)
            }
            try {
                result.await()
            } finally {
                monitor.cancel()
                jobs.forEach { it.cancel() }
            }
        }
        return winner?.let { (candidate, stream) ->
            candidate.label to TvPlayback(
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
                                val ref = req.requestHeaders?.entries
                                    ?.firstOrNull { it.key.equals("Referer", true) }?.value
                                    ?: candidate.referer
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
        if (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".mp4") || path.endsWith(".js") || path.endsWith(".css")) return false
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
}
