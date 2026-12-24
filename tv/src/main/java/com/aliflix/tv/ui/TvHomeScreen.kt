package com.aliflix.tv.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aliflix.tv.R
import com.aliflix.tv.data.TvHomeFeed
import com.aliflix.tv.data.TvLibraryState
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvMediaType

enum class TvNavTab(val label: String) {
    HOME("Home"),
    SEARCH("Search"),
    MY_SPACE("My Space"),
}

/** Netflix 2025/2026-inspired floating top navigation bar with smooth D-pad focus pills. */
@Composable
fun TvTopNavBar(
    activeTab: TvNavTab,
    updateLabel: String?,
    onSelectTab: (TvNavTab) -> Unit,
    onUpdate: () -> Unit,
    onUnlink: () -> Unit,
    modifier: Modifier = Modifier,
    homeFocusRequester: FocusRequester? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(TvPalette.Background.copy(alpha = 0.92f), Color.Transparent),
                ),
            )
            .padding(horizontal = TvPalette.SafeMargin, vertical = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(end = 36.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.aliflix_logo),
                contentDescription = null,
                tint = TvPalette.AccentFocus,
                modifier = Modifier.size(28.dp),
            )
            Text(
                "ALIFLIX",
                color = TvPalette.ContentPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 2.sp,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f),
        ) {
            TvNavTab.entries.forEach { tab ->
                val icon = when (tab) {
                    TvNavTab.HOME -> Icons.Rounded.Home
                    TvNavTab.SEARCH -> Icons.Rounded.Search
                    TvNavTab.MY_SPACE -> Icons.Rounded.VideoLibrary
                }
                TvPillButton(
                    label = tab.label,
                    icon = icon,
                    selected = activeTab == tab,
                    onClick = { onSelectTab(tab) },
                    modifier = if (tab == TvNavTab.HOME && homeFocusRequester != null) {
                        Modifier.focusRequester(homeFocusRequester)
                    } else Modifier,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!updateLabel.isNullOrBlank()) {
                TvPillButton(label = updateLabel, icon = Icons.Rounded.SystemUpdate, onClick = onUpdate)
            }
            TvPillButton(label = "Unlink", icon = Icons.Rounded.LinkOff, onClick = onUnlink)
        }
    }
}

