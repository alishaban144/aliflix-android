@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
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
 * Brand-new Netflix-modern Compose TV Player HUD wrapping Media3 PlayerView +
 * TvExternalCaptions. Supports:
 * - Animated top/bottom translucent chrome
 * - D-pad seek controls (-15s, Play/Pause, +15s)
 * - Standalone "Sync subtitles" button (works with phone closed/locked/unlinked!)
 * - Online Worker subtitle picker drawer
 * - In-player Episodes drawer
 * - Skip Intro pill
 * - Netflix-style progressing "Next Episode" countdown + auto-play overlay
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
    onToggleControls: () -> Unit,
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
    var drawer by remember { mutableStateOf<String?>(null) } // "subs" | "episodes" | null
    var nextDismissed by remember(title, currentSeason, currentEpisodeNumber) { mutableStateOf(false) }
    var nextAdvanced by remember(title, currentSeason, currentEpisodeNumber) { mutableStateOf(false) }
    var countdownMs by remember(title, currentSeason, currentEpisodeNumber) { mutableStateOf(0L) }
    val syncFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }

    val nextWindowStart = remember(durationMs, outroStartMs) {
        if (durationMs <= 0L) null
        else {
            val tail = (durationMs / 10L).coerceIn(1_000L, 30_000L)
            val validOutro = outroStartMs.takeIf { it >= 0 && it < durationMs && (durationMs < 120_000L || it >= durationMs / 2) }
            minOf(validOutro ?: durationMs, durationMs - tail)
        }
    }
    val inNextWindow = nextEpisode != null && (isEnded || (nextWindowStart != null && positionMs >= nextWindowStart))
    val showNext = inNextWindow && !nextDismissed && !nextAdvanced && drawer == null
    val countdownTotal = if (isEnded) 3_000L else 10_000L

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

    LaunchedEffect(controlsVisible, drawer) {
        if (controlsVisible && drawer == null) {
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

        if (buffering && !controlsVisible) {
            CircularProgressIndicator(
                color = TvPalette.AccentFocus,
                modifier = Modifier.align(Alignment.Center).size(42.dp),
            )
        }

        // Skip Intro pill
        AnimatedVisibility(
            visible = showSkipIntro && !showNext && drawer == null,
            enter = fadeIn(tween(180)) + slideInHorizontally { it / 3 },
            exit = fadeOut(tween(150)),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = TvPalette.SafeMargin, bottom = if (controlsVisible) 180.dp else 56.dp),
        ) {
            TvPillButton(label = "Skip Intro", icon = Icons.Rounded.SkipNext, primary = true, onClick = onSkipIntro)
        }

        // Persistent small sync status badge while syncing or right after sync
        AnimatedVisibility(
            visible = !syncStatus.isNullOrBlank() && !controlsVisible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(240)),
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 36.dp, end = TvPalette.SafeMargin),
        ) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(TvPalette.SurfaceElevated.copy(alpha = 0.9f))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (syncBusy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = TvPalette.AccentFocus)
                    Text(syncStatus.orEmpty(), color = TvPalette.ContentPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Netflix-style Next Episode progressing countdown overlay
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

        // Animated translucent HUD chrome
        AnimatedVisibility(
            visible = controlsVisible && drawer == null,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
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
                // Top bar
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .padding(horizontal = TvPalette.SafeMargin, vertical = 32.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    TvPillButton(label = "Back", icon = Icons.AutoMirrored.Rounded.ArrowBack, onClick = onBack)
                    Column(Modifier.weight(1f)) {
                        Text(title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!subtitleBadge.isNullOrBlank()) {
                            Text(subtitleBadge, color = TvPalette.AccentFocus, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (!syncStatus.isNullOrBlank()) {
                        TvMetaChip(syncStatus, if (syncBusy) TvPalette.AccentFocus else TvPalette.Success)
                    }
                }

                // Bottom controls + seek bar
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = TvPalette.SafeMargin, vertical = 36.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    val fraction = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(formatClock(positionMs), color = TvPalette.ContentPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Box(
                            Modifier
                                .weight(1f)
                                .height(6.dp)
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

                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        TvPillButton(label = "−15 s", icon = Icons.Rounded.FastRewind, onClick = { onUserActivity(); onSeekBy(-15_000L) })
                        TvPillButton(
                            label = if (isPlaying) "Pause" else "Play",
                            icon = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            primary = true,
                            onClick = { onUserActivity(); onPlayPause() },
                            modifier = Modifier.focusRequester(playFocus),
                        )
                        TvPillButton(label = "+15 s", icon = Icons.Rounded.FastForward, onClick = { onUserActivity(); onSeekBy(15_000L) })
                        Spacer(Modifier.weight(1f))
                        TvPillButton(
                            label = if (syncBusy) "Syncing…" else "Sync subtitles",
                            icon = Icons.Rounded.Sync,
                            onClick = { onUserActivity(); onSyncSubtitles() },
                            modifier = Modifier.focusRequester(syncFocus),
                        )
                        TvPillButton(
                            label = "Subtitles",
                            icon = Icons.Rounded.Subtitles,
                            onClick = { onUserActivity(); onOpenSubtitles(); drawer = "subs" },
                        )
                        if (episodes.isNotEmpty()) {
                            TvPillButton(
                                label = "Episodes",
                                icon = Icons.AutoMirrored.Rounded.List,
                                onClick = { onUserActivity(); drawer = "episodes" },
                            )
                        }
                    }
                }
            }
        }

        // Slide-in Subtitles / Episodes drawer
        AnimatedVisibility(
            visible = drawer != null,
            enter = fadeIn(tween(180)) + slideInHorizontally { it / 2 },
            exit = fadeOut(tween(150)) + slideOutHorizontally { it / 2 },
            modifier = Modifier.align(Alignment.CenterEnd),
        ) {
            Column(
                modifier = Modifier
                    .width(420.dp)
                    .fillMaxHeight()
                    .background(TvPalette.SurfacePrimary.copy(alpha = 0.96f))
                    .padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        if (drawer == "subs") "Subtitles" else "Episodes",
                        color = TvPalette.ContentPrimary,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    TvPillButton(label = "Close", icon = Icons.Rounded.Close, onClick = { drawer = null })
                }
                if (drawer == "subs") {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvPillButton(label = "Sync subtitles", icon = Icons.Rounded.Sync, primary = true, onClick = { onSyncSubtitles(); drawer = null })
                        TvPillButton(label = "Off", onClick = { onDisableSubtitles(); drawer = null })
                    }
                    if (loadingSubtitles) {
                        Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = TvPalette.AccentFocus)
                        }
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                            items(subtitleOptions, key = { it.id }) { opt ->
                                TvFocusableSurface(
                                    onClick = { onPickSubtitle(opt); drawer = null },
                                    containerColor = TvPalette.SurfaceSecondary,
                                    shape = RoundedCornerShape(12.dp),
                                    focusedScale = 1.03f,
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
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                        items(episodes, key = { "dr:${it.season}:${it.number}" }) { ep ->
                            val current = ep.season == currentSeason && ep.number == currentEpisodeNumber
                            TvFocusableSurface(
                                onClick = { onPickEpisode(ep); drawer = null },
                                containerColor = if (current) TvPalette.AccentContainer else TvPalette.SurfaceSecondary,
                                shape = RoundedCornerShape(12.dp),
                                focusedScale = 1.03f,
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

private fun formatClock(ms: Long): String {
    val total = (ms.coerceAtLeast(0L)) / 1000L
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
