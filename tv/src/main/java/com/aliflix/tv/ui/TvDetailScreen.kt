@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.aliflix.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aliflix.tv.TvDeviceProfile
import com.aliflix.tv.data.*

/**
 * Netflix/Max/Prime-style "More Info" detail screen.
 * Zero descriptive plot text — crisp metadata tokens, Resume/Play, Start Over, My List, Like,
 * underlined Season tabs, Episodes, clickable Cast (opens TvPersonScreen), and More Like This.
 */
@Composable
fun TvDetailScreen(
    media: TvMedia,
    catalog: TvCatalogClient,
    library: TvLibraryState,
    profile: TvDeviceProfile,
    onBack: () -> Unit,
    onWarmPlayback: (TvMedia, Int, Int) -> Unit,
    onPlay: (TvMedia, Int, Int, String, List<TvEpisode>, Boolean) -> Unit,
    onOpenDetail: (TvMedia) -> Unit,
    onOpenPerson: (TvPerson) -> Unit,
    onToggleMyList: (TvMedia) -> Unit,
    onToggleFavorite: (TvMedia) -> Unit,
) {
    var detail by remember(media.key) { mutableStateOf<TvTitleDetail?>(null) }
    var selectedSeason by remember(media.key) { mutableIntStateOf(1) }
    var episodes by remember(media.key) { mutableStateOf<List<TvEpisode>>(emptyList()) }
    var loadingEpisodes by remember(media.key) { mutableStateOf(false) }
    var episodesError by remember(media.key) { mutableStateOf(false) }
    var episodesRetry by remember(media.key) { mutableIntStateOf(0) }
    val playFocus = remember(media.key) { FocusRequester() }

    val savedProgress = remember(library.progress, media.key) {
        if (media.type == TvMediaType.MOVIE) library.progress[media.key]
        else library.progress.values.filter { it.key.startsWith("${media.key}:") }.maxByOrNull { it.updatedAt }
    }

    LaunchedEffect(media.key) {
        savedProgress?.season?.takeIf { it > 0 && media.type == TvMediaType.TV }?.let {
            selectedSeason = it
        }
        runCatching { catalog.details(media) }.onSuccess { d ->
            detail = d
            if (d.seasons.isNotEmpty() && selectedSeason !in d.seasons && episodes.isEmpty()) {
                selectedSeason = d.seasons.first()
            }
        }
    }

    LaunchedEffect(media.key, selectedSeason, episodesRetry) {
        if (media.type != TvMediaType.TV) return@LaunchedEffect
        episodes = emptyList()
        episodesError = false
        loadingEpisodes = true
        val fetched = runCatching { catalog.episodes(media.id, selectedSeason) }.getOrNull()
        if (fetched == null) {
            episodesError = true
        } else {
            episodes = fetched
        }
        loadingEpisodes = false
    }

    LaunchedEffect(media.key) {
        if (!runCatching { playFocus.requestFocus() }.getOrDefault(false)) {
            kotlinx.coroutines.delay(30)
            runCatching { playFocus.requestFocus() }
        }
    }

    val active = detail?.media ?: media
    val inList = remember(library.myList, media.key) { library.myList.any { it.key == media.key } }
    val liked = remember(library.favorites, media.key) { library.favorites.any { it.key == media.key } }
    val backdropReq = rememberTvImageRequest(
        url = active.heroUrl(profile.heroTmdbSize),
        widthDp = if (profile.isConstrainedTv) 780.dp else 1280.dp,
        heightDp = if (profile.isConstrainedTv) 440.dp else 720.dp,
        maxWidthPx = if (profile.isConstrainedTv) 780 else 1280,
        maxHeightPx = if (profile.isConstrainedTv) 440 else 720,
    )
    val resumable = savedProgress != null && savedProgress.canResume() &&
        (media.type == TvMediaType.MOVIE || savedProgress.season == selectedSeason)

    Box(Modifier.fillMaxSize().background(TvPalette.Background)) {
        AsyncImage(
            model = backdropReq,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.72f),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.horizontalGradient(listOf(TvPalette.Background, TvPalette.Background.copy(alpha = 0.78f), Color.Transparent)),
            ),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(TvPalette.Background.copy(alpha = 0.30f), TvPalette.Background.copy(alpha = 0.86f), TvPalette.Background)),
            ),
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            item(key = "header", contentType = "detail_header") {
                Column(
                    modifier = Modifier.padding(horizontal = TvPalette.SafeMargin),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    TvActionButton(
                        label = "Back",
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        onClick = onBack,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        active.title,
                        color = TvPalette.ContentPrimary,
                        fontSize = 42.sp,
                        fontWeight = FontWeight.Black,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 680.dp),
                    )
                    val meta = buildList {
                        if (active.year.isNotBlank()) add(active.year to TvPalette.ContentSecondary)
                        val imdb = detail?.imdbRating ?: 0.0
                        if (imdb > 0.0) add("IMDb ${"%.1f".format(java.util.Locale.US, imdb)}" to TvPalette.Gold)
                        else if (active.rating > 0.0) add("★ ${"%.1f".format(java.util.Locale.US, active.rating)}" to TvPalette.Gold)
                        val rt = detail?.rottenTomatoesRating ?: -1
                        if (rt in 0..100) add("RT $rt%" to if (rt >= 60) TvPalette.Success else TvPalette.Warning)
                        val runtime = detail?.runtimeMinutes ?: 0
                        if (runtime > 0) add("${runtime}m" to TvPalette.ContentSecondary)
                        active.genres.take(3).forEach { add(it to TvPalette.ContentSecondary) }
                    }
                    TvMetaRow(items = meta)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.focusGroup(),
                    ) {
                        val targetSeason = if (resumable && savedProgress.season > 0) savedProgress.season else (episodes.firstOrNull()?.season ?: selectedSeason)
                        val targetEp = if (resumable && savedProgress.episode > 0) savedProgress.episode else (episodes.firstOrNull()?.number ?: 1)
                        val targetTitle = episodes.firstOrNull { it.season == targetSeason && it.number == targetEp }?.title.orEmpty()
                        val playLabel = when {
                            media.type == TvMediaType.TV && resumable -> "Resume S$targetSeason E$targetEp"
                            media.type == TvMediaType.TV -> "Play S$targetSeason E$targetEp"
                            resumable -> "Resume"
                            else -> "Play"
                        }
                        TvActionButton(
                            label = playLabel,
                            icon = Icons.Rounded.PlayArrow,
                            primary = true,
                            onClick = {
                                if (media.type == TvMediaType.TV) {
                                    onPlay(active, targetSeason, targetEp, targetTitle, episodes, false)
                                } else {
                                    onPlay(active, 0, 0, "", emptyList(), false)
                                }
                            },
                            modifier = Modifier.focusRequester(playFocus),
                            onFocused = {
                                if (media.type == TvMediaType.TV) onWarmPlayback(active, targetSeason, targetEp)
                                else onWarmPlayback(active, 0, 0)
                            },
                        )
                        if (resumable) {
                            TvActionButton(
                                label = "Start Over",
                                icon = Icons.Rounded.Replay,
                                onClick = {
                                    if (media.type == TvMediaType.TV) {
                                        onPlay(active, targetSeason, targetEp, targetTitle, episodes, true)
                                    } else {
                                        onPlay(active, 0, 0, "", emptyList(), true)
                                    }
                                },
                            )
                        }
                        TvActionButton(
                            label = if (inList) "Saved" else "My List",
                            icon = if (inList) Icons.Rounded.Check else Icons.Rounded.Add,
                            selected = inList,
                            onClick = { onToggleMyList(active) },
                        )
                        TvActionButton(
                            label = if (liked) "Liked" else "Like",
                            icon = if (liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            selected = liked,
                            onClick = { onToggleFavorite(active) },
                        )
                    }
                }
            }

            if (media.type == TvMediaType.TV) {
                item(key = "seasons", contentType = "seasons") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = TvPalette.SafeMargin),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f).focusRestorer().focusGroup(),
                        ) {
                            val seasons = detail?.seasons.orEmpty().ifEmpty { listOf(selectedSeason.coerceAtLeast(1)) }
                            items(seasons, key = { "s:$it" }, contentType = { "season_tab" }) { s ->
                                TvUnderlineTab(
                                    label = "Season $s",
                                    selected = selectedSeason == s,
                                    onClick = { if (selectedSeason != s) { episodes = emptyList(); selectedSeason = s } },
                                )
                            }
                        }
                        if (loadingEpisodes) {
                            CircularProgressIndicator(
                                modifier = Modifier.padding(end = TvPalette.SafeMargin).size(20.dp),
                                strokeWidth = 2.dp,
                                color = TvPalette.AccentFocus,
                            )
                        }
                    }
                }
                if (episodes.isNotEmpty()) {
                    item(key = "episodes", contentType = "episodes") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = TvPalette.SafeMargin, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            modifier = Modifier.focusRestorer().focusGroup(),
                        ) {
                            items(episodes, key = { "s${it.season}e${it.number}" }, contentType = { "episode_card" }) { ep ->
                                val epProg = library.progress["${media.key}:s${ep.season}:e${ep.number}"]
                                val frac = epProg?.let {
                                    if (it.durationMs > 0) (it.positionMs.toFloat() / it.durationMs).coerceIn(0f, 1f) else 0f
                                } ?: 0f
                                TvEpisodeCard(
                                    episode = ep,
                                    fallbackUrl = active.landscapeUrl(profile.landscapeTmdbSize),
                                    profile = profile,
                                    progress = frac,
                                    onFocused = { onWarmPlayback(active, ep.season, ep.number) },
                                    onClick = { onPlay(active, ep.season, ep.number, ep.title, episodes, false) },
                                )
                            }
                        }
                    }
                } else if (episodesError && !loadingEpisodes) {
                    item(key = "episodes_retry", contentType = "retry") {
                        Box(Modifier.padding(horizontal = TvPalette.SafeMargin)) {
                            TvActionButton(
                                label = "Retry",
                                icon = Icons.Rounded.Refresh,
                                onClick = { episodesRetry++ },
                            )
                        }
                    }
                }
            }

            val cast = detail?.cast.orEmpty().take(16)
            if (cast.isNotEmpty()) {
                item(key = "cast", contentType = "cast") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "Cast",
                            color = TvPalette.ContentPrimary,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = TvPalette.SafeMargin),
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = TvPalette.SafeMargin, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.focusRestorer().focusGroup(),
                        ) {
                            items(cast, key = { "c:${it.id}" }, contentType = { "cast_card" }) { person ->
                                TvCastCard(person = person, onClick = { onOpenPerson(person) })
                            }
                        }
                    }
                }
            }

            val recs = detail?.recommendations.orEmpty().take(16)
            if (recs.isNotEmpty()) {
                item(key = "more", contentType = "recommendations") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "More Like This",
                            color = TvPalette.ContentPrimary,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = TvPalette.SafeMargin),
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = TvPalette.SafeMargin, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.focusRestorer().focusGroup(),
                        ) {
                            items(recs, key = TvMedia::key, contentType = { "poster_card" }) { rec ->
                                TvPosterCard(media = rec, profile = profile, onClick = { onOpenDetail(rec) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvEpisodeCard(
    episode: TvEpisode,
    fallbackUrl: String,
    profile: TvDeviceProfile,
    progress: Float,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    val w = 252.dp
    val h = 142.dp
    val req = rememberTvImageRequest(
        url = episode.stillUrl(profile.landscapeTmdbSize).ifBlank { fallbackUrl },
        widthDp = w,
        heightDp = h,
        maxWidthPx = if (profile.isConstrainedTv) 300 else 500,
        maxHeightPx = if (profile.isConstrainedTv) 169 else 281,
    )
    TvCardSurface(
        onFocused = onFocused,
        onClick = onClick,
        containerColor = TvPalette.SurfacePrimary,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.width(w).height(h),
    ) {
        AsyncImage(
            model = req,
            contentDescription = episode.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.88f))),
            ),
        )
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "E${episode.number} · ${episode.title}",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (episode.runtimeMinutes > 0) {
                    Text("${episode.runtimeMinutes}m", color = TvPalette.ContentSecondary, fontSize = 11.sp)
                }
            }
            if (progress > 0f) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = 0.25f)),
                ) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(TvPalette.AccentFocus))
                }
            }
        }
    }
}

@Composable
fun TvCastCard(
    person: TvPerson,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val req = rememberTvImageRequest(
        url = person.profileUrl,
        widthDp = 88.dp,
        heightDp = 88.dp,
    )
    TvCardSurface(
        onClick = onClick,
        containerColor = TvPalette.SurfacePrimary,
        shape = RoundedCornerShape(10.dp),
        focusedScale = 1.05f,
        modifier = modifier.width(124.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
        ) {
            AsyncImage(
                model = req,
                contentDescription = person.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(68.dp).clip(CircleShape).background(TvPalette.SurfaceElevated),
            )
            Text(
                person.name,
                color = TvPalette.ContentPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
