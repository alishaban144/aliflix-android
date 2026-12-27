@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.aliflix.tv.ui

import androidx.activity.compose.BackHandler
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.tv.TvDeviceProfile
import com.aliflix.tv.data.TvLibraryState
import com.aliflix.tv.data.TvMedia

enum class TvSpaceTab(val label: String) {
    RECENT("Recently Played"),
    MY_LIST("My List"),
    FAVORITES("Favorites"),
}

class TvMySpaceState {
    var tab by mutableStateOf(TvSpaceTab.RECENT)
    val gridState = LazyGridState()
}

@Composable
fun TvMySpaceScreen(
    state: TvMySpaceState,
    library: TvLibraryState,
    profile: TvDeviceProfile,
    navFocusRequester: FocusRequester,
    contentFocusRequester: FocusRequester,
    onOpenDetail: (TvMedia) -> Unit,
    onPlay: (TvMedia) -> Unit = onOpenDetail,
    onRemoveItem: (TvSpaceTab, TvMedia) -> Unit = { _, _ -> },
    onRequestClearHistory: () -> Unit = {},
) {
    val tab = state.tab
    var actionTarget by remember { mutableStateOf<TvMedia?>(null) }
    val itemsForTab = remember(library, tab) {
        when (tab) {
            TvSpaceTab.RECENT -> library.recent
            TvSpaceTab.MY_LIST -> library.myList
            TvSpaceTab.FAVORITES -> library.favorites
        }
    }
    val progressByMedia = remember(library.progress) {
        val map = HashMap<String, Float>()
        val updated = HashMap<String, Long>()
        library.progress.values.forEach { p ->
            val baseKey = if (p.key.startsWith("tv:")) {
                val parts = p.key.split(':')
                if (parts.size >= 2) "${parts[0]}:${parts[1]}" else p.key
            } else p.key
            val prevTs = updated[baseKey] ?: -1L
            if (p.updatedAt >= prevTs && p.durationMs > 0L) {
                updated[baseKey] = p.updatedAt
                map[baseKey] = (p.positionMs.toFloat() / p.durationMs).coerceIn(0f, 1f)
            }
        }
        map
    }

    LaunchedEffect(Unit) {
        if (!runCatching { contentFocusRequester.requestFocus() }.getOrDefault(false)) {
            kotlinx.coroutines.delay(30)
            runCatching { contentFocusRequester.requestFocus() }
        }
    }

    Box(Modifier.fillMaxSize().background(TvPalette.Background)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = TvPalette.SafeMargin, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusGroup()
                    .focusProperties { up = navFocusRequester },
            ) {
                TvSpaceTab.entries.forEach { t ->
                    val count = when (t) {
                        TvSpaceTab.RECENT -> library.recent.size
                        TvSpaceTab.MY_LIST -> library.myList.size
                        TvSpaceTab.FAVORITES -> library.favorites.size
                    }
                    TvUnderlineTab(
                        label = t.label,
                        selected = tab == t,
                        countBadge = count.takeIf { it > 0 },
                        onClick = { state.tab = t },
                        modifier = if (tab == t) Modifier.focusRequester(contentFocusRequester) else Modifier,
                    )
                }
                Spacer(Modifier.weight(1f))
                if (tab == TvSpaceTab.RECENT && itemsForTab.isNotEmpty()) {
                    TvActionButton(
                        label = "Clear",
                        icon = Icons.Rounded.DeleteOutline,
                        destructive = true,
                        onClick = onRequestClearHistory,
                    )
                }
            }

            if (itemsForTab.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("Empty", color = TvPalette.ContentTertiary, fontSize = 18.sp)
                }
            } else {
                LazyVerticalGrid(
                    state = state.gridState,
                    columns = GridCells.Adaptive(144.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 48.dp),
                    modifier = Modifier.weight(1f).focusGroup(),
                ) {
                    items(itemsForTab, key = TvMedia::key, contentType = { "poster_card" }) { media ->
                        TvPosterCard(
                            media = media,
                            profile = profile,
                            progress = if (tab == TvSpaceTab.RECENT) progressByMedia[media.key] ?: 0f else 0f,
                            onClick = { onOpenDetail(media) },
                            onLongClick = { actionTarget = media },
                            modifier = Modifier.onPreviewKeyEvent { ev ->
                                if (ev.type == KeyEventType.KeyDown && ev.nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_MENU) {
                                    actionTarget = media
                                    true
                                } else false
                            },
                        )
                    }
                }
            }
        }

        actionTarget?.let { target ->
            TvItemActionsOverlay(
                title = target.title,
                removeLabel = "Remove",
                onPlay = { actionTarget = null; onPlay(target) },
                onOpenDetail = { actionTarget = null; onOpenDetail(target) },
                onRemove = { actionTarget = null; onRemoveItem(tab, target) },
                onDismiss = { actionTarget = null },
            )
        }
    }
    BackHandler(enabled = actionTarget != null) { actionTarget = null }
}
