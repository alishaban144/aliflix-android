package com.aliflix.app.player

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aliflix.app.model.Episode
import com.aliflix.app.ui.common.*
import com.aliflix.app.ui.theme.*

/**
 * Netflix-style Up Next card with a smoothly filling "Next episode" progress bar
 * when auto-play is enabled, or a clean static action when auto-play is off.
 * Entire card triggers playback; dismiss stays clearly separated.
 */
@Composable
internal fun MobileUpNextCard(
    episode: Episode,
    progress: Float,
    onPlay: () -> Unit,
    onCredits: () -> Unit,
    modifier: Modifier = Modifier,
    autoPlayEnabled: Boolean = false,
) {
    val fill by animateFloatAsState(
        targetValue = if (autoPlayEnabled) progress.coerceIn(0f, 1f) else 0f,
        animationSpec = tween(260, easing = LinearEasing),
        label = "next-episode-fill",
    )
    Surface(
        modifier = modifier
            .widthIn(max = 352.dp)
            .clip(RoundedCornerShape(22.dp))
            .clickable(onClick = onPlay)
            .animateContentSize(spring(stiffness = 420f)),
        shape = RoundedCornerShape(22.dp),
        color = AliflixSurfaceDefaults.color(AliflixSurfaceLevel.Elevated),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier
                        .size(width = 88.dp, height = 56.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(AliflixAccentPrimary.copy(alpha = .12f)),
                ) {
                    AsyncImage(episode.stillUrl, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .55f))),
                        ),
                    )
                    Text(
                        "S${episode.seasonNumber} E${episode.number}",
                        Modifier.align(Alignment.BottomStart).padding(horizontal = 6.dp, vertical = 4.dp),
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        episode.title,
                        color = AliflixContentPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onCredits, modifier = Modifier.size(44.dp)) {
                    Icon(
                        Icons.Rounded.Close,
                        "Dismiss next episode",
                        tint = AliflixContentSecondary,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
            // Progressing Netflix-style primary play pill.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(AliflixAccentPrimary.copy(alpha = if (autoPlayEnabled) 0.22f else 0.92f))
                    .clickable(onClick = onPlay),
                contentAlignment = Alignment.Center,
            ) {
                if (autoPlayEnabled && fill > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(fill)
                            .align(Alignment.CenterStart)
                            .background(AliflixAccentPrimary),
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        Icons.Rounded.PlayArrow,
                        "Play next episode",
                        tint = Color.White,
                        modifier = Modifier.size(19.dp),
                    )
                    Text(
                        text = "Next episode",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}
