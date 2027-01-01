@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewStartUpConfig
import androidx.webkit.WebViewStartUpResult
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewStartupException
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.Coil
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.size.Precision
import com.aliflix.tv.data.*
import com.aliflix.tv.playback.TvProviderCycleTracker
import com.aliflix.tv.playback.tvProviderFamily
import com.aliflix.tv.playback.TvStandaloneSubtitleSync
import com.aliflix.tv.playback.TvSubtitleSyncStore
import com.aliflix.tv.playback.TvStreamResolver
import com.aliflix.tv.playback.TvReplayCache
import com.aliflix.tv.playback.TvPlaybackKey
import com.aliflix.tv.playback.attemptOrNull
import com.aliflix.tv.ui.*
import com.aliflix.tvlink.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.channels.ReceiveChannel
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

private enum class TvRoute {
    PAIRING,
    MAIN,
    PLAYER,
    LIVE_TV_PLAYER,
}

private sealed interface TvOverlayRoute {
    data class Detail(val media: TvMedia) : TvOverlayRoute
    data class Person(val person: TvPerson) : TvOverlayRoute
}

private enum class TvConfirmAction {
    UNLINK,
    CLEAR_HISTORY,
}

class TvApplication : android.app.Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        // Move Chromium initialization off the first Play press on non-constrained TVs.
        // Low-RAM (<= 1 GB) TVs defer Chromium until a WebView fallback is actually needed.
        if (!TvDeviceProfile.get(this).isConstrainedTv) {
            val config = WebViewStartUpConfig.Builder(Dispatchers.IO.asExecutor()).build()
            runCatching {
                WebViewCompat.startUpWebView(this, config,
                    object : WebViewOutcomeReceiver<WebViewStartUpResult, WebViewStartupException> {
                        override fun onResult(result: WebViewStartUpResult) = Unit
                        override fun onError(error: WebViewStartupException) {
                            android.util.Log.w("AliflixTV", "WebView startup unavailable")
                        }
                    })
            }
        }
    }

    override fun newImageLoader(): ImageLoader {
        val profile = TvDeviceProfile.get(this)
        return ImageLoader.Builder(this)
            .memoryCache { MemoryCache.Builder(this).maxSizePercent(profile.coilMemoryPercent).build() }
            .diskCache { DiskCache.Builder().directory(File(cacheDir, "tv_images")).maxSizeBytes(profile.coilDiskBytes).build() }
            .bitmapConfig(Bitmap.Config.RGB_565)
            .allowRgb565(true)
            .precision(Precision.INEXACT)
            .crossfade(false)
            .build()
    }
}

class TvActivity : ComponentActivity() {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var deviceProfile: TvDeviceProfile
    private lateinit var libraryStore: TvLibraryStore
    private lateinit var liveTvFavoritesStore: com.aliflix.tvlink.livetv.LiveTvFavoritesStore
    private lateinit var famelackRepository: com.aliflix.tvlink.livetv.FamelackRepository
    private lateinit var catalog: TvCatalogClient
    private val replay = TvReplayCache(SystemClock::elapsedRealtime)
    private val providerCycle = TvProviderCycleTracker()
    private var activeStreamEntry: Pair<TvPlaybackKey, Pair<String, TvStream>>? = null
    private var warmup: Warmup? = null
    @Volatile private var resolverCreated = false
    private val streamResolver by lazy {
        resolverCreated = true
        TvStreamResolver(this)
    }
    private val syncStore by lazy { TvSubtitleSyncStore(applicationContext) }
    internal var subtitleSearch: suspend (TvMedia, Int, Int, String) -> List<TvSubtitleOption> = { media, s, e, code ->
        coroutineScope {
            val workerJob = async { attemptOrNull { catalog.searchSubtitles(media.type.route, media.id, s, e, code) }.orEmpty() }
            val flixerJob = async { attemptOrNull { catalog.searchFlixerSubtitles(media.type.route, media.id, s, e) }.orEmpty() }
            workerJob.await() + flixerJob.await()
        }
    }
    internal var subtitleDownload: suspend (TvSubtitleOption, Int, Int) -> String = { option, s, e ->
        catalog.downloadSubtitleVtt(option, s, e)
    }
    private lateinit var updater: TvUpdater

    private var receiver: TvReceiver? = null
    private var localAddress by mutableStateOf<String?>(null)
    private var receiverFingerprint by mutableStateOf<String?>(null)
    private var discovery: TvDiscoveryResponder? = null
    private var nsdManager: NsdManager? = null
    private var nsdRegistration: NsdManager.RegistrationListener? = null
    private var lastSavedProgressSec = -1L

    internal lateinit var engine: TvPlayerEngine
    private val exo get() = if (::engine.isInitialized) engine.player else null
    private var foreground = false
    private var resumeOnStart = false
    private var playbackScope: CoroutineScope? = null
    private var subtitleJob: Job? = null
    private var subtitlePrefetch: Deferred<List<TvSubtitleOption>>? = null
    private var captionTrack: TvCaptionTrack? = null
    private var captionsEnabled by mutableStateOf(false)
    private var statusJob: Job? = null
    private var trickplayJob: Job? = null
    private var linkJob: Job? = null
    private var drawerSeasonJob: Job? = null
    private var libraryReady by mutableStateOf(false)
    internal var hasCaptions by mutableStateOf(false)
    private var playerTitle by mutableStateOf("")
    private var seekPending = 0L
    private var seekAccumulatedDelta = 0L
    private var lastSeekTime = 0L
    private val commitSeek = Runnable {
        exo?.seekTo(seekPending)
        externalCaptions.render(seekPending)
        lastSeekTime = 0L
    }
    private lateinit var playerView: PlayerView
    private lateinit var externalCaptions: TvExternalCaptions

