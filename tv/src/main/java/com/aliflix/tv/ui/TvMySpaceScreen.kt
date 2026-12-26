@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.aliflix.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.tv.TvDeviceProfile
import com.aliflix.tv.data.TvLibraryState
import com.aliflix.tv.data.TvMedia

private enum class TvSpaceTab(val label: String) {
    RECENT("Recently Played"),
    MY_LIST("My List"),
    FAVORITES("Favorites"),
}

@Composable
fun TvMySpaceScreen(
    library: TvLibraryState,
    profile: TvDeviceProfile,
    navFocusRequester: FocusRequester,
    contentFocusRequester: FocusRequester,
    onOpenDetail: (TvMedia) -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(TvSpaceTab.RECENT) }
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
        kotlinx.coroutines.delay(60)
        runCatching { contentFocusRequester.requestFocus() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvPalette.Background)
            .padding(horizontal = TvPalette.SafeMargin, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .focusGroup()
                .focusProperties { up = navFocusRequester },
        ) {
            TvSpaceTab.entries.forEachIndexed { idx, t ->
                TvUnderlineTab(
                    label = t.label,
                    selected = tab == t,
                    onClick = { tab = t },
                    modifier = if (idx == 0) Modifier.focusRequester(contentFocusRequester) else Modifier,
                )
            }
        }

        if (itemsForTab.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("Empty", color = TvPalette.ContentTertiary, fontSize = 18.sp)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(144.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(top = 4.dp, bottom = 48.dp),
                modifier = Modifier.weight(1f).focusGroup(),
            ) {
                items(itemsForTab, key = TvMedia::key) { media ->
                    TvPosterCard(
                        media = media,
                        profile = profile,
                        progress = if (tab == TvSpaceTab.RECENT) progressByMedia[media.key] ?: 0f else 0f,
                        onClick = { onOpenDetail(media) },
                    )
                }
            }
        }
    }
}
