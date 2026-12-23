@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.audiofx.LoudnessEnhancer
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.aliflix.tvlink.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONObject
import java.net.Inet4Address
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class TvActivity : ComponentActivity() {
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("tv-link", MODE_PRIVATE) }
    private lateinit var root: FrameLayout
    private lateinit var updater: TvUpdater
    private var updateButton: Button? = null
    private var updateDetail: TextView? = null
    private var initialUpdateChecked = false
    private var launchComplete = false
    private var launchView: TvLaunchView? = null
    private var lastControlUpdate = 0L
    private var receiver: TvReceiver? = null
    private var discoveryResponder: TvDiscoveryResponder? = null
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var pairedSecret: String? = null
    private var pairingCode = ""
    private var pairingPin = ""
    private var pinFailures = 0
    private var pairingExpires = 0L
    private var showPairing = true
    private var lastAddress: String? = null
    private var player: ExoPlayer? = null
    private var session: MediaSession? = null
    private var view: PlayerView? = null
    private var boost: LoudnessEnhancer? = null
    private var overlay: LinearLayout? = null
    private var current: TvPlayback? = null
    private var currentId: String? = null
    private var currentState = "idle"
    private var started = false
    private var firstFrame = false
    private var appliedTracks = false
    private var remoteControls: TvRemoteControls? = null
    private var externalCaptions: TvExternalCaptions? = null
    private var syncRequest: String? = null
    private var syncPosition = 0L
    private var syncRequestedAt = 0L
    private var phoneContact = 0L
    private var syncStatus = ""
    private val hideControls = Runnable { if (player?.playWhenReady == true) hidePlaybackControls() }
    private val playbackTicker = object : Runnable {
        override fun run() {
            val exo = player ?: return
            externalCaptions?.render(exo.currentPosition)
            val requested = syncRequest
            if (requested != null) {
                val now = SystemClock.elapsedRealtime()
                if (now - syncRequestedAt >= 90_000) {
                    syncRequest = null
                    syncStatus = "Subtitle sync timed out. Try again."
                } else if (now - syncRequestedAt >= 8_000 && phoneContact < syncRequestedAt) {
                    syncStatus = "Open this title in Aliflix on your phone to sync."
                }
            }
            val now = SystemClock.elapsedRealtime()
            if (remoteControls?.visibility == View.VISIBLE && now - lastControlUpdate >= 250) {
                lastControlUpdate = now
                updatePlaybackControls()
            }
            main.postDelayed(this, 100)
        }
    }
    @Volatile private var foreground = false
    private var receiverFailure = false
    @Volatile private var receiverGeneration = 0
    private val receiverStartLock = Any()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root = FrameLayout(this).apply { setBackgroundColor(TvStyle.background) }
        setContentView(root)
        updater = TvUpdater(this) { refreshUpdateControls(it) }
        onBackPressedDispatcher.addCallback(this) {
            if (remoteControls?.visibility == View.VISIBLE) hidePlaybackControls()
            else if (current != null) { releasePlayback(); showHome() } else finish()
        }
        pairedSecret = prefs.getString("secret", null)
        showPairing = pairedSecret == null
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        if (!launchComplete) {
            val splash = TvLaunchView(this) {
                if (foreground && !isDestroyed && !launchComplete) {
                    launchComplete = true
                    launchView?.let(root::removeView)
                    launchView = null
                    beginHome()
                }
            }
            launchView = splash
            root.addView(splash, FrameLayout.LayoutParams(-1, -1))
        } else beginHome()
    }

    private fun beginHome() {
        startReceiver()
        main.post(tick)
        if (!initialUpdateChecked) {
            initialUpdateChecked = true
            updater.check()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::updater.isInitialized) updater.onResume(::startActivity)
    }

    override fun onDestroy() {
        if (::updater.isInitialized) updater.close()
        super.onDestroy()
    }

    private fun refreshUpdateControls(state: TvUpdateUi) {
        updateButton?.apply {
            text = state.action
            isEnabled = !state.busy
        }
        updateDetail?.text = state.detail
    }

    private fun startReceiver() {
        val generation = ++receiverGeneration
        receiverFailure = false
        showHome()
        Thread {
            val result = runCatching {
                synchronized(receiverStartLock) {
                    check(foreground && generation == receiverGeneration)
                    val opened = TvReceiver(applicationContext, ::onCommand)
                    if (!foreground || generation != receiverGeneration) {
                        opened.close()
                        error("TV link activity closed")
                    }
                    opened
                }
            }
            main.post {
                if (!foreground || isDestroyed || generation != receiverGeneration) result.getOrNull()?.close()
                else {
                    val opened = result.getOrNull()
                    receiver = opened
                    receiverFailure = opened == null
                    if (opened != null) startDiscovery(opened.fingerprint)
                    if (current == null) showHome()
                }
            }
        }.start()
    }

    private fun startDiscovery(fingerprint: String) {
        stopDiscovery()
        val deviceName = Build.MODEL?.trim().takeUnless { it.isNullOrBlank() || it.equals("Android TV", true) }
            ?: "Android TV"
        discoveryResponder = runCatching {
            TvDiscoveryResponder(
                nameProvider = { deviceName },
                addressProvider = ::localAddress,
                port = TV_PORT,
                fingerprint = fingerprint,
                isPairingProvider = { current == null && showPairing },
            )
        }.getOrNull()
        runCatching {
            val manager = getSystemService(NsdManager::class.java) ?: return@runCatching
            val info = NsdServiceInfo().apply {
                serviceName = "Aliflix-${fingerprint.take(6)}"
                serviceType = TV_NSD_SERVICE_TYPE
                port = TV_PORT
                setAttribute("fp", fingerprint)
                setAttribute("name", deviceName.take(40))
                setAttribute("pairing", if (showPairing) "1" else "0")
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            }
            nsdManager = manager
            nsdListener = listener
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun stopDiscovery() {
        discoveryResponder?.close()
        discoveryResponder = null
        val manager = nsdManager
        val listener = nsdListener
        nsdManager = null
        nsdListener = null
        if (manager != null && listener != null) {
            runCatching { manager.unregisterService(listener) }
        }
    }

    private fun rotatePairingCredentials() {
        pairingCode = tvPairingSecret()
        pairingPin = tvPairingPin()
        pinFailures = 0
        pairingExpires = SystemClock.elapsedRealtime() + 5 * 60_000
    }

    override fun onStop() {
        foreground = false
        launchView?.let(root::removeView)
        launchView = null
        receiverGeneration++
        main.removeCallbacks(tick)
        stopDiscovery()
        receiver?.close()
        receiver = null
        releasePlayback()
        super.onStop()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!foreground) return
            val address = localAddress()
            if (current == null && (address != lastAddress ||
                (receiver != null && showPairing && SystemClock.elapsedRealtime() >= pairingExpires))) showHome()
            main.postDelayed(this, 2_000)
        }
    }

    private fun localAddress(): String? {
        val manager = getSystemService(ConnectivityManager::class.java)
        return manager.allNetworks.asSequence().mapNotNull { manager.getLinkProperties(it) }
            .flatMap { it.linkAddresses.asSequence() }.map { it.address }
            .filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress || it.isLinkLocalAddress }?.hostAddress
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun label(text: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun action(text: String, click: () -> Unit) = TvStyle.button(this, text, click)

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(32), dp(12), dp(32), dp(12))
    }

    private fun add(container: LinearLayout, view: View, gap: Int = 12) {
        container.addView(view, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(gap) })
    }

    private fun showHome() {
        root.removeAllViews()
        currentState = "idle"
        val address = localAddress()
        lastAddress = address
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(42), dp(28), dp(42), dp(26))
        }
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val mark = ImageView(this).apply {
            setImageResource(R.drawable.aliflix_logo)
            contentDescription = null
        }
        header.addView(mark, LinearLayout.LayoutParams(dp(54), dp(54)))
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brand.addView(TvStyle.text(this, "Aliflix", 27f, true))
        brand.addView(TvStyle.text(this, "COMPANION", 12f, true, TvStyle.purple).apply { letterSpacing = .18f })
        header.addView(brand, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        val updateColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        updateButton = action("Check updates") { updater.activate(::startActivity) }.apply { textSize = 14f }
        updateDetail = TvStyle.text(this, "", 12f, color = TvStyle.secondary).apply {
            gravity = Gravity.END
            maxLines = 1
        }
        updateColumn.addView(updateButton, LinearLayout.LayoutParams(-2, -2))
        updateColumn.addView(updateDetail, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
        header.addView(updateColumn, LinearLayout.LayoutParams(-2, -2))
        content.addView(header, LinearLayout.LayoutParams(-1, -2))
        refreshUpdateControls(updater.state)

        val body = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        content.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), dp(32), dp(12))
        }
        body.addView(left, LinearLayout.LayoutParams(0, -1, 0.95f))
        fun heading(value: String) {
            left.addView(TvStyle.text(this, value, 38f, true).apply { maxLines = 1 })
        }
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun primary(title: String, click: () -> Unit): Button {
            val button = action(title, click)
            actions.addView(button, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(12) })
            return button
        }
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(22), dp(24), dp(22))
            background = TvStyle.surface(this@TvActivity)
        }
        body.addView(right, LinearLayout.LayoutParams(0, -1, 1.1f).apply { topMargin = dp(12); bottomMargin = dp(12) })
        val activeReceiver = receiver
        val focusTarget: Button
        when {
            activeReceiver == null && receiverFailure -> {
                heading("Unavailable")
                focusTarget = primary("Retry") { startReceiver() }
            }
            activeReceiver == null -> {
                heading("Starting…")
                focusTarget = primary("Close") { finish() }
            }
            address == null -> {
                heading("Offline")
                focusTarget = primary("Retry") { showHome() }
            }
            showPairing -> {
                if (SystemClock.elapsedRealtime() >= pairingExpires || pairingPin.length != 6) {
                    rotatePairingCredentials()
                }
                heading("Link TV")
                val formattedPin = "${pairingPin.substring(0, 3)} ${pairingPin.substring(3, 6)}"
                val pinBox = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    background = TvStyle.surface(this@TvActivity, TvStyle.pinSurface, Color.rgb(88, 76, 134), 18)
                    setPadding(dp(28), dp(20), dp(28), dp(20))
                }
                pinBox.addView(TvStyle.text(this, formattedPin, 52f, true, TvStyle.primary).apply {
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    letterSpacing = 0.14f
                    contentDescription = "Pairing code $pairingPin"
                    maxLines = 1
                })
                left.addView(pinBox, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(20) })
                focusTarget = primary("Refresh") { pairingExpires = 0; showHome() }
                if (pairedSecret != null) primary("Cancel") { showPairing = false; showHome() }

                val code = TvEndpoint(address, TV_PORT, activeReceiver.fingerprint, pairingCode).encodeQr()
                val matrix = QRCodeWriter().encode(
                    code,
                    BarcodeFormat.QR_CODE,
                    0,
                    0,
                    mapOf(
                        EncodeHintType.MARGIN to 4,
                        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
                    ),
                )
                val targetSide = minOf(dp(320), resources.displayMetrics.heightPixels * 58 / 100)
                val modulePx = (targetSide / matrix.width).coerceAtLeast(4)
                val sizePx = matrix.width * modulePx
                val pixels = IntArray(sizePx * sizePx)
                for (y in 0 until sizePx) {
                    val my = y / modulePx
                    val rowOffset = y * sizePx
                    for (x in 0 until sizePx) {
                        pixels[rowOffset + x] = if (matrix[x / modulePx, my]) TvStyle.qrForeground else TvStyle.qrBackground
                    }
                }
                val image = ImageView(this).apply {
                    setImageBitmap(
                        Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
                            density = Bitmap.DENSITY_NONE
                        },
                    )
                    contentDescription = "Aliflix TV pairing QR code"
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val qrFrame = FrameLayout(this).apply {
                    setBackgroundColor(TvStyle.qrBackground)
                    background = GradientDrawable().apply {
                        setColor(TvStyle.qrBackground)
                        cornerRadius = dp(18).toFloat()
                    }
                    clipToOutline = true
                    addView(image, FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER))
                }
                right.addView(qrFrame, LinearLayout.LayoutParams(sizePx, sizePx))
            }
            else -> {
                heading("Linked")
                focusTarget = primary("Link phone") { showPairing = true; pairingExpires = 0; showHome() }
                primary("Unlink") {
                    pairedSecret = null; prefs.edit().remove("secret").apply()
                    showPairing = true; pairingExpires = 0; showHome()
                }
                right.addView(TvStyle.text(this, "✓", 44f, true, Color.rgb(147, 220, 182)).apply {
                    gravity = Gravity.CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(80), dp(80)).apply { bottomMargin = dp(8) })
                right.addView(TvStyle.text(this, "Ready", 24f, true, Color.rgb(147, 220, 182)).apply {
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(-1, -2))
            }
        }
        if (right.childCount == 0) {
            right.addView(ImageView(this).apply {
                setImageResource(R.drawable.aliflix_logo)
                contentDescription = null
            }, LinearLayout.LayoutParams(dp(152), dp(152)))
        }
        left.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(22) })
        updateButton?.nextFocusDownId = focusTarget.id
        focusTarget.nextFocusUpId = updateButton?.id ?: View.NO_ID
        focusTarget.requestFocus()
    }

    private fun onCommand(message: JSONObject): JSONObject {
        val task = FutureTask { handleCommand(message) }
        main.post(task)
        return try { task.get(5, TimeUnit.SECONDS) } catch (_: Exception) {
            task.cancel(false)
            response("unavailable")
        }
    }

    private fun response(state: String) = JSONObject().put("state", state)

    private fun handleCommand(message: JSONObject): JSONObject {
        if (!foreground || message.optInt("version") != TV_PROTOCOL) return response("unavailable")
        val secret = message.optString("secret")
        if (message.optString("command") == "pair") {
            if (current != null || !showPairing || SystemClock.elapsedRealtime() >= pairingExpires) return response("rejected")
            val pin = message.optString("pin")
            val pinMatched = pin.length == 6 && pairingPin.length == 6 && secretsEqual(pin, pairingPin)
            val qrMatched = secret.isNotEmpty() && pairingCode.isNotEmpty() && secretsEqual(secret, pairingCode)
            if (!pinMatched && !qrMatched) {
                if (pin.isNotEmpty()) {
                    pinFailures++
                    if (pinFailures >= 5) {
                        rotatePairingCredentials()
                        showHome()
                    }
                }
                return response("rejected")
            }
            val token = tvSecret()
            pairedSecret = token
            prefs.edit().putString("secret", token).apply()
            pairingCode = ""; pairingPin = ""; pinFailures = 0; pairingExpires = 0; showPairing = false
            showHome()
            return response("paired").put("secret", token)
        }
        if (pairedSecret?.let { secretsEqual(secret, it) } != true) return response("unlinked")
        val id = message.optString("id")
        return when (message.optString("command")) {
            "ping" -> response("linked")
            "unlink" -> {
                pairedSecret = null; prefs.edit().remove("secret").apply()
                showPairing = true; pairingExpires = 0
                syncRequest = null
                if (current == null) showHome()
                else { syncStatus = "Phone unlinked"; updatePlaybackControls() }
                response("unlinked")
            }
            "prepare" -> {
                if (!id.matches(Regex("[0-9a-f]{64}"))) return response("rejected")
                if (id == currentId) return response(currentState)
                val payload = runCatching { TvPlayback.parse(message.getJSONObject("playback")) }.getOrNull()
                    ?: return response("rejected")
                prepare(payload, id)
                response(currentState)
            }
            "status" -> response(if (id == currentId) currentState else "idle")
            "caption-status" -> {
                if (id != currentId || !started) return response("idle")
                phoneContact = SystemClock.elapsedRealtime()
                response(currentState).put("syncRequest", syncRequest).put("position", syncPosition)
            }
            "captions" -> {
                if (id != currentId || !started) return response("idle")
                phoneContact = SystemClock.elapsedRealtime()
                val nonce = message.optString("syncRequest")
                val result = message.optString("result")
                if (nonce.isNotBlank() && nonce != syncRequest) return response("stale")
                val update = message.optJSONObject("captions")?.let {
                    runCatching { TvCaptions.parse(it) }.getOrNull() ?: return response("rejected")
                }
                if (update != null && !applyCaptionUpdate(update)) return response("rejected")
                when (result) {
                    "syncing" -> syncStatus = "Syncing on your phone…"
                    "synced", "updated", "unavailable" -> if (nonce.isNotBlank()) {
                        syncRequest = null
                        syncStatus = when (result) {
                            "synced" -> "Subtitles synced"
                            "updated" -> "Subtitles updated"
                            else -> "Could not sync. Try syncing on your phone."
                        }
                        if (remoteControls?.visibility != View.VISIBLE)
                            android.widget.Toast.makeText(this, syncStatus, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                updatePlaybackControls()
                response("accepted")
            }
            "start" -> {
                if (id != currentId) return response("idle")
                if (currentState == "ready" || started) {
                    started = true
                    player?.play()
                    overlay?.visibility = View.GONE
                    currentState = "playing"
                    view?.requestFocus()
                    showPlaybackControls(focus = false)
                }
                response(currentState)
            }
            "cancel" -> {
                if (id == currentId && !started) { releasePlayback(); showHome() }
                response(currentState)
            }
            else -> response("rejected")
        }
    }

    private fun prepare(payload: TvPlayback, id: String) {
        releasePlayback()
        current = payload; currentId = id; currentState = "preparing"
        firstFrame = false; appliedTracks = false; started = false
        root.removeAllViews()
        updateButton = null; updateDetail = null
        val nativeView = PlayerView(this).apply {
            useController = false
            resizeMode = if (payload.zoom) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
            controllerShowTimeoutMs = 4_000
            isFocusable = true
            setOnKeyListener { _, _, event -> handlePlaybackKey(event) }
        }
        root.addView(nativeView, FrameLayout.LayoutParams(-1, -1))
        view = nativeView
        val externalView = SubtitleView(this).apply { isFocusable = false }
        root.addView(externalView, FrameLayout.LayoutParams(-1, -1))
        externalCaptions = TvExternalCaptions(externalView)
        if (runCatching { externalCaptions?.replace(payload.captions()) }.isFailure) {
            currentState = "error"; showOverlay("Could not read the transferred subtitles", retry = true)
            return
        }
        val caption = nativeView.subtitleView
        caption?.setApplyEmbeddedFontSizes(false)
        caption?.setApplyEmbeddedStyles(false)
        caption?.setFractionalTextSize(0.0533f * payload.subtitleSize / 24f)
        caption?.setBottomPaddingFraction((0.08f + payload.subtitleOffset / 1200f).coerceIn(0f, .35f))
        caption?.visibility = if (payload.subtitlesVtt.isBlank()) View.VISIBLE else View.GONE
        caption?.setStyle(CaptionStyleCompat(Color.WHITE,
            Color.argb((payload.subtitleOpacity * 255).toInt(), 0, 0, 0), Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
        showOverlay("Preparing " + payload.title)
        try {
            val exo = ExoPlayer.Builder(this).build()
            player = exo
            nativeView.player = exo
            session = MediaSession.Builder(this, exo).build()
            exo.setAudioAttributes(AudioAttributes.DEFAULT, true)
            exo.setPlaybackSpeed(payload.speed)
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setPreferredAudioLanguage(payload.audio?.language?.ifBlank { null })
                .setPreferredTextLanguage(payload.embeddedSubtitle?.language ?: payload.subtitleLanguage.ifBlank { null })
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, payload.subtitlesVtt.isNotBlank() || payload.embeddedSubtitle == null)
                .setMaxVideoSize(if (payload.lowQuality) 854 else payload.stream.videoWidth.takeIf { it > 0 } ?: Int.MAX_VALUE,
                    if (payload.lowQuality) 480 else payload.stream.videoHeight.takeIf { it > 0 } ?: Int.MAX_VALUE)
                .build()
            exo.addListener(object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    if (!appliedTracks && tracks.groups.isNotEmpty()) {
                        appliedTracks = true
                        selectTracks(exo, payload, tracks)
                    }
                }
                override fun onRenderedFirstFrame() { firstFrame = true; checkReady() }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) checkReady()
                    if (state == Player.STATE_ENDED) {
                        currentState = "ended"; showOverlay("Playback finished")
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    currentState = "error"; showOverlay("TV could not play this stream", retry = true)
                }
                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    boost?.release(); boost = null
                    if (payload.boostAudio && audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
                        boost = runCatching { LoudnessEnhancer(audioSessionId).apply { setTargetGain(600); enabled = true } }.getOrNull()
                    }
                }
            })
            val controls = TvRemoteControls(this, payload.title, exo, ::requestSubtitleSync, ::scheduleControlsHide)
            remoteControls = controls
            root.addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            controls.visibility = View.GONE
            overlay?.bringToFront()
            exo.setMediaSource(payload.mediaSource(this), payload.positionMs)
            exo.prepare()
            main.post(playbackTicker)
            main.postDelayed({
                if (currentId == id && !started && currentState in setOf("preparing", "ready")) {
                    releasePlayback(); showHome()
                }
            }, 55_000)
        } catch (_: Exception) {
            currentState = "error"; showOverlay("TV could not open this stream", retry = true)
        }
    }

    private fun selectTracks(exo: ExoPlayer, payload: TvPlayback, tracks: Tracks) {
        val settings = exo.trackSelectionParameters.buildUpon()
        fun select(type: Int, wanted: TvTrack?) {
            if (wanted == null) return
            val candidates = tracks.groups.filter { it.type == type }.flatMap { group ->
                (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
            }
            val exact = candidates.firstOrNull { (group, index) ->
                val format = group.getTrackFormat(index)
                wanted.id.isNotBlank() && wanted.id == format.id
            } ?: candidates.firstOrNull { (group, index) ->
                val format = group.getTrackFormat(index)
                wanted.label.isNotBlank() && wanted.label.equals(format.label, true) &&
                    (wanted.language.isBlank() || wanted.language.equals(format.language, true))
            }
            exact?.let { (group, index) -> settings.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)) }
        }
        select(C.TRACK_TYPE_AUDIO, payload.audio)
        if (payload.subtitlesVtt.isBlank()) select(C.TRACK_TYPE_TEXT, payload.embeddedSubtitle)
        exo.trackSelectionParameters = settings.build()
    }

    private fun checkReady() {
        val exo = player ?: return
        if (!started && firstFrame && exo.playbackState == Player.STATE_READY) currentState = "ready"
    }

    private fun showOverlay(text: String, retry: Boolean = false) {
        overlay?.let(root::removeView)
        val panel = column().apply { setBackgroundColor(Color.argb(230, 16, 16, 24)) }
        add(panel, label(text, 23f, bold = true))
        if (retry) add(panel, action("Retry") {
            val payload = current ?: return@action
            val id = currentId ?: return@action
            val resume = started
            val position = player?.currentPosition?.coerceAtLeast(0) ?: payload.positionMs
            prepare(payload.copy(positionMs = position), id)
            if (resume) {
                started = true; currentState = "playing"; player?.play()
                overlay?.visibility = View.GONE; showPlaybackControls(focus = false)
            }
        })
        val back = action("Back") { releasePlayback(); showHome() }
        add(panel, back)
        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        overlay = panel
        back.requestFocus()
    }

    private fun releasePlayback() {
        session?.release(); session = null
        view?.player = null; view = null
        boost?.release(); boost = null
        player?.release(); player = null
        main.removeCallbacks(playbackTicker)
        main.removeCallbacks(hideControls)
        remoteControls = null; externalCaptions = null
        syncRequest = null; syncStatus = ""; phoneContact = 0L
        current = null; currentId = null; started = false; currentState = "idle"
        overlay = null
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        handlePlaybackKey(event) || super.onKeyDown(keyCode, event)

    private fun requestSubtitleSync() {
        val exo = player ?: return
        if (!started || syncRequest != null || externalCaptions?.settings?.vtt.isNullOrBlank()) return
        syncRequest = tvSecret()
        syncPosition = exo.currentPosition
        syncRequestedAt = SystemClock.elapsedRealtime()
        syncStatus = "Waiting for subtitle sync on your phone…"
        updatePlaybackControls()
        scheduleControlsHide()
    }

    private fun applyCaptionUpdate(next: TvCaptions): Boolean {
        val exo = player ?: return false
        val captions = externalCaptions ?: return false
        if (runCatching { captions.replace(next) }.isFailure) return false
        current = current?.let { payload -> payload.copy(subtitlesVtt = next.vtt, subtitleLanguage = next.language,
            subtitleSize = next.size, subtitleOpacity = next.opacity, subtitleOffset = next.offset,
            embeddedSubtitle = payload.embeddedSubtitle.takeIf { next.vtt.isBlank() }) }
        view?.subtitleView?.visibility = if (next.vtt.isBlank()) View.VISIBLE else View.GONE
        val enableEmbedded = next.vtt.isBlank() && current?.embeddedSubtitle != null
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enableEmbedded).build()
        captions.setControlsVisible(remoteControls?.visibility == View.VISIBLE)
        captions.render(exo.currentPosition)
        return true
    }

    internal fun externalCaptionText(): List<String> = externalCaptions?.visibleText().orEmpty()

    private fun updatePlaybackControls() {
        remoteControls?.update(!externalCaptions?.settings?.vtt.isNullOrBlank(), syncStatus, syncRequest != null)
    }

    private fun showPlaybackControls(focus: Boolean) {
        remoteControls?.visibility = View.VISIBLE
        externalCaptions?.setControlsVisible(true)
        updatePlaybackControls()
        if (focus) remoteControls?.focusPlaybackButton()
        scheduleControlsHide()
    }

    private fun scheduleControlsHide() {
        main.removeCallbacks(hideControls)
        main.postDelayed(hideControls, 5_000)
    }

    private fun hidePlaybackControls() {
        remoteControls?.visibility = View.GONE
        externalCaptions?.setControlsVisible(false)
        view?.requestFocus()
    }

    private fun handlePlaybackKey(event: KeyEvent): Boolean {
        val exo = player ?: return false
        if (!started || overlay?.visibility == View.VISIBLE || event.action != KeyEvent.ACTION_DOWN) return false
        val controlsFocused = remoteControls?.hasFocus() == true
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (event.repeatCount == 0) { if (exo.playWhenReady) exo.pause() else exo.play() }
                showPlaybackControls(focus = false); return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { exo.play(); showPlaybackControls(false); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { exo.pause(); showPlaybackControls(false); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { remoteControls?.seekBy(-15_000); showPlaybackControls(false); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { remoteControls?.seekBy(15_000); showPlaybackControls(false); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (!controlsFocused) {
                if (event.repeatCount == 0) { if (exo.playWhenReady) exo.pause() else exo.play() }
                showPlaybackControls(false); return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (!controlsFocused) {
                remoteControls?.seekBy(-15_000); showPlaybackControls(false); return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (!controlsFocused) {
                remoteControls?.seekBy(15_000); showPlaybackControls(false); return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (!controlsFocused) {
                showPlaybackControls(true); return true
            }
        }
        return false
    }
}
