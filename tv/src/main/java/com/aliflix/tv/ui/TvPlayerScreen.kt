@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.aliflix.tv.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.Tracks
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.aliflix.tv.TvDeviceProfile
import com.aliflix.tv.TvTrackOption
import com.aliflix.tv.data.TvEpisode
import com.aliflix.tv.data.TvSubtitleOption
import com.aliflix.tv.options
import com.aliflix.tv.videoQualityOptions
import com.aliflix.tvlink.TvEpisodeRef
import com.aliflix.tvlink.TvPlayback
import com.aliflix.tvlink.TvProgressEntry
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * 10-foot full-parity Compose TV Player HUD wrapping Media3 PlayerView + TvExternalCaptions.
 * Zero descriptive text and zero provider names while loading/buffering/recovering.
 */
@Composable
internal fun TvPlayerScreen(
    playerView: PlayerView,
    title: String,
    artworkUrl: String = "",
    profile: TvDeviceProfile,
    tracks: Tracks,
    playback: TvPlayback?,
    selectedVideoHeight: Int?,
    onSelectVideoQuality: (height: Int?, lowQuality: Boolean) -> Unit,
    onSwitchSource: () -> Unit,
    onPlaybackChange: (TvPlayback) -> Unit,
    onTrack: (Int, TvTrackOption?) -> Unit,
    onLanguage: (String) -> Unit,
    language: String,
    dismissNext: Int,
    onIntroVisibleChanged: (Boolean) -> Unit,
    subtitleBadge: String?,
    isPlaying: Boolean,
    isEnded: Boolean,
    buffering: Boolean,
    playedOnce: Boolean,
    positionMs: Long,
    bufferedMs: Long,
    durationMs: Long,
    trickplayLabel: String?,
    controlsVisible: Boolean,
    drawerOpen: String?,
    onDrawerChange: (String?) -> Unit,
    syncStatus: String?,
    syncDetail: String?,
    syncApplied: Boolean,
    syncBusy: Boolean,
    hasCaptions: Boolean,
    subtitleDelayMs: Long,
    onStepSubtitleDelay: (Long) -> Unit,
    onResetSubtitleDelay: () -> Unit,
    onResetSubtitleSync: () -> Unit,
    activeSubtitleOptionId: String?,
    showSkipIntro: Boolean,
    nextEpisode: TvEpisodeRef?,
    outroStartMs: Long,
    autoPlayNext: Boolean,
    availableSeasons: List<Int>,
    selectedDrawerSeason: Int,
    loadingDrawerSeason: Boolean,
    onSelectDrawerSeason: (Int) -> Unit,
    episodes: List<TvEpisode>,
    progressMap: Map<String, TvProgressEntry>,
    mediaKey: String,
    currentSeason: Int,
    currentEpisodeNumber: Int,
    subtitleOptions: List<TvSubtitleOption>,
    loadingSubtitles: Boolean,
    playbackError: String? = null,
    onRetryPlayback: () -> Unit = {},
    onNextOverlayVisibleChanged: (Boolean) -> Unit,
    onBack: () -> Unit,
    onPlayPause: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onSyncSubtitles: () -> Unit,
    onOpenSubtitles: () -> Unit,
    onPickSubtitle: (TvSubtitleOption) -> Unit,
    onDisableSubtitles: () -> Unit,
    onSkipIntro: () -> Unit,
    onPlayNext: () -> Unit,
    onPickEpisode: (TvEpisode) -> Unit,
    onUserActivity: () -> Unit,
) {
    var nextDismissed by remember(title, currentSeason, currentEpisodeNumber) { mutableStateOf(false) }
    var nextAdvanced by remember(title, currentSeason, currentEpisodeNumber) { mutableStateOf(false) }
    var countdownMs by remember(title, currentSeason, currentEpisodeNumber) { mutableLongStateOf(0L) }
    var showLanguagePicker by remember { mutableStateOf(false) }
    val skipFocus = remember { FocusRequester() }
    val triggerFocus = remember { FocusRequester() }
    var previousDrawer by remember { mutableStateOf<String?>(null) }
    val audio = remember(tracks) { tracks.options(C.TRACK_TYPE_AUDIO) }
    val videoQualities = remember(tracks) { tracks.videoQualityOptions() }
    val subtitles = remember(tracks) { tracks.options(C.TRACK_TYPE_TEXT) }
    val playFocus = remember { FocusRequester() }
    val drawerFirstFocus = remember { FocusRequester() }
    val drawerCloseFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val episodesListState = rememberLazyListState()

    val validOutro = outroStartMs.takeIf {
        it >= 0 && it < durationMs && (durationMs < 120_000L || it >= durationMs / 2)
    }
    val nextWindowStart = remember(durationMs, validOutro) {
        if (durationMs <= 0L) null
        else {
            val tail = (durationMs / 10L).coerceIn(1_000L, 30_000L)
            validOutro ?: (durationMs - tail)
        }
    }
    val inNextWindow = nextEpisode != null && (isEnded || (nextWindowStart != null && positionMs >= nextWindowStart))
    val showNext = inNextWindow && !nextDismissed && !nextAdvanced && drawerOpen == null &&
        !controlsVisible && playbackError == null && !buffering
    val canSkip = showSkipIntro && !showNext && !controlsVisible && drawerOpen == null && playbackError == null && playback != null
    val canAdvance = isEnded || (validOutro != null && positionMs >= validOutro)

    LaunchedEffect(canSkip) {
        onIntroVisibleChanged(canSkip)
        if (canSkip) runCatching { skipFocus.requestFocus() }
    }
    var handledDismiss by remember { mutableIntStateOf(dismissNext) }
    LaunchedEffect(dismissNext) {
        if (dismissNext != handledDismiss) {
            handledDismiss = dismissNext
            nextDismissed = true
        }
    }
    val countdownTotal = if (isEnded) 3_000L else 10_000L

    LaunchedEffect(showNext) { onNextOverlayVisibleChanged(showNext) }
    LaunchedEffect(inNextWindow) { if (!inNextWindow) countdownMs = 0L }
    LaunchedEffect(inNextWindow, nextDismissed) { if (nextDismissed && !inNextWindow) nextDismissed = false }

    LaunchedEffect(showNext, autoPlayNext, isPlaying, isEnded, canAdvance) {
        if (!showNext || !canAdvance || !autoPlayNext || (!isPlaying && !isEnded)) return@LaunchedEffect
        while (countdownMs < countdownTotal && !nextAdvanced) {
            delay(250L)
            countdownMs += 250L
        }
        if (!nextAdvanced) {
            nextAdvanced = true
            onPlayNext()
        }
    }

    LaunchedEffect(playbackError) {
        if (playbackError != null) {
            delay(50)
            runCatching { retryFocus.requestFocus() }
        }
    }

    LaunchedEffect(controlsVisible, drawerOpen) {
        if (drawerOpen == null) showLanguagePicker = false
        if (drawerOpen != null) {
            previousDrawer = drawerOpen
            if (drawerOpen == "episodes" && episodes.isNotEmpty()) {
                val curIdx = episodes.indexOfFirst { it.season == currentSeason && it.number == currentEpisodeNumber }
                if (curIdx > 0) runCatching { episodesListState.scrollToItem(curIdx) }
            }
            delay(32)
            if (!runCatching { drawerFirstFocus.requestFocus() }.getOrDefault(false)) {
                runCatching { drawerCloseFocus.requestFocus() }
            }
        } else if (controlsVisible) {
            val restore = previousDrawer
            previousDrawer = null
            if (restore == null || !runCatching { triggerFocus.requestFocus() }.getOrDefault(false)) {
                runCatching { playFocus.requestFocus() }
            }
        }
    }

    val initialLoading = !playedOnce && buffering && playbackError == null
    val loadingBackdropReq = rememberTvImageRequest(
        url = artworkUrl,
        widthDp = if (profile.isConstrainedTv) 780.dp else 1280.dp,
        heightDp = if (profile.isConstrainedTv) 440.dp else 720.dp,
        maxWidthPx = if (profile.isConstrainedTv) 780 else 1280,
        maxHeightPx = if (profile.isConstrainedTv) 440 else 720,
    )

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = {
                (playerView.parent as? android.view.ViewGroup)?.removeView(playerView)
                playerView
            },
            modifier = Modifier.fillMaxSize(),
        )

        // Initial loading slate: dimmed artwork + title + badge + spinner (ZERO provider names!)
        if (initialLoading) {
            Box(Modifier.fillMaxSize().background(TvPalette.Background)) {
                if (artworkUrl.isNotBlank()) {
                    AsyncImage(
                        model = loadingBackdropReq,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        alpha = 0.34f,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(
                            listOf(
                                TvPalette.Background.copy(alpha = 0.45f),
                                TvPalette.Background.copy(alpha = 0.85f),
                            ),
                        ),
                    ),
                )
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    CircularProgressIndicator(
                        color = TvPalette.AccentFocus,
                        strokeWidth = 3.dp,
                        modifier = Modifier.size(44.dp),
                    )
                    if (title.isNotBlank()) {
                        Text(
                            text = title,
                            color = TvPalette.ContentPrimary,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = TvPalette.SafeMargin),
                        )
                    }
                    if (!subtitleBadge.isNullOrBlank()) {
                        Text(
                            text = subtitleBadge,
                            color = TvPalette.AccentFocus,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        } else if (buffering && playbackError == null) {
            CircularProgressIndicator(
                color = TvPalette.AccentFocus,
                modifier = Modifier.align(Alignment.Center).size(42.dp),
            )
        }

        if (playbackError != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(TvPalette.SurfaceElevated.copy(alpha = 0.96f))
                    .padding(horizontal = 36.dp, vertical = 28.dp)
                    .focusGroup(),
                verticalArrangement = Arrangement.spacedBy(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = playbackError,
                    color = TvPalette.ContentPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvActionButton(
                        label = "Retry",
                        icon = Icons.Rounded.Refresh,
                        primary = true,
                        onClick = onRetryPlayback,
                        modifier = Modifier.focusRequester(retryFocus),
                    )
                    TvActionButton(
                        label = "Back",
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        onClick = onBack,
                    )
                }
            }
        }

        if (canSkip) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = TvPalette.SafeMargin, bottom = if (controlsVisible) 180.dp else 56.dp),
            ) {
                TvActionButton(
                    label = "Skip Intro",
                    icon = Icons.Rounded.SkipNext,
                    primary = true,
                    onClick = onSkipIntro,
                    modifier = Modifier.focusRequester(skipFocus),
                )
            }
        }

        // Sync status badge (top-right, cleanly separated from trickplay HUD)
        AnimatedVisibility(
            visible = !syncStatus.isNullOrBlank() && !controlsVisible && playbackError == null,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(180)),
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 36.dp, end = TvPalette.SafeMargin),
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(TvPalette.SurfaceElevated.copy(alpha = 0.92f))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (syncBusy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = TvPalette.AccentFocus)
                Text(syncStatus.orEmpty(), color = TvPalette.ContentPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }

        // Hidden-controls trickplay mini seekbar + delta pill
        AnimatedVisibility(
            visible = !trickplayLabel.isNullOrBlank() && !controlsVisible && drawerOpen == null && playbackError == null,
            enter = fadeIn(tween(100)),
            exit = fadeOut(tween(180)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = TvPalette.SafeMargin, vertical = 38.dp),
        ) {
            val frac = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(TvPalette.SurfaceElevated.copy(alpha = 0.92f))
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(trickplayLabel.orEmpty(), color = TvPalette.AccentFocus, fontSize = 14.sp, fontWeight = FontWeight.Black)
                    Text(formatClock(positionMs), color = TvPalette.ContentPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = 0.25f)),
                ) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(TvPalette.AccentFocus))
                }
            }
        }

        TvNextEpisodeOverlay(
            visible = showNext,
            episode = nextEpisode,
            progress = (countdownMs.toFloat() / countdownTotal).coerceIn(0f, 1f),
            autoPlay = autoPlayNext && canAdvance,
            onPlayNow = {
                if (!nextAdvanced) {
                    nextAdvanced = true
                    onPlayNext()
                }
            },
            onDismiss = { nextDismissed = true },
            modifier = Modifier.align(Alignment.BottomEnd),
        )

        if (controlsVisible && drawerOpen == null && playbackError == null && !initialLoading) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.Black.copy(alpha = 0.72f),
                                Color.Transparent,
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.88f),
                            ),
                        ),
                    ),
            ) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .padding(horizontal = TvPalette.SafeMargin, vertical = 30.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    TvActionButton(label = "Back", icon = Icons.AutoMirrored.Rounded.ArrowBack, onClick = onBack)
                    Column(Modifier.weight(1f)) {
                        Text(title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!subtitleBadge.isNullOrBlank()) {
                            Text(subtitleBadge, color = TvPalette.AccentFocus, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (!syncStatus.isNullOrBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (syncBusy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = TvPalette.AccentFocus)
                            Text(
                                syncStatus,
                                color = if (syncBusy) TvPalette.AccentFocus else TvPalette.Success,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = TvPalette.SafeMargin, vertical = 32.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    TvSeekBarRow(positionMs, bufferedMs, durationMs, onSeekBy, onPlayPause)

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.focusGroup(),
                    ) {
                        TvActionButton(label = "−15 s", icon = Icons.Rounded.FastRewind, onClick = { onUserActivity(); onSeekBy(-15_000L) })
                        TvActionButton(
                            label = if (isEnded) "Replay" else if (isPlaying) "Pause" else "Play",
                            icon = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            primary = true,
                            onClick = { onUserActivity(); onPlayPause() },
                            modifier = Modifier.focusRequester(playFocus),
                        )
                        TvActionButton(label = "+15 s", icon = Icons.Rounded.FastForward, onClick = { onUserActivity(); onSeekBy(15_000L) })
                        if (nextEpisode != null) {
                            TvActionButton("Next", onPlayNext, icon = Icons.Rounded.SkipNext)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.focusGroup()) {
                        fun trigger(name: String): Modifier =
                            if (previousDrawer == name) Modifier.focusRequester(triggerFocus) else Modifier
                        TvActionButton(
                            "Subtitles",
                            {
                                onOpenSubtitles()
                                onDrawerChange("subs")
                            },
                            trigger("subs"),
                            Icons.Rounded.Subtitles,
                            selected = hasCaptions || subtitles.any { it.selected },
                        )
                        if (hasCaptions) {
                            TvActionButton(
                                if (syncBusy) "Syncing…" else "Sync subtitles",
                                onSyncSubtitles,
                                icon = Icons.Rounded.Sync,
                                selected = syncApplied,
                            )
                        }
                        if (episodes.isNotEmpty() || availableSeasons.isNotEmpty()) {
                            TvActionButton("Episodes", { onDrawerChange("episodes") }, trigger("episodes"), Icons.AutoMirrored.Rounded.List)
                        }
                        TvActionButton("Playback", { onDrawerChange("playback") }, trigger("playback"), Icons.Rounded.Tune)
                    }
                }
            }
        }

        if (drawerOpen != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(440.dp)
                    .fillMaxHeight()
                    .background(TvPalette.SurfacePrimary.copy(alpha = 0.97f))
                    .padding(28.dp)
                    .focusProperties { onExit = { cancelFocusChange() } }
                    .focusGroup(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        when (drawerOpen) { "subs" -> "Subtitles"; "episodes" -> "Episodes"; else -> "Playback" },
                        color = TvPalette.ContentPrimary,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    TvActionButton(
                        label = "Close",
                        icon = Icons.Rounded.Close,
                        onClick = { onDrawerChange(null) },
                        modifier = Modifier.focusRequester(drawerCloseFocus),
                    )
                }

                when {
                    drawerOpen == "playback" && playback != null -> {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                            item(key = "pb_speed", contentType = "drawer_row") {
                                TvSettingRow(
                                    label = "Speed",
                                    value = "${playback.speed}×",
                                    onClick = {
                                        val next = nextFloatAfterNearest(PLAYBACK_SPEEDS, playback.speed)
                                        onPlaybackChange(playback.copy(speed = next))
                                    },
                                    onStep = { dir ->
                                        val next = stepFloatOption(PLAYBACK_SPEEDS, playback.speed, dir)
                                        onPlaybackChange(playback.copy(speed = next))
                                    },
                                    modifier = Modifier.focusRequester(drawerFirstFocus),
                                )
                            }
                            item(key = "pb_picture", contentType = "drawer_row") {
                                TvSettingRow(
                                    label = "Picture",
                                    value = if (playback.zoom) "Zoom" else "Fit",
                                    onClick = { onPlaybackChange(playback.copy(zoom = !playback.zoom)) },
                                    onStep = { onPlaybackChange(playback.copy(zoom = !playback.zoom)) },
                                )
                            }
                            item(key = "pb_boost", contentType = "drawer_row") {
                                TvSettingRow(
                                    label = "Audio Boost",
                                    value = if (playback.boostAudio) "On" else "Off",
                                    accentValue = playback.boostAudio,
                                    onClick = { onPlaybackChange(playback.copy(boostAudio = !playback.boostAudio)) },
                                    onStep = { onPlaybackChange(playback.copy(boostAudio = !playback.boostAudio)) },
                                )
                            }
                            item(key = "pb_switch", contentType = "drawer_row") {
                                TvSettingRow(
                                    label = "Switch Source",
                                    value = "Next",
                                    icon = Icons.Rounded.SwapHoriz,
                                    onClick = {
                                        onDrawerChange(null)
                                        onSwitchSource()
                                    },
                                )
                            }
                            item(key = "pb_q_head", contentType = "drawer_heading") { DrawerHeading("Quality") }
                            item(key = "pb_q_auto", contentType = "drawer_row") {
                                val autoSelected = selectedVideoHeight == null && !playback.lowQuality
                                TvSettingRow(
                                    label = "Auto",
                                    value = if (autoSelected) "✓" else "",
                                    accentValue = autoSelected,
                                    onClick = { onSelectVideoQuality(null, false) },
                                )
                            }
                            item(key = "pb_q_saver", contentType = "drawer_row") {
                                val saverSelected = selectedVideoHeight == null && playback.lowQuality
                                TvSettingRow(
                                    label = "Data Saver",
                                    value = if (saverSelected) "✓" else "480p",
                                    accentValue = saverSelected,
                                    onClick = { onSelectVideoQuality(null, true) },
                                )
                            }
                            items(videoQualities, key = { "vq:${it.height}" }, contentType = { "drawer_row" }) { q ->
                                val selected = selectedVideoHeight == q.height
                                TvSettingRow(
                                    label = q.label,
                                    value = if (selected) "✓" else "",
                                    accentValue = selected,
                                    onClick = { onSelectVideoQuality(q.height, false) },
                                )
                            }
                            if (audio.isNotEmpty()) item(key = "pb_a_head", contentType = "drawer_heading") { DrawerHeading("Audio") }
                            items(audio, contentType = { "drawer_row" }) { option ->
                                TvSettingRow(
                                    option.label,
                                    if (option.selected) "✓" else "",
                                    { onTrack(C.TRACK_TYPE_AUDIO, option) },
                                    accentValue = option.selected,
                                )
                            }
                        }
                    }

                    drawerOpen == "subs" && playback != null -> {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                            item {
                                TvSettingRow(
                                    label = "Off",
                                    value = if (!hasCaptions && subtitles.none { it.selected }) "✓" else "",
                                    accentValue = !hasCaptions && subtitles.none { it.selected },
                                    onClick = {
                                        onDisableSubtitles()
                                        onDrawerChange(null)
                                    },
                                    modifier = Modifier.focusRequester(drawerFirstFocus),
                                )
                            }
                            if (hasCaptions) {
                                item {
                                    TvSettingRow(
                                        label = "Sync subtitles",
                                        value = when {
                                            syncBusy -> "…"
                                            syncApplied && !syncDetail.isNullOrBlank() -> "✓ $syncDetail"
                                            syncApplied -> "✓"
                                            else -> ""
                                        },
                                        accentValue = syncApplied || syncBusy,
                                        onClick = {
                                            onSyncSubtitles()
                                            onDrawerChange(null)
                                        },
                                    )
                                }
                                if (syncApplied) {
                                    item {
                                        TvSettingRow(
                                            label = "Reset Sync",
                                            value = "",
                                            icon = Icons.Rounded.RestartAlt,
                                            onClick = onResetSubtitleSync,
                                        )
                                    }
                                }
                                item {
                                    TvSubtitleTimingRow(
                                        delayMs = subtitleDelayMs,
                                        onStep = onStepSubtitleDelay,
                                        onReset = onResetSubtitleDelay,
                                    )
                                }
                            }
                            item(key = "sub_lang", contentType = "drawer_row") {
                                TvSettingRow(
                                    "Language",
                                    SUBTITLE_LANGUAGES.find { it.first.equals(language, true) }?.second ?: language.uppercase(),
                                    onClick = { showLanguagePicker = true },
                                    onStep = { dir ->
                                        val idx = SUBTITLE_LANGUAGES.indexOfFirst { it.first.equals(language, true) }.coerceAtLeast(0)
                                        val next = SUBTITLE_LANGUAGES[(idx + dir + SUBTITLE_LANGUAGES.size) % SUBTITLE_LANGUAGES.size].first
                                        onLanguage(next)
                                    },
                                )
                            }
                            item(key = "sub_online_head", contentType = "drawer_heading") { DrawerHeading("Online") }
                            if (loadingSubtitles) item(key = "sub_loading", contentType = "drawer_loading") {
                                CircularProgressIndicator(Modifier.padding(12.dp).size(28.dp), color = TvPalette.AccentFocus)
                            } else if (subtitleOptions.isEmpty()) item(key = "sub_retry", contentType = "drawer_row") {
                                TvActionButton("Retry", onOpenSubtitles, icon = Icons.Rounded.Refresh)
                            }
                            items(subtitleOptions, key = { it.id }, contentType = { "drawer_row" }) { opt ->
                                val selected = activeSubtitleOptionId == opt.id
                                TvSettingRow(
                                    opt.releaseName.ifBlank { opt.fileName }.ifBlank { opt.languageName },
                                    if (selected) "✓" else if (opt.hearingImpaired) "SDH" else opt.languageCode,
                                    { onPickSubtitle(opt); onDrawerChange(null) },
                                    accentValue = selected,
                                )
                            }
                            if (subtitles.isNotEmpty()) item(key = "sub_emb_head", contentType = "drawer_heading") { DrawerHeading("Embedded") }
                            items(subtitles, contentType = { "drawer_row" }) { option ->
                                TvSettingRow(
                                    option.label,
                                    if (option.selected) "✓" else "",
                                    {
                                        onTrack(C.TRACK_TYPE_TEXT, option)
                                        onDrawerChange(null)
                                    },
                                    accentValue = option.selected,
                                )
                            }
                            item(key = "sub_style_head", contentType = "drawer_heading") { DrawerHeading("Appearance") }
                            item(key = "sub_size", contentType = "drawer_row") {
                                TvSettingRow(
                                    label = "Text Size",
                                    value = subtitleSizeLabel(playback.subtitleSize),
                                    onClick = {
                                        val size = nextFloatAfterNearest(SUBTITLE_SIZES.map { it.first }, playback.subtitleSize)
                                        onPlaybackChange(playback.copy(subtitleSize = size))
                                    },
                                    onStep = { dir ->
                                        val size = stepFloatOption(SUBTITLE_SIZES.map { it.first }, playback.subtitleSize, dir)
                                        onPlaybackChange(playback.copy(subtitleSize = size))
                                    },
                                )
                            }
                            item(key = "sub_bg", contentType = "drawer_row") {
                                TvSettingRow(
                                    label = "Background",
                                    value = subtitleOpacityLabel(playback.subtitleOpacity),
                                    onClick = {
                                        val op = nextFloatAfterNearest(SUBTITLE_OPACITIES, playback.subtitleOpacity)
                                        onPlaybackChange(playback.copy(subtitleOpacity = op))
                                    },
                                    onStep = { dir ->
                                        val op = stepFloatOption(SUBTITLE_OPACITIES, playback.subtitleOpacity, dir)
                                        onPlaybackChange(playback.copy(subtitleOpacity = op))
                                    },
                                )
                            }
                            item(key = "sub_pos", contentType = "drawer_row") {
                                TvSettingRow(
                                    label = "Position",
                                    value = subtitlePositionLabel(playback.subtitleOffset),
                                    onClick = {
                                        val pos = nextIntAfterNearest(SUBTITLE_POSITIONS.map { it.first }, playback.subtitleOffset)
                                        onPlaybackChange(playback.copy(subtitleOffset = pos))
                                    },
                                    onStep = { dir ->
                                        val pos = stepIntOption(SUBTITLE_POSITIONS.map { it.first }, playback.subtitleOffset, dir)
                                        onPlaybackChange(playback.copy(subtitleOffset = pos))
                                    },
                                )
                            }
                        }
                    }

                    else -> {
                        val drawerEpisodes = remember(episodes, selectedDrawerSeason, availableSeasons) {
                            if (availableSeasons.size > 1) episodes.filter { it.season == selectedDrawerSeason }
                            else episodes
                        }
                        if (availableSeasons.size > 1) {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth().focusRestorer().focusGroup(),
                            ) {
                                items(availableSeasons, key = { "ds:$it" }, contentType = { "season_tab" }) { seasonNum ->
                                    TvUnderlineTab(
                                        label = "S$seasonNum",
                                        selected = selectedDrawerSeason == seasonNum,
                                        onClick = { onSelectDrawerSeason(seasonNum) },
                                    )
                                }
                            }
                        }
                        if (loadingDrawerSeason) {
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = TvPalette.AccentFocus, modifier = Modifier.size(30.dp))
                            }
                        } else {
                            LazyColumn(
                                state = episodesListState,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                itemsIndexed(drawerEpisodes, key = { _, ep -> "dr:${ep.season}:${ep.number}" }, contentType = { _, _ -> "episode_row" }) { idx, ep ->
                                    val current = ep.season == currentSeason && ep.number == currentEpisodeNumber
                                    val epProg = progressMap["$mediaKey:s${ep.season}:e${ep.number}"]
                                    val frac = epProg?.let {
                                        if (it.durationMs > 0) (it.positionMs.toFloat() / it.durationMs).coerceIn(0f, 1f) else 0f
                                    } ?: 0f
                                    val stillReq = rememberTvImageRequest(
                                        url = ep.stillUrl("w300"),
                                        widthDp = 96.dp,
                                        heightDp = 54.dp,
                                        maxWidthPx = 300,
                                        maxHeightPx = 169,
                                    )
                                    TvCardSurface(
                                        onClick = { onPickEpisode(ep); onDrawerChange(null) },
                                        containerColor = if (current) TvPalette.AccentContainer else TvPalette.SurfaceSecondary,
                                        shape = RoundedCornerShape(10.dp),
                                        focusedScale = 1.02f,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .then(
                                                if (current || (drawerEpisodes.none { it.season == currentSeason && it.number == currentEpisodeNumber } && idx == 0))
                                                    Modifier.focusRequester(drawerFirstFocus) else Modifier,
                                            ),
                                    ) {
                                        Column(Modifier.fillMaxWidth()) {
                                            Row(
                                                Modifier.padding(10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            ) {
                                                Box(
                                                    Modifier
                                                        .size(width = 96.dp, height = 54.dp)
                                                        .clip(RoundedCornerShape(6.dp))
                                                        .background(TvPalette.SurfacePrimary),
                                                ) {
                                                    if (ep.stillUrl.isNotBlank()) {
                                                        AsyncImage(
                                                            model = stillReq,
                                                            contentDescription = ep.title,
                                                            contentScale = ContentScale.Crop,
                                                            modifier = Modifier.fillMaxSize(),
                                                        )
                                                    }
                                                }
                                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                    Text(
                                                        "S${ep.season} E${ep.number}" + if (ep.runtimeMinutes > 0) " · ${ep.runtimeMinutes}m" else "",
                                                        color = TvPalette.AccentFocus,
                                                        fontSize = 11.sp,
                                                        fontWeight = FontWeight.Black,
                                                    )
                                                    Text(
                                                        ep.title,
                                                        color = TvPalette.ContentPrimary,
                                                        fontSize = 14.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                            if (frac > 0f) {
                                                Box(
                                                    Modifier
                                                        .fillMaxWidth()
                                                        .height(3.dp)
                                                        .background(Color.White.copy(alpha = 0.20f)),
                                                ) {
                                                    Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(TvPalette.AccentFocus))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (showLanguagePicker) {
            TvLanguagePickerOverlay(
                selectedCode = language,
                languages = SUBTITLE_LANGUAGES,
                onSelect = { code ->
                    showLanguagePicker = false
                    onLanguage(code)
                },
                onDismiss = { showLanguagePicker = false },
            )
        }
    }
}

@Composable
private fun TvSubtitleTimingRow(
    delayMs: Long,
    onStep: (Long) -> Unit,
    onReset: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val sec = delayMs / 1000.0
    val formatted = when {
        delayMs == 0L -> "0.0 s"
        delayMs > 0L -> "+%.1f s".format(Locale.US, sec)
        else -> "%.1f s".format(Locale.US, sec)
    }
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (focused) TvPalette.SurfaceElevated else TvPalette.SurfacePrimary, shape)
            .border(if (focused) 2.dp else 0.dp, if (focused) TvPalette.ContentPrimary else Color.Transparent, shape)
            .onPreviewKeyEvent {
                if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val step = if (it.nativeKeyEvent.repeatCount > 4) 500L else 100L
                when (it.key) {
                    Key.DirectionLeft -> { onStep(-step); true }
                    Key.DirectionRight -> { onStep(step); true }
                    else -> false
                }
            }
            .clickable(interactionSource = interaction, indication = null, onClick = onReset)
            .padding(horizontal = 20.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Timing", color = TvPalette.ContentPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Text("◀  $formatted  ▶", color = if (delayMs != 0L) TvPalette.AccentFocus else TvPalette.ContentSecondary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun TvSeekBarRow(
    positionMs: Long,
    bufferedMs: Long,
    durationMs: Long,
    onSeek: (Long) -> Unit,
    onPlayPause: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val fraction = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val bufferedFraction = if (durationMs > 0L) (bufferedMs.toFloat() / durationMs).coerceIn(fraction, 1f) else 0f
    val remainingMs = (durationMs - positionMs).coerceAtLeast(0L)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .semantics { contentDescription = "Seek" }
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent {
                if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (it.key) {
                    Key.DirectionLeft -> {
                        val step = when {
                            it.nativeKeyEvent.repeatCount > 10 -> 60_000L
                            it.nativeKeyEvent.repeatCount > 4 -> 30_000L
                            else -> 10_000L
                        }
                        onSeek(-step)
                        true
                    }
                    Key.DirectionRight -> {
                        val step = when {
                            it.nativeKeyEvent.repeatCount > 10 -> 60_000L
                            it.nativeKeyEvent.repeatCount > 4 -> 30_000L
                            else -> 10_000L
                        }
                        onSeek(step)
                        true
                    }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (it.nativeKeyEvent.repeatCount == 0) onPlayPause()
                        true
                    }
                    else -> false
                }
            }
            .focusable(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(formatClock(positionMs), color = TvPalette.ContentPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        BoxWithConstraints(
            modifier = Modifier.weight(1f).height(20.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            val barH = if (focused) 8.dp else 5.dp
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(barH)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color.White.copy(alpha = if (focused) 0.42f else 0.24f)),
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(bufferedFraction)
                        .background(Color.White.copy(alpha = 0.34f)),
                )
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(fraction)
                        .background(TvPalette.AccentFocus),
                )
            }
            if (focused) {
                val thumbX = (maxWidth - 14.dp) * fraction
                Box(
                    Modifier
                        .offset(x = thumbX)
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(TvPalette.ContentPrimary),
                )
            }
        }
        Text(
            if (durationMs > 0L) "-${formatClock(remainingMs)}" else "0:00",
            color = TvPalette.ContentSecondary,
            fontSize = 13.sp,
        )
    }
}

@Composable
private fun DrawerHeading(label: String) {
    Text(
        label.uppercase(),
        color = TvPalette.AccentFocus,
        fontSize = 11.sp,
        fontWeight = FontWeight.Black,
        letterSpacing = 1.4.sp,
        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
    )
}

internal fun formatClock(ms: Long): String {
    val total = (ms.coerceAtLeast(0L)) / 1000L
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
