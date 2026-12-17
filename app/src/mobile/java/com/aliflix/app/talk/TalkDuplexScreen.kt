package com.aliflix.app.talk

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.draw.alpha
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aliflix.app.BuildConfig
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val DUPLEX_ORIGIN = "https://aliflix-duplex.invalid"
private const val DUPLEX_PAGE = "$DUPLEX_ORIGIN/"

private enum class DuplexState { Ready, Connecting, Connected, Permission, Audio, Network, Service, Ended }

/** WebRTC owns audio only. Both surfaces keep their existing orb and controls. */
internal class DuplexAudio(
    val phase: String,
    val muted: Boolean,
    val ready: Boolean,
    val toggleMute: () -> Unit,
    val retry: () -> Unit,
    val switchToLive: () -> Unit,
) {
    fun presentation(live: TalkVoiceState) = TalkVoiceState(
        phase = phase, muted = muted, microphoneReady = ready, voice = live.voice,
        conversationId = live.conversationId,
    )
}

@Composable
internal fun rememberDuplexAudio(
    answer: suspend (offer: String, previous: String?, rotate: Boolean) -> DuplexAnswerResult,
    onLiveMode: () -> Unit,
): DuplexAudio {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val page = remember(context) { context.assets.open("talk-duplex.html").bufferedReader().use { it.readText() } }
    var status by remember { mutableStateOf(DuplexState.Ready) }
    var connection by remember { mutableStateOf<DuplexConnection?>(null) }
    var connectingJob by remember { mutableStateOf<Job?>(null) }
    var muted by remember { mutableStateOf(false) }
    var modelSpeaking by remember { mutableStateOf(false) }
    var switchingToLive by remember { mutableStateOf(false) }
    var duplexSessionId by remember { mutableStateOf<String?>(null) }
    var retryRotate by remember { mutableStateOf(false) }
    var started by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    var autoStarted by remember { mutableStateOf(false) }
    var recoveryAttempts by remember { mutableStateOf(0) }

    fun end(next: DuplexState) {
        connectingJob?.cancel()
        connectingJob = null
        connection?.stop()
        connection = null
        modelSpeaking = false
        status = next
    }

    fun start() {
        if (switchingToLive || connection != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val previousSession = duplexSessionId
        val rotate = retryRotate && !previousSession.isNullOrBlank()
        retryRotate = false
        modelSpeaking = false
        status = DuplexState.Connecting
        val view = WebView(context)
        val active = DuplexConnection(view)
        connection = active
        active.start(page, object : DuplexBridge(view) {
            override val mutedAtStart = muted
            override fun onOffer(sdp: String) {
                if (connection !== active || connectingJob != null || sdp.length !in 64..16_384) return
                connectingJob = scope.launch {
                    try {
                        val result = answer(sdp, previousSession, rotate)
                        duplexSessionId = result.session ?: duplexSessionId
                        if (connection === active) view.evaluateJavascript("accept(${JSONObject.quote(result.answer)})", null)
                    } catch (cancelled: CancellationException) {
                        if (connection === active) end(DuplexState.Service)
                        throw cancelled
                    } catch (_: Exception) {
                        if (connection === active) {
                            duplexSessionId = null
                            end(DuplexState.Service)
                        }
                    }
                }
            }

            override fun onStatus(value: String) {
                if (connection !== active) return
                when (value) {
                    "connected" -> {
                        retryRotate = false
                        view.evaluateJavascript("mute($muted)", null)
                        status = DuplexState.Connected
                    }
                    "permission" -> end(DuplexState.Permission)
                    "audio" -> end(DuplexState.Audio)
                    "network" -> {
                        retryRotate = true
                        end(DuplexState.Network)
                    }
                    "ended" -> {
                        retryRotate = false
                        end(DuplexState.Ended)
                    }
                    "service" -> {
                        retryRotate = true
                        end(DuplexState.Service)
                    }
                }
            }

            override fun onSpeaking(speaking: Boolean) {
                if (connection !== active) return
                modelSpeaking = speaking
            }
        })
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start() else status = DuplexState.Permission
    }

    fun startWithPermission() {
        if (switchingToLive) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun switchToLive() {
        if (switchingToLive) return
        switchingToLive = true
        end(DuplexState.Ready)
        scope.launch {
            delay(160)
            TalkAudioLease.awaitOwnRelease(context, timeoutMs = 1_800L)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) onLiveMode() else switchingToLive = false
        }
    }

    LaunchedEffect(started) {
        if (started && !autoStarted) {
            autoStarted = true
            TalkAudioLease.awaitOwnRelease(context)
            startWithPermission()
        }
    }

    DisposableEffect(lifecycle) {
        val auth = FirebaseAuth.getInstance()
        var owner = auth.currentUser?.uid
        val ownerObserver = FirebaseAuth.AuthStateListener {
            val next = it.currentUser?.uid
            if (owner != next) { owner = next; end(DuplexState.Ready) }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> started = true
                Lifecycle.Event.ON_STOP -> {
                    started = false
                    switchingToLive = false
                    retryRotate = false
                    end(DuplexState.Ready)
                }
                else -> Unit
            }
        }
        auth.addAuthStateListener(ownerObserver)
        lifecycle.addObserver(observer)
        onDispose {
            auth.removeAuthStateListener(ownerObserver)
            lifecycle.removeObserver(observer)
            end(DuplexState.Ready)
        }
    }

    LaunchedEffect(status) {
        when (status) {
            DuplexState.Connecting -> { delay(25_000); retryRotate = true; end(DuplexState.Network) }
            DuplexState.Connected -> { delay(20 * 60_000L); end(DuplexState.Ended) }
            else -> Unit
        }
    }

    LaunchedEffect(status, started) {
        if (started && retryRotate && !switchingToLive && recoveryAttempts < 2 &&
            (status == DuplexState.Network || status == DuplexState.Service)) {
            recoveryAttempts++
            delay(300L * recoveryAttempts)
            TalkAudioLease.awaitOwnRelease(context)
            startWithPermission()
        }
    }

    connection?.let { active ->
        androidx.compose.runtime.key(active) {
            // The player root supplies exact full-screen constraints. Keep the
            // transport view out of the picture and outside the touch targets.
            AndroidView(factory = { active.view }, modifier = Modifier.requiredSize(1.dp).alpha(0f))
        }
    }
    val ready = status == DuplexState.Connected
    val phase = when {
        switchingToLive || status == DuplexState.Connecting -> "Connecting"
        status == DuplexState.Ready && !autoStarted -> "Connecting"
        !ready -> "Reconnect"
        modelSpeaking -> "Speaking"
        muted -> "Muted"
        else -> "Listening"
    }
    return DuplexAudio(phase, muted, ready, toggleMute = {
        muted = !muted
        connection?.view?.evaluateJavascript("mute($muted)", null)
    }, retry = {
        recoveryAttempts = 0
        startWithPermission()
    }, switchToLive = ::switchToLive)
}

