@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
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
fun TvPlayerScreen(
    playerView: PlayerView,
    title: String,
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
    val syncFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    val drawerCloseFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }

    val nextWindowStart = remember(durationMs, outroStartMs) {
        if (durationMs <= 0L) null
        else {
            val tail = (durationMs / 10L).coerceIn(1_000L, 30_000L)
            val validOutro = outroStartMs.takeIf { it >= 0 && it < durationMs && (durationMs < 120_000L || it >= durationMs / 2) }
            minOf(validOutro ?: durationMs, durationMs - tail)
        }
    }
    val inNextWindow = nextEpisode != null && (isEnded || (nextWindowStart != null && positionMs >= nextWindowStart))
    val showNext = inNextWindow && !nextDismissed && !nextAdvanced && drawerOpen == null
    val countdownTotal = if (isEnded) 3_000L else 10_000L

    LaunchedEffect(showNext) {
        onNextOverlayVisibleChanged(showNext)
    }

    LaunchedEffect(inNextWindow) {
        if (!inNextWindow) countdownMs = 0L
    }

    LaunchedEffect(positionMs, nextWindowStart) {
        if (nextDismissed && nextWindowStart != null && positionMs < nextWindowStart - 5_000L) {
            nextDismissed = false
        }
    }

    LaunchedEffect(showNext, autoPlayNext, isPlaying, isEnded) {
        if (!showNext || !autoPlayNext || (!isPlaying && !isEnded)) return@LaunchedEffect
        while (countdownMs < countdownTotal && !nextAdvanced) {
            delay(100L)
            countdownMs += 100L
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
            delay(40)
            runCatching { drawerCloseFocus.requestFocus() }
        } else if (controlsVisible) {
            delay(40)
            runCatching {
                if (hasCaptions) syncFocus.requestFocus() else playFocus.requestFocus()
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { playerView },
            modifier = Modifier.fillMaxSize(),
        )

        if (buffering && !controlsVisible && playbackError == null) {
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

        if (showSkipIntro && !showNext && drawerOpen == null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = TvPalette.SafeMargin, bottom = if (controlsVisible) 180.dp else 56.dp),
            ) {
                TvActionButton(label = "Skip Intro", icon = Icons.Rounded.SkipNext, primary = true, onClick = onSkipIntro)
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
            autoPlay = autoPlayNext,
            onPlayNow = {
                if (!nextAdvanced) {
                    nextAdvanced = true
                    onPlayNext()
                }
            },
            onDismiss = { nextDismissed = true },
            modifier = Modifier.align(Alignment.BottomEnd),
        )

        AnimatedVisibility(
            visible = controlsVisible && drawerOpen == null,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(150)),
            modifier = Modifier.fillMaxSize(),
        ) {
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
                    TvSeekBarRow(positionMs = positionMs, durationMs = durationMs)

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.focusGroup(),
                    ) {
                        TvActionButton(label = "−15 s", icon = Icons.Rounded.FastRewind, onClick = { onUserActivity(); onSeekBy(-15_000L) })
                        TvActionButton(
                            label = if (isPlaying) "Pause" else "Play",
                            icon = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            primary = true,
                            onClick = { onUserActivity(); onPlayPause() },
                            modifier = Modifier.focusRequester(playFocus),
                        )
                        TvActionButton(label = "+15 s", icon = Icons.Rounded.FastForward, onClick = { onUserActivity(); onSeekBy(15_000L) })
                        Spacer(Modifier.weight(1f))
                        TvActionButton(
                            label = if (syncBusy) "Syncing…" else "Sync subtitles",
                            icon = Icons.Rounded.Sync,
                            onClick = { onUserActivity(); onSyncSubtitles() },
                            modifier = Modifier.focusRequester(syncFocus),
                        )
                        TvActionButton(
                            label = "Subtitles",
                            icon = Icons.Rounded.Subtitles,
                            onClick = { onUserActivity(); onOpenSubtitles(); onDrawerChange("subs") },
                        )
                        if (episodes.isNotEmpty()) {
                            TvActionButton(
                                label = "Episodes",
                                icon = Icons.AutoMirrored.Rounded.List,
                                onClick = { onUserActivity(); onDrawerChange("episodes") },
                            )
                        }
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
                        if (drawerOpen == "subs") "Subtitles" else "Episodes",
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
                if (drawerOpen == "subs") {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvActionButton(label = "Sync subtitles", icon = Icons.Rounded.Sync, primary = true, onClick = { onSyncSubtitles(); onDrawerChange(null) })
                        TvActionButton(label = "Off", onClick = { onDisableSubtitles(); onDrawerChange(null) })
                    }
                    if (loadingSubtitles) {
                        Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = TvPalette.AccentFocus)
                        }
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                            items(subtitleOptions, key = { it.id }) { opt ->
                                TvCardSurface(
                                    onClick = { onPickSubtitle(opt); onDrawerChange(null) },
                                    containerColor = TvPalette.SurfaceSecondary,
                                    shape = RoundedCornerShape(10.dp),
                                    focusedScale = 1.02f,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            "${opt.languageName}${if (opt.hearingImpaired) " · SDH" else ""}",
                                            color = TvPalette.ContentPrimary,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Text(
                                            opt.releaseName.ifBlank { opt.fileName },
                                            color = TvPalette.ContentSecondary,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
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
                                    Text("E${ep.number}", color = TvPalette.AccentFocus, fontSize = 14.sp, fontWeight = FontWeight.Black)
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
private fun TvSeekBarRow(positionMs: Long, durationMs: Long) {
    val fraction = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(formatClock(positionMs), color = TvPalette.ContentPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Box(
            Modifier
                .weight(1f)
                .height(5.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Color.White.copy(alpha = 0.25f)),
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

private fun formatClock(ms: Long): String {
    val total = (ms.coerceAtLeast(0L)) / 1000L
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
