package com.aliflix.app.player

import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics

import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.rounded.GraphicEq

import androidx.compose.material.icons.automirrored.rounded.ArrowBack

import android.content.res.Configuration
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.BrightnessHigh
import androidx.compose.material.icons.filled.BrightnessLow
import androidx.compose.material.icons.filled.BrightnessMedium
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeMute
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import coil.compose.AsyncImage
import com.aliflix.app.model.Episode
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackProvider
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.ui.common.AliflixCorners
import com.aliflix.app.ui.common.AliflixSurfaceDefaults
import com.aliflix.app.ui.theme.AliflixAccentPrimary
import com.aliflix.app.ui.theme.AliflixAccentPrimaryContainer
import com.aliflix.app.ui.theme.AliflixAccentSecondary
import com.aliflix.app.ui.theme.AliflixError
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

internal const val ONLINE_SOURCES_UNAVAILABLE = "No playable streaming source"

internal data class NativePlayerUi(
    val videoBottomPx: Int = 0,
    val captionBottomPx: Int = 0,
    val captionTopPx: Int = 0,
    val captionDragging: Boolean = false,
    val title: String = "Aliflix",
    val detail: String = "",
    val artwork: String? = null,
    val stage: String? = null,
    val error: String? = null,
    val server: String = "Auto",
    val availableServers: List<String> = emptyList(),
    val availableProviders: List<PlaybackProvider> = emptyList(),
    val providerDiscovery: ProviderServerDiscovery = ProviderServerDiscovery(),
    val checkingAlternativeProvider: Boolean = false,
    val ready: Boolean = false,
    val external: Boolean = false,
    val revision: Int = 0,
    val episodes: List<Episode> = emptyList(),
    val seasons: List<com.aliflix.app.model.Season> = emptyList(),
    val loadingSeason: Int? = null,
    val seasonError: String? = null,
    val episodeNumber: Int? = null,
    val subtitleTracks: List<SubtitleTrack> = emptyList(),
    val activeSubtitleTrack: SubtitleTrack? = null,
    val subtitleLoading: Boolean = false,
    val subtitleCatalogueLoading: Boolean = false,
    val subtitleError: String? = null,
    val audioSyncState: String? = null,
    val audioSyncDetail: String? = null,
    val audioSyncProgress: Float? = null,
    val audioSyncRemainingSeconds: Int? = null,
    val audioSyncAvailable: Boolean = false,
    val audioSyncApplied: Boolean = false,
    val audioSyncMessage: String? = null,
    val uploadedSubtitles: List<SubtitleTrack> = emptyList(),
    val isLocalMedia: Boolean = false,
    val localSubtitleSearchOpen: Boolean = false,
    val localSubtitleQuery: String = "",
    val localSubtitleSearching: Boolean = false,
    val localSubtitleMatches: List<Media> = emptyList(),
    val localSubtitleSelectedMedia: Media? = null,
    val localSubtitleSeason: Int = 1,
    val localSubtitleEpisode: Int = 1,
    val message: String? = null,
    val segments: List<IntroSegment> = emptyList(),
    val playbackSelection: PlaybackSelection? = null,
    val regionalWatchLink: String? = null,
    val sourceAudioOptions: List<SourceAudioOption> = emptyList(),
    val sourceAudioLanguage: String = "",
    val companionAudioId: String? = null,
    val pendingSourceAudioLanguage: String? = null,
    val verificationRequired: Boolean = false,
    val videoReleaseInfo: VideoReleaseInfo? = null,
)

private val PlayerInk = Color(0xFF07080C)
private val PlayerScrimColor = Color.Black.copy(alpha = 0.42f)

private data class HudFeedback(
    val icon: ImageVector,
    val text: String,
    val progress: Float? = null,
)