@Composable
fun TvHomeScreen(
    feed: TvHomeFeed?,
    loading: Boolean,
    library: TvLibraryState,
    onPlay: (TvMedia) -> Unit,
    onOpenDetail: (TvMedia) -> Unit,
    onToggleMyList: (TvMedia) -> Unit,
) {
    var filter by remember { mutableStateOf("All") }
    var focusedMedia by remember(feed) { mutableStateOf(feed?.hero?.firstOrNull()) }
    val heroItem = focusedMedia ?: feed?.hero?.firstOrNull()

    val continueItems = remember(library.recent, library.progress, filter) {
        library.recent.filter { media ->
            when (filter) {
                "Movies" -> media.type == TvMediaType.MOVIE
                "Series" -> media.type == TvMediaType.TV
                else -> true
            }
        }.filter { m ->
            library.progress.values.any { it.key == m.key || it.key.startsWith("${m.key}:") }
        }.take(18)
    }

    val visibleRails = remember(feed, filter) {
        feed?.rails.orEmpty().mapNotNull { rail ->
            val filtered = rail.items.filter { m ->
                when (filter) {
                    "Movies" -> m.type == TvMediaType.MOVIE
                    "Series" -> m.type == TvMediaType.TV
                    else -> true
                }
            }
            if (filtered.isEmpty()) null else rail.copy(items = filtered)
        }
    }

    Box(Modifier.fillMaxSize().background(TvPalette.Background)) {
        // Dynamic crossfading full-bleed hero backdrop reacting to D-pad focus.
        if (heroItem != null) {
            Crossfade(
                targetState = heroItem.backdropUrl,
                animationSpec = tween(360),
                label = "tv-hero-backdrop",
            ) { url ->
                Box(Modifier.fillMaxWidth().fillMaxHeight(0.66f)) {
                    AsyncImage(
                        model = url,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.horizontalGradient(
                                listOf(TvPalette.Background, TvPalette.Background.copy(alpha = 0.65f), Color.Transparent),
                            ),
                        ),
                    )
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.verticalGradient(
                                listOf(TvPalette.Background.copy(alpha = 0.45f), Color.Transparent, TvPalette.Background),
                            ),
                        ),
                    )
                }
            }
        }

        if (loading && feed == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = TvPalette.AccentFocus)
            }
            return@Box
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 80.dp, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // Dynamic Hero header (zero descriptive text — title, metadata chips, actions only).
            if (heroItem != null) {
                item("hero") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = TvPalette.SafeMargin)
                            .padding(top = 18.dp, bottom = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = heroItem.title,
                            color = TvPalette.ContentPrimary,
                            fontSize = 42.sp,
                            fontWeight = FontWeight.Black,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 620.dp),
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (heroItem.year.isNotBlank()) {
                                TvMetaChip(heroItem.year)
                            }
                            if (heroItem.rating > 0.0) {
                                TvMetaChip(
                                    text = "★ ${"%.1f".format(java.util.Locale.US, heroItem.rating)}",
                                    accent = TvPalette.Gold,
                                )
                            }
                            heroItem.genres.take(2).forEach { TvMetaChip(it) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TvPillButton(
                                label = "Play",
                                icon = Icons.Rounded.PlayArrow,
                                primary = true,
                                onClick = { onPlay(heroItem) },
                            )
                            TvPillButton(
                                label = "Details",
                                icon = Icons.Rounded.Info,
                                onClick = { onOpenDetail(heroItem) },
                            )
                            val inList = library.myList.any { it.key == heroItem.key }
                            TvPillButton(
                                label = if (inList) "Saved" else "My List",
                                icon = if (inList) Icons.Rounded.Check else Icons.Rounded.Add,
                                selected = inList,
                                onClick = { onToggleMyList(heroItem) },
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                            listOf("All", "Movies", "Series").forEach { label ->
                                TvPillButton(
                                    label = label,
                                    selected = filter == label,
                                    onClick = { filter = label },
                                )
                            }
                        }
                    }
                }
            }

            if (continueItems.isNotEmpty()) {
                item("continue") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "Continue Watching",
                            color = TvPalette.ContentPrimary,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = TvPalette.SafeMargin),
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = TvPalette.SafeMargin, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            items(continueItems, key = { "cw:${it.key}" }) { media ->
                                val prog = library.progress.values
                                    .filter { it.key == media.key || it.key.startsWith("${media.key}:") }
                                    .maxByOrNull { it.updatedAt }
                                val fraction = prog?.let {
                                    if (it.durationMs > 0L) (it.positionMs.toFloat() / it.durationMs).coerceIn(0f, 1f) else 0f
                                } ?: 0f
                                TvContinueCard(
                                    media = media,
                                    progress = fraction,
                                    badge = prog?.takeIf { it.season > 0 && it.episode > 0 }?.let { "S${it.season} E${it.episode}" },
                                    onFocused = { focusedMedia = media },
                                    onClick = { onPlay(media) },
                                )
                            }
                        }
                    }
                }
            }

            items(visibleRails, key = { it.id }) { rail ->
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        rail.title,
                        color = TvPalette.ContentPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = TvPalette.SafeMargin),
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = TvPalette.SafeMargin, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        itemsIndexed(rail.items, key = { idx, item -> "${rail.id}:${item.key}:$idx" }) { index, media ->
                            TvPosterCard(
                                media = media,
                                rank = if (rail.ranked && index < 10) index + 1 else null,
                                onFocused = { focusedMedia = media },
                                onClick = { onOpenDetail(media) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TvMetaChip(text: String, accent: Color = TvPalette.ContentSecondary) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(TvPalette.SurfaceElevated.copy(alpha = 0.8f))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(text, color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun TvPosterCard(
    media: TvMedia,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    rank: Int? = null,
    onFocused: (() -> Unit)? = null,
) {
    TvFocusableSurface(
        onClick = onClick,
        onFocused = onFocused,
        containerColor = TvPalette.SurfacePrimary,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.width(156.dp).aspectRatio(2f / 3f),
    ) { focused ->
        AsyncImage(
            model = media.posterUrl,
            contentDescription = media.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (rank != null) {
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(TvPalette.Background.copy(alpha = 0.82f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text("#$rank", color = TvPalette.AccentFocus, fontSize = 12.sp, fontWeight = FontWeight.Black)
            }
        }
        if (media.rating > 0.0) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.78f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    "★ ${"%.1f".format(java.util.Locale.US, media.rating)}",
                    color = TvPalette.Gold,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = focused || media.posterUrl.isBlank(),
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(120)),
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth(),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f))),
                    )
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Text(
                    media.title,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun TvContinueCard(
    media: TvMedia,
    progress: Float,
    badge: String?,
    onClick: () -> Unit,
    onFocused: (() -> Unit)? = null,
) {
    TvFocusableSurface(
        onClick = onClick,
        onFocused = onFocused,
        containerColor = TvPalette.SurfacePrimary,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.width(256.dp).height(128.dp),
    ) {
        AsyncImage(
            model = media.backdropUrl,
            contentDescription = media.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f))),
            ),
        )
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    media.title,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (!badge.isNullOrBlank()) {
                    Text(badge, color = TvPalette.AccentFocus, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
            Box(
                Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(999.dp))
                    .background(Color.White.copy(alpha = 0.25f)),
            ) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(TvPalette.AccentFocus))
            }
        }
    }
}
