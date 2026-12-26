package com.aliflix.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aliflix.tv.TvDeviceProfile
import com.aliflix.tv.data.TvCatalogClient
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvPerson

/**
 * Cast & crew filmography page backed by /v3/people/{id}/credits so no actor card is ever dead.
 */
@Composable
fun TvPersonScreen(
    person: TvPerson,
    catalog: TvCatalogClient,
    profile: TvDeviceProfile,
    onBack: () -> Unit,
    onOpenDetail: (TvMedia) -> Unit,
) {
    var resolvedPerson by remember(person.id) { mutableStateOf(person) }
    var credits by remember(person.id) { mutableStateOf<List<TvMedia>>(emptyList()) }
    var loading by remember(person.id) { mutableStateOf(true) }
    var failed by remember(person.id) { mutableStateOf(false) }
    var retry by remember(person.id) { mutableIntStateOf(0) }
    val firstCardFocus = remember(person.id) { FocusRequester() }
    val backFocus = remember(person.id) { FocusRequester() }

    LaunchedEffect(person.id, retry) {
        loading = true
        failed = false
        val data = runCatching { catalog.personCredits(person.id) }.getOrNull()
        if (data == null) {
            failed = true
        } else {
            if (data.person.name.isNotBlank()) resolvedPerson = data.person
            credits = data.results
        }
        loading = false
        val target = if (credits.isNotEmpty()) firstCardFocus else backFocus
        if (!runCatching { target.requestFocus() }.getOrDefault(false)) {
            kotlinx.coroutines.delay(30)
            runCatching { target.requestFocus() }
        }
    }

    val avatarReq = rememberTvImageRequest(resolvedPerson.profileUrl, 76.dp, 76.dp)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvPalette.Background)
            .padding(horizontal = TvPalette.SafeMargin, vertical = 30.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            TvActionButton(
                label = "Back",
                icon = Icons.AutoMirrored.Rounded.ArrowBack,
                onClick = onBack,
                modifier = Modifier.focusRequester(backFocus),
            )
            AsyncImage(
                model = avatarReq,
                contentDescription = resolvedPerson.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(64.dp).clip(CircleShape).background(TvPalette.SurfaceElevated),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    resolvedPerson.name,
                    color = TvPalette.ContentPrimary,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Black,
                    maxLines = 1,
                )
                if (!loading && credits.isNotEmpty()) {
                    Text(
                        "${credits.size}",
                        color = TvPalette.ContentSecondary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        if (loading) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = TvPalette.AccentFocus)
            }
        } else if (failed && credits.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                TvActionButton(
                    label = "Retry",
                    icon = Icons.Rounded.Refresh,
                    primary = true,
                    onClick = { retry++ },
                )
            }
        } else if (credits.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("No titles", color = TvPalette.ContentTertiary, fontSize = 18.sp)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(144.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(top = 6.dp, bottom = 48.dp),
                modifier = Modifier.weight(1f),
            ) {
                itemsIndexed(credits, key = { _, m -> m.key }, contentType = { _, _ -> "poster_card" }) { index, media ->
                    TvPosterCard(
                        media = media,
                        profile = profile,
                        onClick = { onOpenDetail(media) },
                        modifier = if (index == 0) Modifier.focusRequester(firstCardFocus) else Modifier,
                    )
                }
            }
        }
    }
}
