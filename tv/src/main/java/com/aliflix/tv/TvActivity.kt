@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.aliflix.app.player.LightweightSpeechBuffer
import com.aliflix.app.player.LightweightSpeechRenderersFactory
import com.aliflix.tv.data.*
import com.aliflix.tv.playback.TvStandaloneSubtitleSync
import com.aliflix.tv.playback.TvStreamResolver
import com.aliflix.tv.ui.*
import com.aliflix.tvlink.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

private enum class TvRoute {
    PAIRING,
    MAIN,
    DETAIL,
    PLAYER,
}

class TvActivity : ComponentActivity(), ImageLoaderFactory {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var libraryStore: TvLibraryStore
    private lateinit var catalog: TvCatalogClient
    private lateinit var streamResolver: TvStreamResolver
    private lateinit var standaloneSync: TvStandaloneSubtitleSync
    private lateinit var updater: TvUpdater

    private var receiver: TvReceiver? = null
    private var receiverFingerprint by mutableStateOf<String?>(null)
    private var discovery: TvDiscoveryResponder? = null
    private var nsdManager: NsdManager? = null
    private var nsdRegistration: NsdManager.RegistrationListener? = null
    private var lastSavedProgressSec = -1L

    private val speechBuffer = LightweightSpeechBuffer()
    private var exo: ExoPlayer? = null
    private var session: MediaSession? = null
    private lateinit var playerView: PlayerView
    private lateinit var externalCaptions: TvExternalCaptions

    // Pairing & link state
    private val prefs by lazy { getSharedPreferences("tv-link", Context.MODE_PRIVATE) }
    private var pairingSecret by mutableStateOf(tvPairingSecret())
    private var pairingPin by mutableStateOf(tvPairingPin())
    private var pairingExpires = 0L
    private var failedPinAttempts = 0
    private var linkedSecret by mutableStateOf<String?>(null)
    private var guestMode by mutableStateOf(false)
    private var pairingStatus by mutableStateOf<String?>(null)

    // Active playback & handoff session state
    private var activeHandoffId: String? = null
    private var handoffState = "idle"
    private var handoffStarted = false
    private var syncRequestNonce = ""
    private var syncRequestedAt = 0L
    private var currentPlayback by mutableStateOf<TvPlayback?>(null)
    private var currentVtt = ""
    private var activeMedia by mutableStateOf<TvMedia?>(null)
    private var activeEpisodes by mutableStateOf<List<TvEpisode>>(emptyList())
    private var activeSkipSegments by mutableStateOf<List<TvSkipSegment>>(emptyList())
    private var activeSeason by mutableIntStateOf(0)
    private var activeEpisodeNumber by mutableIntStateOf(0)

    // Navigation & UI state
    private var route by mutableStateOf(TvRoute.PAIRING)
    private var activeTab by mutableStateOf(TvNavTab.HOME)
    private var detailMedia by mutableStateOf<TvMedia?>(null)
    private var homeFeed by mutableStateOf<TvHomeFeed?>(null)
    private var homeLoading by mutableStateOf(false)
    private var confirmUnlink by mutableStateOf(false)
    private var updateLabel by mutableStateOf<String?>(null)

    // Player HUD state
    private var controlsVisible by mutableStateOf(false)
    private var isPlaying by mutableStateOf(false)
    private var isEnded by mutableStateOf(false)
    private var buffering by mutableStateOf(false)
    private var positionMs by mutableLongStateOf(0L)
    private var durationMs by mutableLongStateOf(0L)
    private var syncStatus by mutableStateOf<String?>(null)
    private var syncBusy by mutableStateOf(false)
    private var subtitleOptions by mutableStateOf<List<TvSubtitleOption>>(emptyList())
    private var loadingSubtitles by mutableStateOf(false)
    private var hideControlsRunnable: Runnable? = null
    private var resolveJob: Job? = null
    private var syncJob: Job? = null

