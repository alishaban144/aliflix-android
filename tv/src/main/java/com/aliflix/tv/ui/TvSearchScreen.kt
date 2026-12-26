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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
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

/**
 * Instant two-pane 10-foot TV Search:
 * Left pane: instant D-pad on-screen keyboard (zero IME trap!) + hardware key passthrough.
 * Right pane: live typo-tolerant Worker search results, clickable people, and Trending grid when idle.
 */
@Composable
fun TvSearchScreen(
    catalog: TvCatalogClient,
    homeFeed: TvHomeFeed?,
    profile: TvDeviceProfile,
    navFocusRequester: FocusRequester,
    contentFocusRequester: FocusRequester,
    onOpenDetail: (TvMedia) -> Unit,
    onOpenPerson: (TvPerson) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var items by remember { mutableStateOf<List<TvMedia>>(emptyList()) }
    var people by remember { mutableStateOf<List<TvPerson>>(emptyList()) }
    var corrected by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }

    val trendingFallback = remember(homeFeed) {
        homeFeed?.rails?.flatMap { it.items }?.distinctBy(TvMedia::key)?.take(24).orEmpty()
    }

    LaunchedEffect(Unit) {
        delay(60)
        runCatching { contentFocusRequester.requestFocus() }
    }

    LaunchedEffect(query, retry) {
        val trimmed = query.trim()
        failed = false
        items = emptyList()
        people = emptyList()
        corrected = null
        loading = trimmed.length >= 2
        if (!loading) return@LaunchedEffect
        delay(180)
        val results = com.aliflix.tv.playback.attemptOrNull { catalog.search(trimmed) }
        if (results == null) failed = true else {
            items = results.first
            people = results.second
            corrected = results.third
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
                        if (query.isNotEmpty()) {
                            query = query.dropLast(1)
                            true
                        } else false
                    }
                    native.keyCode == AndroidKeyEvent.KEYCODE_SPACE -> {
                        if (query.length < 48) query += " "
                        true
                    }
                    native.unicodeChar in 32..126 -> {
                        val ch = native.unicodeChar.toChar()
                        if (ch.isLetterOrDigit() || ch == ' ') {
                            if (query.length < 48) query += ch
                            true
                        } else false
                    }
                    else -> false
                }
            },
        horizontalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        // Left pane: query display + TV on-screen keyboard
        Column(
            modifier = Modifier
                .width(336.dp)
                .fillMaxHeight()
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Query display box (not an EditText so no system IME steals D-pad focus!)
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
                    text = query.ifEmpty { "Search" },
                    color = if (query.isEmpty()) TvPalette.ContentTertiary else TvPalette.ContentPrimary,
                    fontSize = 18.sp,
                    fontWeight = if (query.isEmpty()) FontWeight.Medium else FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (loading) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = TvPalette.AccentFocus)
                }
            }

            // Utility keys row
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusProperties { up = navFocusRequester },
            ) {
                TvKeyUtilityButton(
                    icon = Icons.Rounded.SpaceBar,
                    label = "Space",
                    onClick = { if (query.length < 48) query += " " },
                    modifier = Modifier.weight(1.3f),
                )
                TvKeyUtilityButton(
                    icon = Icons.AutoMirrored.Rounded.Backspace,
                    label = "Del",
                    onClick = { if (query.isNotEmpty()) query = query.dropLast(1) },
                    modifier = Modifier.weight(1f),
                )
                TvKeyUtilityButton(
                    icon = Icons.Rounded.Clear,
                    label = "Clear",
                    onClick = { query = "" },
                    modifier = Modifier.weight(1f),
                )
            }

            // 6x6 A-Z / 0-9 keyboard grid (initial focus lands directly on 'A')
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
                                onClick = { if (query.length < 48) query += ch.lowercase() },
                                modifier = Modifier
                                    .weight(1f)
                                    .then(if (isFirstKey) Modifier.focusRequester(contentFocusRequester) else Modifier),
                            )
                        }
                    }
                }
            }

            if (!corrected.isNullOrBlank()) {
                Text(
                    "→ $corrected",
                    color = TvPalette.AccentFocus,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }

        // Right pane: instant results or Trending fallback
        val showingSearch = query.trim().length >= 2
        val gridItems = if (showingSearch) items else trendingFallback

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = if (showingSearch) "Results" else "Trending",
                color = TvPalette.ContentPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )

            if (showingSearch && people.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.focusGroup(),
                ) {
                    items(people.take(10), key = { "p:${it.id}" }) { person ->
                        TvCastCard(person = person, onClick = { onOpenPerson(person) })
                    }
                }
            }

            if (gridItems.isNotEmpty()) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(144.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 48.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    items(gridItems, key = { it.key }) { media ->
                        TvPosterCard(
                            media = media,
                            profile = profile,
                            onClick = { onOpenDetail(media) },
                        )
                    }
                }
            } else if (showingSearch && !loading) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (failed) TvActionButton("Retry", { retry++ }) else Text("No results", color = TvPalette.ContentTertiary, fontSize = 18.sp)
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
