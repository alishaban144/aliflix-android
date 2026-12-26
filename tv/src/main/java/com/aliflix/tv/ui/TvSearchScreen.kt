@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.aliflix.tv.ui

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SpaceBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.tv.TvDeviceProfile
import com.aliflix.tv.data.TvCatalogClient
import com.aliflix.tv.data.TvHomeFeed
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvPerson
import kotlinx.coroutines.delay

private val TV_KEY_CHARS = listOf(
    "A", "B", "C", "D", "E", "F",
    "G", "H", "I", "J", "K", "L",
    "M", "N", "O", "P", "Q", "R",
    "S", "T", "U", "V", "W", "X",
    "Y", "Z", "0", "1", "2", "3",
    "4", "5", "6", "7", "8", "9",
)

/** Hoisted across Detail/Person overlays so Back restores exact query, results, and scroll position. */
class TvSearchState {
    var query by mutableStateOf("")
    var typeFilter by mutableStateOf("all")
    var lastExecutedQuery by mutableStateOf("")
    var lastExecutedType by mutableStateOf("all")
    var items by mutableStateOf<List<TvMedia>>(emptyList())
    var people by mutableStateOf<List<TvPerson>>(emptyList())
    var corrected by mutableStateOf<String?>(null)
    val gridState = LazyGridState()
}

/**
 * Instant two-pane 10-foot TV Search:
 * Left pane: instant D-pad on-screen keyboard (zero IME trap!) + hardware key passthrough.
 * Right pane: live typo-tolerant Worker search results, clickable people, and Trending grid when idle.
 */