private abstract class DuplexBridge(private val view: WebView) {
    abstract val mutedAtStart: Boolean
    @JavascriptInterface fun initiallyMuted() = mutedAtStart
    abstract fun onOffer(sdp: String)
    abstract fun onStatus(value: String)
    abstract fun onSpeaking(speaking: Boolean)

    @JavascriptInterface fun offer(value: String) { view.post { onOffer(value) } }
    @JavascriptInterface fun status(value: String) { view.post { onStatus(value) } }
    @JavascriptInterface fun speaking(speaking: Boolean) { view.post { onSpeaking(speaking) } }
}

private class DuplexConnection(val view: WebView) {
    private var stopped = false

    @SuppressLint("SetJavaScriptEnabled")
    fun start(page: String, bridge: DuplexBridge) {
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        view.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        view.importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.isFocusable = false
        view.settings.apply {
            javaScriptEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                if (request.isForMainFrame && request.url.toString() == DUPLEX_PAGE) {
                    return WebResourceResponse("text/html", "utf-8", page.byteInputStream())
                }
                return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), null)
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (!stopped && request.origin.toString().trimEnd('/') == DUPLEX_ORIGIN &&
                    request.resources.contentEquals(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) &&
                    ContextCompat.checkSelfPermission(view.context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                ) request.grant(request.resources) else request.deny()
            }
        }
        view.addJavascriptInterface(bridge, "AliflixDuplex")
        view.loadUrl(DUPLEX_PAGE)
    }

    fun stop() {
        if (stopped) return
        stopped = true
        TalkAudioLease.markExternalRelease()
        // Let the page finish its DataChannel close after turning off the mic.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            view.removeJavascriptInterface("AliflixDuplex")
            view.onPause()
            view.destroy()
        }, 120)
        view.evaluateJavascript("stop()", null)
    }
}
