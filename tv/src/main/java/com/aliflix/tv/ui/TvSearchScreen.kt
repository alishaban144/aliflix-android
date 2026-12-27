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
import com.aliflix.tv.data.TvLibraryState
import com.aliflix.tv.data.TvLocalSearchIndex
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvMediaType
import com.aliflix.tv.data.TvPerson
import com.aliflix.tv.data.TvSearchResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val TV_KEY_CHARS = listOf(
    "A", "B", "C", "D", "E", "F",
    "G", "H", "I", "J", "K", "L",
    "M", "N", "O", "P", "Q", "R",
    "S", "T", "U", "V", "W", "X",
    "Y", "Z", "0", "1", "2", "3",
    "4", "5", "6", "7", "8", "9",
)

/** Hoisted across Detail/Person overlays so Back restores exact query, results, suggestions, and scroll position. */
class TvSearchState {
    var query by mutableStateOf("")
    var typeFilter by mutableStateOf("all")
    var lastExecutedQuery by mutableStateOf("")
    var lastExecutedType by mutableStateOf("all")
    var items by mutableStateOf<List<TvMedia>>(emptyList())
    var people by mutableStateOf<List<TvPerson>>(emptyList())
    var corrected by mutableStateOf<String?>(null)
    var suggestions by mutableStateOf<List<String>>(emptyList())
    val localIndex = TvLocalSearchIndex()
    val gridState = LazyGridState()
    private val cacheLock = Any()
    private val responseCache = object : LinkedHashMap<String, TvSearchResponse>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TvSearchResponse>?): Boolean = size > 64
    }

    fun cached(query: String, type: String): TvSearchResponse? = synchronized(cacheLock) {
        responseCache["${query.lowercase()}|$type"]
    }

    fun putCached(query: String, type: String, response: TvSearchResponse) {
        synchronized(cacheLock) {
            responseCache["${query.lowercase()}|$type"] = response
        }
        localIndex.record(response.items)
    }
}

/**
 * Instant two-pane 10-foot TV Search:
 * Left pane: instant D-pad on-screen keyboard + hardware key passthrough.
 * Right pane: predictive suggestion pills from 1 character, sub-2ms local poster hits,
 * live typo-tolerant Worker search from 2 characters (110 ms debounce), clickable people,
 * and Trending grid when idle. Zero blank-screen flicker while typing.
 */