@Composable
fun TvSearchScreen(
    state: TvSearchState,
    catalog: TvCatalogClient,
    homeFeed: TvHomeFeed?,
    profile: TvDeviceProfile,
    navFocusRequester: FocusRequester,
    contentFocusRequester: FocusRequester,
    onOpenDetail: (TvMedia) -> Unit,
    onOpenPerson: (TvPerson) -> Unit,
) {
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }

    val trendingFallback = remember(homeFeed, state.typeFilter) {
        homeFeed?.rails?.flatMap { it.items }?.distinctBy(TvMedia::key)
            ?.filter { m ->
                when (state.typeFilter) {
                    "movie" -> m.type == com.aliflix.tv.data.TvMediaType.MOVIE
                    "tv" -> m.type == com.aliflix.tv.data.TvMediaType.TV
                    else -> true
                }
            }
            ?.take(24).orEmpty()
    }

    LaunchedEffect(Unit) {
        if (!runCatching { contentFocusRequester.requestFocus() }.getOrDefault(false)) {
            delay(30)
            runCatching { contentFocusRequester.requestFocus() }
        }
    }

    LaunchedEffect(state.query, state.typeFilter, retry) {
        val trimmed = state.query.trim()
        failed = false
        if (trimmed.length < 2) {
            state.items = emptyList()
            state.people = emptyList()
            state.corrected = null
            state.lastExecutedQuery = ""
            state.lastExecutedType = state.typeFilter
            loading = false
            return@LaunchedEffect
        }
        // Skip redundant network refetch when returning from Detail/Person overlay.
        if (retry == 0 && trimmed == state.lastExecutedQuery && state.typeFilter == state.lastExecutedType &&
            (state.items.isNotEmpty() || state.people.isNotEmpty())
        ) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        delay(180)
        val results = com.aliflix.tv.playback.attemptOrNull { catalog.search(trimmed, state.typeFilter) }
        if (results == null) {
            failed = true
        } else {
            state.items = results.first
            state.people = results.second
            state.corrected = results.third
            state.lastExecutedQuery = trimmed
            state.lastExecutedType = state.typeFilter
        }
        loading = false
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(TvPalette.Background)
            .padding(horizontal = TvPalette.SafeMargin, vertical = 14.dp)
            .onPreviewKeyEvent { keyEvent ->
                if (keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val native = keyEvent.nativeKeyEvent
                when {
                    native.keyCode == AndroidKeyEvent.KEYCODE_DEL -> {
                        if (state.query.isNotEmpty()) {
                            state.query = state.query.dropLast(1)
                            true
                        } else false
                    }
                    native.keyCode == AndroidKeyEvent.KEYCODE_SPACE -> {
                        if (state.query.length < 48) state.query += " "
                        true
                    }
                    native.unicodeChar in 32..126 -> {
                        val ch = native.unicodeChar.toChar()
                        if (ch.isLetterOrDigit() || ch == ' ') {
                            if (state.query.length < 48) state.query += ch
                            true
                        } else false
                    }
                    else -> false
                }
            },
        horizontalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        Column(
            modifier = Modifier
                .width(336.dp)
                .fillMaxHeight()
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(TvPalette.SurfacePrimary)
                    .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Rounded.Search, contentDescription = null, tint = TvPalette.AccentFocus, modifier = Modifier.size(20.dp))
                Text(
                    text = state.query.ifEmpty { "Search" },
                    color = if (state.query.isEmpty()) TvPalette.ContentTertiary else TvPalette.ContentPrimary,
                    fontSize = 18.sp,
                    fontWeight = if (state.query.isEmpty()) FontWeight.Medium else FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (loading) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = TvPalette.AccentFocus)
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusProperties { up = navFocusRequester },
            ) {
                TvKeyUtilityButton(
                    icon = Icons.Rounded.SpaceBar,
                    label = "Space",
                    onClick = { if (state.query.length < 48) state.query += " " },
                    modifier = Modifier.weight(1.3f),
                )
                TvKeyUtilityButton(
                    icon = Icons.AutoMirrored.Rounded.Backspace,
                    label = "Del",
                    onClick = { if (state.query.isNotEmpty()) state.query = state.query.dropLast(1) },
                    modifier = Modifier.weight(1f),
                )
                TvKeyUtilityButton(
                    icon = Icons.Rounded.Clear,
                    label = "Clear",
                    onClick = { state.query = "" },
                    modifier = Modifier.weight(1f),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TV_KEY_CHARS.chunked(6).forEachIndexed { rowIdx, row ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        row.forEachIndexed { colIdx, ch ->
                            val isFirstKey = rowIdx == 0 && colIdx == 0
                            TvKeyTile(
                                label = ch,
                                onClick = { if (state.query.length < 48) state.query += ch.lowercase() },
                                modifier = Modifier
                                    .weight(1f)
                                    .then(if (isFirstKey) Modifier.focusRequester(contentFocusRequester) else Modifier),
                            )
                        }
                    }
                }
            }

            state.corrected?.takeIf { it.isNotBlank() && !it.equals(state.query.trim(), ignoreCase = true) }?.let { suggestion ->
                TvActionButton(
                    label = "→ $suggestion",
                    onClick = { state.query = suggestion },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        val showingSearch = state.query.trim().length >= 2
        val gridItems = if (showingSearch) state.items else trendingFallback

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxWidth().focusGroup(),
            ) {
                Text(
                    text = if (showingSearch) "Results" else "Trending",
                    color = TvPalette.ContentPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.weight(1f))
                listOf("all" to "All", "movie" to "Movies", "tv" to "Series").forEach { (code, label) ->
                    TvUnderlineTab(
                        label = label,
                        selected = state.typeFilter == code,
                        onClick = { state.typeFilter = code },
                    )
                }
            }

            if (showingSearch && state.people.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.focusRestorer().focusGroup(),
                ) {
                    items(state.people.take(10), key = { "p:${it.id}" }, contentType = { "cast_card" }) { person ->
                        TvCastCard(person = person, onClick = { onOpenPerson(person) })
                    }
                }
            }

            if (gridItems.isNotEmpty()) {
                LazyVerticalGrid(
                    state = state.gridState,
                    columns = GridCells.Adaptive(144.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 48.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    items(gridItems, key = { it.key }, contentType = { "poster_card" }) { media ->
                        TvPosterCard(
                            media = media,
                            profile = profile,
                            onClick = { onOpenDetail(media) },
                        )
                    }
                }
            } else if (showingSearch && !loading) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (failed) TvActionButton("Retry", { retry++ })
                    else Text("No results", color = TvPalette.ContentTertiary, fontSize = 18.sp)
                }
            }
        }
    }
}

@Composable
private fun TvKeyTile(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val bg = when {
        pressed -> TvPalette.AccentPrimary
        focused -> TvPalette.ContentPrimary
        else -> TvPalette.SurfacePrimary
    }
    val fg = when {
        pressed -> Color.White
        focused -> TvPalette.Background
        else -> TvPalette.ContentPrimary
    }
    Box(
        modifier = modifier
            .height(46.dp)
            .graphicsLayer {
                val s = if (focused) 1.07f else 1f
                scaleX = s
                scaleY = s
            }
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = fg, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun TvKeyUtilityButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val bg = if (focused) TvPalette.ContentPrimary else TvPalette.SurfaceSecondary
    val fg = if (focused) TvPalette.Background else TvPalette.ContentPrimary
    Row(
        modifier = modifier
            .height(42.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, contentDescription = label, tint = fg, modifier = Modifier.size(16.dp))
        Text(label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}