    private val ticker = object : Runnable {
        override fun run() {
            val p = exo
            if (p != null && route == TvRoute.PLAYER) {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val dur = p.duration.coerceAtLeast(0L)
                positionMs = pos
                durationMs = dur
                isPlaying = p.isPlaying
                isEnded = p.playbackState == Player.STATE_ENDED
                buffering = p.playbackState == Player.STATE_BUFFERING
                externalCaptions.render(pos)
                val sec = pos / 1000L
                if (dur > 0L && sec > 0L && activeMedia != null && (lastSavedProgressSec < 0L || sec - lastSavedProgressSec >= 10L)) {
                    lastSavedProgressSec = sec
                    activeMedia?.let { m ->
                        libraryStore.saveProgress(m, activeSeason, activeEpisodeNumber, currentPlayback?.title.orEmpty(), pos, dur)
                    }
                }
            }
            main.postDelayed(this, 100L)
        }
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.20).build() }
        .diskCache { DiskCache.Builder().directory(File(cacheDir, "tv_images")).maxSizeBytes(80L * 1024 * 1024).build() }
        .crossfade(220)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        coil.Coil.setImageLoader(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        libraryStore = TvLibraryStore(this)
        catalog = TvCatalogClient(this)
        streamResolver = TvStreamResolver(this)
        standaloneSync = TvStandaloneSubtitleSync(catalog)
        updater = TvUpdater(this) { state ->
            updateLabel = state.action.takeIf { it.startsWith("Update") || it.startsWith("Install") }
        }

        linkedSecret = prefs.getString("secret", null)?.takeIf { it.isNotBlank() }
        rotatePairingCredentials()

        playerView = PlayerView(this).apply {
            useController = false
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        externalCaptions = TvExternalCaptions(playerView.subtitleView!!)

        homeFeed = catalog.loadCachedHome()
        route = if (linkedSecret != null) TvRoute.MAIN else TvRoute.PAIRING
        if (linkedSecret != null) loadHome()

        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        confirmUnlink -> confirmUnlink = false
                        route == TvRoute.PLAYER -> if (controlsVisible) hideControls() else exitPlayer()
                        route == TvRoute.DETAIL -> route = TvRoute.MAIN
                        route == TvRoute.MAIN && activeTab != TvNavTab.HOME -> activeTab = TvNavTab.HOME
                        else -> {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                            isEnabled = true
                        }
                    }
                }
            },
        )

        setContent {
            AliflixTvTheme {
                val library by libraryStore.state.collectAsState()
                Box(Modifier.fillMaxSize().background(TvPalette.Background)) {
                    AnimatedContent(
                        targetState = route,
                        transitionSpec = {
                            fadeIn(tween(260)) togetherWith fadeOut(tween(200))
                        },
                        label = "tv-route",
                    ) { screen ->
                        when (screen) {
                            TvRoute.PAIRING -> TvPairingScreen(
                                qrPayload = buildQrPayload(),
                                pin = pairingPin,
                                statusLabel = pairingStatus,
                                onBrowseGuest = {
                                    guestMode = true
                                    route = TvRoute.MAIN
                                    loadHome()
                                },
                            )
                            TvRoute.MAIN -> Box(Modifier.fillMaxSize()) {
                                AnimatedContent(
                                    targetState = activeTab,
                                    transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
                                    label = "tv-tab",
                                ) { tab ->
                                    when (tab) {
                                        TvNavTab.HOME -> TvHomeScreen(
                                            feed = homeFeed,
                                            loading = homeLoading,
                                            library = library,
                                            onPlay = { m -> startStandaloneMedia(m) },
                                            onOpenDetail = { m -> detailMedia = m; route = TvRoute.DETAIL },
                                            onToggleMyList = { m -> libraryStore.toggleMyList(m) },
                                        )
                                        TvNavTab.SEARCH -> TvSearchScreen(
                                            catalog = catalog,
                                            onOpenDetail = { m -> detailMedia = m; route = TvRoute.DETAIL },
                                        )
                                        TvNavTab.MY_SPACE -> TvMySpaceScreen(
                                            library = library,
                                            onOpenDetail = { m -> detailMedia = m; route = TvRoute.DETAIL },
                                            onPlay = { m -> startStandaloneMedia(m) },
                                        )
                                    }
                                }
                                TvTopNavBar(
                                    activeTab = activeTab,
                                    updateLabel = updateLabel,
                                    onSelectTab = { activeTab = it },
                                    onUpdate = { updater.activate { startActivity(it) } },
                                    onUnlink = { confirmUnlink = true },
                                    modifier = Modifier.align(Alignment.TopStart),
                                )
                            }
                            TvRoute.DETAIL -> {
                                val target = detailMedia
                                if (target != null) {
                                    TvDetailScreen(
                                        media = target,
                                        catalog = catalog,
                                        library = library,
                                        onBack = { route = TvRoute.MAIN },
                                        onPlay = { m, s, e, title, eps ->
                                            startStandaloneMedia(m, s, e, title, eps)
                                        },
                                        onOpenDetail = { m -> detailMedia = m },
                                        onToggleMyList = { m -> libraryStore.toggleMyList(m) },
                                        onToggleFavorite = { m -> libraryStore.toggleFavorite(m) },
                                    )
                                }
                            }
                            TvRoute.PLAYER -> {
                                val pb = currentPlayback
                                val nextEp = computeNextEpisodeRef()
                                val outro = pb?.outroStartMs?.takeIf { it >= 0 }
                                    ?: activeSkipSegments.firstOrNull { it.isOutro }?.startMs ?: -1L
                                val intro = activeSkipSegments.firstOrNull { !it.isOutro }
                                val showSkip = intro != null && positionMs in intro.startMs until intro.endMs ||
                                    (pb != null && pb.introStartMs >= 0 && pb.introEndMs > pb.introStartMs && positionMs in pb.introStartMs until pb.introEndMs)
                                TvPlayerScreen(
                                    playerView = playerView,
                                    title = pb?.title.orEmpty(),
                                    subtitleBadge = activeMedia
                                        ?.takeIf { it.type == TvMediaType.TV && activeEpisodeNumber > 0 }
                                        ?.let { "S$activeSeason E$activeEpisodeNumber" }
                                        ?.takeUnless { badge -> pb?.title?.endsWith(badge) == true },
                                    isPlaying = isPlaying,
                                    isEnded = isEnded,
                                    buffering = buffering,
                                    positionMs = positionMs,
                                    durationMs = durationMs,
                                    controlsVisible = controlsVisible,
                                    syncStatus = syncStatus,
                                    syncBusy = syncBusy,
                                    hasCaptions = currentVtt.isNotBlank(),
                                    showSkipIntro = showSkip,
                                    nextEpisode = nextEp,
                                    outroStartMs = outro,
                                    autoPlayNext = library.preferences.playNextEpisode,
                                    episodes = activeEpisodes,
                                    currentSeason = activeSeason,
                                    currentEpisodeNumber = activeEpisodeNumber,
                                    subtitleOptions = subtitleOptions,
                                    loadingSubtitles = loadingSubtitles,
                                    onToggleControls = { toggleControls() },
                                    onBack = { exitPlayer() },
                                    onPlayPause = {
                                        exo?.let { p -> if (p.isPlaying) p.pause() else p.play() }
                                        scheduleHideControls()
                                    },
                                    onSeekBy = { delta ->
                                        exo?.let { p -> p.seekTo((p.currentPosition + delta).coerceIn(0L, p.duration.coerceAtLeast(0L))) }
                                        scheduleHideControls()
                                    },
                                    onSyncSubtitles = { requestSubtitleSync() },
                                    onOpenSubtitles = { fetchOnlineSubtitles() },
                                    onPickSubtitle = { opt -> applyOnlineSubtitle(opt) },
                                    onDisableSubtitles = {
                                        currentVtt = ""
                                        externalCaptions.replace(TvCaptions("", "", 24f, 0f, 0))
                                    },
                                    onSkipIntro = {
                                        val end = intro?.endMs ?: pb?.introEndMs ?: -1L
                                        if (end > 0L) exo?.seekTo(end)
                                    },
                                    onPlayNext = { playNextEpisode() },
                                    onPickEpisode = { ep ->
                                        activeMedia?.let { m -> startStandaloneMedia(m, ep.season, ep.number, ep.title, activeEpisodes) }
                                    },
                                    onUserActivity = { scheduleHideControls() },
                                )
                            }
                        }
                    }

                    if (confirmUnlink) {
                        AlertDialog(
                            onDismissRequest = { confirmUnlink = false },
                            containerColor = TvPalette.SurfaceElevated,
                            titleContentColor = TvPalette.ContentPrimary,
                            textContentColor = TvPalette.ContentSecondary,
                            title = { Text("Unlink TV?") },
                            text = { Text("Clear library and link?") },
                            confirmButton = {
                                TvPillButton(label = "Unlink", primary = true, onClick = {
                                    confirmUnlink = false
                                    performUnlink()
                                })
                            },
                            dismissButton = {
                                TvPillButton(label = "Cancel", onClick = { confirmUnlink = false })
                            },
                        )
                    }
                }
            }
        }
        main.post(ticker)
    }

    override fun onStart() {
        super.onStart()
        startLinkServices()
        updater.check()
    }

    override fun onResume() {
        super.onResume()
        updater.onResume { startActivity(it) }
    }

    override fun onStop() {
        stopLinkServices()
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacks(ticker)
        resolveJob?.cancel()
        syncJob?.cancel()
        scope.cancel()
        releasePlayer()
        stopLinkServices()
        updater.close()
        super.onDestroy()
    }

    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && route == TvRoute.PLAYER) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> {
                    if (!controlsVisible) {
                        showControls()
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    exo?.let { if (it.isPlaying) it.pause() else it.play() }
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { exo?.pause(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { exo?.play(); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    exo?.let { it.seekTo((it.currentPosition + 15_000L).coerceAtMost(it.duration.coerceAtLeast(0L))) }
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    exo?.let { it.seekTo((it.currentPosition - 15_000L).coerceAtLeast(0L)) }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun startLinkServices() {
        if (receiver != null) return
        runCatching {
            val rx = TvReceiver(this) { command ->
                val task = FutureTask { handleCommand(command) }
                main.post(task)
                try { task.get(5, TimeUnit.SECONDS) } catch (_: Exception) { JSONObject().put("state", "busy") }
            }
            receiver = rx
            receiverFingerprint = rx.fingerprint
            discovery = TvDiscoveryResponder(
                nameProvider = { Build.MODEL.ifBlank { "Aliflix TV" } },
                addressProvider = { localIpv4Address() },
                port = TV_PORT,
                fingerprint = rx.fingerprint,
                isPairingProvider = { linkedSecret == null },
            )
            registerNsd(rx.fingerprint)
        }
    }

    private fun stopLinkServices() {
        runCatching { nsdRegistration?.let { nsdManager?.unregisterService(it) } }
        nsdRegistration = null
        runCatching { discovery?.close() }
        discovery = null
        runCatching { receiver?.close() }
        receiver = null
        receiverFingerprint = null
    }

    private fun registerNsd(fingerprint: String) {
        val manager = getSystemService(NsdManager::class.java) ?: return
        nsdManager = manager
        val info = NsdServiceInfo().apply {
            serviceName = "Aliflix TV"
            serviceType = TV_NSD_SERVICE_TYPE
            port = TV_PORT
            setAttribute("fp", fingerprint)
            setAttribute("name", Build.MODEL.ifBlank { "Aliflix TV" })
            setAttribute("pairing", if (linkedSecret == null) "1" else "0")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
        }
        nsdRegistration = listener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun handleCommand(req: JSONObject): JSONObject {
        val cmd = req.optString("command")
        val secret = req.optString("secret")
        if (cmd == "pair") {
            if (linkedSecret != null || SystemClock.elapsedRealtime() > pairingExpires) {
                return JSONObject().put("state", "rejected")
            }
            val pinAttempt = req.optString("pin")
            val pinOk = pinAttempt.isNotBlank() && secretsEqual(pinAttempt, pairingPin)
            val secretOk = secret.isNotBlank() && secretsEqual(secret, pairingSecret)
            if (!pinOk && !secretOk) {
                if (pinAttempt.isNotBlank()) {
                    failedPinAttempts++
                    if (failedPinAttempts >= 5) rotatePairingCredentials()
                }
                return JSONObject().put("state", "rejected")
            }
            val minted = tvSecret()
            prefs.edit().putString("secret", minted).apply()
            linkedSecret = minted
            guestMode = false
            failedPinAttempts = 0
            pairingStatus = null
            if (route == TvRoute.PAIRING) {
                route = TvRoute.MAIN
                loadHome()
            }
            refreshNsdPairingFlag()
            return JSONObject().put("state", "paired").put("secret", minted)
        }

        val saved = linkedSecret
        if (saved == null || !secretsEqual(secret, saved)) {
            return JSONObject().put("state", "unlinked")
        }
        return when (cmd) {
            "ping" -> JSONObject().put("state", "linked")
            "unlink" -> {
                performUnlink()
                JSONObject().put("state", "unlinked")
            }
            "sync-state" -> {
                runCatching {
                    val state = TvSyncPayload.parse(req.getJSONObject("state"))
                    libraryStore.applySync(state)
                }
                JSONObject().put("state", "accepted")
            }
            "pull-state" -> JSONObject().put("state", "ok").put("data", libraryStore.exportPayload().json())
            "prepare" -> {
                val id = req.optString("id")
                val payload = TvPlayback.parse(req.getJSONObject("playback"))
                prepareHandoff(id, payload)
                JSONObject().put("state", handoffState)
            }
            "status" -> JSONObject().put("state", handoffState)
            "start" -> {
                if (handoffState == "ready" || handoffState == "playing") {
                    handoffStarted = true
                    handoffState = "playing"
                    route = TvRoute.PLAYER
                    hideControls()
                    exo?.play()
                }
                JSONObject().put("state", handoffState)
            }
            "cancel" -> {
                if (!handoffStarted && req.optString("id") == activeHandoffId) {
                    activeHandoffId = null
                    handoffState = "idle"
                    releasePlayer()
                }
                JSONObject().put("state", handoffState)
            }
            "caption-status" -> JSONObject()
                .put("state", if (exo != null) "active" else "idle")
                .put("syncRequest", syncRequestNonce)
                .put("position", exo?.currentPosition ?: 0L)
            "captions" -> {
                val incomingReq = req.optString("syncRequest")
                val captions = TvCaptions.parse(req.getJSONObject("captions"))
                syncJob?.cancel()
                currentVtt = captions.vtt
                externalCaptions.replace(captions)
                if (incomingReq.isNotBlank() && incomingReq == syncRequestNonce) {
                    syncRequestNonce = ""
                    syncBusy = false
                    syncStatus = "Synced"
                    main.postDelayed({ if (!syncBusy) syncStatus = null }, 3_500L)
                }
                JSONObject().put("state", "accepted")
            }
            else -> JSONObject().put("state", "rejected")
        }
    }

    private fun prepareHandoff(id: String, payload: TvPlayback) {
        activeHandoffId = id
        handoffState = "preparing"
        handoffStarted = false
        currentPlayback = payload
        currentVtt = payload.subtitlesVtt
        activeMedia = if (payload.tmdbId > 0) {
            TvMedia(payload.tmdbId, TvMediaType.from(payload.mediaType), payload.title.substringBefore(" · "), originalLanguage = payload.originalLanguage)
        } else null
        activeSeason = payload.season
        activeEpisodeNumber = payload.episode
        activeSkipSegments = emptyList()
        startExoPlayer(payload, playWhenReady = false)
    }

    private fun startStandaloneMedia(
        media: TvMedia,
        season: Int = 0,
        episode: Int = 0,
        episodeTitle: String = "",
        episodeList: List<TvEpisode> = emptyList(),
    ) {
        resolveJob?.cancel()
        val saved = if (media.type == TvMediaType.TV && season > 0 && episode > 0) {
            libraryStore.progressForEpisode(media, season, episode)
        } else libraryStore.progressFor(media)
        val startSeason = if (season > 0) season else (saved?.season?.takeIf { it > 0 } ?: 1)
        val startEpisode = if (episode > 0) episode else (saved?.episode?.takeIf { it > 0 } ?: 1)
        val resumeMs = if (saved != null && saved.durationMs > 0 && saved.positionMs < saved.durationMs * 0.9) saved.positionMs else 0L

        activeMedia = media
        activeSeason = if (media.type == TvMediaType.TV) startSeason else 0
        activeEpisodeNumber = if (media.type == TvMediaType.TV) startEpisode else 0
        activeEpisodes = episodeList
        route = TvRoute.PLAYER
        buffering = true
        syncStatus = "Loading…"
        currentPlayback = TvPlayback(
            stream = TvStream("https://aliflix.local/pending.m3u8", "application/x-mpegURL"),
            title = if (media.type == TvMediaType.TV) "${media.title} · S$startSeason E$startEpisode" else media.title,
            positionMs = resumeMs,
            tmdbId = media.id,
            mediaType = media.type.route,
            season = activeSeason,
            episode = activeEpisodeNumber,
            originalLanguage = media.originalLanguage,
        )
        libraryStore.markPlayed(media)

        resolveJob = scope.launch {
            if (media.type == TvMediaType.TV && activeEpisodes.isEmpty()) {
                runCatching { catalog.episodes(media.id, startSeason) }.onSuccess { activeEpisodes = it }
            }
            val resolved = streamResolver.resolve(
                media = media,
                season = startSeason,
                episode = startEpisode,
                episodeTitle = episodeTitle,
                positionMs = resumeMs,
                lowQuality = libraryStore.state.value.preferences.lowQuality,
                onStatus = { label -> syncStatus = label },
            )
            if (resolved == null) {
                buffering = false
                syncStatus = "Stream unavailable"
                return@launch
            }
            val (_, playback) = resolved
            currentPlayback = playback
            syncStatus = null
            startExoPlayer(playback, playWhenReady = true)
            if (libraryStore.state.value.preferences.autoSubtitles) {
                val lang = libraryStore.state.value.preferences.subtitleLanguage
                runCatching {
                    val opts = catalog.searchSubtitles(media.type.route, media.id, startSeason, startEpisode, lang)
                    subtitleOptions = opts
                    opts.firstOrNull()?.let { first ->
                        val vtt = catalog.downloadSubtitleVtt(first)
                        if (vtt.isNotBlank()) {
                            currentVtt = vtt
                            externalCaptions.replace(TvCaptions(vtt, lang, libraryStore.state.value.preferences.subtitleSize, libraryStore.state.value.preferences.subtitleOpacity, 0))
                        }
                    }
                }
            }
            if (media.type == TvMediaType.TV) {
                runCatching {
                    val detail = catalog.details(media)
                    if (detail.imdbId.isNotBlank()) {
                        activeSkipSegments = catalog.fetchSkipMarkers(detail.imdbId, startSeason, startEpisode)
                    }
                }
            }
        }
    }

    private fun startExoPlayer(payload: TvPlayback, playWhenReady: Boolean) {
        releasePlayer()
        lastSavedProgressSec = -1L
        speechBuffer.reset()
        val player = ExoPlayer.Builder(this, LightweightSpeechRenderersFactory(this, speechBuffer)).build().apply {
            setMediaSource(payload.mediaSource(this@TvActivity))
            setPlaybackSpeed(payload.speed)
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY && activeHandoffId != null && !handoffStarted) {
                        handoffState = "ready"
                    } else if (playbackState == Player.STATE_ENDED && activeHandoffId != null) {
                        handoffState = "ended"
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (activeHandoffId != null) handoffState = "error"
                    syncStatus = "Playback error"
                }
            })
            if (payload.positionMs > 0L) seekTo(payload.positionMs)
            this.playWhenReady = playWhenReady
            prepare()
        }
        exo = player
        playerView.player = player
        session = MediaSession.Builder(this, player).build()
        if (payload.subtitlesVtt.isNotBlank()) {
            externalCaptions.replace(payload.captions())
        }
    }

    private fun releasePlayer() {
        session?.release(); session = null
        playerView.player = null
        exo?.release(); exo = null
    }

    private fun exitPlayer() {
        resolveJob?.cancel()
        syncJob?.cancel()
        activeMedia?.let { m ->
            val p = exo
            if (p != null && p.duration > 0L) {
                libraryStore.saveProgress(m, activeSeason, activeEpisodeNumber, currentPlayback?.title.orEmpty(), p.currentPosition, p.duration)
            }
        }
        releasePlayer()
        activeHandoffId = null
        handoffState = "idle"
        handoffStarted = false
        syncStatus = null
        syncBusy = false
        controlsVisible = false
        route = if (linkedSecret != null || guestMode) TvRoute.MAIN else TvRoute.PAIRING
    }

    /** Standalone TV Sync With Audio: works with phone closed/locked/unlinked AND keeps LAN nonce compatible! */
    private fun requestSubtitleSync() {
        val pb = currentPlayback ?: return
        val nonce = tvSecret()
        syncRequestNonce = nonce
        syncRequestedAt = SystemClock.elapsedRealtime()
        if (currentVtt.isBlank()) {
            syncStatus = "No subtitles"
            return
        }
        syncJob?.cancel()
        syncBusy = true
        syncStatus = "Syncing…"
        val posSec = (exo?.currentPosition ?: 0L) / 1000.0
        val durSec = (exo?.duration ?: 0L) / 1000.0
        syncJob = scope.launch {
            val outcome = standaloneSync.sync(
                playback = pb,
                currentVtt = currentVtt,
                positionSeconds = posSec,
                durationSeconds = durSec,
                speechBuffer = speechBuffer,
                onStatus = { status -> syncStatus = status },
            )
            syncBusy = false
            if (outcome != null) {
                currentVtt = outcome.syncedVtt
                externalCaptions.replace(
                    TvCaptions(
                        vtt = outcome.syncedVtt,
                        language = outcome.switchedOption?.languageCode ?: pb.subtitleLanguage,
                        size = pb.subtitleSize,
                        opacity = pb.subtitleOpacity,
                        offset = pb.subtitleOffset,
                    ),
                )
                syncRequestNonce = ""
                syncStatus = "Synced · ${outcome.label}"
                main.postDelayed({ if (!syncBusy) syncStatus = null }, 4_000L)
            } else {
                syncStatus = "Retry"
                main.postDelayed({ if (!syncBusy) syncStatus = null }, 3_500L)
            }
        }
    }

    private fun fetchOnlineSubtitles() {
        val media = activeMedia ?: return
        loadingSubtitles = true
        scope.launch {
            val lang = libraryStore.state.value.preferences.subtitleLanguage
            subtitleOptions = runCatching {
                catalog.searchSubtitles(media.type.route, media.id, activeSeason, activeEpisodeNumber, lang)
            }.getOrDefault(emptyList())
            loadingSubtitles = false
        }
    }

    private fun applyOnlineSubtitle(option: TvSubtitleOption) {
        scope.launch {
            val vtt = runCatching { catalog.downloadSubtitleVtt(option) }.getOrNull().orEmpty()
            if (vtt.isNotBlank()) {
                currentVtt = vtt
                val prefs = libraryStore.state.value.preferences
                externalCaptions.replace(TvCaptions(vtt, option.languageCode, prefs.subtitleSize, prefs.subtitleOpacity, 0))
                syncStatus = option.languageName
                main.postDelayed({ if (!syncBusy) syncStatus = null }, 2_500L)
            }
        }
    }

    private fun computeNextEpisodeRef(): TvEpisodeRef? {
        currentPlayback?.nextEpisode?.let { return it }
        if (activeMedia?.type != TvMediaType.TV || activeEpisodeNumber <= 0) return null
        val next = activeEpisodes
            .filter { it.season > activeSeason || (it.season == activeSeason && it.number > activeEpisodeNumber) }
            .minWithOrNull(compareBy({ it.season }, { it.number }))
            ?: return null
        return TvEpisodeRef(next.season, next.number, next.title, next.stillUrl)
    }

    private fun playNextEpisode() {
        val next = computeNextEpisodeRef() ?: return
        val media = activeMedia ?: return
        startStandaloneMedia(media, next.season, next.episode, next.title, activeEpisodes)
    }

    private fun loadHome() {
        if (homeLoading) return
        homeLoading = true
        scope.launch {
            runCatching { catalog.fetchHome() }.onSuccess { homeFeed = it }
            homeLoading = false
        }
    }

    private fun performUnlink() {
        prefs.edit().remove("secret").apply()
        linkedSecret = null
        guestMode = false
        libraryStore.clear()
        rotatePairingCredentials()
        refreshNsdPairingFlag()
        if (route != TvRoute.PLAYER) route = TvRoute.PAIRING
    }

    private fun rotatePairingCredentials() {
        pairingSecret = tvPairingSecret()
        pairingPin = tvPairingPin()
        pairingExpires = SystemClock.elapsedRealtime() + 5 * 60_000L
        failedPinAttempts = 0
    }

    private fun refreshNsdPairingFlag() {
        runCatching { nsdRegistration?.let { nsdManager?.unregisterService(it) } }
        nsdRegistration = null
        receiver?.fingerprint?.let(::registerNsd)
    }

    private fun buildQrPayload(): String {
        val fp = receiverFingerprint ?: return "ALIFLIX2:127.0.0.1:::"
        val ip = localIpv4Address() ?: "127.0.0.1"
        return TvEndpoint(ip, TV_PORT, fp, pairingSecret).encodeQr()
    }

    private fun localIpv4Address(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    private fun showControls() {
        controlsVisible = true
        externalCaptions.setControlsVisible(true)
        scheduleHideControls()
    }

    private fun hideControls() {
        controlsVisible = false
        externalCaptions.setControlsVisible(false)
        hideControlsRunnable?.let(main::removeCallbacks)
    }

    private fun toggleControls() {
        if (controlsVisible) hideControls() else showControls()
    }

    private fun scheduleHideControls() {
        hideControlsRunnable?.let(main::removeCallbacks)
        val task = Runnable { hideControls() }
        hideControlsRunnable = task
        main.postDelayed(task, 5_000L)
    }

    /** Used by TvHandoffTest to verify external captions rendered on screen. */
    internal fun externalCaptionText(): List<String> = externalCaptions.visibleText()
}
