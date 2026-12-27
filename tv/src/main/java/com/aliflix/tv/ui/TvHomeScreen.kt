@file:OptIn(kotlinx.coroutines.FlowPreview::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.aliflix.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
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
import com.aliflix.tv.TvDeviceProfile
import com.aliflix.tv.TvUpdateUi
import com.aliflix.tv.data.TvHomeFeed
import com.aliflix.tv.data.TvLibraryState
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvMediaType
import com.aliflix.tv.data.canResume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged

enum class TvNavTab(val label: String) {
    HOME("Home"),
    LIVE_TV("TV"),
    SEARCH("Search"),
    MY_SPACE("My Space"),
    SETTINGS("Settings"),
}

/**
 * Netflix/Max-style flat top navigation bar with underlined tabs.
 * Wrapped in focusGroup + focusRestorer with explicit downward exit to active screen content.
 */
@Composable
internal fun TvTopNavBar(
    activeTab: TvNavTab,
    isLinked: Boolean,
    hasUpdate: Boolean,
    navFocusRequester: FocusRequester,
    contentFocusRequester: FocusRequester,
    onSelectTab: (TvNavTab) -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    updateUi: TvUpdateUi = TvUpdateUi(),
    onActivateUpdate: () -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(TvPalette.Background.copy(alpha = 0.96f), TvPalette.Background.copy(alpha = 0.72f), Color.Transparent),
                ),
            )
            .padding(horizontal = TvPalette.SafeMargin, vertical = 18.dp)
            .onFocusChanged { onFocusChanged(it.hasFocus) }
            .onPreviewKeyEvent {
                if (it.key != Key.DirectionDown || it.type != KeyEventType.KeyDown) false
                else runCatching { contentFocusRequester.requestFocus() }.getOrDefault(false)
            }
            .focusGroup(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(end = 34.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.aliflix_logo),
                contentDescription = null,
                tint = TvPalette.AccentFocus,
                modifier = Modifier.size(26.dp),
            )
            Text(
                "ALIFLIX",
                color = TvPalette.ContentPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 2.sp,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            TvNavTab.entries.forEach { tab ->
                val icon = when (tab) {
                    TvNavTab.HOME -> Icons.Rounded.Home
                    TvNavTab.LIVE_TV -> Icons.Rounded.LiveTv
                    TvNavTab.SEARCH -> Icons.Rounded.Search
                    TvNavTab.MY_SPACE -> Icons.Rounded.VideoLibrary
                    TvNavTab.SETTINGS -> Icons.Rounded.Settings
                }
                TvUnderlineTab(
                    label = tab.label,
                    icon = icon,
                    selected = activeTab == tab,
                    badgeDot = tab == TvNavTab.SETTINGS && hasUpdate,
                    onClick = {
                        if (tab == activeTab) runCatching { contentFocusRequester.requestFocus() }
                        else onSelectTab(tab)
                    },
                    modifier = if (activeTab == tab) Modifier.focusRequester(navFocusRequester) else Modifier,
                )
            }
        }
        val showUpdatePill = updateUi.hasAvailableUpdate ||
            (updateUi.busy && updateUi.action.startsWith("Downloading"))
        if (showUpdatePill) {
            val pillLabel = when {
                updateUi.busy -> "Downloading ${updateUi.detail}".trim()
                updateUi.action.startsWith("Install") -> "Install"
                updateUi.action.startsWith("Retry") -> "Retry"
                else -> "Update"
            }
            TvActionButton(
                label = pillLabel,
                icon = Icons.Rounded.SystemUpdate,
                primary = true,
                onClick = { if (!updateUi.busy) onActivateUpdate() },
                modifier = Modifier.padding(end = 16.dp),
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (isLinked) TvPalette.Success else TvPalette.ContentTertiary),
            )
            Text(
                text = if (isLinked) "Linked" else "Guest",
                color = if (isLinked) TvPalette.ContentSecondary else TvPalette.ContentTertiary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
fun TvHomeScreen(
    feed: TvHomeFeed?,
    loading: Boolean,
    library: TvLibraryState,
    profile: TvDeviceProfile,
    listState: LazyListState,
    navFocusRequester: FocusRequester,
    contentFocusRequester: FocusRequester,
    onWarmPlayback: (TvMedia) -> Unit,
    onPlay: (TvMedia) -> Unit,
    onOpenDetail: (TvMedia) -> Unit,
    onToggleMyList: (TvMedia) -> Unit,
    onRetryHome: () -> Unit = {},
    onOpenLiveTv: () -> Unit = {},
) {
    var filter by rememberSaveable { mutableStateOf("All") }
    val heroFocusFlow = remember { MutableStateFlow<TvMedia?>(null) }
    val heroVisible by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex == 0 } }
    val retryFocus = remember { FocusRequester() }

    // ROW 1: ALL recently played items (phone-synced & TV-played), sorted newest-first!
    val recentlyPlayed = remember(library.recent, filter) {
        library.recent.filter { media ->
            when (filter) {
                "Movies" -> media.type == TvMediaType.MOVIE
                "Series" -> media.type == TvMediaType.TV
                else -> true
            }
        }.take(24)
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

    val defaultHero = remember(feed, recentlyPlayed, visibleRails, filter) {
        recentlyPlayed.firstOrNull() ?: feed?.hero?.firstOrNull {
            filter == "All" || (filter == "Movies") == (it.type == TvMediaType.MOVIE)
        } ?: visibleRails.firstOrNull()?.items?.firstOrNull()
    }
    LaunchedEffect(defaultHero, filter) { heroFocusFlow.value = defaultHero }
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    val cardFocus = remember { FocusRequester() }
    val progressByMedia = remember(library.progress) {
        val map = HashMap<String, com.aliflix.tvlink.TvProgressEntry>()
        library.progress.values.forEach { entry ->
            val baseKey = if (entry.key.startsWith("tv:")) {
                val parts = entry.key.split(':')
                if (parts.size >= 2) "${parts[0]}:${parts[1]}" else entry.key
            } else entry.key
            val prev = map[baseKey]
            if (prev == null || entry.updatedAt >= prev.updatedAt) {
                map[baseKey] = entry
            }
        }
        map
    }

    val heroFocusReady = defaultHero != null
    LaunchedEffect(heroFocusReady) {
        if (heroFocusReady) {
            val focused = if (selectedKey != null && runCatching { cardFocus.requestFocus() }.getOrDefault(false)) {
                selectedKey = null
                true
            } else {
                if (listState.firstVisibleItemIndex > 0) listState.scrollToItem(0)
                runCatching { contentFocusRequester.requestFocus() }.getOrDefault(false)
            }
            if (!focused) {
                kotlinx.coroutines.delay(30)
                if (selectedKey != null && runCatching { cardFocus.requestFocus() }.getOrDefault(false)) {
                    selectedKey = null
                } else {
                    runCatching { contentFocusRequester.requestFocus() }
                }
            }
        }
    }

    LaunchedEffect(loading, feed == null, recentlyPlayed.isEmpty()) {
        if (!loading && feed == null && recentlyPlayed.isEmpty()) {
            kotlinx.coroutines.delay(60)
            runCatching { retryFocus.requestFocus() }
        }
    }

    Box(Modifier.fillMaxSize().background(TvPalette.Background)) {
        // Isolated debounced hero backdrop — never recomposes LazyColumn or any LazyRow!
        if (heroVisible) TvHeroBackdropLayer(
            heroFlow = heroFocusFlow,
            fallback = defaultHero,
            profile = profile,
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.62f).align(Alignment.TopCenter),
        )

        if (loading && feed == null && recentlyPlayed.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = TvPalette.AccentFocus)
            }
            LaunchedEffect(Unit) { runCatching { navFocusRequester.requestFocus() } }
            return@Box
        }

        if (!loading && feed == null && recentlyPlayed.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Unavailable",
                    color = TvPalette.ContentSecondary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                TvActionButton(
                    label = "Retry",
                    icon = Icons.Rounded.Refresh,
                    primary = true,
                    onClick = onRetryHome,
                    modifier = Modifier
                        .focusRequester(retryFocus)
                        .focusRequester(contentFocusRequester)
                        .focusProperties { up = navFocusRequester },
                )
            }
            return@Box
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 4.dp, bottom = 56.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (defaultHero != null) {
                item(key = "hero", contentType = "hero") {
                    TvHeroHeader(
                        heroFlow = heroFocusFlow,
                        fallback = defaultHero,
                        filter = filter,
                        myListKeys = remember(library.myList) { library.myList.mapTo(HashSet()) { it.key } },
                        progressByMedia = progressByMedia,
                        navFocusRequester = navFocusRequester,
                        contentFocusRequester = contentFocusRequester,
                        onFilterChange = { filter = it },
                        onOpenLiveTv = onOpenLiveTv,
                        onWarmPlayback = onWarmPlayback,
                        onPlay = onPlay,
                        onOpenDetail = onOpenDetail,
                        onToggleMyList = onToggleMyList,
                    )
                }
            }

            // ROW 1 — ALWAYS Recently Played directly under Hero.
            if (recentlyPlayed.isNotEmpty()) {
                item(key = "recently_played", contentType = "recent_rail") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "Recently Played",
                            color = TvPalette.ContentPrimary,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = TvPalette.SafeMargin),
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = TvPalette.SafeMargin, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            modifier = Modifier.focusRestorer().focusGroup(),
                        ) {
                            items(recentlyPlayed, key = { "rp:${it.key}" }, contentType = { "recent_card" }) { media ->
                                val prog = progressByMedia[media.key]
                                val fraction = prog?.let {
                                    if (it.durationMs > 0L) (it.positionMs.toFloat() / it.durationMs).coerceIn(0f, 1f) else 0f
                                } ?: 0f
                                val badge = prog?.takeIf { it.season > 0 && it.episode > 0 }?.let { "S${it.season} E${it.episode}" }
                                TvRecentCard(
                                    media = media,
                                    profile = profile,
                                    progress = fraction,
                                    badge = badge,
                                    onFocused = { if (heroVisible) heroFocusFlow.value = media },
                                    onClick = { selectedKey = "recent:${media.key}"; onOpenDetail(media) },
                                    modifier = if (selectedKey == "recent:${media.key}") Modifier.focusRequester(cardFocus) else Modifier,
                                )
                            }
                        }
                    }
                }
            }

            items(visibleRails, key = { "rail:${it.id}" }, contentType = { "poster_rail" }) { rail ->
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        rail.title,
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
                        itemsIndexed(
                            rail.items,
                            key = { idx, item -> "${rail.id}:${item.key}:$idx" },
                            contentType = { _, _ -> "poster_card" },
                        ) { index, media ->
                            TvPosterCard(
                                media = media,
                                profile = profile,
                                rank = if (rail.ranked && index < 10) index + 1 else null,
                                onFocused = { if (heroVisible) heroFocusFlow.value = media },
                                onClick = { selectedKey = "${rail.id}:${media.key}"; onOpenDetail(media) },
                                modifier = if (selectedKey == "${rail.id}:${media.key}") Modifier.focusRequester(cardFocus) else Modifier,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvHeroBackdropLayer(
    heroFlow: MutableStateFlow<TvMedia?>,
    fallback: TvMedia?,
    profile: TvDeviceProfile,
    modifier: Modifier = Modifier,
) {
    val active by remember(heroFlow, profile.heroDebounceMs) {
        heroFlow.debounce(profile.heroDebounceMs).distinctUntilChanged { a, b -> a?.key == b?.key }
    }.collectAsState(initial = fallback)
    val url = (active ?: fallback)?.heroUrl(profile.heroTmdbSize).orEmpty()
    val request = rememberTvImageRequest(
        url = url,
        widthDp = if (profile.isConstrainedTv) 780.dp else 1280.dp,
        heightDp = if (profile.isConstrainedTv) 440.dp else 720.dp,
        crossfade = !profile.isConstrainedTv,
        maxWidthPx = if (profile.isConstrainedTv) 780 else 1280,
        maxHeightPx = if (profile.isConstrainedTv) 440 else 720,
    )

    Box(modifier) {
        if (url.isNotBlank()) {
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.horizontalGradient(
                    listOf(TvPalette.Background, TvPalette.Background.copy(alpha = 0.72f), Color.Transparent),
                ),
            ),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    listOf(TvPalette.Background.copy(alpha = 0.25f), Color.Transparent, TvPalette.Background),
                ),
            ),
        )
    }
}

