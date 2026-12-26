@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.content.Context
import android.graphics.Bitmap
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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.Coil
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.size.Precision
import com.aliflix.tv.data.*
import com.aliflix.tv.playback.TvStandaloneSubtitleSync
import com.aliflix.tv.playback.TvStreamResolver
import com.aliflix.tv.playback.attemptOrNull
import com.aliflix.tv.ui.*
import com.aliflix.tvlink.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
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
    private lateinit var catalog: TvCatalogClient
    private val streamResolver by lazy { TvStreamResolver(this) }
    private val standaloneSync by lazy { TvStandaloneSubtitleSync(catalog) }
    private lateinit var updater: TvUpdater

    private var receiver: TvReceiver? = null
    private var localAddress by mutableStateOf<String?>(null)
    private var receiverFingerprint by mutableStateOf<String?>(null)
    private var discovery: TvDiscoveryResponder? = null
    private var nsdManager: NsdManager? = null
    private var nsdRegistration: NsdManager.RegistrationListener? = null
    private var lastSavedProgressSec = -1L

    private lateinit var engine: TvPlayerEngine
    private val exo get() = if (::engine.isInitialized) engine.player else null
    private var foreground = false
    private var resumeOnStart = false
    private var playbackScope: CoroutineScope? = null
    private var subtitleJob: Job? = null
    private var parseJob: Job? = null
    private var searchJob: Job? = null
    private var statusJob: Job? = null
    private var trickplayJob: Job? = null
    private var linkJob: Job? = null
    private var drawerSeasonJob: Job? = null
    private var libraryReady by mutableStateOf(false)
    private var hasCaptions by mutableStateOf(false)
    private var playerTitle by mutableStateOf("")
    private var seekPending = 0L
    private var seekAccumulatedDelta = 0L
    private var lastSeekTime = 0L
    private val commitSeek = Runnable {
        exo?.seekTo(seekPending)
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
        engine = TvPlayerEngine(this, playerView, deviceProfile.isConstrainedTv, ::recoverPlayback)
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
    private var selectedSubtitleLanguage by mutableStateOf("en")
    private var currentPlayback by mutableStateOf<TvPlayback?>(null)
    private var currentVtt = ""
    private var originalUnsyncedVtt = ""
    private var activeSubtitleOptionId by mutableStateOf<String?>(null)
    private var subtitleDelayMs by mutableLongStateOf(0L)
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
    private var syncStatus by mutableStateOf<String?>(null)
    private var syncDetail by mutableStateOf<String?>(null)
    private var syncApplied by mutableStateOf(false)
    private var syncBusy by mutableStateOf(false)
    private var playbackError by mutableStateOf<String?>(null)
    private var lastPlayRequest: (() -> Unit)? = null
    private var subtitleOptions by mutableStateOf<List<TvSubtitleOption>>(emptyList())
    private var loadingSubtitles by mutableStateOf(false)
    private var hideControlsRunnable: Runnable? = null
    internal lateinit var sources: (TvMedia, Int, Int, String?, Boolean, Set<String>) -> Flow<Pair<String, TvStream>>
    private var recover: (() -> Unit)? = null
    private var played = false
    private var playedState by mutableStateOf(false)
    private var bufferSince = 0L
    private var dismissNext by mutableIntStateOf(0)
    private var introVisible = false
    private var syncJob: Job? = null
    private var tickerRunning = false

    private val ticker = object : Runnable {
        override fun run() {
            val p = exo
            if (p != null && route == TvRoute.PLAYER) {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val dur = p.duration.coerceAtLeast(0L)
                val buf = p.bufferedPosition.coerceAtLeast(pos)
                if (lastSeekTime == 0L && (kotlin.math.abs(positionMs - pos) >= 400L || !p.isPlaying)) {
                    positionMs = pos
                }
                bufferedMs = if (dur > 0L) buf.coerceAtMost(dur) else buf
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
                if (buffering && p.playWhenReady) {
                    val now = SystemClock.elapsedRealtime()
                    if (bufferSince == 0L) bufferSince = now
                    if (now - bufferSince >= 12_000L) {
                        tickerRunning = false
                        recoverPlayback()
                        return
                    }
                } else bufferSince = 0L
                val sec = pos / 1000L
                if (played && dur > 0 && sec > 0 && (lastSavedProgressSec < 0 || kotlin.math.abs(sec - lastSavedProgressSec) >= 10)) {
                    savePosition()
                }
                main.postDelayed(this, if (hasCaptions && isPlaying) 100L else 300L)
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
        catalog = TvCatalogClient(this)
        sources = { media, s, e, preferred, lowQuality, excluded ->
            streamResolver.candidates(media, s, e, preferred, lowQuality, excluded) { item ->
                val detail = attemptOrNull { catalog.details(item, includeSeasons = false) }
                if (detail != null) item.enrichWith(detail.media).copy(imdbId = item.imdbId.ifBlank { detail.imdbId }) else item
            }
        }
        updater = TvUpdater(this) { state -> updateUi = state }
        updateUi = updater.state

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
                                                    onPlay = { m -> startStandaloneMedia(m) },
                                                    onOpenDetail = { m -> overlayStack = overlayStack + TvOverlayRoute.Detail(m) },
                                                    onToggleMyList = { m -> libraryStore.toggleMyList(m) },
                                                    onRetryHome = { loadHome() },
                                                )
                                                TvNavTab.SEARCH -> TvSearchScreen(
                                                    state = searchState,
                                                    catalog = catalog,
                                                    homeFeed = homeFeed,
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
                                onLanguage = { lang ->
                                    selectedSubtitleLanguage = lang
                                    libraryStore.updatePreferences { it.copy(subtitleLanguage = lang) }
                                    fetchOnlineSubtitles()
                                },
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
                                syncDetail = syncDetail,
                                syncApplied = syncApplied,
                                syncBusy = syncBusy,
                                hasCaptions = hasCaptions,
                                subtitleDelayMs = subtitleDelayMs,
                                onStepSubtitleDelay = ::stepSubtitleDelay,
                                onResetSubtitleDelay = ::resetSubtitleDelay,
                                onResetSubtitleSync = ::resetSubtitleSync,
                                activeSubtitleOptionId = activeSubtitleOptionId,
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
                                subtitleOptions = subtitleOptions,
                                loadingSubtitles = loadingSubtitles,
                                playbackError = playbackError,
                                onRetryPlayback = { lastPlayRequest?.invoke() },
                                onNextOverlayVisibleChanged = { nextOverlayVisible = it },
                                onBack = { exitPlayer() },
                                onPlayPause = ::togglePlay,
                                onSeekBy = ::seekBy,
                                onSyncSubtitles = { requestSubtitleSync() },
                                onOpenSubtitles = { fetchOnlineSubtitles() },
                                onPickSubtitle = { opt -> applyOnlineSubtitle(opt) },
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
            runCatching { Coil.imageLoader(this).memoryCache?.clear() }
        }
    }

    override fun onDestroy() {
        stopPlayerTicker()
        playbackScope?.cancel()
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        if (::engine.isInitialized) engine.release()
        if (libraryReady) libraryStore.close()
        stopLinkServices()
        updater.close()
        super.onDestroy()
    }

    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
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
                        val step = when {
                            event.repeatCount > 10 -> 60_000L
                            event.repeatCount > 4 -> 30_000L
                            else -> 15_000L
                        }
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
        positionMs = seekPending
        lastSeekTime = SystemClock.elapsedRealtime()
        main.removeCallbacks(commitSeek)
        main.postDelayed(commitSeek, 120L)
        if (fromHiddenControls || !controlsVisible) {
            seekAccumulatedDelta += delta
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
                    homeFeed?.let { feed ->
                        libraryStore.enrichFromCatalog(feed.hero + feed.rails.flatMap { it.items })
                    }
                }
                JSONObject().put("state", if (accepted.isSuccess) "accepted" else "rejected")
            }
            "pull-state" -> JSONObject().put("state", "ok").put("data", libraryStore.exportPayload().json())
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
                        installCaptions(captions, isSyncResult = nonce.isNotBlank(), syncSummary = if (nonce.isNotBlank()) "Synced" else null)
                        if (nonce.isNotBlank()) showStatus("Synced")
                    }
                } else if (nonce.isBlank()) return JSONObject().put("state", "rejected")
                else when (req.optString("result")) {
                    "syncing" -> { syncBusy = true; syncStatus = "Syncing…" }
                    "unavailable" -> {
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
        if (deviceProfile.isConstrainedTv) {
            runCatching { Coil.imageLoader(this).memoryCache?.clear() }
        }
        resetPlayback()
        val jobs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        playbackScope = jobs
        confirmAction = null
        activeMedia = media
        activeSeason = season
        activeEpisodeNumber = episode
        selectedDrawerSeason = season.coerceAtLeast(1)
        playerTitle = title.take(512)
        selectedSubtitleLanguage = libraryStore.state.value.preferences.subtitleLanguage.lowercase()
        route = TvRoute.PLAYER
        buffering = true
        return jobs
    }

    private fun prepareHandoff(id: String, payload: TvPlayback) {
        val media = if (payload.tmdbId > 0) TvMedia(
            payload.tmdbId, TvMediaType.from(payload.mediaType),
            payload.title.substringBefore(" · "), originalLanguage = payload.originalLanguage,
        ) else null
        val jobs = newPlayback(media, payload.season, payload.episode, payload.title)
        activeHandoffId = id
        handoffState = "preparing"
        lastPhoneCaptions = payload.captions()
        lastPlayRequest = {
            if (media != null) startStandaloneMedia(
                media, payload.season, payload.episode,
                recoveryPosition = positionMs.takeIf { played } ?: payload.positionMs,
            ) else retryHandoff(payload.copy(positionMs = positionMs.takeIf { played } ?: payload.positionMs))
        }
        jobs.launch {
            if (attemptOrNull { engine.prepare(payload, 0, 16_000L) } != true) {
                handoffState = "error"
                failPlayback()
                return@launch
            }
            currentPlayback = payload.copy(subtitlesVtt = "")
            positionMs = payload.positionMs
            lastPhoneCaptions?.takeIf { it.vtt.isNotBlank() }?.let { installCaptions(it, resetOriginal = true) }
            handoffState = "ready"
            if (media != null) loadEpisodeInfo(jobs, media, payload.season, payload.episode)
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
            if (payload.subtitlesVtt.isNotBlank()) installCaptions(payload.captions(), resetOriginal = true)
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

    private fun switchToNextSource() {
        recoverPlayback()
    }

    private fun startStandaloneMedia(
        media: TvMedia,
        season: Int = 0,
        episode: Int = 0,
        episodeTitle: String = "",
        episodeList: List<TvEpisode> = emptyList(),
        restart: Boolean = false,
        failed: Set<String> = emptySet(),
        recoveryPosition: Long? = null,
    ) {
        val series = media.type == TvMediaType.TV
        val saved = if (series && season > 0 && episode > 0) {
            libraryStore.progressForEpisode(media, season, episode)
        } else libraryStore.progressFor(media)
        val s = if (series) (season.takeIf { it > 0 } ?: saved?.season ?: 1).coerceAtLeast(1) else 0
        val e = if (series) (episode.takeIf { it > 0 } ?: saved?.episode ?: 1).coerceAtLeast(1) else 0
        val resume = recoveryPosition ?: saved?.takeIf { !restart && it.canResume() }?.positionMs ?: 0L
        val prefs = libraryStore.state.value.preferences
        val title = if (series) "${media.title} · ${episodeTitle.ifBlank { "S$s E$e" }}" else media.title
        val jobs = newPlayback(media, s, e, title)
        activeEpisodes = episodeList.filter { it.season == s }
        positionMs = resume
        lastPlayRequest = { startStandaloneMedia(media, s, e, episodeTitle, activeEpisodes, restart, recoveryPosition = recoveryPosition) }
        loadEpisodeInfo(jobs, media, s, e)
        jobs.launch {
            val rejected = failed.toMutableSet()
            val tried = mutableSetOf<String>()
            val winner = attemptOrNull {
                withTimeoutOrNull(38_000L) {
                    sources(media, s, e, prefs.preferredProvider, prefs.lowQuality, failed).firstOrNull { (label, stream) ->
                        if (!tried.add(stream.url)) return@firstOrNull false
                        val payload = TvPlayback(
                            stream = stream, title = playerTitle, positionMs = resume,
                            speed = prefs.playbackSpeed, lowQuality = prefs.lowQuality, boostAudio = prefs.boostAudio,
                            subtitleSize = prefs.subtitleSize, subtitleOpacity = prefs.subtitleOpacity,
                            subtitleOffset = prefs.subtitleOffset,
                            subtitleLanguage = prefs.subtitleLanguage, originalLanguage = media.originalLanguage,
                            tmdbId = media.id, mediaType = media.type.route, season = s, episode = e,
                        )
                        val minutes = if (series) activeEpisodes.find { it.season == s && it.number == e }?.runtimeMinutes ?: 0
                        else media.runtimeMinutes
                        val ok = attemptOrNull { engine.prepare(payload, minutes, 8_000L) } == true
                        streamResolver.record(label, ok, titleKey = media.key)
                        if (ok) currentPlayback = payload
                        else {
                            rejected.add(label)
                            engine.release()
                        }
                        ok
                    }
                }
            }
            if (winner == null) {
                failPlayback()
                return@launch
            }
            recover = {
                streamResolver.record(winner.first, false, titleKey = media.key)
                val position = exo?.currentPosition?.coerceAtLeast(0L) ?: positionMs
                startStandaloneMedia(
                    media, s, e, episodeTitle, activeEpisodes,
                    failed = rejected + winner.first, recoveryPosition = position,
                )
            }
            startReadyPlayer()
            if (prefs.autoSubtitles) fetchOnlineSubtitles(automatic = true)
        }
    }

    private fun startReadyPlayer() {
        buffering = false
        if (foreground) {
            exo?.play()
            startPlayerTicker()
        } else resumeOnStart = true
    }

    private fun recoverPlayback() {
        val fallback = recover
        if (fallback != null) fallback() else {
            if (activeHandoffId != null) handoffState = "error"
            failPlayback()
        }
    }

    private fun failPlayback() {
        savePosition()
        playbackScope?.cancel()
        main.removeCallbacks(commitSeek)
        stopPlayerTicker()
        engine.release()
        hideControls()
        playerDrawer = null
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
        drawerSeasonJob?.cancel()
        trickplayJob?.cancel()
        stopPlayerTicker()
        main.removeCallbacks(commitSeek)
        lastSeekTime = 0L
        seekAccumulatedDelta = 0L
        trickplayLabel = null
        hideControls()
        engine.release()
        externalCaptions.replace(TvCaptions("", "", 24f, 0f, 0))
        externalCaptions.setDelayMs(0L, 0L)
        subtitleDelayMs = 0L
        currentVtt = ""
        originalUnsyncedVtt = ""
        activeSubtitleOptionId = null
        hasCaptions = false
        syncApplied = false
        syncDetail = null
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
        syncBusy = false
        subtitleOptions = emptyList()
        loadingSubtitles = false
        playbackError = null
        lastPlayRequest = null
        recover = null
        playerDrawer = null
        nextOverlayVisible = false
        introVisible = false
        isPlaying = false
        isEnded = false
        played = false
        playedState = false
        bufferSince = 0L
        lastSavedProgressSec = -1L
        bufferedMs = 0L
        durationMs = 0L
        positionMs = 0L
    }

    private fun exitPlayer() {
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
            if (currentVtt.isNotEmpty()) {
                installCaptions(
                    next.captions().copy(vtt = currentVtt, language = selectedSubtitleLanguage),
                    resetOriginal = false,
                )
            }
        }
    }

    private fun stepSubtitleDelay(deltaMs: Long) {
        val next = (subtitleDelayMs + deltaMs).coerceIn(-60_000L, 60_000L)
        subtitleDelayMs = next
        externalCaptions.setDelayMs(next, exo?.currentPosition ?: positionMs)
    }

    private fun resetSubtitleDelay() {
        subtitleDelayMs = 0L
        externalCaptions.setDelayMs(0L, exo?.currentPosition ?: positionMs)
    }

    private fun resetSubtitleSync() {
        val pb = currentPlayback ?: return
        if (originalUnsyncedVtt.isBlank()) return
        syncApplied = false
        syncDetail = null
        subtitleDelayMs = 0L
        externalCaptions.setDelayMs(0L, exo?.currentPosition ?: positionMs)
        installCaptions(
            TvCaptions(originalUnsyncedVtt, selectedSubtitleLanguage, pb.subtitleSize, pb.subtitleOpacity, pb.subtitleOffset),
            resetOriginal = false,
        )
        showStatus("Reset")
    }

    private fun selectTrack(type: Int, option: TvTrackOption?) {
        if (type == C.TRACK_TYPE_TEXT) {
            subtitleJob?.cancel()
            parseJob?.cancel()
            syncJob?.cancel()
            syncRequestNonce = ""
            syncBusy = false
            syncStatus = null
            syncApplied = false
            syncDetail = null
            activeSubtitleOptionId = null
            hasCaptions = false
            currentVtt = ""
            originalUnsyncedVtt = ""
            subtitleDelayMs = 0L
            externalCaptions.setDelayMs(0L, 0L)
            externalCaptions.replace(TvCaptions("", "", 24f, 0f, 0))
            if (option != null) {
                val prefs = libraryStore.state.value.preferences
                externalCaptions.applyStyle(prefs.subtitleSize, prefs.subtitleOpacity, prefs.subtitleOffset, controlsVisible)
            }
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

    private fun installCaptions(
        captions: TvCaptions,
        resetOriginal: Boolean = true,
        isSyncResult: Boolean = false,
        syncSummary: String? = null,
    ) {
        parseJob?.cancel()
        parseJob = playbackScope?.launch {
            val parsed = attemptOrNull { withContext(Dispatchers.Default) { externalCaptions.parse(captions) } }
            if (parsed == null || (parsed.isEmpty() && captions.vtt.isNotBlank())) {
                showStatus("Unavailable")
                return@launch
            }
            exo?.chooseTrack(C.TRACK_TYPE_TEXT, null)
            currentPlayback = currentPlayback?.copy(
                subtitleLanguage = captions.language,
                subtitleSize = captions.size,
                subtitleOpacity = captions.opacity,
                subtitleOffset = captions.offset,
            )
            if (resetOriginal) {
                originalUnsyncedVtt = captions.vtt
                syncApplied = false
                syncDetail = null
                subtitleDelayMs = 0L
                externalCaptions.setDelayMs(0L, exo?.currentPosition ?: positionMs)
            }
            if (isSyncResult) {
                syncApplied = true
                syncDetail = syncSummary
                subtitleDelayMs = 0L
                externalCaptions.setDelayMs(0L, exo?.currentPosition ?: positionMs)
            }
            currentVtt = captions.vtt
            hasCaptions = currentVtt.isNotBlank()
            if (captions.language.isNotBlank()) selectedSubtitleLanguage = captions.language.lowercase()
            externalCaptions.replace(captions, parsed)
            externalCaptions.setControlsVisible(controlsVisible)
            externalCaptions.render(exo?.currentPosition ?: 0L)
        }
    }

    private fun requestSubtitleSync() {
        val pb = currentPlayback ?: return
        if (currentVtt.isBlank() || syncBusy) return
        syncRequestNonce = if (activeHandoffId != null) tvSecret() else ""
        syncJob?.cancel()
        syncBusy = true
        syncStatus = "Syncing…"
        val posSec = (exo?.currentPosition ?: 0L) / 1000.0
        val durSec = (exo?.duration ?: 0L) / 1000.0
        val vtt = currentVtt
        val lang = externalCaptions.settings?.language ?: pb.subtitleLanguage
        syncJob = playbackScope?.launch {
            val outcome = attemptOrNull {
                withTimeoutOrNull(26_000L) {
                    withContext(Dispatchers.IO) {
                        standaloneSync.sync(pb.copy(subtitleLanguage = lang), vtt, posSec, durSec, engine.speech)
                    }
                }
            }
            if (outcome == null && syncRequestNonce.isNotBlank()) delay(20_000L)
            syncRequestNonce = ""
            syncBusy = false
            if (outcome != null) {
                outcome.switchedOption?.let { activeSubtitleOptionId = it.id }
                installCaptions(
                    TvCaptions(
                        outcome.syncedVtt,
                        outcome.switchedOption?.languageCode ?: lang,
                        pb.subtitleSize,
                        pb.subtitleOpacity,
                        pb.subtitleOffset,
                    ),
                    resetOriginal = false,
                    isSyncResult = true,
                    syncSummary = outcome.label,
                )
                showStatus("Synced")
            } else {
                showStatus("Retry")
            }
        }
    }

    private fun fetchOnlineSubtitles(automatic: Boolean = false) {
        val media = activeMedia ?: return
        val lang = selectedSubtitleLanguage
        if (!automatic && subtitleOptions.isNotEmpty() && subtitleOptions.first().languageCode.equals(lang, true)) return
        searchJob?.cancel()
        subtitleJob?.cancel()
        subtitleOptions = emptyList()
        loadingSubtitles = true
        searchJob = playbackScope?.launch {
            subtitleOptions = attemptOrNull {
                catalog.searchSubtitles(media.type.route, media.id, activeSeason, activeEpisodeNumber, lang)
            }.orEmpty().filter { it.languageCode.equals(lang, true) }
            loadingSubtitles = false
        }
        if (automatic) subtitleJob = playbackScope?.launch {
            searchJob?.join()
            for (option in subtitleOptions.take(4)) {
                if (downloadSubtitle(option)) break
            }
        }
    }

    private suspend fun downloadSubtitle(option: TvSubtitleOption): Boolean {
        val pb = currentPlayback ?: return false
        val vtt = attemptOrNull { catalog.downloadSubtitleVtt(option) }?.takeIf { it.isNotBlank() } ?: return false
        val captions = attemptOrNull {
            TvCaptions(vtt, option.languageCode, pb.subtitleSize, pb.subtitleOpacity, pb.subtitleOffset)
        } ?: return false
        activeSubtitleOptionId = option.id
        installCaptions(captions, resetOriginal = true)
        return true
    }

    private fun applyOnlineSubtitle(option: TvSubtitleOption) {
        subtitleJob?.cancel()
        syncJob?.cancel()
        syncRequestNonce = ""
        syncBusy = false
        subtitleJob = playbackScope?.launch {
            showStatus(if (downloadSubtitle(option)) option.languageName else "Unavailable")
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
        }
    }

    private fun performUnlink() {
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

    /** Used by TvHandoffTest to verify external captions rendered on screen. */
    internal fun externalCaptionText(): List<String> =
        if (::externalCaptions.isInitialized) externalCaptions.visibleText() else emptyList()
}
