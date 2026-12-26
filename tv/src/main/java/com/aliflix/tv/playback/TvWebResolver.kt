package com.aliflix.tv.playback

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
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

/** An attached, inaccessible preparation surface. Only Media3 presents video. */
internal class TvWebResolver(private val activity: Activity) {
    private val main = Handler(Looper.getMainLooper())
    private val discovery by lazy {
        nativeStreamDiscoveryScript() + "\n" + nativePreparationScript()
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun resolve(batch: List<TvProviderCandidate>, timeoutMs: Long): Pair<String, TvStream>? =
        withContext(Dispatchers.Main.immediate) {
            val result = CompletableDeferred<Pair<String, TvStream>?>()
            val candidate = batch.first()
            val parent = candidate.parentUrl
            val top = parent ?: candidate.embedUrl
            val topHost = URI(top).host
            val allowed = setOf(topHost) + batch.map { URI(it.embedUrl).host }
            val origins = nativePlaybackOriginRules(topHost) + allowed.map { "https://$it" }
            val cookies = CookieManager.getInstance()
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val host = FrameLayout(activity).apply {
                alpha = 0f
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            val view = WebView(activity)
            var rendererGone = false
            var documentScript = false
            var pending: Job? = null
            var probe: Job? = null
            val ua = browserCompatibleUserAgent(view.settings.userAgentString.orEmpty())

            fun accept(url: String, mime: String, referer: String, master: Boolean) {
                if (result.isCompleted || rendererGone || url.length > 16_384) return
                val stream = runCatching {
                    val ref = URI(referer)
                    val owner = batch.firstOrNull { URI(it.embedUrl).host == ref.host } ?: candidate
                    val source = if (topHost == "flixer.gd") "https://${ref.rawAuthority}/" else referer
                    owner.label to TvStream(url, mime, source, ua, cookies.getCookie(url).orEmpty())
                }.getOrNull() ?: return
                if (master || mime == "video/mp4") result.complete(stream)
                else if (pending == null) pending = launch {
                    delay(350)
                    result.complete(stream)
                }
            }

            try {
                view.isFocusable = false
                view.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    loadsImagesAutomatically = false
                    blockNetworkImage = true
                    allowFileAccess = false
                    allowContentAccess = false
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    setSupportMultipleWindows(false)
                    javaScriptCanOpenWindowsAutomatically = false
                    userAgentString = ua
                }
                cookies.setAcceptThirdPartyCookies(view, true)
                // Some system WebViews advertise an optional API but reject its installation.
                // Keep the request interceptor and the page-level probe usable on those versions.
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
                    runCatching { WebViewCompat.setAudioMuted(view, true) }
                }
                fun report(stream: JSONObject, originHost: String?) {
                    val url = stream.getString("url")
                    val ref = stream.getString("referer")
                    val source = URI(ref)
                    if (source.scheme != "https" || source.host != originHost ||
                        PlaybackNavigationPolicy.isBlockedAdResource(url)) return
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
                        main.post { result.complete(null) }
                    },
                )
                root.addView(host, 0, ViewGroup.LayoutParams(-1, -1))
                host.addView(view, FrameLayout.LayoutParams(-1, -1))
                if (parent == null) {
                    view.loadUrl(top, mapOf("Referer" to candidate.referer))
                    if (!bridge || !documentScript) probe = launch {
                        while (isActive && !result.isCompleted && !rendererGone) {
                            delay(300)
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
                        "<iframe src='${TextUtils.htmlEncode(it.embedUrl)}' allow='autoplay; fullscreen' " +
                            "style='border:0;width:100vw;height:${100 / batch.size}vh'></iframe>"
                    }
                    view.loadDataWithBaseURL(parent, "<html><meta name='viewport' content='width=device-width,initial-scale=1'>" +
                        "<body style='margin:0;background:black'>$frames</body></html>", "text/html", "UTF-8", null)
                }
                withTimeoutOrNull(timeoutMs) { result.await() }
            } finally {
                result.cancel()
                pending?.cancel()
                probe?.cancel()
                if (!rendererGone) runCatching { view.stopLoading() }
                host.removeView(view)
                root.removeView(host)
                main.post { if (!rendererGone) runCatching { view.destroy() } }
            }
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
            // Chromium calls this on its IO thread. Only immutable request data crosses to main.
            val url = request.url.toString()
            val headers = request.requestHeaders.orEmpty()
            if (finished() || PlaybackNavigationPolicy.isNonEssentialNativePreparationRequest(url, headers)) {
                return emptyResponse()
            }
            if (request.method == "GET" && isVideoPlaylist(url)) {
                val ref = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
                    ?.takeIf { it.startsWith("https://") } ?: fallbackRef
                val master = url.contains("master", true) || url.contains("playlist", true)
                main.post { onPlaylist(url, ref, master) }
                if (master) return emptyResponse()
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
