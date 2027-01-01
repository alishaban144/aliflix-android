package com.aliflix.tv.playback

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.os.SystemClock
import android.webkit.*
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.aliflix.app.player.PlaybackNavigationPolicy
import com.aliflix.app.player.browserCompatibleUserAgent
import com.aliflix.app.player.nativePlaybackOriginRules
import com.aliflix.app.player.nativePreparationScript
import com.aliflix.app.player.nativeStreamDiscoveryScript
import com.aliflix.tvlink.TvStream
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Collections

internal fun isAcceptableTvPlaylistUrl(url: String): Boolean =
    isVideoPlaylist(url) &&
        !PlaybackNavigationPolicy.isBlockedMoviepireResource(url) &&
        !PlaybackNavigationPolicy.isIgnoredNonFeatureMediaUrl(url)

/**
 * Compact (640x360), hidden, accessibility-silent preparation surface behind the opaque Compose UI.
 * Only Media3 presents video, and every candidate URL is pre-probed over HTTP
 * before being handed off so dead mirrors never stall ExoPlayer or leak provider UI.
 */
internal class TvWebResolver(private val activity: Activity) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var webViewWarmed = false
    private var prewarmed: SilentResolverWebView? = null
    private val discovery by lazy {
        "window.open = () => null;\n" + nativeStreamDiscoveryScript() + "\n" + nativePreparationScript()
    }

    fun prewarm() {
        main.post {
            if (prewarmed != null || activity.isFinishing || activity.isDestroyed) return@post
            val view = runCatching { SilentResolverWebView(activity) }.getOrNull() ?: return@post
            runCatching {
                view.apply {
                    isFocusable = false
                    isFocusableInTouchMode = false
                    isClickable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        loadsImagesAutomatically = false
                        blockNetworkImage = true
                        allowFileAccess = false
                        allowContentAccess = false
                    }
                    loadUrl("about:blank")
                }
                webViewWarmed = true
                prewarmed = view
            }.onFailure {
                runCatching { view.destroy() }
            }
        }
    }

    fun clearPrewarmed() {
        val action = {
            val view = prewarmed
            prewarmed = null
            if (view != null) {
                runCatching {
                    view.stopLoading()
                    view.onPause()
                    view.destroy()
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun resolve(
        batch: List<TvProviderCandidate>,
        timeoutMs: Long,
        validateStream: suspend (TvStream) -> Boolean = { true },
    ): Pair<String, TvStream>? = withContext(Dispatchers.Main.immediate) {
        val result = CompletableDeferred<Pair<String, TvStream>?>()
        val candidate = batch.first()
        val parent = candidate.parentUrl
        val top = parent ?: candidate.embedUrl
        val topHost = runCatching { URI(top).host }.getOrNull()?.takeIf { !it.isNullOrBlank() } ?: return@withContext null
        val hosterRedirectHosts = if (
            topHost.endsWith("aniworld.to", ignoreCase = true) ||
            topHost.endsWith("serienstream.to", ignoreCase = true) ||
            topHost.endsWith("s.to", ignoreCase = true)
        ) setOf(
            "voe.sx", "vidoza.net", "streamtape.com", "doodstream.com", "d000d.com",
            "filemoon.sx", "vidmoly.to", "vidmoly.me", "loadx.ws", "luluvdo.com", "mixdrop.ag",
        ) else emptySet()
        val allowed = setOf(topHost) + hosterRedirectHosts + batch.mapNotNull { runCatching { URI(it.embedUrl).host }.getOrNull() }
        val origins = nativePlaybackOriginRules(topHost) + allowed.map { "https://$it" }
        val cookies = runCatching { CookieManager.getInstance() }.getOrNull()
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return@withContext null
        val host = FrameLayout(activity).apply {
            alpha = 0f
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            isEnabled = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val view = prewarmed?.also { prewarmed = null }
            ?: runCatching { SilentResolverWebView(activity) }.getOrNull()
            ?: return@withContext null
        val coldGrace = if (!webViewWarmed) {
            webViewWarmed = true
            2_000L
        } else 0L
        val effectiveTimeoutMs = timeoutMs + coldGrace
        var rendererGone = false
        var documentScript = false
        val rejectedUrls = Collections.synchronizedSet(mutableSetOf<String>())
        val validatingUrls = Collections.synchronizedSet(mutableSetOf<String>())
        val probeJobs = mutableSetOf<Job>()
        val started = SystemClock.elapsedRealtime()
        var pendingFallback: Job? = null
        var domProbeJob: Job? = null
        val ua = browserCompatibleUserAgent(runCatching { view.settings.userAgentString.orEmpty() }.getOrDefault(""))

        fun accept(url: String, mime: String, referer: String, master: Boolean) {
            if (result.isCompleted || rendererGone || url.length > 16_384) return
            if (PlaybackNavigationPolicy.isBlockedMoviepireResource(url) ||
                PlaybackNavigationPolicy.isIgnoredNonFeatureMediaUrl(url)) return
            if (url in rejectedUrls || validatingUrls.size >= 4 || !validatingUrls.add(url)) return
            val streamPair = runCatching {
                val ref = URI(referer)
                val owner = batch.firstOrNull { runCatching { URI(it.embedUrl).host }.getOrNull() == ref.host } ?: candidate
                val source = if (topHost == "flixer.gd") "https://${ref.rawAuthority}/" else referer
                owner.label to TvStream(url, mime, source, ua, runCatching { cookies?.getCookie(url).orEmpty() }.getOrDefault(""))
            }.getOrNull() ?: run {
                validatingUrls.remove(url)
                return
            }
            val job = launch {
                val alive = attemptOrNull { withTimeoutOrNull(4_500L) { validateStream(streamPair.second) } == true } == true
                validatingUrls.remove(url)
                if (!alive) {
                    if (rejectedUrls.size < 64) rejectedUrls.add(url)
                    return@launch
                }
                if (result.isCompleted || rendererGone) return@launch
                if (master || mime == "video/mp4") {
                    result.complete(streamPair)
                } else if (pendingFallback == null) {
                    pendingFallback = launch {
                        delay(350L)
                        result.complete(streamPair)
                    }
                }
            }
            probeJobs.add(job)
            job.invokeOnCompletion { probeJobs.remove(job) }
        }

        try {
            view.apply {
                isFocusable = false
                isFocusableInTouchMode = false
                isClickable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun getAccessibilityNodeProvider(host: View) = null
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                        info.isVisibleToUser = false
                    }
                }
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    loadsImagesAutomatically = false
                    blockNetworkImage = true
                    allowFileAccess = false
                    allowContentAccess = false
                    useWideViewPort = false
                    loadWithOverviewMode = false
                    setSupportMultipleWindows(false)
                    javaScriptCanOpenWindowsAutomatically = false
                    userAgentString = ua
                }
                runCatching { setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) }
            }
            runCatching { cookies?.setAcceptThirdPartyCookies(view, true) }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
                runCatching { WebViewCompat.setAudioMuted(view, true) }
            }
            fun report(stream: JSONObject, originHost: String?) {
                val url = stream.optString("url")
                val ref = stream.optString("referer")
                if (url.isBlank() || ref.isBlank()) return
                val source = runCatching { URI(ref) }.getOrNull() ?: return
                if (source.scheme != "https" || source.host != originHost ||
                    PlaybackNavigationPolicy.isBlockedAdResource(url) ||
                    PlaybackNavigationPolicy.isIgnoredNonFeatureMediaUrl(url)) return
                val mime = stream.optString("mimeType")
                if (mime == "video/mp4" || mime == "application/x-mpegURL") {
                    accept(url, mime, ref, stream.optString("manifestKind") == "master")
                }
            }
            val bridge = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) && runCatching {
                WebViewCompat.addWebMessageListener(view, "AliflixPlaybackProgress", origins) { _, message, origin, _, _ ->
                    if (!result.isCompleted && origin.scheme == "https") runCatching {
                        val raw = message.data?.takeIf { it.length <= 32_768 } ?: return@runCatching
                        val stream = JSONObject(raw).optJSONObject("nativeStream") ?: return@runCatching
                        report(stream, origin.host)
                    }
                }
            }.isSuccess
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                documentScript = runCatching {
                    WebViewCompat.addDocumentStartJavaScript(view, discovery, origins)
                }.isSuccess
            }
            view.webViewClient = ResolverClient(
                allowed = allowed,
                fallbackRef = candidate.embedUrl,
                finished = { result.isCompleted },
                onPlaylist = { url, ref, master -> accept(url, "application/x-mpegURL", ref, master) },
                onDocument = { url ->
                    if (!documentScript && !result.isCompleted && !rendererGone &&
                        PlaybackNavigationPolicy.isAllowedTopLevel(url, allowed)) {
                        runCatching {
                            view.evaluateJavascript("if (!window.__aliflixStreamDiscovery) {\n$discovery\n}", null)
                        }
                    }
                },
                onFailure = { gone ->
                    if (gone) rendererGone = true
                    result.complete(null)
                },
            )
            // Keep a standard 16:9 viewport so responsive embed overlays stay visible to JS clickers
            // while remaining hidden behind the opaque Compose UI (alpha = 0f).
            root.addView(host, 0, ViewGroup.LayoutParams(640, 360))
            host.addView(view, FrameLayout.LayoutParams(640, 360))
            if (parent == null || (batch.size == 1 && PlaybackNavigationPolicy.shouldLoadEmbedDirectly(candidate.embedUrl))) {
                val loadUrl = com.aliflix.app.player.normalizeNativeEmbedUrl(if (parent == null) top else candidate.embedUrl)
                view.loadUrl(loadUrl, mapOf("Referer" to candidate.referer))
                if (!bridge || !documentScript || topHost == "flixer.gd") domProbeJob = launch {
                    while (isActive && !result.isCompleted && !rendererGone) {
                        delay(300L)
                        if (result.isCompleted || rendererGone) break
                        val page = view.url ?: continue
                        if (!PlaybackNavigationPolicy.isAllowedTopLevel(page, allowed)) continue
                        runCatching {
                            view.evaluateJavascript(
                                "window.__aliflixNativeStream && window.__aliflixNativeStream(document.querySelector('video'))"
                            ) { value ->
                                if (!result.isCompleted && !rendererGone && value?.startsWith("{") == true &&
                                    value.length <= 32_768) runCatching { report(JSONObject(value), URI(page).host) }
                            }
                        }
                    }
                }
            } else {
                val frames = batch.joinToString("") {
                    val normalizedEmbed = com.aliflix.app.player.normalizeNativeEmbedUrl(it.embedUrl)
                    "<iframe src='${TextUtils.htmlEncode(normalizedEmbed)}' allow='autoplay; fullscreen' " +
                        "style='border:0;width:100vw;height:${100 / batch.size}vh'></iframe>"
                }
                view.loadDataWithBaseURL(parent, "<html><meta name='viewport' content='width=device-width,initial-scale=1'>" +
                    "<body style='margin:0;background:black'>$frames</body></html>", "text/html", "UTF-8", null)
            }
            val resolved = withTimeoutOrNull(effectiveTimeoutMs) { result.await() }
            if (resolved == null && !rendererGone && validatingUrls.isNotEmpty()) {
                // A late playlist may already be validating when the page times out.
                withTimeoutOrNull(1_200L) { result.await() }
            } else resolved
        } finally {
            result.cancel()
            pendingFallback?.cancel()
            domProbeJob?.cancel()
            probeJobs.toList().forEach(Job::cancel)
            if (!rendererGone) runCatching {
                view.stopLoading()
                view.onPause()
            }
            runCatching { host.removeView(view) }
            runCatching { root.removeView(host) }
            if (!rendererGone) runCatching { view.destroy() }
            if (rendererGone) android.util.Log.w("AliflixTvResolve", "Renderer lost after ${SystemClock.elapsedRealtime() - started}ms")
        }
    }

    private class SilentResolverWebView(context: Context) : WebView(context) {
        override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider? = null
        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isVisibleToUser = false
            info.text = null
            info.contentDescription = null
        }
        override fun isImportantForAccessibility(): Boolean = false
    }

    private class ResolverClient(
        private val allowed: Set<String>,
        private val fallbackRef: String,
        private val finished: () -> Boolean,
        private val onPlaylist: (String, String, Boolean) -> Unit,
        private val onDocument: (String) -> Unit,
        private val onFailure: (rendererGone: Boolean) -> Unit,
    ) : WebViewClient() {
        private val main = Handler(Looper.getMainLooper())

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            if (request.isForMainFrame) !PlaybackNavigationPolicy.isAllowedTopLevel(request.url.toString(), allowed)
            else PlaybackNavigationPolicy.isBlockedMoviepireSubframeNavigation(request.url.toString())

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url.toString()
            val headers = request.requestHeaders.orEmpty()
            if (finished() || PlaybackNavigationPolicy.isNonEssentialNativePreparationRequest(url, headers)) {
                return emptyResponse()
            }
            if (request.method == "GET" && isAcceptableTvPlaylistUrl(url)) {
                val ref = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
                    ?.takeIf { it.startsWith("https://") } ?: fallbackRef
                val master = url.contains("master", true) || url.contains("playlist", true)
                main.post { onPlaylist(url, ref, master) }
                // Do not return emptyResponse() prematurely so invalid/403 URLs fail validation cleanly
                // and multi-server players (e.g. Flixer) continue automatically to their next server.
            }
            return null
        }

        private fun emptyResponse() = WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) = onDocument(url)
        override fun onPageFinished(view: WebView, url: String) = onDocument(url)

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) onFailure(false)
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) {
            if (request.isForMainFrame && error.statusCode >= 400) onFailure(false)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onFailure(true)
            (view.parent as? ViewGroup)?.removeView(view)
            runCatching { view.destroy() }
            return true
        }
    }
}