    private fun ensurePlayerReady() {
        if (::playerView.isInitialized && ::externalCaptions.isInitialized && ::engine.isInitialized) return
        playerView = PlayerView(this).apply {
            useController = false
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        externalCaptions = TvExternalCaptions(playerView.subtitleView!!)
        engine = TvPlayerEngine(
            context = this,
            view = playerView,
            constrained = deviceProfile.isConstrainedTv,
            onFailure = { error -> recoverPlayback(error = error, reason = "player_error") },
            onEmbeddedCues = { seen -> if (seen) embeddedCueSeen = true },
        )
    }

    // Pairing & link state
    private val prefs by lazy { getSharedPreferences("tv-link", Context.MODE_PRIVATE) }
    private var pairingSecret by mutableStateOf(tvPairingSecret())
    private var pairingPin by mutableStateOf(tvPairingPin())
    private var pairingExpires = 0L
    private var failedPinAttempts = 0
    private var linkedSecret by mutableStateOf<String?>(null)
    private var guestMode by mutableStateOf(false)
    private var pairingFromSettings by mutableStateOf(false)
    private var pairingStatus by mutableStateOf<String?>(null)

    // Active playback & handoff session state
    private var activeHandoffId: String? = null
    private var handoffState = "idle"
    private var handoffStarted = false
    private var lastPhoneCaptions: TvCaptions? = null
    private var syncRequestNonce = ""
    private var phoneSyncAcked = false
    private var selectedSubtitleLanguage by mutableStateOf("en")
    private var currentPlayback by mutableStateOf<TvPlayback?>(null)
    private var activeSubtitleOptionId: String? = null
    private var activeMedia by mutableStateOf<TvMedia?>(null)
    private var availableSeasons by mutableStateOf<List<Int>>(emptyList())
    private var selectedDrawerSeason by mutableIntStateOf(1)
    private var loadingDrawerSeason by mutableStateOf(false)
    private var activeEpisodes by mutableStateOf<List<TvEpisode>>(emptyList())
    private var activeSkipSegments by mutableStateOf<List<TvSkipSegment>>(emptyList())
    private var activeSeason by mutableIntStateOf(0)
    private var activeEpisodeNumber by mutableIntStateOf(0)

    // Navigation & UI state (hoisted so Back from Detail/Person preserves exact state)
    private val searchState = TvSearchState()
    private val mySpaceState = TvMySpaceState()
    private val liveTvState = TvLiveTvState()
    private var activeLiveChannel by mutableStateOf<com.aliflix.tvlink.livetv.LiveTvChannel?>(null)
    private var activeLiveCountryName by mutableStateOf("")
    private var activeLiveQueue by mutableStateOf<List<com.aliflix.tvlink.livetv.LiveTvChannel>>(emptyList())
    private var route by mutableStateOf(TvRoute.PAIRING)
    private var activeTab by mutableStateOf(TvNavTab.HOME)
    private var overlayStack by mutableStateOf<List<TvOverlayRoute>>(emptyList())
    private var navBarFocused by mutableStateOf(false)
    private var homeFeed by mutableStateOf<TvHomeFeed?>(null)
    private var homeLoading by mutableStateOf(false)
    private var confirmAction by mutableStateOf<TvConfirmAction?>(null)
    private var updateUi by mutableStateOf(TvUpdateUi())
    private var cacheCleared by mutableStateOf(false)

    // Player HUD state
    private var controlsVisible by mutableStateOf(false)
    private var playerDrawer by mutableStateOf<String?>(null)
    private var nextOverlayVisible = false
    private var isPlaying by mutableStateOf(false)
    private var isEnded by mutableStateOf(false)
    private var buffering by mutableStateOf(false)
    private var positionMs by mutableLongStateOf(0L)
    private var bufferedMs by mutableLongStateOf(0L)
    private var durationMs by mutableLongStateOf(0L)
    private var trickplayLabel by mutableStateOf<String?>(null)
    internal var syncStatus by mutableStateOf<String?>(null)
    internal var syncApplied = false
    private var activeCorrection: com.aliflix.app.player.AudioSubtitleCorrection? = null
    internal var syncBusy by mutableStateOf(false)
    internal var playbackError by mutableStateOf<String?>(null)
    private var lastPlayRequest: (() -> Unit)? = null
    private var subtitleOptions = emptyList<TvSubtitleOption>()
    private var allSubtitleOptions = emptyList<TvSubtitleOption>()
    private var loadingSubtitles by mutableStateOf(false)
    private var hideControlsRunnable: Runnable? = null
    internal lateinit var sources: (TvMedia, Int, Int, String?, Boolean, Set<String>, Set<String>) -> Flow<Pair<String, TvStream>>
    private var recover: (() -> Unit)? = null
    private var played = false
    private var playedState by mutableStateOf(false)
    private var bufferSince = 0L
    private var frozenSince = 0L
    private var healthyReadySince = 0L
    private var lastObservedPos = -1L
    private val softRestartTimes = ArrayDeque<Long>()
    private var prematureEndedCount = 0
    private var embeddedCueSeen = false
    private var embeddedCueWatchdogJob: Job? = null
    private var dismissNext by mutableIntStateOf(0)
    private var introVisible = false
    private var syncJob: Job? = null
    private var tickerRunning = false
    private var tvNetworkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var tvLastValidatedHandle = -1L
    @Volatile private var tvNetworkLostPending = false
    private var lastFailedSourceLabel: String? = null
    private var lastFailedSourceUrl: String = ""

    private val ticker = object : Runnable {
        override fun run() {
            val p = exo
            if (p != null && route == TvRoute.PLAYER) {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val dur = p.duration.coerceAtLeast(0L)
                val buf = p.bufferedPosition.coerceAtLeast(pos)
                val needsClock = controlsVisible || trickplayLabel != null || activeMedia?.type == TvMediaType.TV
                if (lastSeekTime == 0L && (needsClock || !p.isPlaying) &&
                    (kotlin.math.abs(positionMs - pos) >= 400L || !p.isPlaying)) {
                    positionMs = pos
                }
                if (controlsVisible) bufferedMs = if (dur > 0L) buf.coerceAtMost(dur) else buf
                durationMs = dur
                isPlaying = p.isPlaying
                isEnded = p.playbackState == Player.STATE_ENDED
                buffering = p.playbackState == Player.STATE_BUFFERING
                if (activeHandoffId != null && handoffStarted) handoffState = if (isEnded) "ended" else "playing"
                if (p.isPlaying && !played) {
                    played = true
                    playedState = true
                    activeMedia?.let(libraryStore::markPlayed)
                }
                externalCaptions.render(pos)
                val now = SystemClock.elapsedRealtime()
                when {
                    buffering && p.playWhenReady -> {
                        frozenSince = 0L
                        healthyReadySince = 0L
                        if (bufferSince == 0L) bufferSince = now
                        if (now - bufferSince >= 12_000L) {
                            bufferSince = 0L
                            tickerRunning = false
                            recoverPlayback(reason = "buffering_timeout")
                            return
                        }
                    }
                    p.playbackState == Player.STATE_READY && p.playWhenReady && p.isPlaying -> {
                        bufferSince = 0L
                        val lastFrame = engine.lastVideoFrameAtMs
                        val frameFrozen = lastFrame > 0L && now - lastFrame >= 8_000L
                        val posFrozen = if (lastObservedPos >= 0L && kotlin.math.abs(pos - lastObservedPos) < 100L) {
                            healthyReadySince = 0L
                            if (frozenSince == 0L) frozenSince = now
                            now - frozenSince >= 8_000L
                        } else {
                            if (lastObservedPos >= 0L) {
                                if (healthyReadySince == 0L) healthyReadySince = now
                                if (now - healthyReadySince >= 20_000L) {
                                    prematureEndedCount = 0
                                    activeMedia?.let { activeM ->
                                        val ck = if (activeM.type == TvMediaType.TV) "${activeM.key}:s$activeSeason:e$activeEpisodeNumber" else activeM.key
                                        providerCycle.resetRefreshHistory(ck)
                                    }
                                    healthyReadySince = now
                                }
                            }
                            lastObservedPos = pos
                            frozenSince = 0L
                            false
                        }
                        if (frameFrozen || posFrozen) {
                            val why = if (frameFrozen) "frozen_video_frame" else "frozen_ready"
                            frozenSince = 0L
                            healthyReadySince = 0L
                            lastObservedPos = -1L
                            tickerRunning = false
                            recoverPlayback(reason = why)
                            return
                        }
                    }
                    p.playbackState == Player.STATE_ENDED && dur > 120_000L && pos < dur - 25_000L && prematureEndedCount < 2 -> {
                        bufferSince = 0L
                        frozenSince = 0L
                        healthyReadySince = 0L
                        prematureEndedCount++
                        android.util.Log.w("AliflixTV", "premature_ended pos=$pos dur=$dur attempt=$prematureEndedCount")
                        tickerRunning = false
                        recoverPlayback(reason = "premature_ended")
                        return
                    }
                    else -> {
                        bufferSince = 0L
                        frozenSince = 0L
                        healthyReadySince = 0L
                    }
                }
                val sec = pos / 1000L
                if (played && dur > 0 && sec > 0 && (lastSavedProgressSec < 0 || kotlin.math.abs(sec - lastSavedProgressSec) >= 10)) {
                    savePosition()
                }
                main.postDelayed(this, when {
                    hasCaptions && isPlaying -> 80L
                    controlsVisible || buffering -> 250L
                    else -> 500L
                })
            } else {
                tickerRunning = false
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deviceProfile = TvDeviceProfile.get(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        scope.launch {
            val store = withContext(Dispatchers.IO) {
                com.aliflix.tv.playback.TvProviderHealth.initialize(applicationContext)
                TvLibraryStore(applicationContext)
            }
            libraryStore = store
            libraryReady = true
            if (foreground) startLinkServices()
        }
        liveTvFavoritesStore = com.aliflix.tvlink.livetv.LiveTvFavoritesStore.get(applicationContext)
        famelackRepository = com.aliflix.tvlink.livetv.FamelackRepository(applicationContext)
        catalog = TvCatalogClient(this)
        sources = { media, s, e, preferred, lowQuality, excluded, excludedFamilies ->
            streamResolver.candidates(media, s, e, preferred, lowQuality, excluded, excludedFamilies) { item ->
                val detail = attemptOrNull { catalog.details(item, includeSeasons = false) }
                if (detail != null) item.enrichWith(detail.media).copy(imdbId = item.imdbId.ifBlank { detail.imdbId }) else item
            }
        }
        updater = TvUpdater(this) { state -> updateUi = state }
        updateUi = updater.state
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            if (cm != null) {
                val initCaps = cm.getNetworkCapabilities(cm.activeNetwork)
                val initValidated = initCaps != null &&
                    initCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    initCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (initValidated) {
                    tvLastValidatedHandle = cm.activeNetwork?.networkHandle ?: -1L
                    tvNetworkLostPending = false
                } else {
                    tvNetworkLostPending = true
                }
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        com.aliflix.tv.playback.TvProviderHealth.store.resetCooldowns()
                        com.aliflix.tv.playback.TvPlaybackHttp.evictStreamingConnections()
                    }
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        val handle = network.networkHandle
                        if (!validated) {
                            if (handle == tvLastValidatedHandle || tvLastValidatedHandle == -1L) {
                                tvNetworkLostPending = true
                            }
                            return
                        }
                        val recovered = tvNetworkLostPending || (tvLastValidatedHandle != -1L && tvLastValidatedHandle != handle)
                        tvLastValidatedHandle = handle
                        if (recovered) {
                            tvNetworkLostPending = false
                            com.aliflix.tv.playback.TvProviderHealth.store.resetCooldowns()
                            com.aliflix.tv.playback.TvPlaybackHttp.evictStreamingConnections()
                            main.post {
                                if (foreground && route == TvRoute.PLAYER && playbackError != null) {
                                    lastPlayRequest?.invoke()
                                }
                            }
                        }
                    }
                    override fun onLost(network: Network) {
                        if (tvLastValidatedHandle != -1L && network.networkHandle != tvLastValidatedHandle) return
                        tvNetworkLostPending = true
                        com.aliflix.tv.playback.TvPlaybackHttp.evictStreamingConnections()
                    }
                }
                cm.registerDefaultNetworkCallback(cb)
                tvNetworkCallback = cb
            }
        }

        linkedSecret = prefs.getString("secret", null)?.takeIf { it.isNotBlank() }
        guestMode = prefs.getBoolean("guestMode", false)
        rotatePairingCredentials()

        route = if (linkedSecret != null || guestMode) TvRoute.MAIN else TvRoute.PAIRING

        val navFocus = FocusRequester()
        val contentFocus = FocusRequester()

        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        confirmAction != null -> confirmAction = null
                        route == TvRoute.LIVE_TV_PLAYER -> {
                            activeLiveChannel = null
                            route = TvRoute.MAIN
                            activeTab = TvNavTab.LIVE_TV
                        }
                        route == TvRoute.PLAYER -> when {
                            playerDrawer != null -> changeDrawer(null)
                            nextOverlayVisible -> dismissNext++
                            controlsVisible -> hideControls()
                            else -> exitPlayer()
                        }
                        route == TvRoute.PAIRING && pairingFromSettings -> {
                            pairingFromSettings = false
                            route = TvRoute.MAIN
                            activeTab = TvNavTab.SETTINGS
                        }
                        overlayStack.isNotEmpty() -> {
                            overlayStack = overlayStack.dropLast(1)
                        }
                        route == TvRoute.MAIN && !navBarFocused -> {
                            runCatching { navFocus.requestFocus() }
                        }
                        route == TvRoute.MAIN && activeTab != TvNavTab.HOME -> {
                            activeTab = TvNavTab.HOME
                            runCatching { navFocus.requestFocus() }
                        }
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
            CompositionLocalProvider(LocalTvDeviceProfile provides deviceProfile) {
            AliflixTvTheme {
                if (!libraryReady) {
                    Box(Modifier.fillMaxSize().background(TvPalette.Background))
                    return@AliflixTvTheme
                }
                val library by libraryStore.state.collectAsState()
                val savedTabs = rememberSaveableStateHolder()
                LaunchedEffect(Unit) {
                    if (route == TvRoute.MAIN) loadHome()
                }
                LaunchedEffect(route, pairingSecret) {
                    if (route == TvRoute.PAIRING) {
                        delay((pairingExpires - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
                        rotatePairingCredentials()
                    }
                }
                val homeListState = rememberLazyListState()
                val hasUpdate = updateUi.hasAvailableUpdate

                LaunchedEffect(navBarFocused, activeTab, overlayStack.isEmpty()) {
                    if (navBarFocused && activeTab == TvNavTab.HOME && overlayStack.isEmpty() && homeListState.firstVisibleItemIndex > 0) {
                        homeListState.scrollToItem(0)
                    }
                }

                Box(Modifier.fillMaxSize().background(TvPalette.Background)) {
                    when (route) {
                        TvRoute.PAIRING -> TvPairingScreen(
                            qrPayload = buildQrPayload(),
                            pin = pairingPin,
                            statusLabel = pairingStatus,
                            onBrowseGuest = {
                                guestMode = true
                                prefs.edit().putBoolean("guestMode", true).apply()
                                pairingFromSettings = false
                                route = TvRoute.MAIN
                                activeTab = TvNavTab.HOME
                                loadHome()
                            },
                            onOpenSettings = {
                                guestMode = true
                                prefs.edit().putBoolean("guestMode", true).apply()
                                pairingFromSettings = false
                                route = TvRoute.MAIN
                                activeTab = TvNavTab.SETTINGS
                                loadHome()
                            },
                        )

                        TvRoute.MAIN -> {
                            val topOverlay = overlayStack.lastOrNull()
                            if (topOverlay != null) {
                                when (topOverlay) {
                                    is TvOverlayRoute.Detail -> TvDetailScreen(
                                        media = topOverlay.media,
                                        catalog = catalog,
                                        library = library,
                                        profile = deviceProfile,
                                        onBack = { overlayStack = overlayStack.dropLast(1) },
                                        onWarmPlayback = ::warmPlayback,
                                        onPlay = { m, s, e, title, eps, restart ->
                                            startStandaloneMedia(m, s, e, title, eps, restart)
                                        },
                                        onOpenDetail = { m -> overlayStack = overlayStack + TvOverlayRoute.Detail(m) },
                                        onOpenPerson = { p -> overlayStack = overlayStack + TvOverlayRoute.Person(p) },
                                        onToggleMyList = { m -> libraryStore.toggleMyList(m) },
                                        onToggleFavorite = { m -> libraryStore.toggleFavorite(m) },
                                    )
                                    is TvOverlayRoute.Person -> TvPersonScreen(
                                        person = topOverlay.person,
                                        catalog = catalog,
                                        profile = deviceProfile,
                                        onBack = { overlayStack = overlayStack.dropLast(1) },
                                        onOpenDetail = { m -> overlayStack = overlayStack + TvOverlayRoute.Detail(m) },
                                    )
                                }
                            } else {
                                Column(Modifier.fillMaxSize()) {
                                    TvTopNavBar(
                                        activeTab = activeTab,
                                        isLinked = linkedSecret != null,
                                        hasUpdate = hasUpdate,
                                        navFocusRequester = navFocus,
                                        contentFocusRequester = contentFocus,
                                        updateUi = updateUi,
                                        onActivateUpdate = { updater.activate { startActivity(it) } },
                                        onSelectTab = { tab ->
                                            activeTab = tab
                                            if (tab == TvNavTab.SETTINGS) cacheCleared = false
                                        },
                                        onFocusChanged = { navBarFocused = it },
                                    )
                                    Box(Modifier.weight(1f).fillMaxWidth()) {
                                        savedTabs.SaveableStateProvider(activeTab.name) {
                                            when (activeTab) {
                                                TvNavTab.HOME -> TvHomeScreen(
                                                    feed = homeFeed,
                                                    loading = homeLoading,
                                                    library = library,
                                                    profile = deviceProfile,
                                                    listState = homeListState,
                                                    navFocusRequester = navFocus,
                                                    contentFocusRequester = contentFocus,
                                                    onWarmPlayback = ::warmHero,
                                                    onPlay = { m -> startStandaloneMedia(m) },
                                                    onOpenDetail = { m -> overlayStack = overlayStack + TvOverlayRoute.Detail(m) },
                                                    onToggleMyList = { m -> libraryStore.toggleMyList(m) },
                                                    onRetryHome = { loadHome() },
                                                    onOpenLiveTv = { activeTab = TvNavTab.LIVE_TV },
                                                )
                                                TvNavTab.LIVE_TV -> {
                                                    val liveFavs by liveTvFavoritesStore.favorites.collectAsState()
                                                    TvLiveTvScreen(
                                                        state = liveTvState,
                                                        repository = famelackRepository,
                                                        favorites = liveFavs,
                                                        navFocusRequester = navFocus,
                                                        contentFocusRequester = contentFocus,
                                                        onToggleFavorite = { ch, countryName ->
                                                            liveTvFavoritesStore.toggle(ch, countryName)
                                                        },
                                                        onPlayChannel = { ch, countryName, queue ->
                                                            activeLiveChannel = ch
                                                            activeLiveCountryName = countryName
                                                            activeLiveQueue = queue
                                                            route = TvRoute.LIVE_TV_PLAYER
                                                        },
                                                    )
                                                }
                                                TvNavTab.SEARCH -> TvSearchScreen(
                                                    state = searchState,
                                                    catalog = catalog,
                                                    homeFeed = homeFeed,
                                                    library = library,
                                                    profile = deviceProfile,
                                                    navFocusRequester = navFocus,
                                                    contentFocusRequester = contentFocus,
                                                    onOpenDetail = { m -> overlayStack = overlayStack + TvOverlayRoute.Detail(m) },
                                                    onOpenPerson = { p -> overlayStack = overlayStack + TvOverlayRoute.Person(p) },
                                                )
                                                TvNavTab.MY_SPACE -> TvMySpaceScreen(
                                                    state = mySpaceState,
                                                    library = library,
                                                    profile = deviceProfile,
                                                    navFocusRequester = navFocus,
                                                    contentFocusRequester = contentFocus,
                                                    onOpenDetail = { m -> overlayStack = overlayStack + TvOverlayRoute.Detail(m) },
                                                    onPlay = { m -> startStandaloneMedia(m) },
                                                    onRemoveItem = { tab, m ->
                                                        when (tab) {
                                                            TvSpaceTab.RECENT -> libraryStore.removeRecent(m.key)
                                                            TvSpaceTab.MY_LIST -> libraryStore.toggleMyList(m)
                                                            TvSpaceTab.FAVORITES -> libraryStore.toggleFavorite(m)
                                                        }
                                                    },
                                                    onRequestClearHistory = { confirmAction = TvConfirmAction.CLEAR_HISTORY },
                                                )
                                                TvNavTab.SETTINGS -> TvSettingsScreen(
                                                    preferences = library.preferences,
                                                    updateUi = updateUi,
                                                    isLinked = linkedSecret != null,
                                                    deviceIp = localAddress.orEmpty(),
                                                    cacheCleared = cacheCleared,
                                                    navFocusRequester = navFocus,
                                                    contentFocusRequester = contentFocus,
                                                    onActivateUpdate = { updater.activate { startActivity(it) } },
                                                    onCheckUpdate = { updater.check() },
                                                    onUpdatePrefs = { transform -> libraryStore.updatePreferences(transform) },
                                                    onOpenPairing = {
                                                        rotatePairingCredentials()
                                                        pairingFromSettings = true
                                                        route = TvRoute.PAIRING
                                                    },
                                                    onRequestUnlink = { confirmAction = TvConfirmAction.UNLINK },
                                                    onClearImageCache = {
                                                        val loader = Coil.imageLoader(this@TvActivity)
                                                        loader.memoryCache?.clear()
                                                        scope.launch(Dispatchers.IO) {
                                                            @OptIn(coil.annotation.ExperimentalCoilApi::class)
                                                            runCatching { loader.diskCache?.clear() }
                                                        }
                                                        cacheCleared = true
                                                    },
                                                    onRequestClearHistory = { confirmAction = TvConfirmAction.CLEAR_HISTORY },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        TvRoute.LIVE_TV_PLAYER -> {
                            val ch = activeLiveChannel
                            if (ch == null) {
                                route = TvRoute.MAIN
                            } else {
                                val liveFavs by liveTvFavoritesStore.favorites.collectAsState()
                                val favIds = remember(liveFavs) { liveFavs.mapTo(HashSet()) { it.channel.id } }
                                TvLiveTvPlayerScreen(
                                    channel = ch,
                                    countryName = activeLiveCountryName,
                                    channels = activeLiveQueue,
                                    favoriteIds = favIds,
                                    onToggleFavorite = { c, countryName ->
                                        liveTvFavoritesStore.toggle(c, countryName)
                                    },
                                    onSelectChannel = { next ->
                                        activeLiveChannel = next
                                        if (liveTvState.panel == TvLiveTvPanel.FAVORITES) {
                                            liveFavs.firstOrNull { it.channel.id == next.id }?.countryName?.let {
                                                activeLiveCountryName = it
                                            }
                                        }
                                    },
                                    onBack = {
                                        activeLiveChannel = null
                                        route = TvRoute.MAIN
                                        activeTab = TvNavTab.LIVE_TV
                                    },
                                )
                            }
                        }

                        TvRoute.PLAYER -> {
                            val pb = currentPlayback
                            val nextEp = remember(pb, activeEpisodes, activeMedia) { computeNextEpisodeRef() }
                            val outro = pb?.outroStartMs?.takeIf { it >= 0 }
                                ?: activeSkipSegments.firstOrNull { it.isOutro }?.startMs ?: -1L
                            val intro = activeSkipSegments.firstOrNull { !it.isOutro }
                            val showSkip = (intro != null && positionMs in intro.startMs until intro.endMs) ||
                                (pb != null && pb.introStartMs >= 0 && pb.introEndMs > pb.introStartMs && positionMs in pb.introStartMs until pb.introEndMs)
                            val artUrl = activeMedia?.heroUrl(deviceProfile.heroTmdbSize).orEmpty()
                            TvPlayerScreen(
                                playerView = playerView,
                                title = playerTitle,
                                artworkUrl = artUrl,
                                profile = deviceProfile,
                                tracks = engine.tracks,
                                playback = pb,
                                selectedVideoHeight = engine.selectedVideoHeight,
                                onSelectVideoQuality = ::selectVideoQuality,
                                onSwitchSource = ::switchToNextSource,
                                onPlaybackChange = ::changePlayback,
                                onTrack = ::selectTrack,
                                onLanguage = ::chooseLanguage,
                                language = selectedSubtitleLanguage,
                                dismissNext = dismissNext,
                                onIntroVisibleChanged = { introVisible = it },
                                subtitleBadge = activeMedia
                                    ?.takeIf { it.type == TvMediaType.TV && activeEpisodeNumber > 0 }
                                    ?.let { "S$activeSeason E$activeEpisodeNumber" }
                                    ?.takeUnless { badge -> playerTitle.endsWith(badge) },
                                isPlaying = isPlaying,
                                isEnded = isEnded,
                                buffering = buffering,
                                playedOnce = playedState,
                                positionMs = positionMs,
                                bufferedMs = bufferedMs,
                                durationMs = durationMs,
                                trickplayLabel = trickplayLabel,
                                controlsVisible = controlsVisible,
                                drawerOpen = playerDrawer,
                                onDrawerChange = ::changeDrawer,
                                syncStatus = syncStatus,
                                phoneHandoff = activeHandoffId != null,
                                syncBusy = syncBusy,
                                hasCaptions = hasCaptions,
                                captionsEnabled = captionsEnabled,
                                showSkipIntro = showSkip,
                                nextEpisode = nextEp,
                                outroStartMs = outro,
                                autoPlayNext = library.preferences.playNextEpisode,
                                availableSeasons = availableSeasons,
                                selectedDrawerSeason = selectedDrawerSeason,
                                loadingDrawerSeason = loadingDrawerSeason,
                                onSelectDrawerSeason = ::loadDrawerSeason,
                                episodes = activeEpisodes,
                                progressMap = library.progress,
                                mediaKey = activeMedia?.key.orEmpty(),
                                currentSeason = activeSeason,
                                currentEpisodeNumber = activeEpisodeNumber,
                                loadingSubtitles = loadingSubtitles,
                                playbackError = playbackError,
                                canSwitchSourceOnError = activeMedia != null,
                                onRetryPlayback = { lastPlayRequest?.invoke() },
                                onNextOverlayVisibleChanged = { nextOverlayVisible = it },
                                onBack = { exitPlayer() },
                                onPlayPause = ::togglePlay,
                                onSeekBy = ::seekBy,
                                onSyncSubtitles = { requestSubtitleSync() },
                                onOpenSubtitles = { if (captionsEnabled && !hasCaptions) fetchOnlineSubtitles() },
                                onDisableSubtitles = { selectTrack(C.TRACK_TYPE_TEXT, null) },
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

                    when (confirmAction) {
                        TvConfirmAction.UNLINK -> TvConfirmOverlay(
                            title = "Unlink TV?",
                            confirmLabel = "Unlink",
                            destructive = true,
                            onConfirm = {
                                confirmAction = null
                                performUnlink()
                            },
                            onDismiss = { confirmAction = null },
                        )
                        TvConfirmAction.CLEAR_HISTORY -> TvConfirmOverlay(
                            title = "Clear Watch History?",
                            confirmLabel = "Clear",
                            destructive = true,
                            onConfirm = {
                                confirmAction = null
                                libraryStore.clearHistory()
                            },
                            onDismiss = { confirmAction = null },
                        )
                        null -> Unit
                    }
                }
            }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        if (::playerView.isInitialized) playerView.onResume()
        if (libraryReady) startLinkServices()
        main.post { if (!isDestroyed) updater.check() }
        if (route == TvRoute.PLAYER && ::engine.isInitialized && engine.ready && (activeHandoffId == null || handoffStarted)) {
            startPlayerTicker()
            if (resumeOnStart) exo?.play()
        }
        resumeOnStart = false
    }

    override fun onResume() {
        super.onResume()
        updater.onResume { startActivity(it) }
    }

    override fun onStop() {
        foreground = false
        cancelWarmup()
        resumeOnStart = exo?.playWhenReady == true
        exo?.pause()
        if (::playerView.isInitialized) playerView.onPause()
        savePosition()
        stopPlayerTicker()
        stopLinkServices()
        super.onStop()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            replay.clear()
            activeStreamEntry = null
            cancelWarmup()
            if (resolverCreated) streamResolver.clearCaches()
            runCatching { Coil.imageLoader(this).memoryCache?.clear() }
        }
    }

    override fun onDestroy() {
        tvNetworkCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        tvNetworkCallback = null
        stopPlayerTicker()
        playbackScope?.cancel()
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        if (::engine.isInitialized) engine.release()
        if (resolverCreated) streamResolver.clearCaches()
        if (libraryReady) libraryStore.close()
        stopLinkServices()
        updater.close()
        super.onDestroy()
    }

    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (route == TvRoute.PLAYER && event.action == KeyEvent.ACTION_UP && lastSeekTime != 0L &&
            event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND)) {
            main.removeCallbacks(commitSeek)
            main.postDelayed(commitSeek, 80L)
            return true
        }
        if (route == TvRoute.PLAYER && event.action == KeyEvent.ACTION_DOWN && confirmAction == null) {
            if (playbackError != null) return super.dispatchKeyEvent(event)
            val key = event.keyCode
            if (!engine.ready || (activeHandoffId != null && !handoffStarted)) {
                if (key in REMOTE_KEYS) return true
                return super.dispatchKeyEvent(event)
            }
            if (controlsVisible && playerDrawer == null) scheduleHideControls()
            when (key) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (!controlsVisible && !nextOverlayVisible) {
                        val step = tvSeekStep(event.repeatCount)
                        seekBy(if (key == KeyEvent.KEYCODE_DPAD_LEFT) -step else step, fromHiddenControls = true)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (!controlsVisible && !nextOverlayVisible && !introVisible) {
                        if (event.repeatCount == 0) togglePlay()
                        showControls()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU -> {
                    if (!controlsVisible) {
                        if (nextOverlayVisible) dismissNext++
                        showControls()
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (event.repeatCount == 0) togglePlay(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { exo?.pause(); showControls(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { play(); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(15_000L, fromHiddenControls = !controlsVisible); return true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-15_000L, fromHiddenControls = !controlsVisible); return true }
                KeyEvent.KEYCODE_MEDIA_NEXT -> { if (event.repeatCount == 0) playNextEpisode(); return true }
                KeyEvent.KEYCODE_MEDIA_STOP -> { exitPlayer(); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun play() {
        exo?.let {
            if (it.playbackState == Player.STATE_ENDED) it.seekTo(0)
            it.play()
        }
        scheduleHideControls()
    }

    private fun togglePlay() {
        if (exo?.playWhenReady == true && exo?.playbackState != Player.STATE_ENDED) exo?.pause() else play()
        scheduleHideControls()
    }

    private fun seekBy(delta: Long, fromHiddenControls: Boolean = false) {
        val p = exo ?: return
        if (!p.isCurrentMediaItemSeekable || p.duration <= 0L) return
        val base = if (lastSeekTime == 0L) p.currentPosition else seekPending
        seekPending = (base + delta).coerceIn(0L, p.duration)
        if (seekPending == base) return
        positionMs = seekPending
        lastSeekTime = SystemClock.elapsedRealtime()
        main.removeCallbacks(commitSeek)
        main.postDelayed(commitSeek, 220L)
        if (fromHiddenControls || !controlsVisible) {
            seekAccumulatedDelta += seekPending - base
            val sec = seekAccumulatedDelta / 1000L
            trickplayLabel = if (sec >= 0) "+${sec} s" else "${sec} s"
            trickplayJob?.cancel()
            trickplayJob = scope.launch {
                delay(1_200L)
                seekAccumulatedDelta = 0L
                trickplayLabel = null
            }
        } else {
            scheduleHideControls()
        }
    }

    private fun changeDrawer(value: String?) {
        playerDrawer = value
        playerView.subtitleView?.visibility = if (value == "subs") android.view.View.INVISIBLE else android.view.View.VISIBLE
        if (value == null) scheduleHideControls() else hideControlsRunnable?.let(main::removeCallbacks)
    }

    private companion object {
        val REMOTE_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_UP,
        )
    }

    private fun startPlayerTicker() {
        if (tickerRunning) return
        tickerRunning = true
        main.post(ticker)
    }

    private fun stopPlayerTicker() {
        tickerRunning = false
        main.removeCallbacks(ticker)
    }

    private fun startLinkServices() {
        if (linkJob?.isActive == true) return
        linkJob = scope.launch {
            while (isActive) {
                if (receiver == null) {
                    var pending: TvReceiver? = null
                    try {
                        withContext(Dispatchers.IO) {
                            pending = TvReceiver(applicationContext) { command ->
                                val task = FutureTask {
                                    if (foreground) handleCommand(command) else JSONObject().put("state", "busy")
                                }
                                main.post(task)
                                try {
                                    task.get(5, TimeUnit.SECONDS)
                                } catch (_: Exception) {
                                    task.cancel(false)
                                    JSONObject().put("state", "busy")
                                }
                            }
                        }
                        val rx = pending
                        if (rx != null) {
                            receiver = rx
                            pending = null
                            receiverFingerprint = rx.fingerprint
                        }
                    } catch (_: Exception) {
                        ensureActive()
                    } finally {
                        pending?.close()
                    }
                }
                val rx = receiver
                if (rx != null && discovery == null) {
                    runCatching {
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
                localAddress = withContext(Dispatchers.IO) { localIpv4Address() }
                pairingStatus = if (localAddress == null || receiver == null) "Offline" else null
                delay(10_000L)
            }
        }
    }

    private fun stopLinkServices() {
        linkJob?.cancel()
        linkJob = null
        localAddress = null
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
            prefs.edit().putString("secret", minted).putBoolean("guestMode", false).apply()
            linkedSecret = minted
            guestMode = false
            pairingFromSettings = false
            failedPinAttempts = 0
            pairingStatus = null
            if (route == TvRoute.PAIRING) {
                route = TvRoute.MAIN
                activeTab = TvNavTab.HOME
                loadHome()
            }
            refreshNsdPairingFlag()
            return JSONObject().put("state", "paired").put("secret", minted)
        }

        val saved = linkedSecret
        if (saved == null || !secretsEqual(secret, saved)) {
            return JSONObject().put("state", "unlinked")
        }
        if (cmd in setOf("status", "start", "cancel", "caption-status", "captions") &&
            req.optString("id") != activeHandoffId
        ) return JSONObject().put("state", "idle")
        return when (cmd) {
            "ping" -> JSONObject().put("state", "linked")
            "unlink" -> {
                performUnlink()
                JSONObject().put("state", "unlinked")
            }
            "sync-state" -> {
                val accepted = runCatching {
                    val state = TvSyncPayload.parse(req.getJSONObject("state"))
                    libraryStore.applySync(state)
                    if (state.liveTvFavorites.isNotEmpty()) {
                        liveTvFavoritesStore.mergeJson(state.liveTvFavorites)
                    }
                    homeFeed?.let { feed ->
                        libraryStore.enrichFromCatalog(feed.hero + feed.rails.flatMap { it.items })
                    }
                }
                JSONObject().put("state", if (accepted.isSuccess) "accepted" else "rejected")
            }
            "pull-state" -> JSONObject().put(
                "state",
                "ok",
            ).put(
                "data",
                libraryStore.exportPayload()
                    .copy(liveTvFavorites = if (::liveTvFavoritesStore.isInitialized) liveTvFavoritesStore.exportJson() else emptyList())
                    .json(),
            )
            "prepare" -> {
                val id = req.optString("id")
                if (id.isBlank()) return JSONObject().put("state", "rejected")
                if (id == activeHandoffId) return JSONObject().put("state", handoffState)
                val payload = runCatching { TvPlayback.parse(req.getJSONObject("playback")) }.getOrNull()
                    ?: return JSONObject().put("state", "rejected")
                prepareHandoff(id, payload)
                JSONObject().put("state", handoffState)
            }
            "status" -> JSONObject().put("state", handoffState)
            "start" -> {
                if (handoffState == "ready") {
                    handoffStarted = true
                    handoffState = "playing"
                    route = TvRoute.PLAYER
                    playerDrawer = null
                    hideControls()
                    startPlayerTicker()
                    exo?.play()
                }
                JSONObject().put("state", handoffState)
            }
            "cancel" -> {
                if (!handoffStarted) exitPlayer()
                JSONObject().put("state", handoffState)
            }
            "caption-status" -> JSONObject()
                .put("state", handoffState)
                .put("syncRequest", syncRequestNonce)
                .put("position", exo?.currentPosition ?: 0L)
            "captions" -> {
                val nonce = req.optString("syncRequest")
                if (nonce.isNotBlank() && nonce != syncRequestNonce) return JSONObject().put("state", "rejected")
                val incoming = req.optJSONObject("captions")
                if (incoming != null) {
                    val captions = runCatching { TvCaptions.parse(incoming) }.getOrNull()
                        ?: return JSONObject().put("state", "rejected")
                    if (nonce.isNotBlank() || syncRequestNonce.isBlank() && captions != lastPhoneCaptions) {
                        lastPhoneCaptions = captions
                        subtitleJob?.cancel()
                        syncJob?.cancel()
                        syncRequestNonce = ""
                        syncBusy = false
                        installPhoneCaptions(captions, corrected = nonce.isNotBlank())
                        if (nonce.isNotBlank()) showStatus("Synced")
                    }
                } else if (nonce.isBlank()) return JSONObject().put("state", "rejected")
                else when (req.optString("result")) {
                    "syncing" -> { phoneSyncAcked = true; syncBusy = true; syncStatus = "Syncing…" }
                    "unavailable" -> {
                        phoneSyncAcked = true
                        syncRequestNonce = ""
                        if (syncJob?.isActive != true) {
                            syncBusy = false
                            showStatus("Retry")
                        }
                    }
                    else -> return JSONObject().put("state", "rejected")
                }
                JSONObject().put("state", "accepted")
            }
            else -> JSONObject().put("state", "rejected")
        }
    }

    private fun newPlayback(media: TvMedia?, season: Int, episode: Int, title: String): CoroutineScope {
        ensurePlayerReady()
        resetPlayback()
        val jobs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        playbackScope = jobs
        confirmAction = null
        activeMedia = media
        activeSeason = season
        activeEpisodeNumber = episode
        selectedDrawerSeason = season.coerceAtLeast(1)
        playerTitle = title.take(512)
        selectedSubtitleLanguage = subtitleLanguage(libraryStore.state.value.preferences.subtitleLanguage)
        route = TvRoute.PLAYER
        buffering = true
        return jobs
    }

    private fun prepareHandoff(id: String, payload: TvPlayback) {
        cancelWarmup()
        val media = if (payload.tmdbId > 0) TvMedia(
            payload.tmdbId, TvMediaType.from(payload.mediaType),
            payload.title.substringBefore(" · "), originalLanguage = payload.originalLanguage,
        ) else null
        val normalizedPayload = payload.copy(subtitleOffset = 0)
        val jobs = newPlayback(media, normalizedPayload.season, normalizedPayload.episode, normalizedPayload.title)
        activeHandoffId = id
        handoffState = "preparing"
        lastPhoneCaptions = normalizedPayload.captions()
        lastPlayRequest = {
            if (media != null) startStandaloneMedia(
                media, normalizedPayload.season, normalizedPayload.episode,
                recoveryPosition = positionMs.takeIf { played } ?: normalizedPayload.positionMs,
            ) else retryHandoff(normalizedPayload.copy(positionMs = positionMs.takeIf { played } ?: normalizedPayload.positionMs, subtitleOffset = 0))
        }
        jobs.launch {
            if (attemptOrNull { engine.prepare(normalizedPayload, 0, 16_000L) } != true) {
                handoffState = "error"
                failPlayback()
                return@launch
            }
            currentPlayback = normalizedPayload.copy(subtitlesVtt = "")
            positionMs = normalizedPayload.positionMs
            startCaptions(normalizedPayload, fromPhone = true)
            handoffState = "ready"
            if (media != null) loadEpisodeInfo(jobs, media, normalizedPayload.season, normalizedPayload.episode)
            delay(20_000L)
            if (!handoffStarted && activeHandoffId == id) exitPlayer()
        }
    }

    private fun retryHandoff(payload: TvPlayback) {
        val jobs = newPlayback(null, 0, 0, payload.title)
        lastPlayRequest = { retryHandoff(payload) }
        jobs.launch {
            if (attemptOrNull { engine.prepare(payload, 0, 12_000L) } != true) {
                failPlayback()
                return@launch
            }
            currentPlayback = payload.copy(subtitlesVtt = "")
            startCaptions(payload, fromPhone = true)
            startReadyPlayer()
        }
    }

    private fun loadEpisodeInfo(jobs: CoroutineScope, media: TvMedia, season: Int, episode: Int) {
        if (media.type != TvMediaType.TV || season <= 0) return
        jobs.launch {
            if (activeEpisodes.none { it.season == season && it.number == episode }) {
                activeEpisodes = attemptOrNull { catalog.episodes(media.id, season) }.orEmpty()
            }
            if (activeEpisodes.isNotEmpty() && activeEpisodes.none { it.season > season || it.number > episode }) {
                val following = attemptOrNull { catalog.episodes(media.id, season + 1) }.orEmpty()
                activeEpisodes = activeEpisodes + following
            }
        }
        jobs.launch {
            val detail = attemptOrNull { catalog.details(media, includeSeasons = true) }
            if (detail != null) {
                if (detail.seasons.isNotEmpty()) availableSeasons = detail.seasons
                val imdbId = media.imdbId.ifBlank { detail.imdbId }
                if (imdbId.isNotBlank()) {
                    activeSkipSegments = attemptOrNull { catalog.fetchSkipMarkers(imdbId, season, episode) }.orEmpty()
                }
            } else if (media.imdbId.isNotBlank()) {
                activeSkipSegments = attemptOrNull { catalog.fetchSkipMarkers(media.imdbId, season, episode) }.orEmpty()
            }
        }
    }

    private fun loadDrawerSeason(season: Int) {
        val media = activeMedia ?: return
        if (season == selectedDrawerSeason && activeEpisodes.any { it.season == season }) return
        selectedDrawerSeason = season
        drawerSeasonJob?.cancel()
        loadingDrawerSeason = true
        drawerSeasonJob = playbackScope?.launch {
            val fetched = attemptOrNull { catalog.episodes(media.id, season) }.orEmpty()
            if (fetched.isNotEmpty()) {
                activeEpisodes = (activeEpisodes.filterNot { it.season == season } + fetched)
                    .sortedWith(compareBy({ it.season }, { it.number }))
            }
            loadingDrawerSeason = false
        }
    }

    private class Warmup(
        val key: TvPlaybackKey,
        val candidates: ReceiveChannel<Pair<String, TvStream>>,
        val playNow: CompletableDeferred<Unit>,
    )

    private fun cancelWarmup() {
        warmup?.candidates?.cancel()
        warmup = null
    }

    private fun warmPlayback(media: TvMedia, season: Int, episode: Int) {
        if (!foreground || route != TvRoute.MAIN) return
        val prefs = libraryStore.state.value.preferences
        val key = TvPlaybackKey(media.key, season, episode, prefs.lowQuality)
        if (warmup?.key == key || replay.contains(key)) return
        cancelWarmup()
        val playNow = CompletableDeferred<Unit>()
        val candidates = kotlinx.coroutines.flow.flow {
            // Moving focus across a row should not start a search for each card.
            withTimeoutOrNull(550L) { playNow.await() }
            emitAll(sources(media, season, episode, prefs.preferredProvider, prefs.lowQuality, emptySet(), emptySet()))
        }.buffer(1).produceIn(scope)
        val pending = Warmup(key, candidates, playNow)
        warmup = pending
        scope.launch {
            delay(25_000L)
            if (warmup === pending) cancelWarmup()
        }
    }

    private fun warmHero(media: TvMedia) {
        val progress = libraryStore.progressFor(media)
        val series = media.type == TvMediaType.TV
        warmPlayback(media, if (series) progress?.season?.coerceAtLeast(1) ?: 1 else 0,
            if (series) progress?.episode?.coerceAtLeast(1) ?: 1 else 0)
    }

    private fun switchToNextSource() {
        val media = activeMedia ?: run { recoverPlayback(); return }
        val currentEntry = activeStreamEntry?.second
        val currentLabel = currentEntry?.first ?: lastFailedSourceLabel
        val currentUrl = currentEntry?.second?.url ?: lastFailedSourceUrl
        val currentPos = exo?.currentPosition?.takeIf { it > 0L } ?: positionMs
        val contentKey = if (media.type == TvMediaType.TV) "${media.key}:s$activeSeason:e$activeEpisodeNumber" else media.key
        replay.clear()
        activeStreamEntry = null
        lastFailedSourceLabel = null
        lastFailedSourceUrl = ""
        val excludedFamilies = providerCycle.nextManualExcludedFamilies(contentKey, currentLabel, currentUrl)
        val epTitle = activeEpisodes.find { it.season == activeSeason && it.number == activeEpisodeNumber }?.title.orEmpty()
        android.util.Log.i("AliflixTV", "manual_switch_source from=$currentLabel excludedFamilies=$excludedFamilies pos=$currentPos")
        startStandaloneMedia(
            media, activeSeason, activeEpisodeNumber, epTitle, activeEpisodes,
            failed = emptySet(),
            excludedFamilies = excludedFamilies,
            manualSwitch = true,
            rollbackStream = currentEntry,
            recoveryPosition = currentPos,
        )
    }

    internal fun startStandaloneMedia(
        media: TvMedia,
        season: Int = 0,
        episode: Int = 0,
        episodeTitle: String = "",
        episodeList: List<TvEpisode> = emptyList(),
        restart: Boolean = false,
        failed: Set<String> = emptySet(),
        excludedFamilies: Set<String> = emptySet(),
        manualSwitch: Boolean = false,
        manualWrapped: Boolean = false,
        rollbackStream: Pair<String, TvStream>? = null,
        recoveryPosition: Long? = null,
    ) {
        val started = SystemClock.elapsedRealtime()
        val series = media.type == TvMediaType.TV
        val saved = if (series && season > 0 && episode > 0) {
            libraryStore.progressForEpisode(media, season, episode)
        } else libraryStore.progressFor(media)
        val s = if (series) (season.takeIf { it > 0 } ?: saved?.season ?: 1).coerceAtLeast(1) else 0
        val e = if (series) (episode.takeIf { it > 0 } ?: saved?.episode ?: 1).coerceAtLeast(1) else 0
        val contentKey = if (series) "${media.key}:s$s:e$e" else media.key
        providerCycle.ensureOwner(contentKey)
        val resume = recoveryPosition ?: saved?.takeIf { !restart && it.canResume() }?.positionMs ?: 0L
        val prefs = libraryStore.state.value.preferences
        val title = if (series) "${media.title} · ${episodeTitle.ifBlank { "S$s E$e" }}" else media.title
        val jobs = newPlayback(media, s, e, title)
        // Reclaim Home poster bitmaps before ExoPlayer/HLS buffers spin up on low-RAM TVs.
        runCatching { Coil.imageLoader(this@TvActivity).memoryCache?.clear() }
        activeEpisodes = episodeList.filter { it.season == s }
        positionMs = resume
        lastPlayRequest = {
            val livePos = exo?.currentPosition?.takeIf { played && it > 0L }
                ?: positionMs.takeIf { played && it > 0L }
                ?: recoveryPosition
            startStandaloneMedia(
                media, s, e, episodeTitle, activeEpisodes,
                restart = restart && !played,
                recoveryPosition = livePos,
            )
        }
        val key = TvPlaybackKey(media.key, s, e, prefs.lowQuality)
        val cached = replay.take(key)?.takeUnless { it.first in failed || tvProviderFamily(it.first) in excludedFamilies || manualSwitch }
        val warmed = warmup?.takeIf { it.key == key && failed.isEmpty() && excludedFamilies.isEmpty() && !manualSwitch }
        if (warmed == null) cancelWarmup() else {
            warmup = null
            warmed.playNow.complete(Unit)
        }
        jobs.launch {
            val tried = mutableSetOf<TvStream>()
            val triedIdentities = mutableSetOf<String>()
            val rollbackIdentity = rollbackStream?.second?.url
                ?.let { com.aliflix.app.player.PlaybackNavigationPolicy.normalizedStreamIdentity(it) }
            val rejected = failed.toMutableSet()
            val winner = attemptOrNull {
                withTimeoutOrNull(65_000L) {
                    // Start fresh discovery even on replay. A stale signed URL must never
                    // prevent another server, including a fresh URL from the same server.
                    val candidates = warmed?.candidates ?: sources(media, s, e, prefs.preferredProvider, prefs.lowQuality, failed, excludedFamilies)
                        .buffer(2).produceIn(this)
                    try {
                        var next = cached
                        while (true) {
                            val source = next ?: candidates.receiveCatching().getOrNull() ?: break
                            next = null
                            val (label, stream) = source
                            val streamIdentity = com.aliflix.app.player.PlaybackNavigationPolicy.normalizedStreamIdentity(stream.url)
                            if (!tried.add(stream) && source !== cached) continue
                            if (manualSwitch && rollbackIdentity != null && streamIdentity == rollbackIdentity) continue
                            if (manualSwitch && !manualWrapped && streamIdentity.isNotBlank() &&
                                providerCycle.hasVisitedIdentity(contentKey, stream.url)) continue
                            if (manualSwitch && streamIdentity.isNotBlank() && !triedIdentities.add(streamIdentity)) continue
                            val payload = TvPlayback(
                                stream = stream, title = title, positionMs = resume,
                                speed = prefs.playbackSpeed, lowQuality = prefs.lowQuality, boostAudio = prefs.boostAudio,
                                subtitleSize = prefs.subtitleSize, subtitleOpacity = prefs.subtitleOpacity,
                                subtitleOffset = 0, // TV subtitles always start in Normal position.
                                subtitleLanguage = prefs.subtitleLanguage, originalLanguage = media.originalLanguage,
                                tmdbId = media.id, mediaType = media.type.route, season = s, episode = e,
                            )
                            val minutes = if (series) activeEpisodes.find { it.season == s && it.number == e }?.runtimeMinutes ?: 0
                            else media.runtimeMinutes
                            if (prefs.autoSubtitles && subtitlePrefetch == null) {
                                val language = selectedSubtitleLanguage
                                subtitlePrefetch = jobs.async {
                                    attemptOrNull { subtitleSearch(media, s, e, language) }.orEmpty()
                                }
                            }
                            val preparing = SystemClock.elapsedRealtime()
                            streamResolver.setPreparing(true)
                            val prepareTimeoutMs = if (recoveryPosition != null && recoveryPosition > 0L) 12_000L else 6_500L
                            val ok = try {
                                attemptOrNull {
                                    engine.prepare(payload, minutes, prepareTimeoutMs, autoPlay = foreground)
                                } == true
                            } finally {
                                streamResolver.setPreparing(false)
                            }
                            val elapsed = SystemClock.elapsedRealtime() - preparing
                            android.util.Log.i("AliflixTV", "${media.key} S$s E$e $label frame=$ok prepareMs=$elapsed")
                            if (ok) {
                                currentPlayback = payload
                                return@withTimeoutOrNull source
                            }
                            rejected.add(label)
                            streamResolver.record(label, false, titleKey = media.key)
                        }
                        null
                    } finally {
                        candidates.cancel()
                    }
                }
            }
            ensureActive()
            if (winner == null) {
                if (manualSwitch && !manualWrapped &&
                    (providerCycle.canWrapAround(contentKey, rollbackStream?.first) ||
                        (rollbackStream == null && excludedFamilies.isNotEmpty()))
                ) {
                    val wrapExcluded = providerCycle.wrapAroundForManualSwitch(contentKey, rollbackStream?.first, rollbackStream?.second?.url.orEmpty())
                    android.util.Log.i("AliflixTV", "manual_switch_wrap excluded=$wrapExcluded pos=$resume")
                    startStandaloneMedia(
                        media, s, e, episodeTitle, activeEpisodes,
                        failed = emptySet(),
                        excludedFamilies = wrapExcluded,
                        manualSwitch = true,
                        manualWrapped = true,
                        rollbackStream = rollbackStream,
                        recoveryPosition = resume,
                    )
                } else if (manualSwitch && rollbackStream != null) {
                    val restorePayload = TvPlayback(
                        stream = rollbackStream.second, title = title, positionMs = resume,
                        speed = prefs.playbackSpeed, lowQuality = prefs.lowQuality, boostAudio = prefs.boostAudio,
                        subtitleSize = prefs.subtitleSize, subtitleOpacity = prefs.subtitleOpacity,
                        subtitleOffset = 0,
                        subtitleLanguage = prefs.subtitleLanguage, originalLanguage = media.originalLanguage,
                        tmdbId = media.id, mediaType = media.type.route, season = s, episode = e,
                    )
                    val minutes = if (series) activeEpisodes.find { it.season == s && it.number == e }?.runtimeMinutes ?: 0
                    else media.runtimeMinutes
                    val restoredOk = attemptOrNull {
                        engine.prepare(restorePayload, minutes, 12_000L, autoPlay = foreground)
                    } == true
                    if (restoredOk) {
                        currentPlayback = restorePayload
                        activeStreamEntry = key to rollbackStream
                        providerCycle.markPlaying(contentKey, rollbackStream.first, rollbackStream.second.url)
                        recover = {
                            replay.clear()
                            activeStreamEntry = null
                            val position = exo?.currentPosition?.coerceAtLeast(0L) ?: positionMs
                            if (providerCycle.consumeSameProviderRefresh(contentKey, rollbackStream.first)) {
                                android.util.Log.i("AliflixTV", "recover_stage2_refresh provider=${rollbackStream.first} pos=$position")
                                startStandaloneMedia(
                                    media, s, e, episodeTitle, activeEpisodes,
                                    failed = emptySet(), recoveryPosition = position,
                                )
                            } else {
                                streamResolver.record(rollbackStream.first, false, titleKey = media.key)
                                android.util.Log.i("AliflixTV", "recover_stage3_failover failed=${setOf(rollbackStream.first)} pos=$position")
                                startStandaloneMedia(
                                    media, s, e, episodeTitle, activeEpisodes,
                                    failed = setOf(rollbackStream.first), recoveryPosition = position,
                                )
                            }
                        }
                        startReadyPlayer()
                        startCaptions(restorePayload, fromPhone = false)
                        showStatus("No other source", duration = 2_500L)
                    } else failPlayback()
                } else if (!manualSwitch && failed.isNotEmpty()) {
                    // Reacquire signed URLs after a midstream failure, even if the
                    // failed provider was the only one with a copy.
                    startStandaloneMedia(media, s, e, episodeTitle, activeEpisodes, recoveryPosition = resume)
                } else failPlayback()
                return@launch
            }
            val elapsed = SystemClock.elapsedRealtime() - started
            val audioDesc = engine.tracks.options(C.TRACK_TYPE_AUDIO).joinToString(",") {
                "${it.format.language}:${it.format.sampleMimeType}${if (it.selected) "*" else ""}"
            }
            val textDesc = engine.tracks.options(C.TRACK_TYPE_TEXT).joinToString(",") {
                "${it.format.language}:${it.format.sampleMimeType}${if (it.selected) "*" else ""}"
            }
            val streamHost = runCatching { android.net.Uri.parse(winner.second.url).host }.getOrNull()
            android.util.Log.i("AliflixTV", "${media.key} S$s E$e winner=${winner.first} host=$streamHost firstFrameMs=$elapsed replay=${winner === cached} audio=[$audioDesc] text=[$textDesc]")
            streamResolver.record(winner.first, true, elapsed, titleKey = media.key)
            providerCycle.markPlaying(contentKey, winner.first, winner.second.url)
            activeStreamEntry = key to winner
            replay.remember(key, winner)
            recover = {
                replay.clear()
                activeStreamEntry = null
                val position = exo?.currentPosition?.coerceAtLeast(0L) ?: positionMs
                if (providerCycle.consumeSameProviderRefresh(contentKey, winner.first)) {
                    android.util.Log.i("AliflixTV", "recover_stage2_refresh provider=${winner.first} pos=$position")
                    startStandaloneMedia(
                        media, s, e, episodeTitle, activeEpisodes,
                        failed = emptySet(), recoveryPosition = position,
                    )
                } else {
                    streamResolver.record(winner.first, false, titleKey = media.key)
                    android.util.Log.i("AliflixTV", "recover_stage3_failover failed=${rejected + winner.first} pos=$position")
                    startStandaloneMedia(
                        media, s, e, episodeTitle, activeEpisodes,
                        failed = rejected + winner.first, recoveryPosition = position,
                    )
                }
            }
            startReadyPlayer()
            startCaptions(requireNotNull(currentPlayback), fromPhone = false)
        }
        loadEpisodeInfo(jobs, media, s, e)
    }

    private fun startReadyPlayer() {
        buffering = false
        if (foreground) {
            if (exo?.playWhenReady != true) exo?.play()
            startPlayerTicker()
        } else resumeOnStart = true
    }

    private fun isAuthOrGoneError(error: PlaybackException?): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is HttpDataSource.InvalidResponseCodeException && cur.responseCode in setOf(401, 403, 410)) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun recoverPlayback(error: PlaybackException? = null, reason: String = "manual") {
        val now = SystemClock.elapsedRealtime()
        // Stage 1: in-place soft restart for transient stalls, freezes, premature EOF, or decoder glitches.
        if (reason != "manual" && !isAuthOrGoneError(error) && ::engine.isInitialized && engine.ready) {
            while (softRestartTimes.isNotEmpty() && now - softRestartTimes.first() > 60_000L) {
                softRestartTimes.removeFirst()
            }
            if (softRestartTimes.size < 2) {
                val stepDown = softRestartTimes.isNotEmpty() || reason == "frozen_ready"
                softRestartTimes.addLast(now)
                val resumePos = exo?.currentPosition?.coerceAtLeast(0L) ?: positionMs
                android.util.Log.i("AliflixTV", "recover_stage1_soft reason=$reason stepDown=$stepDown pos=$resumePos")
                if (engine.softRestart(resumePos, stepDownQuality = stepDown)) {
                    bufferSince = 0L
                    frozenSince = 0L
                    lastObservedPos = -1L
                    startPlayerTicker()
                    return
                }
            }
        }
        val fallback = recover
        if (fallback != null) fallback() else {
            if (activeHandoffId != null) handoffState = "error"
            failPlayback()
        }
    }

    private fun failPlayback() {
        positionMs = exo?.currentPosition?.takeIf { it > 0L } ?: positionMs
        savePosition()
        activeStreamEntry?.second?.let { (label, stream) ->
            lastFailedSourceLabel = label
            lastFailedSourceUrl = stream.url
        }
        activeStreamEntry = null
        playbackScope?.cancel()
        main.removeCallbacks(commitSeek)
        stopPlayerTicker()
        engine.release()
        hideControls()
        playerDrawer = null
        nextOverlayVisible = false
        introVisible = false
        buffering = false
        syncStatus = null
        trickplayLabel = null
        playbackError = "Unavailable"
    }

    private fun savePosition() {
        val p = exo ?: return
        val m = activeMedia ?: return
        if (!played || !engine.ready || p.duration <= 0) return
        lastSavedProgressSec = p.currentPosition / 1000
        val episodeTitle = activeEpisodes.find { it.season == activeSeason && it.number == activeEpisodeNumber }?.title.orEmpty()
        libraryStore.saveProgress(m, activeSeason, activeEpisodeNumber, episodeTitle, p.currentPosition, p.duration)
    }

    private fun resetPlayback() {
        savePosition()
        playbackScope?.cancel()
        playbackScope = null
        activeStreamEntry = null
        drawerSeasonJob?.cancel()
        trickplayJob?.cancel()
        stopPlayerTicker()
        main.removeCallbacks(commitSeek)
        lastSeekTime = 0L
        seekPending = 0L
        seekAccumulatedDelta = 0L
        trickplayLabel = null
        hideControls()
        engine.release()
        externalCaptions.replace(TvCaptions("", "", 24f, 0f, 0))
        subtitlePrefetch = null
        captionTrack = null
        captionsEnabled = false
        activeSubtitleOptionId = null
        hasCaptions = false
        syncApplied = false
        currentPlayback = null
        activeMedia = null
        availableSeasons = emptyList()
        selectedDrawerSeason = 1
        loadingDrawerSeason = false
        activeEpisodes = emptyList()
        activeSkipSegments = emptyList()
        activeHandoffId = null
        handoffState = "idle"
        handoffStarted = false
        lastPhoneCaptions = null
        resumeOnStart = false
        syncStatus = null
        syncRequestNonce = ""
        phoneSyncAcked = false
        syncBusy = false
        subtitleOptions = emptyList()
        allSubtitleOptions = emptyList()
        loadingSubtitles = false
        playbackError = null
        lastPlayRequest = null
        recover = null
        playerDrawer = null
        playerView.subtitleView?.visibility = android.view.View.VISIBLE
        nextOverlayVisible = false
        introVisible = false
        isPlaying = false
        isEnded = false
        played = false
        playedState = false
        bufferSince = 0L
        frozenSince = 0L
        healthyReadySince = 0L
        lastObservedPos = -1L
        softRestartTimes.clear()
        prematureEndedCount = 0
        embeddedCueSeen = false
        embeddedCueWatchdogJob?.cancel()
        embeddedCueWatchdogJob = null
        lastSavedProgressSec = -1L
        bufferedMs = 0L
        durationMs = 0L
        positionMs = 0L
    }

    private fun exitPlayer() {
        if (played && ::engine.isInitialized && engine.ready && playbackError == null) {
            activeStreamEntry?.let { replay.remember(it.first, it.second) }
        }
        resetPlayback()
        route = if (linkedSecret != null || guestMode) TvRoute.MAIN else TvRoute.PAIRING
    }

    private fun selectVideoQuality(height: Int?, lowQuality: Boolean) {
        val prev = currentPlayback ?: return
        engine.selectVideoResolution(height, lowQuality)
        if (prev.lowQuality != lowQuality) {
            currentPlayback = prev.copy(lowQuality = lowQuality)
            libraryStore.updatePreferences { it.copy(lowQuality = lowQuality) }
        }
    }

    private fun changePlayback(next: TvPlayback) {
        val p = exo ?: return
        val previous = currentPlayback ?: return
        if (previous.speed != next.speed) {
            p.setPlaybackSpeed(next.speed)
            libraryStore.updatePreferences { it.copy(playbackSpeed = next.speed) }
        }
        if (previous.boostAudio != next.boostAudio) {
            engine.setBoost(next.boostAudio)
            libraryStore.updatePreferences { it.copy(boostAudio = next.boostAudio) }
        }
        if (previous.lowQuality != next.lowQuality) {
            engine.selectVideoResolution(null, next.lowQuality)
            libraryStore.updatePreferences { it.copy(lowQuality = next.lowQuality) }
        }
        playerView.resizeMode = if (next.zoom) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
        currentPlayback = next
        val styleChanged = next.subtitleSize != previous.subtitleSize ||
            next.subtitleOffset != previous.subtitleOffset ||
            next.subtitleOpacity != previous.subtitleOpacity
        if (styleChanged) {
            libraryStore.updatePreferences {
                it.copy(
                    subtitleSize = next.subtitleSize,
                    subtitleOpacity = next.subtitleOpacity,
                    subtitleOffset = next.subtitleOffset,
                )
            }
            externalCaptions.applyStyle(next.subtitleSize, next.subtitleOpacity, next.subtitleOffset, controlsVisible)
        }
    }

    private fun resetSubtitleSync() {
        val track = captionTrack ?: return
        syncApplied = false
        activeCorrection = null
        externalCaptions.setTimeline(track.timing)
        externalCaptions.render(exo?.currentPosition ?: positionMs)
    }

    private fun clearCaptions() {
        subtitleJob?.cancel()
        subtitlePrefetch?.cancel()
        subtitlePrefetch = null
        syncJob?.cancel()
        statusJob?.cancel()
        embeddedCueWatchdogJob?.cancel()
        embeddedCueWatchdogJob = null
        embeddedCueSeen = false
        syncRequestNonce = ""
        phoneSyncAcked = false
        syncBusy = false
        syncStatus = null
        syncApplied = false
        activeCorrection = null
        activeSubtitleOptionId = null
        hasCaptions = false
        loadingSubtitles = false
        captionTrack = null
        externalCaptions.replace(TvCaptions("", "", 24f, 0f, 0))
        exo?.chooseTrack(C.TRACK_TYPE_TEXT, null)
    }

    private fun selectTrack(type: Int, option: TvTrackOption?) {
        if (type == C.TRACK_TYPE_TEXT) {
            clearCaptions()
            captionsEnabled = option != null
            val code = option?.format?.language?.let(::subtitleLanguage)
            if (code?.length == 2) selectedSubtitleLanguage = code
            libraryStore.updatePreferences { it.copy(autoSubtitles = captionsEnabled, subtitleLanguage = selectedSubtitleLanguage) }
            currentPlayback?.let { externalCaptions.applyStyle(it.subtitleSize, it.subtitleOpacity, it.subtitleOffset, controlsVisible) }
        } else if (type == C.TRACK_TYPE_AUDIO && option?.selected != true) {
            engine.speech.reset()
            syncJob?.cancel()
            resetSubtitleSync()
            captionTrack?.let { monitorAlignment(it) }
        }
        exo?.chooseTrack(type, option)
    }

    private fun showStatus(text: String, duration: Long = 3_000L) {
        statusJob?.cancel()
        syncStatus = text
        statusJob = playbackScope?.launch {
            delay(duration)
            if (!syncBusy) syncStatus = null
        }
    }

    private fun startCaptions(payload: TvPlayback, fromPhone: Boolean) {
        val prefs = libraryStore.state.value.preferences
        captionsEnabled = prefs.autoSubtitles || (fromPhone && payload.subtitlesVtt.isNotBlank())
        android.util.Log.i("AliflixTvSub", "startCaptions lang=$selectedSubtitleLanguage enabled=$captionsEnabled fromPhone=$fromPhone")
        externalCaptions.applyStyle(payload.subtitleSize, payload.subtitleOpacity, 0, controlsVisible)
        val phone = payload.captions()
        if (fromPhone && phone.vtt.isNotBlank() &&
            (!prefs.autoSubtitles || subtitleLanguage(phone.language) == selectedSubtitleLanguage)) {
            installPhoneCaptions(phone, corrected = false)
        } else if (captionsEnabled) {
            fetchOnlineSubtitles()
        }
    }

    internal fun chooseLanguage(code: String) {
        clearCaptions()
        selectedSubtitleLanguage = subtitleLanguage(code)
        captionsEnabled = true
        libraryStore.updatePreferences { it.copy(subtitleLanguage = selectedSubtitleLanguage, autoSubtitles = true) }
        currentPlayback = currentPlayback?.copy(subtitleLanguage = selectedSubtitleLanguage)
        fetchOnlineSubtitles()
    }

    private fun useEmbedded(language: String): Boolean {
        val streamUrl = currentPlayback?.stream?.url.orEmpty()
        // Never trust Punkflix embedded HLS subtitle playlists (segment URLs 404) or streams with attached JSON tracks.
        if (streamUrl.contains("punkflix", ignoreCase = true) ||
            (resolverCreated && streamResolver.streamSubtitlesFor(streamUrl).isNotEmpty())
        ) {
            return false
        }
        val option = engine.tracks.options(C.TRACK_TYPE_TEXT)
            .filter { subtitleLanguage(it.format.language.orEmpty()) == language }
            .filterNot { it.format.selectionFlags and C.SELECTION_FLAG_FORCED != 0 }
            .filterNot { opt ->
                val rawLang = opt.format.language.orEmpty()
                val rawId = opt.format.id.orEmpty()
                val rawLabel = opt.format.label.orEmpty()
                rawLang.contains("forced", ignoreCase = true) ||
                    rawId.contains("forced", ignoreCase = true) ||
                    isPartialSubtitleName(rawLabel) ||
                    isPartialSubtitleName(opt.label)
            }
            .filterNot { opt ->
                val mime = opt.format.sampleMimeType.orEmpty().lowercase()
                mime in setOf(
                    MimeTypes.APPLICATION_CEA608,
                    MimeTypes.APPLICATION_CEA708,
                    MimeTypes.APPLICATION_MP4CEA608,
                )
            }
            .minByOrNull { opt ->
                val descScore = opt.format.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND
                val hiPenalty = if (isHearingImpairedName(opt.format.label.orEmpty()) || isHearingImpairedName(opt.label)) 1024 else 0
                val regionalPenalty = if ("(" in opt.format.label.orEmpty() || "(" in opt.label) 64 else 0
                descScore + hiPenalty + regionalPenalty
            }
            ?: return false
        android.util.Log.i("AliflixTvSub", "useEmbedded lang=$language mime=${option.format.sampleMimeType} label=${option.label}")
        embeddedCueSeen = false
        engine.clearEmbeddedCueHistory()
        exo?.chooseTrack(C.TRACK_TYPE_TEXT, option)
        currentPlayback?.let { externalCaptions.applyStyle(it.subtitleSize, it.subtitleOpacity, it.subtitleOffset, controlsVisible) }
        embeddedCueWatchdogJob?.cancel()
        embeddedCueWatchdogJob = playbackScope?.launch {
            var playedMs = 0L
            while (isActive && playedMs < 30_000L && !embeddedCueSeen && !hasCaptions) {
                delay(1_000L)
                if (exo?.isPlaying == true) playedMs += 1_000L
                if (playedMs >= 12_000L) {
                    val spokenBins = engine.speech.speechWindows(maxBlocks = 6)
                        .sumOf { w -> w.speech.count { it >= 0.55 } }
                    if (spokenBins >= 3 * com.aliflix.app.player.SPEECH_HZ) break
                }
            }
            if (isActive && !embeddedCueSeen && !hasCaptions && captionsEnabled) {
                android.util.Log.i("AliflixTvSync", "embedded_watchdog_fallback lang=$language")
                exo?.chooseTrack(C.TRACK_TYPE_TEXT, null)
                fetchOnlineSubtitles(forceOnline = true)
                return@launch
            }
            // Silently verify active embedded cues against real Whisper speech on each playback generation.
            var verifiedGeneration = -1L
            while (isActive && !hasCaptions && captionsEnabled) {
                val curGen = engine.speech.generation
                if (curGen != verifiedGeneration) {
                    val clip = engine.speech.recentWavClip(10.0)
                    if (clip != null && clip.second.size >= 256_044) {
                        val durSec = (clip.second.size - 44) / 32_000.0
                        val cues = engine.snapshotEmbeddedCues()
                            .filter { it.endSeconds >= clip.first - 12.0 && it.startSeconds <= clip.first + durSec + 12.0 }
                        if (cues.size >= 4) {
                            val pb = currentPlayback ?: return@launch
                            val audioLang = currentAudioLanguage(pb)
                            if (audioLang.isNotBlank() && audioLang != language) return@launch
                            val json = attemptOrNull { catalog.transcribeAudioTiming(clip.second, audioLang.ifBlank { null }) }
                                ?: return@launch
                            if (engine.speech.generation != curGen) continue
                            val words = TvStandaloneSubtitleSync.parseWhisperWords(json, clip.first, durSec)
                            val detected = com.aliflix.app.player.FuzzyTranscriptAligner.whisperLanguageToIso(json.optString("language"))
                            if (words.size < 10) {
                                delay(3_000L)
                                continue
                            }
                            if (detected != null && detected != language) return@launch
                            val match = com.aliflix.app.player.FuzzyTranscriptAligner.alignWordsToCues(
                                cues = cues,
                                clips = listOf(words),
                                currentPositionSeconds = clip.first + durSec / 2.0,
                            )?.takeIf { it.status == com.aliflix.app.player.SyncStatus.SYNCED }?.correction
                            val cuesInWindow = cues.count { it.endSeconds >= clip.first && it.startSeconds <= clip.first + durSec }
                            val misaligned = (match != null && kotlin.math.abs(match.offset) > 0.95 && words.size >= 12) ||
                                (match == null && words.size >= 14 && cuesInWindow >= 4)
                            android.util.Log.i(
                                "AliflixTvSync",
                                "embedded_verify lang=$language words=${words.size} nearCues=${cues.size} matchOff=${match?.offset?.let { "%.2f".format(it) }} cuesInWin=$cuesInWindow misaligned=$misaligned",
                            )
                            if (misaligned && isActive && !hasCaptions && captionsEnabled) {
                                android.util.Log.i("AliflixTvSync", "embedded_desync_fallback lang=$language")
                                exo?.chooseTrack(C.TRACK_TYPE_TEXT, null)
                                fetchOnlineSubtitles(forceOnline = true)
                                return@launch
                            }
                            verifiedGeneration = curGen
                        }
                    }
                }
                delay(1_500L)
            }
        }
        return true
    }

    private fun fetchOnlineSubtitles(forceOnline: Boolean = false, manualSyncAfterInstall: Boolean = false) {
        val lang = selectedSubtitleLanguage
        if (!captionsEnabled || subtitleJob?.isActive == true || hasCaptions) return
        if (!forceOnline && useEmbedded(lang)) return
        val media = activeMedia ?: return
        val season = activeSeason
        val episode = activeEpisodeNumber
        val streamUrl = currentPlayback?.stream?.url.orEmpty()
        loadingSubtitles = true
        subtitleJob = playbackScope?.launch {
            try {
                for (attempt in 0..1) {
                    if (attempt > 0) delay(1_500L)
                    val attached = if (resolverCreated) streamResolver.streamSubtitlesFor(streamUrl) else emptyList()
                    val remote = subtitlePrefetch?.await()
                        ?: attemptOrNull { subtitleSearch(media, season, episode, lang) }.orEmpty()
                    subtitlePrefetch = null
                    ensureActive()
                    if (!forceOnline && useEmbedded(lang)) return@launch
                    allSubtitleOptions = (attached + remote).distinctBy { it.directUrl.ifBlank { it.downloadToken }.ifBlank { it.id } }
                    subtitleOptions = rankSubtitles(allSubtitleOptions, lang, season, episode)
                    android.util.Log.i("AliflixTvSub", "fetchOnline attempt=$attempt lang=$lang attached=${attached.size} remote=${remote.size} ranked=${subtitleOptions.size}")
                    for (option in subtitleOptions.take(8)) {
                        val track = downloadSubtitle(option) ?: continue
                        ensureActive()
                        if (forceOnline || !useEmbedded(lang)) {
                            android.util.Log.i("AliflixTvSub", "installTrack source=${option.source} id=${option.id.take(40)} file=${option.fileName} cues=${track.cues.size}")
                            installTrack(track, option.id, autoSync = !manualSyncAfterInstall)
                            if (manualSyncAfterInstall) runStandaloneSync(manual = true)
                            return@launch
                        }
                        return@launch
                    }
                }
                android.util.Log.w("AliflixTvSub", "subtitles_unavailable lang=$lang ranked=${subtitleOptions.size}")
                if (manualSyncAfterInstall) {
                    syncBusy = false
                    showStatus("Retry", duration = 4_000L)
                } else {
                    showStatus("Subtitles unavailable")
                }
            } finally {
                if (isActive) loadingSubtitles = false
            }
        }
    }

    private suspend fun downloadSubtitle(
        option: TvSubtitleOption,
        expectedDurationMs: Long = if (Looper.myLooper() == Looper.getMainLooper()) (exo?.duration ?: durationMs) else durationMs,
    ): TvCaptionTrack? {
        val pb = currentPlayback ?: return null
        val duration = expectedDurationMs
        val season = activeSeason
        val episode = activeEpisodeNumber
        var timedOut = false
        val track = attemptOrNull {
            val result = withTimeoutOrNull(12_000L) {
                val vtt = try {
                    subtitleDownload(option, season, episode)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Throwable) {
                    android.util.Log.w("AliflixTvSub", "download_err source=${option.source} file=${option.fileName} err=${e.javaClass.simpleName}:${e.message}")
                    return@withTimeoutOrNull null
                }
                withContext(Dispatchers.Default) {
                    val covers = subtitleCoversMedia(vtt, duration)
                    val langOk = subtitleLanguageIsPlausible(vtt, option.languageCode)
                    if (!covers || !langOk) {
                        android.util.Log.w("AliflixTvSub", "download_reject source=${option.source} file=${option.fileName} len=${vtt.length} durMs=$duration covers=$covers langOk=$langOk")
                        return@withContext null
                    }
                    val parsed = externalCaptions.parse(pb.captions().copy(vtt = vtt, language = option.languageCode))
                    if (parsed.cues.isEmpty() || (duration > 120_000L && parsed.cues.size < 4)) {
                        android.util.Log.w("AliflixTvSub", "download_reject source=${option.source} file=${option.fileName} cues=${parsed.cues.size}")
                        null
                    } else parsed
                }
            }
            if (result == null) timedOut = true
            result
        }
        if (track == null) {
            android.util.Log.w("AliflixTvSub", "download_null source=${option.source} file=${option.fileName} timeout=$timedOut")
        }
        return track
    }

    private fun installPhoneCaptions(captions: TvCaptions, corrected: Boolean) {
        subtitleJob?.cancel()
        subtitleJob = playbackScope?.launch {
            val parsed = attemptOrNull { withContext(Dispatchers.Default) { externalCaptions.parse(captions) } }
            ensureActive()
            if (parsed == null || parsed.timing.isEmpty()) {
                if (captions.vtt.isEmpty()) clearCaptions()
                else if (captionsEnabled && !hasCaptions) {
                    subtitleJob = null
                    fetchOnlineSubtitles()
                }
                return@launch
            }
            installTrack(parsed, null, corrected)
        }
    }

    private fun installTrack(
        track: TvCaptionTrack,
        optionId: String?,
        corrected: Boolean = false,
        cancelSync: Boolean = true,
        autoSync: Boolean = true,
    ) {
        val pb = currentPlayback ?: return
        val lang = subtitleLanguage(track.captions.language)
        if (cancelSync) syncJob?.cancel()
        syncRequestNonce = ""
        if (autoSync) syncBusy = false
        syncApplied = corrected
        activeSubtitleOptionId = optionId
        hasCaptions = true
        captionsEnabled = true
        captionTrack = track
        selectedSubtitleLanguage = lang
        currentPlayback = pb.copy(subtitleLanguage = lang)
        exo?.chooseTrack(C.TRACK_TYPE_TEXT, null)
        // A style change made while downloading wins over the original request.
        externalCaptions.replace(pb.captions().copy(language = lang), track.timing, controlsVisible)
        externalCaptions.render(exo?.currentPosition ?: positionMs)
        if (!corrected && autoSync) {
            // Instant cached offset restore + automatic Whisper sync shortly after first frame.
            val mediaKey = activeMedia?.key.orEmpty()
            val audioLang = currentAudioLanguage(pb)
            val cached = optionId?.let { syncStore.get(syncStore.key(mediaKey, activeSeason, activeEpisodeNumber, it, audioLang)) }
            if (cached != null) {
                applySubtitleCorrection(track, cached, "cached", showUiStatus = false)
                syncApplied = true
                monitorAlignment(track, initialSynced = true)
            } else if (activeHandoffId == null) {
                syncJob = playbackScope?.launch {
                    delay(1_500L)
                    if (captionTrack === track && !syncApplied) {
                        runStandaloneSync(manual = false)
                    }
                }
            } else {
                monitorAlignment(track)
            }
        }
    }

    private fun currentAudioLanguage(pb: TvPlayback): String {
        val selected = engine.tracks.options(C.TRACK_TYPE_AUDIO).firstOrNull { it.selected }?.format?.language.orEmpty()
        return subtitleLanguage(selected.ifBlank { pb.originalLanguage })
    }

    private fun applySubtitleCorrection(
        track: TvCaptionTrack,
        correction: com.aliflix.app.player.AudioSubtitleCorrection,
        mode: String,
        showUiStatus: Boolean,
    ) {
        val adjusted = track.corrected(correction)
        if (adjusted.isNotEmpty()) {
            activeCorrection = correction
            externalCaptions.setTimeline(adjusted)
            externalCaptions.render(exo?.currentPosition ?: positionMs)
            syncApplied = true
            // Only display status badge when user manually triggered Sync with Audio.
            if (showUiStatus) {
                val off = formatSyncOffset(correction.offset)
                showStatus("Synced · $off")
            }
            val opt = allSubtitleOptions.firstOrNull { it.id == activeSubtitleOptionId }
            android.util.Log.i(
                "AliflixTvSync",
                "title=${activeMedia?.key} s=$activeSeason e=$activeEpisodeNumber source=${opt?.source} track=${opt?.fileName} mode=$mode offset=${"%.2f".format(correction.offset)} rate=${"%.5f".format(correction.rate)} cuts=${correction.regions.size} ui=$showUiStatus",
            )
        }
    }

    private fun formatSyncOffset(offsetSec: Double): String {
        val sign = if (offsetSec >= 0.0) "+" else ""
        return "$sign${"%.1f".format(java.util.Locale.US, offsetSec)}s"
    }

    private fun runStandaloneSync(manual: Boolean, allowProbe: Boolean = true, isDialogueFollowUp: Boolean = false) {
        val track = captionTrack ?: return
        val pb = currentPlayback ?: return
        val media = activeMedia
        val p = exo ?: return
        syncJob?.cancel()
        if (manual) {
            statusJob?.cancel()
            syncBusy = true
            syncStatus = "Syncing…"
        }
        val activeOptId = activeSubtitleOptionId
        val audioLang = currentAudioLanguage(pb)
        val capLang = selectedSubtitleLanguage
        val candidates = (subtitleOptions + allSubtitleOptions).distinctBy { it.id }
        val posSec = p.currentPosition.coerceAtLeast(0L) / 1000.0
        val durMs = p.duration.coerceAtLeast(0L)
        val season = activeSeason
        val episode = activeEpisodeNumber
        val mediaKey = media?.key.orEmpty()

        syncJob = playbackScope?.launch {
            val thisJob = coroutineContext[Job]
            try {
                val outcome = attemptOrNull {
                    TvStandaloneSubtitleSync.sync(
                        context = applicationContext,
                        payload = pb,
                        activeTrack = track,
                        activeOptionId = activeOptId,
                        speech = engine.speech,
                        durationMs = durMs,
                        currentPositionSeconds = posSec,
                        audioLanguage = audioLang,
                        captionLanguage = capLang,
                        allCandidates = candidates,
                        downloadOption = { opt -> downloadSubtitle(opt, expectedDurationMs = durMs) },
                        transcribeWav = { wav, hint -> catalog.transcribeAudioTiming(wav, hint) },
                        store = syncStore,
                        mediaKey = mediaKey,
                        season = season,
                        episode = episode,
                        allowProbe = allowProbe,
                        allowCached = !manual,
                        searchLanguage = { spoken ->
                            if (media != null) attemptOrNull { subtitleSearch(media, season, episode, spoken) }.orEmpty()
                            else emptyList()
                        },
                    )
                }
                ensureActive()
                if (outcome != null && !outcome.needsDialogueRecheck) {
                    if (outcome.switched && outcome.optionId != activeSubtitleOptionId) {
                        installTrack(outcome.track, outcome.optionId, corrected = true, cancelSync = false)
                    }
                    applySubtitleCorrection(outcome.track, outcome.correction, outcome.mode, showUiStatus = manual)
                    android.util.Log.i(
                        "AliflixTvSync",
                        "done title=$mediaKey s=$season e=$episode mode=${outcome.mode} switched=${outcome.switched} elapsedMs=${outcome.elapsedMs}",
                    )
                    if (manual) syncBusy = false
                    monitorAlignment(outcome.track, initialSynced = true, dialogueRetryDone = true)
                } else if (outcome != null && outcome.needsDialogueRecheck) {
                    if (manual) {
                        syncStatus = null
                        syncBusy = false
                    }
                    android.util.Log.i(
                        "AliflixTvSync",
                        "pending_dialogue title=$mediaKey s=$season e=$episode mode=${outcome.mode} elapsedMs=${outcome.elapsedMs}",
                    )
                    monitorAlignment(track, initialSynced = false, dialogueRetryDone = isDialogueFollowUp)
                } else {
                    if (manual) {
                        syncBusy = false
                        showStatus("Retry", duration = 4_000L)
                    } else {
                        monitorAlignment(track, initialSynced = false, dialogueRetryDone = isDialogueFollowUp)
                    }
                }
            } finally {
                if (manual && syncJob === thisJob) syncBusy = false
            }
        }
    }

    private fun monitorAlignment(
        track: TvCaptionTrack,
        initialSynced: Boolean = false,
        dialogueRetryDone: Boolean = initialSynced,
    ) {
        syncJob?.cancel()
        val p = exo ?: return
        val speech = engine.speech
        syncJob = playbackScope?.launch {
            val initialFrames = speech.speechWindows(maxBlocks = 12).sumOf { it.speech.size }
            var nextCheck = when {
                initialSynced -> 90_000L
                initialFrames >= 18 * com.aliflix.app.player.SPEECH_HZ -> 0L
                else -> 18_000L
            }
            var lastCheck = p.currentPosition
            var generation = speech.generation
            var checkedAlternatives = initialSynced
            var triggeredDialogueWhisper = dialogueRetryDone
            var needsPostSeekWhisper = activeCorrection?.let {
                it.regions.isNotEmpty() || kotlin.math.abs(it.rate - 1.0) >= 0.0004
            } == true
            var postSeekWhisperAttempts = 0
            var lastPostSeekWhisperAt = 0L
            var lastAppliedOffset = Double.NaN
            var lastAppliedRate = Double.NaN
            while (isActive && captionTrack === track) {
                if (generation != speech.generation) {
                    generation = speech.generation
                    nextCheck = 0L
                    needsPostSeekWhisper = true
                    postSeekWhisperAttempts = 0
                }
                val pos = p.currentPosition
                // Studio-logo/musical openings yield zero speech initially; run one Whisper pass
                // automatically the instant real live dialogue PCM accumulates.
                if (!triggeredDialogueWhisper && !initialSynced && !syncApplied && activeHandoffId == null && p.isPlaying) {
                    val hasPcm = speech.recentWavClip(6.5) != null
                    val spokenBins = if (hasPcm) {
                        speech.speechWindows(maxBlocks = 6).sumOf { w -> w.speech.count { it >= 0.55 } }
                    } else 0
                    if (hasPcm && spokenBins >= (2.5 * com.aliflix.app.player.SPEECH_HZ).toInt()) {
                        triggeredDialogueWhisper = true
                        runStandaloneSync(manual = false, allowProbe = false, isDialogueFollowUp = true)
                        return@launch
                    }
                }
                // Silent post-seek / cut-drift Whisper re-lock: catches PAL+cut jumps after seeking
                // anywhere inside a movie or episode, retrying once if the first 8 s clip lacked dialogue.
                if (needsPostSeekWhisper && syncApplied && activeHandoffId == null && p.isPlaying && !syncBusy) {
                    val clip = speech.recentWavClip(10.0)
                    val posSec = pos / 1000.0
                    val nowWall = SystemClock.elapsedRealtime()
                    if (clip != null && clip.second.size >= 256_044 &&
                        kotlin.math.abs(clip.first - posSec) <= 25.0 &&
                        nowWall - lastPostSeekWhisperAt >= 7_000L
                    ) {
                        val pb = currentPlayback
                        val audioLang = pb?.let(::currentAudioLanguage).orEmpty()
                        val capLang = selectedSubtitleLanguage
                        if (audioLang.isBlank() || capLang.isBlank() || audioLang == capLang) {
                            postSeekWhisperAttempts++
                            lastPostSeekWhisperAt = nowWall
                            val json = attemptOrNull { catalog.transcribeAudioTiming(clip.second, audioLang.ifBlank { null }) }
                            ensureActive()
                            if (generation != speech.generation) continue
                            val durSec = (clip.second.size - 44) / 32_000.0
                            val words = json?.let { TvStandaloneSubtitleSync.parseWhisperWords(it, clip.first, durSec) }.orEmpty()
                            val detected = com.aliflix.app.player.FuzzyTranscriptAligner.whisperLanguageToIso(json?.optString("language"))
                            var resolved = false
                            if (words.size >= 6 && (detected == null || detected == capLang || capLang.isBlank())) {
                                val displayed = externalCaptions.snapshotCues()
                                val check = withContext(Dispatchers.Default) {
                                    com.aliflix.app.player.FuzzyTranscriptAligner.alignWordsToCues(
                                        cues = displayed,
                                        clips = listOf(words),
                                        currentPositionSeconds = clip.first + durSec / 2.0,
                                    )
                                }?.takeIf { it.status == com.aliflix.app.player.SyncStatus.SYNCED }?.correction
                                val currentCorr = activeCorrection
                                if (check != null && currentCorr != null) {
                                    resolved = true
                                    val canApplyJump = words.size >= 8 || kotlin.math.abs(check.offset) <= 15.0
                                    if (canApplyJump &&
                                        kotlin.math.abs(check.offset) > 0.85 && kotlin.math.abs(check.offset) <= 120.0 &&
                                        generation == speech.generation
                                    ) {
                                        val delta = check.offset
                                        val curCueIdx = displayed.indexOfFirst { it.endSeconds >= posSec }.takeIf { it >= 0 } ?: 0
                                        val updated = if (currentCorr.regions.isEmpty()) {
                                            currentCorr.copy(offset = currentCorr.offset + delta)
                                        } else {
                                            val nextRegions = currentCorr.regions
                                                .map { r ->
                                                    if (r.firstCue >= curCueIdx) r.copy(offset = r.offset + delta) else r
                                                }.toMutableList()
                                            val baseOffAtCue = currentCorr.regions.lastOrNull { it.firstCue <= curCueIdx }?.offset ?: currentCorr.offset
                                            if (nextRegions.none { it.firstCue == curCueIdx }) {
                                                nextRegions.add(com.aliflix.app.player.TimingRegion(curCueIdx, baseOffAtCue + delta))
                                                nextRegions.sortBy { it.firstCue }
                                            }
                                            currentCorr.copy(
                                                offset = if (curCueIdx == 0) currentCorr.offset + delta else currentCorr.offset,
                                                regions = nextRegions,
                                            )
                                        }
                                        val adjusted = withContext(Dispatchers.Default) { track.corrected(updated) }
                                        ensureActive()
                                        if (adjusted.isNotEmpty() && generation == speech.generation) {
                                            activeCorrection = updated
                                            externalCaptions.setTimeline(adjusted)
                                            externalCaptions.render(p.currentPosition)
                                            lastAppliedOffset = updated.offset
                                            lastAppliedRate = updated.rate
                                            android.util.Log.i(
                                                "AliflixTvSync",
                                                "live_relock title=${activeMedia?.key} posSec=${pos / 1000} delta=${"%.2f".format(delta)} rate=${"%.5f".format(updated.rate)}",
                                            )
                                        }
                                    }
                                }
                            }
                            needsPostSeekWhisper = !resolved && postSeekWhisperAttempts < 2
                        } else {
                            needsPostSeekWhisper = false
                        }
                    }
                }
                if (p.isPlaying && kotlin.math.abs(pos - lastCheck) >= nextCheck) {
                    val correction = attemptOrNull {
                        TvStandaloneSubtitleSync.align(track, speech, p.duration, pos / 1000.0)
                    }
                    ensureActive()
                    if (generation != speech.generation) continue
                    if (correction != null) {
                        val changed = lastAppliedOffset.isNaN() ||
                            kotlin.math.abs(correction.offset - lastAppliedOffset) > 0.12 ||
                            kotlin.math.abs(correction.rate - lastAppliedRate) > 0.0002
                        if (changed) {
                            val adjusted = withContext(Dispatchers.Default) { track.corrected(correction) }
                            ensureActive()
                            if (adjusted.isNotEmpty() && generation == speech.generation) {
                                externalCaptions.setTimeline(adjusted)
                                externalCaptions.render(p.currentPosition)
                                lastAppliedOffset = correction.offset
                                lastAppliedRate = correction.rate
                                syncApplied = true
                            }
                        }
                    } else if (!checkedAlternatives && !syncApplied && activeSubtitleOptionId != null) {
                        val observedFrames = speech.speechWindows(maxBlocks = 12).sumOf { it.speech.size }
                        if (observedFrames >= 24 * com.aliflix.app.player.SPEECH_HZ) {
                            checkedAlternatives = true
                            for (option in subtitleOptions.filterNot { it.id == activeSubtitleOptionId }.take(3)) {
                                val alternative = downloadSubtitle(option) ?: continue
                                val match = attemptOrNull {
                                    TvStandaloneSubtitleSync.align(alternative, speech, p.duration, p.currentPosition / 1000.0)
                                } ?: continue
                                ensureActive()
                                if (generation != speech.generation) break
                                installTrack(alternative, option.id, corrected = true)
                                externalCaptions.setTimeline(alternative.corrected(match))
                                externalCaptions.render(p.currentPosition)
                                syncApplied = true
                                monitorAlignment(alternative, initialSynced = true)
                                return@launch
                            }
                        }
                    }
                    lastCheck = pos
                    nextCheck = if (syncApplied) 90_000L else 24_000L
                }
                delay(1_000L)
            }
        }
    }

    internal fun requestSubtitleSync() {
        if (syncBusy) return
        if (captionTrack == null) {
            if (!captionsEnabled) return
            // Embedded track was selected — switch to online subtitles and run manual Whisper sync.
            subtitleJob?.cancel()
            syncBusy = true
            syncStatus = "Syncing…"
            statusJob?.cancel()
            exo?.chooseTrack(C.TRACK_TYPE_TEXT, null)
            fetchOnlineSubtitles(forceOnline = true, manualSyncAfterInstall = true)
            return
        }
        if (activeHandoffId == null) {
            runStandaloneSync(manual = true)
            return
        }
        syncRequestNonce = tvSecret()
        phoneSyncAcked = false
        syncBusy = true
        syncStatus = "Syncing…"
        statusJob?.cancel()
        statusJob = playbackScope?.launch {
            delay(3_000L)
            if (syncRequestNonce.isNotBlank() && !phoneSyncAcked) {
                // Phone didn't answer within 3 s — run standalone TV Whisper sync seamlessly.
                syncRequestNonce = ""
                runStandaloneSync(manual = true)
            } else {
                delay(17_000L)
                syncRequestNonce = ""
                syncBusy = false
                syncStatus = null
            }
        }
    }

    private fun computeNextEpisodeRef(): TvEpisodeRef? {
        if (activeMedia?.type != TvMediaType.TV || activeEpisodeNumber <= 0) return null
        currentPlayback?.nextEpisode?.let { return it }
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
            if (homeFeed == null) homeFeed = withContext(Dispatchers.IO) { catalog.loadCachedHome() }
            runCatching { catalog.fetchHome() }.onSuccess { feed ->
                homeFeed = feed
                libraryStore.enrichFromCatalog(feed.hero + feed.rails.flatMap { it.items })
            }
            homeLoading = false
            if (deviceProfile.webViewConcurrency >= 2) {
                delay(1_500L)
                if (foreground && route == TvRoute.MAIN) {
                    streamResolver.prewarmWebView()
                }
            }
        }
    }

    private fun performUnlink() {
        cancelWarmup()
        replay.clear()
        activeStreamEntry = null
        prefs.edit().remove("secret").putBoolean("guestMode", false).apply()
        linkedSecret = null
        guestMode = false
        pairingFromSettings = false
        overlayStack = emptyList()
        libraryStore.clear()
        rotatePairingCredentials()
        refreshNsdPairingFlag()
        activeHandoffId = null
        handoffState = "idle"
        if (route != TvRoute.PLAYER) route = TvRoute.PAIRING
        else activeMedia = null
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

    private fun buildQrPayload(): String? {
        val fp = receiverFingerprint ?: return null
        val ip = localAddress ?: return null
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

    private fun scheduleHideControls() {
        hideControlsRunnable?.let(main::removeCallbacks)
        val task = Runnable { if (playerDrawer == null && exo?.playWhenReady == true) hideControls() }
        hideControlsRunnable = task
        main.postDelayed(task, 5_000L)
    }

    internal fun currentCaptionLanguage(): String? {
        if (hasCaptions) return selectedSubtitleLanguage
        return engine.tracks.options(C.TRACK_TYPE_TEXT).firstOrNull { it.selected }
            ?.format?.language?.let(::subtitleLanguage)
    }

    /** Used by TvHandoffTest to verify external captions rendered on screen. */
    internal fun externalCaptionText(): List<String> =
        if (::externalCaptions.isInitialized) externalCaptions.visibleText() else emptyList()

    internal fun hasEmbeddedCaptions(): Boolean =
        ::engine.isInitialized && engine.tracks.options(C.TRACK_TYPE_TEXT).any { it.selected }

    internal fun lastEmbeddedCueText(): String =
        if (::engine.isInitialized) engine.lastEmbeddedCueText else ""

    internal fun currentDisplayedCues(): List<com.aliflix.app.player.SubtitleCue> = when {
        hasCaptions && ::externalCaptions.isInitialized -> externalCaptions.snapshotCues()
        ::engine.isInitialized -> engine.snapshotEmbeddedCues()
        else -> emptyList()
    }

    internal fun activeTracksSummary(): String = if (!::engine.isInitialized) "uninit" else {
        val a = engine.tracks.options(C.TRACK_TYPE_AUDIO).joinToString(",") { "${it.format.language}:${it.format.sampleMimeType}${if (it.selected) "*" else ""}" }
        val t = engine.tracks.options(C.TRACK_TYPE_TEXT).joinToString(",") { "${it.format.language}:${it.format.sampleMimeType}${if (it.selected) "*" else ""}" }
        "audio=[$a] text=[$t]"
    }
}