@Composable
fun TvSearchScreen(
    state: TvSearchState,
    catalog: TvCatalogClient,
    homeFeed: TvHomeFeed?,
    library: TvLibraryState,
    profile: TvDeviceProfile,
    navFocusRequester: FocusRequester,
    contentFocusRequester: FocusRequester,
    onOpenDetail: (TvMedia) -> Unit,
    onOpenPerson: (TvPerson) -> Unit,
) {
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var instantItems by remember { mutableStateOf<List<TvMedia>>(emptyList()) }
    var instantSuggestions by remember { mutableStateOf<List<String>>(emptyList()) }

    val localCorpus = remember(homeFeed, library) {
        buildList {
            homeFeed?.hero?.let(::addAll)
            homeFeed?.rails?.forEach { addAll(it.items) }
            addAll(library.recent)
            addAll(library.myList)
            addAll(library.favorites)
        }.distinctBy(TvMedia::key)
    }

    val trendingFallback = remember(homeFeed, state.typeFilter) {
        homeFeed?.rails?.flatMap { it.items }?.distinctBy(TvMedia::key)
            ?.filter { m ->
                when (state.typeFilter) {
                    "movie" -> m.type == TvMediaType.MOVIE
                    "tv" -> m.type == TvMediaType.TV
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

    // Sub-2ms local prefix/alias/acronym predictions from the very first character.
    LaunchedEffect(state.query, state.typeFilter, localCorpus) {
        val trimmed = state.query.trim()
        if (trimmed.isEmpty()) {
            instantItems = emptyList()
            instantSuggestions = emptyList()
            return@LaunchedEffect
        }
        val (hits, suggs) = withContext(Dispatchers.Default) {
            state.localIndex.search(trimmed, state.typeFilter, localCorpus) to
                state.localIndex.suggest(trimmed, state.typeFilter, localCorpus)
        }
        instantItems = hits
        instantSuggestions = suggs
    }

    LaunchedEffect(state.query, state.typeFilter, retry) {
        val trimmed = state.query.trim()
        failed = false
        if (trimmed.length < 2) {
            state.items = emptyList()
            state.people = emptyList()
            state.corrected = null
            state.suggestions = emptyList()
            state.lastExecutedQuery = ""
            state.lastExecutedType = state.typeFilter
            loading = false
            return@LaunchedEffect
        }
        if (retry == 0 && trimmed == state.lastExecutedQuery && state.typeFilter == state.lastExecutedType &&
            (state.items.isNotEmpty() || state.people.isNotEmpty())
        ) {
            loading = false
            return@LaunchedEffect
        }
        if (retry == 0) {
            val cached = state.cached(trimmed, state.typeFilter)
            if (cached != null) {
                state.items = cached.items
                state.people = cached.people
                state.corrected = cached.correctedQuery
                state.suggestions = cached.suggestions
                state.lastExecutedQuery = trimmed
                state.lastExecutedType = state.typeFilter
                loading = false
                return@LaunchedEffect
            }
        }
        // Keep previous visible results while loading the new prefix so the grid never flashes blank.
        loading = true
        delay(110)
        val results = com.aliflix.tv.playback.attemptOrNull { catalog.search(trimmed, state.typeFilter) }
        if (results == null) {
            if (state.items.isEmpty() && instantItems.isEmpty()) failed = true
        } else {
            state.putCached(trimmed, state.typeFilter, results)
            state.items = results.items
            state.people = results.people
            state.corrected = results.correctedQuery
            state.suggestions = results.suggestions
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

        val trimmed = state.query.trim()
        val hasQuery = trimmed.isNotEmpty()
        val freshMatchesQuery = trimmed.length >= 2 && trimmed == state.lastExecutedQuery && state.typeFilter == state.lastExecutedType
        val displaySuggestions = when {
            !hasQuery -> emptyList()
            freshMatchesQuery && state.suggestions.isNotEmpty() -> state.suggestions
            else -> instantSuggestions
        }
        val gridItems = when {
            !hasQuery -> trendingFallback
            freshMatchesQuery -> state.items
            instantItems.isNotEmpty() -> instantItems
            state.items.isNotEmpty() -> state.items
            else -> emptyList()
        }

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
                    text = if (hasQuery) "Results" else "Trending",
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

            if (displaySuggestions.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().focusRestorer().focusGroup(),
                ) {
                    items(displaySuggestions, key = { "sug:$it" }, contentType = { "suggestion_pill" }) { suggestion ->
                        TvSuggestionPill(
                            label = suggestion,
                            onClick = { state.query = suggestion },
                        )
                    }
                }
            }

            if (hasQuery && freshMatchesQuery && state.people.isNotEmpty()) {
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
            } else if (hasQuery && trimmed.length >= 2 && !loading) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (failed) TvActionButton("Retry", { retry++ })
                    else Text("No results", color = TvPalette.ContentTertiary, fontSize = 18.sp)
                }
            }
        }
    }
}

@Composable
private fun TvSuggestionPill(
    label: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val bg = when {
        pressed -> TvPalette.AccentPrimary
        focused -> TvPalette.ContentPrimary
        else -> TvPalette.SurfaceSecondary
    }
    val fg = when {
        pressed -> Color.White
        focused -> TvPalette.Background
        else -> TvPalette.ContentPrimary
    }
    Box(
        modifier = Modifier
            .height(38.dp)
            .graphicsLayer {
                val s = if (focused) 1.05f else 1f
                scaleX = s
                scaleY = s
            }
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
