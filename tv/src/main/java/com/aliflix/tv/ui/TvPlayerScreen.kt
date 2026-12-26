@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.media3.common.C
import androidx.media3.common.Tracks
import com.aliflix.tv.TvTrackOption
import com.aliflix.tv.options
import com.aliflix.tvlink.TvPlayback
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import com.aliflix.tv.data.TvEpisode
import com.aliflix.tv.data.TvSubtitleOption
import com.aliflix.tvlink.TvEpisodeRef
import kotlinx.coroutines.delay

/**
 * 10-foot Netflix-modern Compose TV Player HUD wrapping Media3 PlayerView + TvExternalCaptions.
 * All buttons use single-node TvActionButton / TvCardSurface so DPAD_CENTER works reliably everywhere.
 */
@Composable
internal fun TvPlayerScreen(
    playerView: PlayerView,
    title: String,
    tracks: Tracks,
    playback: TvPlayback?,
    onPlaybackChange: (TvPlayback) -> Unit,
    onTrack: (Int, TvTrackOption?) -> Unit,
    language: String,
    onLanguage: (String) -> Unit,
    dismissNext: Int,
    onIntroVisibleChanged: (Boolean) -> Unit,
    subtitleBadge: String?,
    isPlaying: Boolean,
    isEnded: Boolean,
    buffering: Boolean,
    positionMs: Long,
    durationMs: Long,
    controlsVisible: Boolean,
    drawerOpen: String?,
    onDrawerChange: (String?) -> Unit,
    syncStatus: String?,
    syncBusy: Boolean,
    hasCaptions: Boolean,
    showSkipIntro: Boolean,
    nextEpisode: TvEpisodeRef?,
    outroStartMs: Long,
    autoPlayNext: Boolean,
    episodes: List<TvEpisode>,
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
    val skipFocus = remember { FocusRequester() }
    val triggerFocus = remember { FocusRequester() }
    var previousDrawer by remember { mutableStateOf<String?>(null) }
    val audio = remember(tracks) { tracks.options(C.TRACK_TYPE_AUDIO) }
    val subtitles = remember(tracks) { tracks.options(C.TRACK_TYPE_TEXT) }
    val playFocus = remember { FocusRequester() }
    val drawerCloseFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }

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

    LaunchedEffect(showNext) {
        onNextOverlayVisibleChanged(showNext)
    }

    LaunchedEffect(inNextWindow) {
        if (!inNextWindow) countdownMs = 0L
    }

    LaunchedEffect(inNextWindow, nextDismissed) {
        if (nextDismissed && !inNextWindow) {
            nextDismissed = false
        }
    }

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
        if (drawerOpen != null) {
            previousDrawer = drawerOpen
            runCatching { drawerCloseFocus.requestFocus() }
        } else if (controlsVisible) {
            val restore = previousDrawer
            previousDrawer = null
            if (restore == null || !runCatching { triggerFocus.requestFocus() }.getOrDefault(false)) {
                runCatching { playFocus.requestFocus() }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = {
                (playerView.parent as? android.view.ViewGroup)?.removeView(playerView)
                playerView
            },
            modifier = Modifier.fillMaxSize(),
        )

        if (buffering && playbackError == null) {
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
                TvActionButton(label = "Skip Intro", icon = Icons.Rounded.SkipNext, primary = true, onClick = onSkipIntro, modifier = Modifier.focusRequester(skipFocus))
            }
        }

        AnimatedVisibility(
            visible = !syncStatus.isNullOrBlank() && !controlsVisible,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(200)),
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

        if (controlsVisible && drawerOpen == null && playbackError == null) {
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
                        Text(
                            syncStatus,
                            color = if (syncBusy) TvPalette.AccentFocus else TvPalette.Success,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = TvPalette.SafeMargin, vertical = 34.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    TvSeekBarRow(positionMs, durationMs, onSeekBy)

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
                        TvActionButton("Subtitles", {
                            onOpenSubtitles()
                            onDrawerChange("subs")
                        }, trigger("subs"), Icons.Rounded.Subtitles, selected = hasCaptions || subtitles.any { it.selected })
                        if (hasCaptions) {
                            TvActionButton(if (syncBusy) "Syncing…" else "Sync subtitles", onSyncSubtitles, icon = Icons.Rounded.Sync)
                        }
                        if (episodes.isNotEmpty()) {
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
                    .width(420.dp)
                    .fillMaxHeight()
                    .background(TvPalette.SurfacePrimary.copy(alpha = 0.96f))
                    .padding(28.dp)
                    .focusGroup(),
                verticalArrangement = Arrangement.spacedBy(14.dp),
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
                if (drawerOpen == "playback" && playback != null) {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                        item {
                            TvSettingRow("Speed", "${playback.speed}×", {
                                val next = PLAYBACK_SPEEDS.nextAfter(playback.speed)
                                onPlaybackChange(playback.copy(speed = next))
                            })
                        }
                        item {
                            TvSettingRow("Quality", if (playback.lowQuality) "Data Saver" else "Auto", {
                                onPlaybackChange(playback.copy(lowQuality = !playback.lowQuality))
                            })
                        }
                        item {
                            TvSettingRow("Picture", if (playback.zoom) "Zoom" else "Fit", {
                                onPlaybackChange(playback.copy(zoom = !playback.zoom))
                            })
                        }
                        item {
                            TvSettingRow("Audio Boost", if (playback.boostAudio) "On" else "Off", {
                                onPlaybackChange(playback.copy(boostAudio = !playback.boostAudio))
                            })
                        }
                        if (audio.isNotEmpty()) item { DrawerHeading("Audio") }
                        items(audio) { option ->
                            TvSettingRow(option.label, if (option.selected) "✓" else "", {
                                onTrack(C.TRACK_TYPE_AUDIO, option)
                            }, accentValue = option.selected)
                        }
                    }
                } else if (drawerOpen == "subs" && playback != null) {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                        item {
                            TvSettingRow("Off", if (!hasCaptions && subtitles.none { it.selected }) "✓" else "", {
                                onDisableSubtitles()
                                onDrawerChange(null)
                            })
                        }
                        if (hasCaptions) {
                            item {
                                TvSettingRow("Sync subtitles", if (syncBusy) "…" else "", {
                                    onSyncSubtitles()
                                    onDrawerChange(null)
                                })
                            }
                            item {
                                TvSettingRow("Text Size", playback.subtitleSize.toInt().toString(), {
                                    val size = SUBTITLE_SIZES.map { it.first }.nextAfter(playback.subtitleSize)
                                    onPlaybackChange(playback.copy(subtitleSize = size))
                                })
                            }
                            item {
                                TvSettingRow("Background", "${(playback.subtitleOpacity * 100).toInt()}%", {
                                    onPlaybackChange(playback.copy(subtitleOpacity = SUBTITLE_OPACITIES.nextAfter(playback.subtitleOpacity)))
                                })
                            }
                            item {
                                TvSettingRow("Position", playback.subtitleOffset.toString(), {
                                    onPlaybackChange(playback.copy(subtitleOffset = listOf(0, 30, 60, 90, -30).nextAfter(playback.subtitleOffset)))
                                })
                            }
                        }
                        if (subtitles.isNotEmpty()) item { DrawerHeading("Embedded") }
                        items(subtitles) { option ->
                            TvSettingRow(option.label, if (option.selected) "✓" else "", {
                                onTrack(C.TRACK_TYPE_TEXT, option)
                                onDrawerChange(null)
                            })
                        }
                        item {
                            val languages = SUBTITLE_LANGUAGES
                            TvSettingRow("Language", languages.find { it.first == language }?.second ?: language.uppercase(), {
                                onLanguage(languages.map { it.first }.nextAfter(language))
                            })
                        }
                        if (loadingSubtitles) item {
                            CircularProgressIndicator(Modifier.padding(12.dp).size(28.dp), color = TvPalette.AccentFocus)
                        } else if (subtitleOptions.isEmpty()) item {
                            TvActionButton("Retry", onOpenSubtitles, icon = Icons.Rounded.Refresh)
                        }
                        items(subtitleOptions, key = { it.id }) { opt ->
                            TvSettingRow(opt.releaseName.ifBlank { opt.fileName }.ifBlank { opt.languageName },
                                if (opt.hearingImpaired) "SDH" else opt.languageCode,
                                { onPickSubtitle(opt); onDrawerChange(null) })
                        }
                    }
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                        items(episodes, key = { "dr:${it.season}:${it.number}" }) { ep ->
                            val current = ep.season == currentSeason && ep.number == currentEpisodeNumber
                            TvCardSurface(
                                onClick = { onPickEpisode(ep); onDrawerChange(null) },
                                containerColor = if (current) TvPalette.AccentContainer else TvPalette.SurfaceSecondary,
                                shape = RoundedCornerShape(10.dp),
                                focusedScale = 1.02f,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("S${ep.season} E${ep.number}", color = TvPalette.AccentFocus, fontSize = 14.sp, fontWeight = FontWeight.Black)
                                    Text(ep.title, color = TvPalette.ContentPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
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
private fun TvSeekBarRow(positionMs: Long, durationMs: Long, onSeek: (Long) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val fraction = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    Row(
        modifier = Modifier.fillMaxWidth().height(32.dp)
            .semantics { contentDescription = "Seek" }
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent {
                val direction = when (it.key) {
                    Key.DirectionLeft -> -1
                    Key.DirectionRight -> 1
                    else -> return@onPreviewKeyEvent false
                }
                if (it.type == KeyEventType.KeyDown) {
                    onSeek(direction * if (it.nativeKeyEvent.repeatCount > 5) 60_000L else 10_000L)
                }
                true
            }.focusable(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(formatClock(positionMs), color = TvPalette.ContentPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Box(
            Modifier
                .weight(1f)
                .height(if (focused) 10.dp else 5.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Color.White.copy(alpha = if (focused) 0.55f else 0.25f)),
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction)
                    .background(TvPalette.AccentFocus),
            )
        }
        Text(formatClock(durationMs), color = TvPalette.ContentSecondary, fontSize = 13.sp)
    }
}

private fun <T> List<T>.nextAfter(value: T): T = this[(indexOf(value) + 1) % size]

@Composable
private fun DrawerHeading(label: String) {
    Text(label, color = TvPalette.AccentFocus, fontWeight = FontWeight.Bold, modifier = Modifier.padding(vertical = 8.dp))
}

internal fun formatClock(ms: Long): String {
    val total = (ms.coerceAtLeast(0L)) / 1000L
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
