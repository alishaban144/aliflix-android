package com.aliflix.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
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
import com.aliflix.tv.data.*

@Composable
fun TvDetailScreen(
    media: TvMedia,
    catalog: TvCatalogClient,
    library: TvLibraryState,
    onBack: () -> Unit,
    onPlay: (TvMedia, Int, Int, String, List<TvEpisode>) -> Unit,
    onOpenDetail: (TvMedia) -> Unit,
    onToggleMyList: (TvMedia) -> Unit,
    onToggleFavorite: (TvMedia) -> Unit,
) {
    var detail by remember(media.key) { mutableStateOf<TvTitleDetail?>(null) }
    var selectedSeason by remember(media.key) { mutableIntStateOf(1) }
    var episodes by remember(media.key) { mutableStateOf<List<TvEpisode>>(emptyList()) }
    var loadingEpisodes by remember(media.key) { mutableStateOf(false) }

    LaunchedEffect(media.key) {
        runCatching { catalog.details(media) }.onSuccess { d ->
            detail = d
            if (d.seasons.isNotEmpty() && selectedSeason !in d.seasons) {
                selectedSeason = d.seasons.first()
            }
        }
    }

    LaunchedEffect(media.key, selectedSeason, detail) {
        if (media.type != TvMediaType.TV) return@LaunchedEffect
        loadingEpisodes = true
        runCatching { catalog.episodes(media.id, selectedSeason) }.onSuccess { episodes = it }
        loadingEpisodes = false
    }

    val active = detail?.media ?: media
    val inList = library.myList.any { it.key == media.key }
    val liked = library.favorites.any { it.key == media.key }

    Box(Modifier.fillMaxSize().background(TvPalette.Background)) {
        AsyncImage(
            model = active.backdropUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.75f),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.horizontalGradient(listOf(TvPalette.Background, TvPalette.Background.copy(alpha = 0.72f), Color.Transparent)),
            ),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(TvPalette.Background.copy(alpha = 0.35f), TvPalette.Background.copy(alpha = 0.85f), TvPalette.Background)),
            ),
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = TvPalette.SafeMargin, vertical = 38.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            item("header") {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    TvPillButton(label = "Back", icon = Icons.AutoMirrored.Rounded.ArrowBack, onClick = onBack)
                    Spacer(Modifier.height(20.dp))
                    Text(
                        active.title,
                        color = TvPalette.ContentPrimary,
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Black,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 680.dp),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (active.year.isNotBlank()) TvMetaChip(active.year)
                        if (active.rating > 0.0) TvMetaChip("★ ${"%.1f".format(java.util.Locale.US, active.rating)}", TvPalette.Gold)
                        val rt = detail?.runtimeMinutes ?: 0
                        if (rt > 0) TvMetaChip("${rt}m")
                        active.genres.take(3).forEach { TvMetaChip(it) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        val firstEp = episodes.firstOrNull()
                        TvPillButton(
                            label = if (media.type == TvMediaType.TV && firstEp != null) "Play S${firstEp.season} E${firstEp.number}" else "Play",
                            icon = Icons.Rounded.PlayArrow,
                            primary = true,
                            onClick = {
                                if (media.type == TvMediaType.TV) {
                                    onPlay(active, firstEp?.season ?: selectedSeason, firstEp?.number ?: 1, firstEp?.title.orEmpty(), episodes)
                                } else {
                                    onPlay(active, 0, 0, "", emptyList())
                                }
                            },
                        )
                        TvPillButton(
                            label = if (inList) "Saved" else "My List",
                            icon = if (inList) Icons.Rounded.Check else Icons.Rounded.Add,
                            selected = inList,
                            onClick = { onToggleMyList(active) },
                        )
                        TvPillButton(
                            label = if (liked) "Liked" else "Like",
                            icon = if (liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            selected = liked,
                            onClick = { onToggleFavorite(active) },
                        )
                    }
                }
            }

            if (media.type == TvMediaType.TV) {
                item("seasons") {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        (detail?.seasons.orEmpty().ifEmpty { listOf(1) }).forEach { s ->
                            TvPillButton(label = "S$s", selected = selectedSeason == s, onClick = { selectedSeason = s })
                        }
                        if (loadingEpisodes) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = TvPalette.AccentFocus)
                    }
                }
                if (episodes.isNotEmpty()) {
                    item("episodes") {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                            items(episodes, key = { "s${it.season}e${it.number}" }) { ep ->
                                val epProg = library.progress["${media.key}:s${ep.season}:e${ep.number}"]
                                val frac = epProg?.let { if (it.durationMs > 0) (it.positionMs.toFloat() / it.durationMs).coerceIn(0f, 1f) else 0f } ?: 0f
                                TvFocusableSurface(
                                    onClick = { onPlay(active, ep.season, ep.number, ep.title, episodes) },
                                    containerColor = TvPalette.SurfacePrimary,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.width(248.dp).height(142.dp),
                                ) {
                                    AsyncImage(
                                        model = ep.stillUrl.ifBlank { active.backdropUrl },
                                        contentDescription = ep.title,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f)))))
                                    Column(Modifier.align(Alignment.BottomStart).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("E${ep.number} · ${ep.title}", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (frac > 0f) {
                                            Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(999.dp)).background(Color.White.copy(alpha = 0.25f))) {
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

            val recs = detail?.recommendations.orEmpty()
            if (recs.isNotEmpty()) {
                item("more") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("More Like This", color = TvPalette.ContentPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                            items(recs.take(16), key = TvMedia::key) { rec ->
                                TvPosterCard(media = rec, onClick = { onOpenDetail(rec) })
                            }
                        }
                    }
                }
            }
        }
    }
}
