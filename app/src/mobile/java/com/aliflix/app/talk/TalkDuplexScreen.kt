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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val DUPLEX_ORIGIN = "https://aliflix-duplex.invalid"
private const val DUPLEX_PAGE = "$DUPLEX_ORIGIN/"

private enum class DuplexState { Ready, Connecting, Connected, Permission, Audio, Network, Service, Ended }

private data class DuplexCaption(val id: String = "", val text: String = "") {
    fun append(next: String, delta: String) = DuplexCaption(next, (if (id == next) text + delta else delta).takeLast(800))
}

@Composable
internal fun TalkDuplexScreen(
    viewing: JSONObject?,
    answer: suspend (offer: String) -> String,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val page = remember(context) { context.assets.open("talk-duplex.html").bufferedReader().use { it.readText() } }
    var status by remember { mutableStateOf(DuplexState.Ready) }
    var connection by remember { mutableStateOf<DuplexConnection?>(null) }
    var connectingJob by remember { mutableStateOf<Job?>(null) }
    var muted by remember { mutableStateOf(false) }
    var userCaption by remember { mutableStateOf(DuplexCaption()) }
    var talkCaption by remember { mutableStateOf(DuplexCaption()) }

    fun end(next: DuplexState) {
        connectingJob?.cancel()
        connectingJob = null
        connection?.stop()
        connection = null
        muted = false
        status = next
    }

    fun start() {
        if (connection != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        userCaption = DuplexCaption()
        talkCaption = DuplexCaption()
        status = DuplexState.Connecting
        val view = WebView(context)
        val active = DuplexConnection(view)
        connection = active
        active.start(page, object : DuplexBridge(view) {
            override fun onOffer(sdp: String) {
                if (connection !== active || connectingJob != null || sdp.length !in 64..16_384) return
                connectingJob = scope.launch {
                    try {
                        val result = answer(sdp)
                        if (connection === active) view.evaluateJavascript("accept(${JSONObject.quote(result)})", null)
                    } catch (cancelled: CancellationException) {
                        if (connection === active) end(DuplexState.Service)
                        throw cancelled
                    } catch (_: Exception) {
                        if (connection === active) end(DuplexState.Service)
                    }
                }
            }

            override fun onStatus(value: String) {
                if (connection !== active) return
                when (value) {
                    "connected" -> status = DuplexState.Connected
                    "permission" -> end(DuplexState.Permission)
                    "audio" -> end(DuplexState.Audio)
                    "network" -> end(DuplexState.Network)
                    "ended" -> end(DuplexState.Ended)
                    "service" -> end(DuplexState.Service)
                }
            }

            override fun onCaption(user: Boolean, id: String, delta: String) {
                if (connection !== active) return
                if (user) userCaption = userCaption.append(id, delta)
                else talkCaption = talkCaption.append(id, delta)
            }
        })
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start() else status = DuplexState.Permission
    }

    DisposableEffect(lifecycle) {
        val auth = FirebaseAuth.getInstance()
        var owner = auth.currentUser?.uid
        val ownerObserver = FirebaseAuth.AuthStateListener {
            val next = it.currentUser?.uid
            if (owner != next) { owner = next; end(DuplexState.Ready) }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) end(DuplexState.Ready)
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
            DuplexState.Connecting -> { delay(25_000); end(DuplexState.Network) }
            DuplexState.Connected -> { delay(20 * 60_000L); end(DuplexState.Ended) }
            else -> Unit
        }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.systemBarsPadding().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Duplex voice", style = MaterialTheme.typography.headlineSmall)
            Text("Have a hands-free conversation in English. Duplex listens while it speaks, so you can interrupt naturally. It uses your microphone until you mute or end the call.")
            if (viewing != null) Text("Discuss ${viewing.optString("title")} here. For scene analysis and playback controls, return to player Talk.")
            Text(when (status) {
                DuplexState.Ready -> "Ready"
                DuplexState.Connecting -> "Connecting…"
                DuplexState.Connected -> if (muted) "Microphone muted" else "Listening"
                DuplexState.Permission -> "Allow microphone access to use Duplex voice."
                DuplexState.Audio -> "Couldn’t open audio."
                DuplexState.Network -> "The voice connection dropped."
                DuplexState.Service -> "Duplex voice is temporarily unavailable."
                DuplexState.Ended -> "Call ended"
            }, modifier = Modifier.testTag("talk-duplex-status"), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (connection == null) {
                    Button(onClick = {
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
                        else permission.launch(Manifest.permission.RECORD_AUDIO)
                    }, modifier = Modifier.testTag("talk-duplex-start")) { Text("Start call") }
                } else {
                    Button(enabled = status == DuplexState.Connected, onClick = {
                        muted = !muted
                        connection?.view?.evaluateJavascript("mute($muted)", null)
                    }) { Text(if (muted) "Unmute" else "Mute") }
                }
                OutlinedButton(onClick = { end(DuplexState.Ready); onClose() }) { Text(if (connection == null) "Back" else "End call") }
            }
            if (userCaption.text.isNotBlank()) Text(userCaption.text, modifier = Modifier.testTag("talk-duplex-user"))
            if (talkCaption.text.isNotBlank()) Text(talkCaption.text, modifier = Modifier.testTag("talk-duplex-answer"))
            connection?.let { active ->
                androidx.compose.runtime.key(active) { AndroidView(factory = { active.view }, modifier = Modifier.size(1.dp)) }
            }
        }
    }
}

private abstract class DuplexBridge(private val view: WebView) {
    abstract fun onOffer(sdp: String)
    abstract fun onStatus(value: String)
    abstract fun onCaption(user: Boolean, id: String, delta: String)

    @JavascriptInterface fun offer(value: String) { view.post { onOffer(value) } }
    @JavascriptInterface fun status(value: String) { view.post { onStatus(value) } }
    @JavascriptInterface fun caption(user: Boolean, id: String, delta: String) {
        view.post { onCaption(user, id.take(128), delta.take(800)) }
    }
}

private class DuplexConnection(val view: WebView) {
    private var stopped = false

    @SuppressLint("SetJavaScriptEnabled")
    fun start(page: String, bridge: DuplexBridge) {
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
        // Let the page finish its DataChannel close after turning off the mic.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            view.removeJavascriptInterface("AliflixDuplex")
            view.destroy()
        }, 250)
        view.evaluateJavascript("stop()", null)
    }
}