@Composable
private fun TvHeroHeader(
    heroFlow: MutableStateFlow<TvMedia?>,
    fallback: TvMedia,
    filter: String,
    myListKeys: Set<String>,
    progressByMedia: Map<String, com.aliflix.tvlink.TvProgressEntry>,
    navFocusRequester: FocusRequester,
    contentFocusRequester: FocusRequester,
    onFilterChange: (String) -> Unit,
    onOpenLiveTv: () -> Unit,
    onWarmPlayback: (TvMedia) -> Unit,
    onPlay: (TvMedia) -> Unit,
    onOpenDetail: (TvMedia) -> Unit,
    onToggleMyList: (TvMedia) -> Unit,
) {
    val active by remember(heroFlow) {
        heroFlow.debounce(140L).distinctUntilChanged { a, b -> a?.key == b?.key }
    }.collectAsState(initial = fallback)
    val hero = active ?: fallback
    val inList = hero.key in myListKeys
    val prog = progressByMedia[hero.key]
    val hasResume = prog != null && prog.canResume()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = TvPalette.SafeMargin)
            .padding(top = 10.dp, bottom = 0.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = hero.title,
            color = TvPalette.ContentPrimary,
            fontSize = 40.sp,
            fontWeight = FontWeight.Black,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 600.dp),
        )
        val metaItems = buildList {
            if (hero.year.isNotBlank()) add(hero.year to TvPalette.ContentSecondary)
            if (hero.rating > 0.0) add("★ ${"%.1f".format(java.util.Locale.US, hero.rating)}" to TvPalette.Gold)
            hero.genres.take(2).forEach { add(it to TvPalette.ContentSecondary) }
        }
        TvMetaRow(items = metaItems)
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .focusGroup()
                .focusProperties { up = navFocusRequester },
        ) {
            TvActionButton(
                label = when {
                    hero.type == TvMediaType.TV && prog != null && prog.season > 0 && prog.episode > 0 ->
                        "${if (hasResume) "Resume" else "Play"} S${prog.season} E${prog.episode}"
                    hasResume -> "Resume"
                    else -> "Play"
                },
                icon = Icons.Rounded.PlayArrow,
                primary = true,
                onFocused = { onWarmPlayback(hero) },
                onClick = { onPlay(hero) },
                modifier = Modifier.focusRequester(contentFocusRequester),
            )
            TvActionButton(
                label = "More Info",
                icon = Icons.Rounded.Info,
                onClick = { onOpenDetail(hero) },
            )
            TvActionButton(
                label = if (inList) "Saved" else "My List",
                icon = if (inList) Icons.Rounded.Check else Icons.Rounded.Add,
                selected = inList,
                onClick = { onToggleMyList(hero) },
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(top = 4.dp).focusGroup(),
        ) {
            listOf("All", "Movies", "Series").forEach { label ->
                TvUnderlineTab(
                    label = label,
                    selected = filter == label,
                    onClick = { onFilterChange(label) },
                )
            }
            TvUnderlineTab(
                label = "TV",
                icon = Icons.Rounded.Public,
                selected = false,
                onClick = onOpenLiveTv,
            )
        }
    }
}