/**
 * Phone player using the approved v3.1.75 mobile playback redesign:
 * - Compact top bar (back, complete identity, Episodes / Subtitles / Rotate / More)
 * - Outlined 64dp play/pause with +/-15 second seek controls
 * - 35% / 30% / 35% double-tap seek zones with cumulative +/-15/+/-30/+/-45 HUD
 * - Redesigned purple timeline with scrub bubble
 * - Redesigned Episodes panel and playback settings (More) menu
 * - 3-second auto-hide during playback
 *
 * Native Media3 playback, subtitles, quality, servers, casting, rotation,
 * fit/fill, brightness/volume gestures, skip intro and next-episode behavior
 * are preserved from the previous native player.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NativePlayerScreen(
    state: NativePlayerUi,
    player: Player?,
    settings: PlayerSettings = PlayerSettings(),
    onBack: () -> Unit = {},
    onResumeClicked: () -> Unit = {},
    onResumeRequested: (() -> Unit)? = null,
    onRetry: () -> Unit = {},
    onOpenOfficialPlayback: (String) -> Unit = {},
    onVerifyProvider: () -> Unit = {},
    onWatchTogether: () -> Unit = {},
    onTalk: () -> Unit = {},
    germanEdition: String? = null,
    onGermanEdition: () -> Unit = {},
    onServer: () -> Unit = {},
    onSelectServer: (String) -> Unit = {},
    onBrowseProvider: (PlaybackProvider) -> Unit = {},
    onSelectProviderServer: (PlaybackProvider, String) -> Unit = { _, _ -> },
    onTryAlternativeProvider: (() -> Unit)? = null,
    onRetryProviderServers: () -> Unit = {},
    onSeasonSelected: (Int) -> Unit = {},
    onStop: () -> Unit = {},
    onStopCast: () -> Unit = {},
    onWireless: () -> Unit = {},
    onPlayOnTv: (() -> Unit)? = null,
    onFit: (Boolean) -> Unit = {},
    onRotate: () -> Unit = {},
    onSubtitleSearch: () -> Unit = {},
    onOpenSubtitleCatalogue: () -> Unit = {},
    onLocalSubtitleSearchToggle: () -> Unit = {},
    onLocalSubtitleQueryChange: (String) -> Unit = {},
    onLocalSubtitleSearchSubmit: () -> Unit = {},
    onSelectLocalSubtitleMedia: (Media) -> Unit = {},
    onLocalSubtitleEpisodeChange: (Int, Int) -> Unit = { _, _ -> },
    onSubtitle: (SubtitleTrack) -> Unit = {},
    onUploadSubtitle: (() -> Unit)? = null,
    onRemoveUploadedSubtitle: ((SubtitleTrack) -> Unit)? = null,
    onEmbeddedSubtitleSelected: ((androidx.media3.common.TrackGroup, Int) -> Unit)? = null,
    onSubtitleSheetVisibilityChanged: (Boolean) -> Unit = {},
    onAudioSelected: (androidx.media3.common.TrackGroup, Int) -> Unit = { _, _ -> },
    onSourceAudioSelected: (String) -> Unit = {},
    onSubtitleDisable: () -> Unit = {},
    onSubtitleDelayChange: (Int) -> Unit = {},
    onSubtitleDelayStep: (Int) -> Unit = { onSubtitleDelayChange(settings.subtitleDelayTenths + it) },
    onSyncWithAudio: () -> Unit = {},
    onResetSubtitleSync: () -> Unit = {},
    onAudioBoostChange: (Boolean) -> Unit = {},
    onSubtitleVerticalOffsetChange: (Int) -> Unit = {},
    onSubtitleFontSizeChange: (Float) -> Unit = {},
    onSubtitleOpacityChange: (Float) -> Unit = {},
    onSpeedChange: (Float) -> Unit = {},
    onEpisode: (Episode) -> Unit = {},
    onAutoEpisode: (Episode) -> Unit = {},
    onReceiver: () -> Unit = {},
    onBrightnessSwipe: (Float) -> Float = { 0.5f },
    onVolumeSwipe: (Float) -> Float = { 0.5f },
    onVolumeGestureStarted: () -> Unit = {},
    onControlsVisibilityChanged: (Boolean) -> Unit = {},
    onOverlayVisibilityChanged: (Boolean) -> Unit = {},
    sceneRange: SharedSceneRange? = null,
    previewSurface: android.view.SurfaceView? = null,
) {
    val subtitleTracks = remember(state.subtitleTracks) { normalizeMobileSubtitleTracks(state.subtitleTracks) }
    val partyContext = androidx.compose.ui.platform.LocalContext.current
    val partyState by remember(partyContext) { com.aliflix.app.party.WatchPartyClient.get(partyContext) }.state.collectAsState()
    var controls by remember { mutableStateOf(true) }
    var interaction by remember { mutableIntStateOf(0) }
    var isScrubbing by remember { mutableStateOf(false) }
    var episodesVisible by remember { mutableStateOf(false) }
    var moreVisible by remember { mutableStateOf(false) }
    var moreInitialSources by remember { mutableStateOf(false) }
    var previewOffset by remember(state.playbackSelection?.key, state.external) { mutableStateOf(false) }
    var shareScene by remember(state.playbackSelection?.key, NativePlaybackService.activeRequestId) { mutableStateOf(false) }
    var partyTopBarHeight by remember { mutableIntStateOf(56) }
    var sheet by remember { mutableStateOf<String?>(null) }
    val subtitleSheetOpen = sheet in listOf("Audio & subtitles", "Languages & subtitles", "Subtitles")
    LaunchedEffect(subtitleSheetOpen) { onSubtitleSheetVisibilityChanged(subtitleSheetOpen) }
    LaunchedEffect(sheet, state.ready, state.playbackSelection?.key) {
        if (state.ready && subtitleSheetOpen) {
            onOpenSubtitleCatalogue()
        }
    }
    var trackRevision by remember(player) { mutableIntStateOf(0) }
    DisposableEffect(player) {
        val observer = object : Player.Listener {
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) { trackRevision++ }
        }
        player?.addListener(observer)
        onDispose { player?.removeListener(observer) }
    }
    var fill by rememberSaveable { mutableStateOf(settings.resizeModeZoom) }
    var hudFeedback by remember { mutableStateOf<HudFeedback?>(null) }
    var hudVisible by remember { mutableStateOf(false) }
    var levelGestureActive by remember { mutableStateOf(false) }
    var hudTimerJob by remember { mutableStateOf<Job?>(null) }
    val coroutineScope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val audioSelection by (NativePlaybackService.audioSelectionState ?: remember {
        kotlinx.coroutines.flow.MutableStateFlow(AudioSelectionState())
    }).collectAsState()
    LaunchedEffect(audioSelection.failed) { audioSelection.failed?.let { snackbar.showSnackbar(it) } }
    val seekFeedback = remember { SeekFeedbackController() }
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val density = LocalDensity.current
    val levelGestureEdge = with(density) { 18.dp.toPx() }
    val layoutDirection = LocalLayoutDirection.current
    val safeInsets = WindowInsets.safeDrawing
    val safeLeftInset = safeInsets.getLeft(density, layoutDirection).toFloat()
    val safeTopInset = safeInsets.getTop(density).toFloat()
    val safeRightInset = safeInsets.getRight(density, layoutDirection).toFloat()
    val safeBottomInset = safeInsets.getBottom(density).toFloat()
    var viewportHeight by remember { mutableIntStateOf(0) }
    var nextCardHeight by remember { mutableIntStateOf(0) }
    val startVolumeGesture = rememberUpdatedState(onVolumeGestureStarted)
    val hudTopPadding = when {
        controls && isLandscape -> 84.dp
        controls -> 104.dp
        isLandscape -> 28.dp
        else -> 72.dp
    }

    LaunchedEffect(seekFeedback.state?.token) {
        if (seekFeedback.state != null) { delay(650); seekFeedback.dismiss() }
    }
    val overlayOpen = sheet != null || episodesVisible || moreVisible || shareScene || previewOffset
    androidx.activity.compose.BackHandler(enabled = previewOffset) { previewOffset = false }
    androidx.activity.compose.BackHandler(enabled = episodesVisible || moreVisible) {
        episodesVisible = false
        moreVisible = false
    }
    LaunchedEffect(overlayOpen) { onOverlayVisibilityChanged(overlayOpen) }
    LaunchedEffect(controls) { onControlsVisibilityChanged(controls) }
    LaunchedEffect(state.message) {
        state.message?.let { snackbar.showSnackbar(it) }
    }
    val preparing = state.stage != null || (!state.ready && state.error == null && player?.mediaItemCount != 0 && (player?.duration ?: 0L) <= 0L)
    val playing = player?.isPlaying == true
    val ended = player?.playbackState == Player.STATE_ENDED
    val duration = (player?.duration ?: 0L).coerceAtLeast(0L)
    val position = (player?.currentPosition ?: 0L).coerceIn(0L, duration.coerceAtLeast(1L))
    val sceneStart = sceneRange?.startMs?.coerceAtMost(duration) ?: 0L
    val sceneEnd = sceneRange?.endMs?.coerceAtMost(duration) ?: duration
    val previewRequest = NativePlaybackService.activeRequest.takeIf {
        !preparing && state.error == null && player?.isCurrentMediaItemSeekable == true && duration > 0
    }
    val thumbnails = remember(NativePlaybackService.activeRequestId, previewRequest?.url, partyContext) {
        previewRequest?.let { PlayerSeekThumbnails(partyContext.applicationContext, it) }
    }
    val previewPosition by rememberUpdatedState(position)
    val previewVisible = com.aliflix.app.ui.common.rememberMobileResumed()
    LaunchedEffect(thumbnails, previewVisible) {
        if (thumbnails != null && previewVisible) thumbnails.run()
    }
    LaunchedEffect(thumbnails, previewVisible, isScrubbing, shareScene) {
        if (thumbnails == null || !previewVisible || isScrubbing || shareScene) return@LaunchedEffect
        delay(650)
        while (true) {
            val anchor = previewPosition
            thumbnails.request((anchor + 2_000L).coerceIn(0, duration - 1), foreground = false)
            delay(2_000)
        }
    }
    LaunchedEffect(thumbnails, previewVisible, playing, previewSurface, state.external) {
        if (thumbnails != null && previewVisible && previewSurface != null && !state.external) {
            delay(120)
            do {
                thumbnails.capture(previewSurface, previewPosition)
                if (playing) delay(1_000)
            } while (playing)
        }
    }
    val currentSeason = state.playbackSelection?.seasonNumber
    val currentEpisode = state.episodeNumber
    val next = if (currentSeason != null && currentEpisode != null) {
        state.episodes
            .asSequence()
            .filter { it.seasonNumber > currentSeason || (it.seasonNumber == currentSeason && it.number > currentEpisode) }
            .minWithOrNull(compareBy<com.aliflix.app.model.Episode>({ it.seasonNumber }, { it.number }))
    } else null
    val activeIntro = state.segments.firstOrNull {
        it.kind == IntroSegmentKind.INTRO && it.isActive(position, duration)
    }

    // Keep the offer through credits and the ended state, including titles without markers.
    var countdownCancelled by remember(state.playbackSelection?.key, state.episodeNumber) { mutableStateOf(false) }
    var episodeAdvanced by remember(state.playbackSelection?.key, state.episodeNumber) { mutableStateOf(false) }
    var lastShownNext by remember(state.playbackSelection?.key, state.episodeNumber) { mutableStateOf<com.aliflix.app.model.Episode?>(null) }
    if (next != null) lastShownNext = next
    val remainingMs = (duration - position).coerceAtLeast(0L)
    val nextWindowStart = upNextWindowStart(duration, state.segments)
    // Reset dismiss if user rewinds well before the outro window.
    LaunchedEffect(position, nextWindowStart) {
        if (countdownCancelled && nextWindowStart != null && position < nextWindowStart - 5_000L) {
            countdownCancelled = false
        }
    }
    val withinNextWindow = ended || (duration > 45_000L && nextWindowStart != null && position >= nextWindowStart)
    val showCountdown = sceneRange == null && !shareScene && next != null && withinNextWindow && !countdownCancelled &&
        !episodeAdvanced && !preparing && state.error == null
    val autoAdvanceArmed = settings.playNextEpisode && (!partyState.active || partyState.host) &&
        showCountdown && !overlayOpen && !isScrubbing && !levelGestureActive && (playing || ended)

    // Smooth Netflix-style 10-second fill countdown (never stuck waiting minutes on long credits,
    // and fires cleanly on HLS STATE_ENDED even when reported duration overshoots decoded length).
    var countdownElapsedMs by remember(state.playbackSelection?.key, state.episodeNumber, showCountdown) { mutableStateOf(0L) }
    val countdownDurationMs = remember(nextWindowStart, duration, ended) {
        if (ended) 2_500L else (nextWindowStart?.let { (duration - it).coerceIn(3_000L, 10_000L) } ?: 10_000L)
    }
    LaunchedEffect(autoAdvanceArmed, ended, state.playbackSelection?.key, state.episodeNumber) {
        if (!autoAdvanceArmed || next == null) return@LaunchedEffect
        if (ended && countdownElapsedMs > countdownDurationMs) countdownElapsedMs = 0L
        val step = 100L
        while (countdownElapsedMs < countdownDurationMs && !episodeAdvanced) {
            delay(step)
            countdownElapsedMs += step
            if (!ended && duration > 0L && (duration - (player?.currentPosition ?: position)) <= 800L) {
                break
            }
        }
        if (!episodeAdvanced) {
            episodeAdvanced = true
            onAutoEpisode(next)
        }
    }
    val countdownProgress = (countdownElapsedMs.toFloat() / countdownDurationMs.coerceAtLeast(1L)).coerceIn(0f, 1f)

    fun showHud(icon: ImageVector, text: String, progress: Float? = null) {
        hudFeedback = HudFeedback(icon, text, progress)
        hudVisible = true
        hudTimerJob?.cancel()
        hudTimerJob = coroutineScope.launch {
            delay(900)
            while (levelGestureActive) delay(100)
            hudVisible = false
        }
    }

    fun seekWithFeedback(forward: Boolean) {
        val current = player ?: return
        if (!current.isCurrentMediaItemSeekable || !current.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) return
        val from = current.currentPosition
        val durationMs = current.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = (from + if (forward) 15_000L else -15_000L).coerceIn(
            sceneRange?.startMs?.coerceAtMost(durationMs) ?: 0L, sceneRange?.endMs?.coerceAtMost(durationMs) ?: durationMs)
        if (target == from) return
        current.seekTo(target)
        seekFeedback.triggerSeek(forward)
        interaction++
    }

    // Auto-hide controls after 3 seconds of inactivity while playing
    LaunchedEffect(playing, controls, interaction, overlayOpen, isScrubbing, state.captionDragging) {
        if (playing && controls && !overlayOpen && !isScrubbing && !state.captionDragging) {
            delay(3000)
            controls = false
        }
    }
    LaunchedEffect(state.error, ended) {
        if (state.error != null) controls = false
        else if (ended) controls = true
    }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { viewportHeight = it.height }
            .pointerInput(preparing, state.error) {
                if (preparing || state.error != null) return@pointerInput
                awaitPointerEventScope {
                    var accumulatedZoom = 1f
                    var pinching = false
                    while (true) {
                        val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        if (event.changes.count { it.pressed } >= 2) {
                            pinching = true
                            val zoomChange = event.calculateZoom()
                            if ((accumulatedZoom > 1f && zoomChange < 1f) || (accumulatedZoom < 1f && zoomChange > 1f)) accumulatedZoom = 1f
                            accumulatedZoom *= zoomChange
                            if (accumulatedZoom > 1.06f && !fill) {
                                accumulatedZoom = 1f
                                fill = true
                                onFit(true)
                                showHud(Icons.Default.AspectRatio, "Fill Screen")
                            } else if (accumulatedZoom < 0.94f && fill) {
                                accumulatedZoom = 1f
                                fill = false
                                onFit(false)
                                showHud(Icons.Default.AspectRatio, "Fit to Screen")
                            }
                        }
                        if (pinching) event.changes.forEach { it.consume() }
                        if (event.changes.none { it.pressed }) {
                            accumulatedZoom = 1f
                            pinching = false
                        }
                    }
                }
            }
            .pointerInput(preparing, state.error, overlayOpen, levelGestureEdge, safeLeftInset, safeTopInset, safeRightInset, safeBottomInset) {
                if (preparing || state.error != null || overlayOpen) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Initial,
                    )
                    if (!playerLevelGestureAllowed(
                            down.position.x,
                            down.position.y,
                            size.width.toFloat(),
                            size.height.toFloat(),
                            levelGestureEdge,
                            safeLeftInset,
                            safeTopInset,
                            safeRightInset,
                            safeBottomInset,
                        )) return@awaitEachGesture
                    awaitPointerEvent(PointerEventPass.Final)
                    if (down.isConsumed && isScrubbing) return@awaitEachGesture
                    val isLeft = down.position.x < size.width / 2f
                    fun adjust(amount: Float) {
                        val delta = -amount / (size.height * .7f).coerceAtLeast(1f)
                        val level = if (isLeft) onBrightnessSwipe(delta) else onVolumeSwipe(delta)
                        val icon = when {
                            isLeft && level <= .25f -> Icons.Default.BrightnessLow
                            isLeft && level < .75f -> Icons.Default.BrightnessMedium
                            isLeft -> Icons.Default.BrightnessHigh
                            level <= .01f -> Icons.AutoMirrored.Filled.VolumeMute
                            level < .5f -> Icons.AutoMirrored.Filled.VolumeDown
                            else -> Icons.AutoMirrored.Filled.VolumeUp
                        }
                        showHud(icon, if (isLeft) "Brightness" else "Volume", level)
                    }
                    var claimed = false
                    var total = androidx.compose.ui.geometry.Offset.Zero
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed || event.changes.count { it.pressed } > 1) break
                            if (change.isConsumed && !claimed) break
                            val delta = change.position - change.previousPosition
                            total += delta
                            if (!claimed) {
                                if (kotlin.math.abs(total.x) > viewConfiguration.touchSlop && kotlin.math.abs(total.x) >= kotlin.math.abs(total.y)) break
                                if (kotlin.math.abs(total.y) <= viewConfiguration.touchSlop) continue
                                claimed = true
                                if (!isLeft) startVolumeGesture.value()
                                levelGestureActive = true
                                adjust(total.y - kotlin.math.sign(total.y) * viewConfiguration.touchSlop)
                            } else adjust(delta.y)
                            change.consume()
                        }
                    } finally { levelGestureActive = false }

                }
            }
    ) {
        // Fullscreen tap / double-tap seek layer (35% / 30% / 35% zones)
        if (!preparing && state.error == null) {
            MobileVideoGestureDetector(
                onToggleControls = {
                    controls = !controls
                    interaction++
                },
                onSeekRewind = { seekWithFeedback(false) },
                onSeekForward = { seekWithFeedback(true) },
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (!controls) SeekFeedbackHud(seekFeedback.state, { seekFeedback.dismiss() })

        // Artwork Background
        AnimatedVisibility(visible = preparing || state.error != null || state.external || ended,
            enter = fadeIn(tween(180)), exit = fadeOut(tween(520, easing = androidx.compose.animation.core.FastOutSlowInEasing))) {
            Box(Modifier.fillMaxSize().background(PlayerInk)) {
                AsyncImage(state.artwork, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = 0.42f)
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(PlayerInk.copy(alpha = 0.32f), PlayerInk.copy(alpha = 0.92f)))))
            }
        }

        // Preparing / Loading Overlay
        AnimatedVisibility(visible = preparing, modifier = Modifier.align(Alignment.Center),
            enter = fadeIn(tween(160)) + androidx.compose.animation.scaleIn(tween(180), initialScale = .96f),
            exit = fadeOut(tween(220)) + androidx.compose.animation.scaleOut(tween(280), targetScale = .92f)) {
            RisingBallLoadingIndicator(Modifier.size(width=144.dp,height=216.dp))
        }

        // In-Player Failure / Error Card (Keeping user inside player)
        if (state.error != null && !preparing) {
            val chooseSource = state.error == ONLINE_SOURCES_UNAVAILABLE
            val officialPlayback = if (chooseSource && !state.isLocalMedia) officialPlaybackLink(state.playbackSelection) else null
            Surface(
                modifier = Modifier.align(Alignment.Center).padding(24.dp).widthIn(max = 440.dp),
                shape = RoundedCornerShape(20.dp),
                color = Color(0xF510131A),
                shadowElevation = 24.dp
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    if (!chooseSource) {
                        Icon(if (state.verificationRequired) Icons.Rounded.VerifiedUser else Icons.Default.CloudOff, contentDescription = null,
                            tint = if (state.verificationRequired) AliflixAccentSecondary else AliflixError, modifier = Modifier.size(42.dp))
                        Text(if (state.verificationRequired) "Verify streaming source" else "Playback Problem", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text(state.error, color = Color.White.copy(alpha = 0.75f), textAlign = TextAlign.Center, fontSize = 13.sp)
                    }
                    if (officialPlayback != null) {
                        FilledTonalButton(onClick = { onOpenOfficialPlayback(officialPlayback.url) }) {
                            Text("Watch on ${officialPlayback.provider}")
                        }
                    }
                    if (chooseSource && officialPlayback == null && state.regionalWatchLink != null) {
                        FilledTonalButton(onClick = { onOpenOfficialPlayback(state.regionalWatchLink) }) {
                            Text("Where to Watch · JustWatch")
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val isOfflineError = state.availableProviders.isEmpty() ||
                            state.error.startsWith("Download unavailable", ignoreCase = true)
                        if (!state.isLocalMedia && !isOfflineError) OutlinedButton(
                            onClick = {
                                moreInitialSources = true
                                moreVisible = true
                            },
                            border = null,
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = com.aliflix.app.ui.common.AliflixSurfaceDefaults.color(com.aliflix.app.ui.common.AliflixSurfaceLevel.Elevated),
                                contentColor = Color.White,
                            ),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.Dns, null, modifier = Modifier.size(16.dp), tint = Color.White)
                            Spacer(Modifier.width(6.dp))
                            Text("Streaming source", color = Color.White, fontSize = 13.sp)
                        }
                        if (officialPlayback == null) Button(
                            onClick = if (state.verificationRequired) onVerifyProvider else onRetry,
                            colors = ButtonDefaults.buttonColors(containerColor = AliflixAccentPrimary),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.Refresh, null, modifier = Modifier.size(16.dp), tint = Color.White)
                            Spacer(Modifier.width(6.dp))
                            Text(if (state.verificationRequired) "Verify" else "Retry", color = Color.White, fontSize = 13.sp)
                        }
                    }
                }
            }
        }

        // External TV Casting Notice
        if (state.external && !preparing && state.error == null) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xE610131A),
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 80.dp).padding(horizontal = 24.dp)
            ) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Default.CastConnected, null, tint = AliflixAccentSecondary, modifier = Modifier.size(22.dp))
                    Column {
                        Text("Playing on your TV", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    }
                }
            }
        }

        if (preparing || state.error != null) {
            IconButton(onClick = onBack, modifier = Modifier.align(Alignment.TopStart)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(20.dp).size(48.dp).clip(CircleShape).background(Color.White.copy(alpha = .07f))) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Color.White)
            }
        }

        // Sleek non-blocking status pill while verifying an alternate provider in the background
        AnimatedVisibility(
            visible = state.checkingAlternativeProvider && !preparing && state.error == null,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(180)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(top = if (controls) 68.dp else 18.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Color(0xE610131A),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = AliflixAccentSecondary,
                    )
                    Text(
                        text = "Switching…",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        // One visibility transition owns the header, transport, timeline and scrim.
        MobilePlayerControlsVisibility(
            visible = controls && !preparing && state.error == null,
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize().background(PlayerScrimColor),
            ) {
                MobilePlayerTopBar(
                    title = state.title,
                    detail = state.detail,
                    // The approved top bar shows the Episodes button for TV content;
                    // the native player knows episode availability directly.
                    isTv = state.episodes.isNotEmpty(),
                    onBack = onBack,
                    onEpisodes = {
                        episodesVisible = true
                        interaction++
                    },
                    onSubtitles = {
                        sheet = if (state.sourceAudioOptions.isNotEmpty()) "Languages & subtitles" else "Subtitles"
                        interaction++
                    },
                    onQuality = {
                        sheet = "Quality"
                        interaction++
                    },
                    onTalk = { interaction++; controls = false; onTalk() },
                    onRotate = {
                        onRotate()
                        interaction++
                    },
                    onMore = {
                        moreInitialSources = false
                        moreVisible = true
                        interaction++
                    },
                    modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(top = 8.dp).onSizeChanged { partyTopBarHeight = it.height },
                )

                com.aliflix.app.party.PartyIndicator(onWatchTogether,
                    Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(top = with(LocalDensity.current) { partyTopBarHeight.toDp() } + 16.dp, end = 20.dp))

                if (!preparing && state.error == null && !(isLandscape && showCountdown)) {
                    MobilePlayerCenterControls(
                        isPlaying = playing,
                        onPlayPause = {
                            player?.let { p ->
                                if (p.playerError != null) p.prepare()
                                if (ended) p.seekTo(sceneStart)
                                if (p.playWhenReady && !ended) p.pause() else { onResumeClicked(); if(onResumeRequested!=null)onResumeRequested()else p.play() }
                            }
                            interaction++
                        },
                        onSeekBack = { seekWithFeedback(false) },
                        onSeekForward = { seekWithFeedback(true) },
                        feedback = seekFeedback.state,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                if (!preparing && state.error == null && sceneEnd > sceneStart) MobilePlayerTimeline(
                    currentPositionMs = (position - sceneStart).coerceAtLeast(0L),
                    durationMs = sceneEnd - sceneStart,
                    bufferedPositionMs = ((player?.bufferedPosition ?: 0L) - sceneStart).coerceAtLeast(0L),
                    onSeek = { targetMs ->
                        player?.seekTo(sceneStart + targetMs)
                        interaction++
                    },
                    preview = { targetMs, modifier -> PlayerSeekThumbnail(thumbnails, sceneStart + targetMs, modifier) },
                    onScrubbingChanged = { scrubbing ->
                        isScrubbing = scrubbing
                        if (scrubbing) interaction++
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                        .padding(bottom = 20.dp),
                )
            }
        }

        // IN-PLAYER BUFFERING INDICATOR (pulsing ring loader)
        if (!preparing && !isScrubbing && state.error == null && player?.playbackState == Player.STATE_BUFFERING) {
            Box(modifier = Modifier.align(Alignment.Center), contentAlignment = Alignment.Center) {
                val infiniteTransition = rememberInfiniteTransition(label = "pulse")
                val pulseScale by infiniteTransition.animateFloat(
                    initialValue = 1f,
                    targetValue = 1.4f,
                    animationSpec = infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse),
                    label = "pulseScale"
                )
                val pulseAlpha by infiniteTransition.animateFloat(
                    initialValue = 0.35f,
                    targetValue = 0.05f,
                    animationSpec = infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse),
                    label = "pulseAlpha"
                )
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .graphicsLayer { scaleX = pulseScale; scaleY = pulseScale; alpha = pulseAlpha }
                        .background(AliflixAccentPrimary, CircleShape)
                )
                CircularProgressIndicator(
                    modifier = Modifier.size(52.dp),
                    color = AliflixAccentPrimary,
                    strokeWidth = 3.dp,
                    trackColor = Color.White.copy(alpha = 0.15f)
                )
            }
        }

        // Hulu end-card action hierarchy in a smaller floating Aliflix control.
        val portraitTop = with(density) {
            val videoBottom = state.videoBottomPx.takeIf { it > 0 } ?: (viewportHeight / 2)
            val captionBottom = state.captionBottomPx.takeIf { it > 0 } ?: videoBottom
            val contentBottom = maxOf(videoBottom, captionBottom)
            val controlsSpace = if (controls) 150.dp.toPx() else 24.dp.toPx()
            val maximum = (viewportHeight - safeBottomInset - controlsSpace - nextCardHeight).coerceAtLeast(safeTopInset)
            (contentBottom + 24.dp.toPx()).coerceIn(safeTopInset, maximum).toDp()
        }
        val animatedPortraitTop by animateDpAsState(portraitTop, spring(dampingRatio = .9f, stiffness = 380f), label = "next-placement")
        val landscapeBottom by animateDpAsState(
            targetValue = with(density) {
                val controlsBottom = (if (controls) 140.dp else 24.dp).toPx()
                val captionsBottom = if (state.captionTopPx > 0) viewportHeight - state.captionTopPx + 16.dp.toPx() else 0f
                maxOf(controlsBottom, captionsBottom).toDp()
            },
            animationSpec = spring(dampingRatio = .9f, stiffness = 380f),
            label = "next-landscape-placement",
        )
        AnimatedVisibility(
            visible = showCountdown,
            enter = fadeIn(tween(180, delayMillis = 40)) + scaleIn(spring(dampingRatio = .88f, stiffness = 430f), initialScale = .94f) +
                slideInVertically(spring(dampingRatio = .9f, stiffness = 430f)) { it / 8 },
            exit = fadeOut(tween(140)) + scaleOut(tween(160), targetScale = .97f) + slideOutVertically(tween(160)) { it / 10 },
            modifier = if (isLandscape) Modifier.align(Alignment.BottomEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                .padding(end = 20.dp, bottom = landscapeBottom)
            else Modifier.align(Alignment.TopCenter).offset(y = animatedPortraitTop).padding(horizontal = 20.dp)
        ) {
            val cardEpisode = next ?: lastShownNext ?: return@AnimatedVisibility
            MobileUpNextCard(
                episode = cardEpisode,
                progress = countdownProgress,
                autoPlayEnabled = settings.playNextEpisode && (!partyState.active || partyState.host),
                onPlay = { if (!episodeAdvanced) { episodeAdvanced = true; onEpisode(cardEpisode) } },
                onCredits = { countdownCancelled = true },
                modifier = Modifier.onSizeChanged { nextCardHeight = it.height },
            )
        }

        // Intro skip control. Outro is represented exclusively by Up Next above.
        val skipSegment = activeIntro
        if (sceneRange == null && !preparing && state.error == null && !overlayOpen && player?.isCurrentMediaItemSeekable == true && !showCountdown) {
            AnimatedVisibility(
                skipSegment != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(end = 20.dp, bottom = if (isLandscape) {
                        if (controls) 140.dp else 24.dp
                    } else with(density) {
                        (viewportHeight - state.videoBottomPx.coerceIn(0, viewportHeight)).toDp() + 12.dp
                    })
            ) {
                skipSegment?.let { marker ->
                    Button(
                        onClick = { player.seekTo(marker.endMs); interaction++ },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AliflixAccentPrimary, contentColor = Color.White),
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)
                    ) {
                        Text(marker.kind.label, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Spacer(Modifier.width(6.dp))
                        Icon(Icons.Default.SkipNext, null, Modifier.size(18.dp))
                    }
                }
            }
        }

        // HUD Indicator (Brightness / Volume / Pinch)
        AnimatedVisibility(
            visible = hudVisible,
            enter = fadeIn(tween(180)) + scaleIn(tween(220, easing = FastOutSlowInEasing), initialScale = 0.96f),
            exit = fadeOut(tween(240)) + scaleOut(tween(240), targetScale = 0.98f),
            modifier = Modifier.align(Alignment.TopCenter).padding(top = hudTopPadding)
        ) {
            hudFeedback?.let { item ->
                val displayedLevel by animateFloatAsState(item.progress ?: 0f,
                    spring(dampingRatio = 1f, stiffness = 800f), label = "player-level")
                Surface(
                    shape = RoundedCornerShape(50), color = Color(0xDC171922),
                    shadowElevation = 4.dp,
                ) {
                    Row(Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(item.icon, item.text, tint = Color.White.copy(alpha = .9f), modifier = Modifier.size(20.dp))
                        if (item.progress != null) {
                            LinearProgressIndicator(
                                progress = { displayedLevel },
                                modifier = Modifier.width(92.dp).height(3.dp).clip(CircleShape),
                                color = Color.White.copy(alpha = .9f), trackColor = Color.White.copy(alpha = .14f),
                            )
                            Text("${(item.progress * 100).toInt()}%", modifier = Modifier.width(36.dp),
                                color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.End)
                        } else Text(item.text, color = Color.White, fontSize = 12.sp)
                    }
                }
            }
        }

        if (previewOffset && !state.external) {
            AliflixSubtitleOffsetCard(
                tenths = settings.subtitleDelayTenths,
                onStep = onSubtitleDelayStep,
                onReset = { onSubtitleDelayChange(0) },
                onTogglePreview = { previewOffset = false },
                preview = true,
                modifier = Modifier.align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .padding(top = if (controls) 80.dp else 12.dp, start = 12.dp, end = 12.dp)
                    .widthIn(max = 340.dp),
            )
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(16.dp))
    }

    // Redesigned Episodes panel (landscape side panel / portrait bottom sheet)
    MobileEpisodesOverlay(
        visible = episodesVisible,
        isLandscape = isLandscape,
        episodes = state.episodes,
        seasonOptions = state.seasons,contentKey=state.title, loadingSeason = state.loadingSeason, seasonError = state.seasonError, onSeasonSelected = onSeasonSelected,
        currentSeason = state.playbackSelection?.seasonNumber,
        currentEpisode = state.episodeNumber,
        onSelectEpisode = { episode ->
            episodesVisible = false
            onEpisode(episode)
            interaction++
        },
        onDismiss = { episodesVisible = false },
    )

    // Redesigned playback settings (More) menu
    val boostAvailability by AudioBoostStatus.availability.collectAsState()
    val playbackSelection = state.playbackSelection
    if (playbackSelection != null) {
        val serverOptions = remember(state.availableServers, state.server) {
            (state.availableServers.ifEmpty { listOf(state.server).filter { it.isNotBlank() } })
                .map { name -> MoviepireServerOption(key = name, label = name, selected = name.equals(state.server, ignoreCase = true)) }
        }
        val activeProvider = playbackSelection.source.identity
        val providerOptions = remember(state.availableProviders, activeProvider, state.server) {
            state.availableProviders.map { provider ->
                StreamingSourceOption(
                    provider = provider,
                    selected = provider == activeProvider,
                    detail = if (provider == activeProvider) state.server else "Choose server",
                )
            }
        }
        MobilePlayerMoreSheet(
            synchronizedPlayback = partyState.active,
            onWatchTogether = onWatchTogether.takeIf { sceneRange == null && !state.isLocalMedia },
            onShareScene = {
                moreVisible = false
                shareScene = true
            }.takeIf { !state.isLocalMedia && duration in 1..86_400_000L && player?.isCurrentMediaItemSeekable == true && !preparing && state.error == null },
            germanEdition = germanEdition.takeUnless { state.isLocalMedia },
            onGermanEdition = onGermanEdition,
            visible = moreVisible,
            audioBoost = settings.boostAudio,
            audioBoostAvailability = boostAvailability,
            onAudioBoostChange = onAudioBoostChange,
            selection = playbackSelection,
            servers = serverOptions,
            providers = providerOptions,
            providerDiscovery = state.providerDiscovery,
            checkingAlternativeProvider = state.checkingAlternativeProvider,
            showStreamingSource = !state.isLocalMedia,
            initialSourcesPage = moreInitialSources,
            allowReselectActive = state.error != null,
            onTryAlternativeProvider = onTryAlternativeProvider.takeIf {
                !state.isLocalMedia && !state.external && state.ready && !preparing &&
                    NativePlaybackService.activeRequest?.offlineDownloadId.isNullOrBlank() && providerOptions.size > 1
            },
            onSelectProvider = { provider -> onSelectProviderServer(provider, "Auto") },
            onRetryProviderServers = onRetryProviderServers,
            onSelectProviderServer = { option ->
                onSelectProviderServer(state.providerDiscovery.provider ?: activeProvider, option.key)
            },
            subtitlesActive = state.activeSubtitleTrack != null,
            subtitleLanguage = state.activeSubtitleTrack?.languageName,
            onOpenSubtitles = {
                moreVisible = false
                sheet = "Audio & subtitles"
            },
            onSelectSpeed = { speed ->
                player?.setPlaybackSpeed(speed)
                onSpeedChange(speed)
                interaction++
            },
            onSelectServer = { option ->
                moreVisible = false
                onSelectServer(option.key)
            },
            onOpenProviderOptions = {
                moreVisible = false
                onServer()
            },
            onDismiss = {
                moreVisible = false
                moreInitialSources = false
            },
            currentSpeed = player?.playbackParameters?.speed,
            onStopPlayback = {
                moreVisible = false
                onStop()
            },
            onOpenWirelessDisplay = ({
                moreVisible = false
                onWireless()
            }).takeIf { sceneRange == null },
            onPlayOnTv = onPlayOnTv.takeIf { sceneRange == null && !state.external },
            castActive = state.external,
            onCast = ({
                moreVisible = false
                if (state.external) {
                    sheet = "CastOptions"
                } else {
                    onReceiver()
                }
                interaction++
                Unit
            }).takeIf { !state.isLocalMedia && (sceneRange == null || state.external) },
        )
        if (shareScene && duration in 1..86_400_000L && !preparing && state.error == null) {
            ShareSceneSheet(playbackSelection, duration, position, thumbnails) {
                shareScene = false
                interaction++
            }
        }
    }

    // MODAL BOTTOM SHEETS (Audio & subtitles, Quality, Cast options)
    if (sheet != null) {
        ModalBottomSheet(
            onDismissRequest = { sheet = null; interaction++ },
            containerColor = Color(0xFF12141B),
            contentColor = Color.White,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            sheetMaxWidth = 560.dp,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            scrimColor = Color.Black.copy(alpha = .48f),
            dragHandle = { BottomSheetDefaults.DragHandle(color = Color.White.copy(alpha = .20f)) }
        ) {
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (sheet == "CastOptions") "Cast" else sheet!!, Modifier.weight(1f),
                    fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                IconButton(onClick = { sheet = null; interaction++ }, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Default.Close, "Close player options", tint = Color.White.copy(alpha = .65f))
                }
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 36.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (sheet) {
                    "CastOptions" -> {
                        SheetOption("Stop casting") {
                            sheet = null
                            onStopCast()
                        }
                        SheetOption("Switch device") {
                            sheet = null
                            onReceiver()
                        }
                    }

                    "Quality" -> {
                        SheetOption("Auto", selected = player?.trackSelectionParameters?.overrides?.values?.none { it.type == C.TRACK_TYPE_VIDEO } == true) {
                            player?.let { it.trackSelectionParameters = it.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO).build() }
                            sheet = null
                        }
                        TrackOptions(player, C.TRACK_TYPE_VIDEO, trackRevision) { _, _ -> sheet = null }
                    }

                    "Audio & subtitles", "Languages & subtitles", "Subtitles" -> {
                        state.videoReleaseInfo?.takeIf { it.displayReleaseName().isNotBlank() }?.let { releaseInfo ->
                            PlayerReleaseIdentityStrip(
                                info = releaseInfo,
                                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            )
                        }
                        if (sheet != "Subtitles") {
                        Text("AUDIO", color = AliflixAccentSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        if (state.sourceAudioOptions.isNotEmpty()) {
                            val nativeGroups=player?.currentTracks?.groups.orEmpty().filter{it.type==C.TRACK_TYPE_AUDIO}
                            val nativeLanguages = nativeGroups.flatMap { group ->
                                (0 until group.length).map { normalizedAudioLanguage(group.getTrackFormat(it).language) }
                            }
                            val haveSourceEditions = state.sourceAudioOptions.any { it.id == it.language }
                            state.sourceAudioOptions.filter { audio ->
                                audio.id != audio.language || (state.companionAudioId == null &&
                                    (nativeLanguages.size <= 1 || audio.language !in nativeLanguages))
                            }.forEach { audio ->
                                SheetOption(audio.label,
                                    if (audio.language.equals(state.playbackSelection?.media?.originalLanguage, true)) "Original" else "",
                                    selected = (state.companionAudioId ?: state.sourceAudioLanguage) == audio.id && state.pendingSourceAudioLanguage == null,
                                    pending = audio.id == state.pendingSourceAudioLanguage) {
                                    onSourceAudioSelected(audio.id)
                                }
                            }
                            if (state.companionAudioId == null && (!haveSourceEditions || nativeLanguages.size > 1))
                                TrackOptions(player, C.TRACK_TYPE_AUDIO, trackRevision, pendingAudio = audioSelection.pending,
                                    confirmedAudio = audioSelection.selected.takeUnless { state.external }, onTrackSelected = onAudioSelected) { _, _ -> }
                        } else TrackOptions(player, C.TRACK_TYPE_AUDIO, trackRevision, pendingAudio = audioSelection.pending, confirmedAudio = audioSelection.selected.takeUnless { state.external }, onTrackSelected = onAudioSelected) { _, _ -> }
                        Spacer(Modifier.height(4.dp))
                        }
                        Text("SUBTITLE SYNC", color = AliflixAccentSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        val syncing = state.audioSyncState == "Syncing…"
                        val synced = state.audioSyncState == "Synced" && state.audioSyncApplied
                        val failed = state.audioSyncState != null && !syncing && !synced
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                FilledTonalButton(
                                    onClick = onSyncWithAudio,
                                    enabled = state.audioSyncAvailable || syncing,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                    shape = RoundedCornerShape(14.dp),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = if (synced) AliflixAccentPrimaryContainer.copy(alpha = .55f)
                                        else AliflixAccentPrimary.copy(alpha = .18f),
                                        contentColor = AliflixAccentSecondary,
                                    ),
                                ) {
                                    when {
                                        syncing -> com.aliflix.app.ui.common.AliflixSyncBars(Modifier.size(22.dp, 26.dp))
                                        synced -> Icon(Icons.Filled.Check, null, Modifier.size(18.dp))
                                        else -> Icon(Icons.Rounded.GraphicEq, null, Modifier.size(20.dp))
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        text = when {
                                            syncing -> "Syncing…"
                                            synced -> "Synced"
                                            else -> "Sync with Audio"
                                        },
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f, fill = false),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        "BETA",
                                        color = AliflixAccentSecondary,
                                        fontSize = 8.sp,
                                        lineHeight = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.5.sp,
                                        maxLines = 1,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(AliflixAccentSecondary.copy(alpha = .12f))
                                            .padding(horizontal = 5.dp, vertical = 2.dp),
                                    )
                                    if (synced && !state.audioSyncDetail.isNullOrBlank()) {
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = state.audioSyncDetail,
                                            color = AliflixAccentSecondary,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(AliflixAccentPrimary.copy(alpha = .24f))
                                                .padding(horizontal = 7.dp, vertical = 3.dp),
                                        )
                                    }
                                    if (syncing) {
                                        Spacer(Modifier.width(8.dp))
                                        Text("Cancel", fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                                    }
                                }
                                if (state.audioSyncApplied) {
                                    TextButton(onClick = onResetSubtitleSync) {
                                        Text("Reset", color = AliflixAccentSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                        if (sheet == "Audio & subtitles" || failed && state.audioSyncAvailable) {
                            AliflixSubtitleOffsetCard(
                                tenths = settings.subtitleDelayTenths,
                                onStep = onSubtitleDelayStep,
                                onReset = { onSubtitleDelayChange(0) },
                                onTogglePreview = {
                                    sheet = null
                                    controls = false
                                    previewOffset = true
                                }.takeIf { state.ready && !state.external },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        // Subtitle Size & Live Preview (exposed in both direct [CC] and More → Audio & subtitles)
                        AliflixSubtitleSizeControl(
                            fontSizeSp = settings.subtitleFontSizeSp,
                            backgroundOpacity = settings.subtitleBackgroundOpacity,
                            onFontSizeChange = onSubtitleFontSizeChange,
                            showPreview = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        )

                        if (sheet == "Audio & subtitles") {
                            AliflixSubtitleOpacityControl(
                                opacity = settings.subtitleBackgroundOpacity,
                                onOpacityChange = onSubtitleOpacityChange,
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            )
                            Spacer(Modifier.height(4.dp))
                        }

                        Text("SUBTITLES", color = AliflixAccentSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                        val embeddedTextSelected = player?.currentTracks?.groups?.any { it.type == C.TRACK_TYPE_TEXT && it.isSelected } == true
                        SheetOption(
                            "Off",
                            selected = state.activeSubtitleTrack == null && (!embeddedTextSelected || player?.trackSelectionParameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true)
                        ) {
                            player?.let { it.trackSelectionParameters = it.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build() }
                            onSubtitleDisable()
                        }
                        TrackOptions(player, C.TRACK_TYPE_TEXT, trackRevision, onTrackSelected = onEmbeddedSubtitleSelected) { _, _ -> }

                        if (state.uploadedSubtitles.isNotEmpty()) {
                            Text("UPLOADED", color = AliflixAccentSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp, modifier = Modifier.padding(top = 6.dp))
                            state.uploadedSubtitles.forEach { track ->
                                val selected = state.activeSubtitleTrack?.id == track.id
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(if (selected) AliflixAccentPrimaryContainer.copy(alpha = .55f) else Color.White.copy(alpha = .035f))
                                        .clickable {
                                            player?.let { it.trackSelectionParameters = it.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build() }
                                            onSubtitle(track)
                                        }
                                        .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            track.releaseName.ifBlank { track.languageName },
                                            color = if (selected) AliflixAccentSecondary else Color.White,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (track.languageName.isNotBlank() && !track.languageName.equals(track.releaseName, ignoreCase = true)) {
                                            Text(track.languageName, color = Color.White.copy(alpha = 0.55f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    if (selected) {
                                        Icon(Icons.Default.Check, "Selected", tint = AliflixAccentSecondary, modifier = Modifier.size(20.dp))
                                    }
                                    onRemoveUploadedSubtitle?.let { remove ->
                                        IconButton(onClick = { remove(track) }, modifier = Modifier.size(48.dp)) {
                                            Icon(Icons.Rounded.DeleteOutline, "Remove subtitle", tint = Color.White.copy(alpha = 0.65f), modifier = Modifier.size(20.dp))
                                        }
                                    }
                                }
                            }
                        }

                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("More Subtitles", Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            onUploadSubtitle?.let { upload ->
                                TextButton(onClick = upload) {
                                    Icon(Icons.Rounded.UploadFile, null, modifier = Modifier.size(16.dp), tint = AliflixAccentSecondary)
                                    Spacer(Modifier.width(4.dp))
                                    Text("Upload", color = AliflixAccentSecondary)
                                }
                            }
                            if (state.isLocalMedia) {
                                TextButton(onClick = onLocalSubtitleSearchToggle) {
                                    Icon(Icons.Rounded.Search, null, modifier = Modifier.size(16.dp), tint = AliflixAccentSecondary)
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = state.localSubtitleSelectedMedia?.title?.takeIf(String::isNotBlank) ?: "Title",
                                        color = AliflixAccentSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 110.dp),
                                    )
                                }
                            }
                            TextButton(onClick = onSubtitleSearch) { Text("Search", color = AliflixAccentSecondary) }
                        }
                        if (state.isLocalMedia && state.localSubtitleSearchOpen) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Color.White.copy(alpha = 0.04f))
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = state.localSubtitleQuery,
                                    onValueChange = onLocalSubtitleQueryChange,
                                    placeholder = { Text("Title") },
                                    singleLine = true,
                                    shape = AliflixCorners.Small,
                                    colors = AliflixSurfaceDefaults.textFieldColors(),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(onSearch = { onLocalSubtitleSearchSubmit() }),
                                    trailingIcon = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (state.localSubtitleQuery.isNotEmpty()) {
                                                IconButton(onClick = { onLocalSubtitleQueryChange("") }, modifier = Modifier.size(36.dp)) {
                                                    Icon(Icons.Rounded.Close, "Clear", tint = Color.White.copy(alpha = 0.65f), modifier = Modifier.size(18.dp))
                                                }
                                            }
                                            IconButton(onClick = onLocalSubtitleSearchSubmit, modifier = Modifier.size(36.dp)) {
                                                Icon(Icons.Rounded.Search, "Search", tint = AliflixAccentSecondary, modifier = Modifier.size(18.dp))
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (state.localSubtitleSearching) {
                                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = AliflixAccentPrimary)
                                }
                                if (state.localSubtitleMatches.isNotEmpty()) {
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        state.localSubtitleMatches.forEach { match ->
                                            val label = buildString {
                                                append(match.title)
                                                if (match.year.isNotBlank()) {
                                                    append(" · ")
                                                    append(match.year)
                                                }
                                            }
                                            FilterChip(
                                                selected = state.localSubtitleSelectedMedia?.id == match.id &&
                                                    state.localSubtitleSelectedMedia.type == match.type,
                                                onClick = { onSelectLocalSubtitleMedia(match) },
                                                label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                                border = null,
                                                colors = AliflixSurfaceDefaults.filterChipColors(),
                                            )
                                        }
                                    }
                                }
                                if (state.localSubtitleSelectedMedia?.type == MediaType.TV) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        LocalEpisodeStepperChip(
                                            prefix = "S",
                                            value = state.localSubtitleSeason,
                                            onStep = { delta ->
                                                val nextSeason = (state.localSubtitleSeason + delta).coerceAtLeast(1)
                                                onLocalSubtitleEpisodeChange(nextSeason, state.localSubtitleEpisode)
                                            },
                                        )
                                        LocalEpisodeStepperChip(
                                            prefix = "E",
                                            value = state.localSubtitleEpisode,
                                            onStep = { delta ->
                                                val nextEpisode = (state.localSubtitleEpisode + delta).coerceAtLeast(1)
                                                onLocalSubtitleEpisodeChange(state.localSubtitleSeason, nextEpisode)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        val loadingTracks = state.subtitleLoading || state.subtitleCatalogueLoading
                        if (loadingTracks) LinearProgressIndicator(Modifier.fillMaxWidth(), color = AliflixAccentPrimary)
                        state.subtitleError?.let { Text(it, color = AliflixError, fontSize = 13.sp) }
                        if (!loadingTracks && subtitleTracks.isEmpty() && state.uploadedSubtitles.isEmpty()) {
                            Text("No subtitles", color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
                        }
                        var language by remember(state.playbackSelection?.key) { mutableStateOf<String?>(null) }
                        val languages = remember(subtitleTracks) {
                            val first = listOf("EN", "AR", "DE")
                            subtitleTracks.distinctBy { it.languageName }.sortedWith(
                                compareBy<SubtitleTrack> { track ->
                                    first.indexOf(track.languageCode).takeIf { it >= 0 } ?: first.size
                                }.thenBy { it.languageName.lowercase(Locale.ROOT) },
                            ).map { it.languageName }
                        }
                        if (languages.isNotEmpty()) {
                            val activeLanguage = language?.takeIf { l -> languages.any { it.equals(l, ignoreCase = true) } }
                                ?: state.activeSubtitleTrack?.let { normalizeMobileSubtitleTracks(listOf(it)).first().languageName }?.takeIf { l -> languages.any { it.equals(l, ignoreCase = true) } }
                                ?: languages.firstOrNull()
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                languages.forEach { name ->
                                    FilterChip(
                                        selected = activeLanguage?.equals(name, ignoreCase = true) == true,
                                        onClick = { language = name },
                                        label = { Text(name) },
                                        border = null,
                                        colors = com.aliflix.app.ui.common.AliflixSurfaceDefaults.filterChipColors()
                                    )
                                }
                            }
                            subtitleTracks.filter { it.languageName.equals(activeLanguage, ignoreCase = true) }.forEach { track ->
                                SheetOption(track.languageName, track.releaseName, selected = state.activeSubtitleTrack?.id == track.id) {
                                    player?.let { it.trackSelectionParameters = it.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build() }
                                    onSubtitle(track)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OpenPlayerButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    Box(
        modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clickable(
            interactionSource = remember { MutableInteractionSource() }, indication = null,
            enabled = enabled, role = Role.Button, onClick = onClick
        ), contentAlignment = Alignment.Center
    ) { content() }
}

@Composable
private fun SheetOption(
    title: String,
    subtitle: String = "",
    selected: Boolean = false,
    pending: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) AliflixAccentPrimaryContainer.copy(alpha = .55f) else Color.White.copy(alpha = .035f))
            .clickable(onClick = onClick)
            .semantics { this.selected = selected; stateDescription = if (pending) "Applying" else if (selected) "Selected" else "" }
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (selected) AliflixAccentSecondary else Color.White, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
            if (subtitle.isNotBlank()) {
                Text(subtitle, color = Color.White.copy(alpha = 0.55f), fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (pending) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = AliflixAccentSecondary)
        } else if (selected) {
            Icon(Icons.Default.Check, "Selected", tint = AliflixAccentSecondary, modifier = Modifier.size(20.dp))
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun TrackOptions(player: Player?, type: Int, revision: Int,
    pendingAudio: String? = null,
    confirmedAudio: String? = null,
    onTrackSelected: ((androidx.media3.common.TrackGroup, Int) -> Unit)? = null, onSelect: (String?, String?) -> Unit) {
    val groups = remember(player, type, revision) { player?.currentTracks?.groups.orEmpty().filter { it.type == type } }
    groups.forEach { group ->
        (0 until group.length).filter { group.isTrackSupported(it, true) }.forEach { index ->
            val format = group.getTrackFormat(index)
            val label = if (type == C.TRACK_TYPE_VIDEO) formatVideoTrackLabel(format.height)
            else if (type == C.TRACK_TYPE_AUDIO) formatAudioTrackLabel(format.language, format.label)
            else format.label ?: format.language?.let { Locale.forLanguageTag(it).displayLanguage }
            ?: "Subtitles"
            SheetOption(label, selected = (if (type == C.TRACK_TYPE_AUDIO && confirmedAudio != null) confirmedAudio == nativeAudioKey(format) else group.isTrackSelected(index)) && pendingAudio != nativeAudioKey(format), pending = pendingAudio == nativeAudioKey(format)) {
                if (onTrackSelected != null) onTrackSelected(group.mediaTrackGroup, index)
                else player?.let {
                    it.trackSelectionParameters = it.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(type, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
                        .build()
                }
                onSelect(format.language, format.label)
            }
        }
    }
    if (groups.isEmpty() && type == C.TRACK_TYPE_AUDIO) {
        Text("Original audio", color = Color.White.copy(alpha = 0.6f), modifier = Modifier.padding(14.dp))
    }
}

internal fun playerTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(Locale.ROOT, seconds / 3600, seconds / 60 % 60, seconds % 60)
    else "%d:%02d".format(Locale.ROOT, seconds / 60, seconds % 60)
}

@Composable
private fun LocalEpisodeStepperChip(
    prefix: String,
    value: Int,
    onStep: (Int) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .padding(horizontal = 4.dp),
    ) {
        IconButton(onClick = { onStep(-1) }, enabled = value > 1, modifier = Modifier.size(36.dp)) {
            Text("−", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
        Text(
            text = "$prefix$value",
            color = AliflixAccentSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"),
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        IconButton(onClick = { onStep(1) }, modifier = Modifier.size(36.dp)) {
            Text("+", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun PlayerReleaseIdentityStrip(
    info: VideoReleaseInfo,
    modifier: Modifier = Modifier,
) {
    val releaseName = remember(info) { info.displayReleaseName() }
    val tags = remember(info) { info.digitalTags() }
    var expanded by remember(releaseName) { mutableStateOf(false) }
    var copied by remember(releaseName) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_600)
            copied = false
        }
    }

    Column(
        modifier = modifier
            .testTag("player-release-identity")
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White.copy(alpha = 0.045f))
            .animateContentSize()
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = releaseName,
                color = Color.White.copy(alpha = 0.90f),
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.Medium,
                maxLines = if (expanded) 4 else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { expanded = !expanded },
            )
            IconButton(
                onClick = {
                    clipboard.setText(AnnotatedString(releaseName))
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    copied = true
                },
                modifier = Modifier.size(30.dp).testTag("player-release-copy"),
            ) {
                Icon(
                    imageVector = if (copied) Icons.Filled.Check else Icons.Rounded.ContentCopy,
                    contentDescription = "Copy",
                    tint = if (copied) AliflixAccentSecondary else Color.White.copy(alpha = 0.62f),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        if (tags.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                tags.forEach { tag ->
                    val highlighted = tag.equals("2160p", true) || tag.equals("4K", true) ||
                        tag.equals("10bit", true) || tag.equals("DV", true) ||
                        tag.startsWith("HDR", true) || tag.equals("HLG", true) ||
                        tag.contains("Atmos", true)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                if (highlighted) AliflixAccentPrimary.copy(alpha = 0.22f)
                                else Color.White.copy(alpha = 0.08f),
                            )
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = tag,
                            color = if (highlighted) Color.White.copy(alpha = 0.96f) else Color.White.copy(alpha = 0.78f),
                            fontSize = 10.5.sp,
                            lineHeight = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}
