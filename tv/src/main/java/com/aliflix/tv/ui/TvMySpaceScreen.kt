package com.aliflix.tv.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.tv.data.TvLibraryState
import com.aliflix.tv.data.TvMedia

private enum class TvSpaceTab(val label: String) {
    CONTINUE("Continue"),
    MY_LIST("My List"),
    FAVORITES("Favorites"),
    HISTORY("History"),
}

@Composable
fun TvMySpaceScreen(
    library: TvLibraryState,
    onOpenDetail: (TvMedia) -> Unit,
    onPlay: (TvMedia) -> Unit,
) {
    var tab by remember { mutableStateOf(TvSpaceTab.CONTINUE) }
    val itemsForTab = remember(library, tab) {
        when (tab) {
            TvSpaceTab.CONTINUE -> library.recent.filter { m ->
                library.progress.values.any { it.key == m.key || it.key.startsWith("${m.key}:") }
            }
            TvSpaceTab.MY_LIST -> library.myList
            TvSpaceTab.FAVORITES -> library.favorites
            TvSpaceTab.HISTORY -> library.recent
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvPalette.Background)
            .padding(top = 92.dp, start = TvPalette.SafeMargin, end = TvPalette.SafeMargin),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TvSpaceTab.entries.forEach { t ->
                TvPillButton(label = t.label, selected = tab == t, onClick = { tab = t })
            }
        }
        AnimatedContent(
            targetState = tab to itemsForTab,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "tv-myspace-content",
            modifier = Modifier.weight(1f),
        ) { (_, list) ->
            if (list.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Empty", color = TvPalette.ContentTertiary, fontSize = 18.sp)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(156.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                    contentPadding = PaddingValues(top = 8.dp, bottom = 48.dp),
                ) {
                    items(list, key = TvMedia::key) { media ->
                        TvPosterCard(
                            media = media,
                            onClick = { if (tab == TvSpaceTab.CONTINUE) onPlay(media) else onOpenDetail(media) },
                        )
                    }
                }
            }
        }
    }
}