@Composable
fun TvPosterCard(
    media: TvMedia,
    profile: TvDeviceProfile,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    rank: Int? = null,
    progress: Float = 0f,
    showTitle: Boolean = true,
    onFocused: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val cardW = 144.dp
    val cardH = 216.dp
    val request = rememberTvImageRequest(
        url = media.posterUrl(profile.posterTmdbSize),
        widthDp = cardW,
        heightDp = cardH,
        maxWidthPx = if (profile.isConstrainedTv) 185 else 342,
        maxHeightPx = if (profile.isConstrainedTv) 278 else 513,
    )
    TvCardSurface(
        onClick = onClick,
        onFocused = onFocused,
        onLongClick = onLongClick,
        containerColor = TvPalette.SurfacePrimary,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.width(cardW).height(cardH),
    ) { focused ->
        AsyncImage(
            model = request,
            contentDescription = media.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (rank != null) {
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(7.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(TvPalette.Background.copy(alpha = 0.85f))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text("#$rank", color = TvPalette.AccentFocus, fontSize = 11.sp, fontWeight = FontWeight.Black)
            }
        }
        if (media.rating > 0.0) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(7.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.78f))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            ) {
                Text(
                    "★ ${"%.1f".format(java.util.Locale.US, media.rating)}",
                    color = TvPalette.Gold,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        if (showTitle || focused || media.posterPath.isBlank()) {
            Column(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color.Transparent,
                            1.0f to Color.Black.copy(alpha = if (focused) 0.94f else 0.84f),
                        ),
                    )
                    .padding(horizontal = 9.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    media.title,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = if (focused) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (focused) {
                    val typeTag = if (media.type == TvMediaType.TV) "Series" else "Movie"
                    val micro = listOf(media.year, typeTag).filter { it.isNotBlank() }.joinToString(" · ")
                    if (micro.isNotBlank()) {
                        Text(
                            micro,
                            color = TvPalette.ContentSecondary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        if (progress > 0f) {
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Color.White.copy(alpha = 0.25f)),
            ) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0f, 1f)).background(TvPalette.AccentFocus))
            }
        }
    }
}

@Composable
fun TvRecentCard(
    media: TvMedia,
    profile: TvDeviceProfile,
    progress: Float,
    badge: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onFocused: (() -> Unit)? = null,
) {
    val cardW = 264.dp
    val cardH = 148.dp
    val request = rememberTvImageRequest(
        url = media.landscapeUrl(profile.landscapeTmdbSize),
        widthDp = cardW,
        heightDp = cardH,
        maxWidthPx = if (profile.isConstrainedTv) 300 else 500,
        maxHeightPx = if (profile.isConstrainedTv) 169 else 281,
    )
    TvCardSurface(
        onClick = onClick,
        onFocused = onFocused,
        containerColor = TvPalette.SurfacePrimary,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.width(cardW).height(cardH),
    ) {
        AsyncImage(
            model = request,
            contentDescription = media.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.86f))),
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
            if (progress > 0f) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = 0.25f)),
                ) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0f, 1f)).background(TvPalette.AccentFocus))
                }
            }
        }
    }
}
