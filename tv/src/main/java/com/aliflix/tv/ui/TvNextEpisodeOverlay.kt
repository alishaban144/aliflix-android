package com.aliflix.tv.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aliflix.tvlink.TvEpisodeRef

/**
 * Netflix-style TV "Next Episode" countdown overlay.
 * Appears at bottom-right inside overscan safe margin; clicking Next Episode plays immediately,
 * letting the progress bar reach 100% triggers auto-play automatically.
 */
@Composable
fun TvNextEpisodeOverlay(
    visible: Boolean,
    episode: TvEpisodeRef?,
    progress: Float,
    autoPlay: Boolean,
    onPlayNow: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var cached by remember { mutableStateOf<TvEpisodeRef?>(null) }
    if (episode != null) cached = episode
    val playFocus = remember { FocusRequester() }

    LaunchedEffect(visible) {
        if (visible) runCatching { playFocus.requestFocus() }
    }

    AnimatedVisibility(
        visible = visible && cached != null,
        enter = fadeIn(tween(220)) + scaleIn(spring(dampingRatio = 0.85f, stiffness = 400f), initialScale = 0.92f) +
            slideInVertically(spring(dampingRatio = 0.88f, stiffness = 400f)) { it / 4 },
        exit = fadeOut(tween(160)) + slideOutVertically(tween(160)) { it / 4 },
        modifier = modifier.padding(end = TvPalette.SafeMargin, bottom = TvPalette.SafeMargin),
    ) {
        val ep = cached ?: return@AnimatedVisibility
        Row(
            modifier = Modifier
                .width(440.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(TvPalette.SurfaceElevated.copy(alpha = 0.96f))
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                Modifier
                    .size(width = 132.dp, height = 84.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(TvPalette.SurfacePrimary),
            ) {
                if (ep.stillUrl.isNotBlank()) {
                    AsyncImage(model = ep.stillUrl, contentDescription = ep.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.65f)))))
                Text(
                    "S${ep.season} E${ep.episode}",
                    Modifier.align(Alignment.BottomStart).padding(8.dp),
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Black,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    ep.title.ifBlank { "Episode ${ep.episode}" },
                    color = TvPalette.ContentPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvPillButton(
                        label = "Next Episode",
                        icon = Icons.Rounded.PlayArrow,
                        primary = true,
                        fillProgress = if (autoPlay) progress else null,
                        onClick = onPlayNow,
                        modifier = Modifier.weight(1f).focusRequester(playFocus),
                    )
                    TvPillButton(
                        label = "Credits",
                        icon = Icons.Rounded.Close,
                        onClick = onDismiss,
                    )
                }
            }
        }
    }
}
