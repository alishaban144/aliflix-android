package com.aliflix.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aliflix.tv.data.TvCatalogClient
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvPerson
import kotlinx.coroutines.delay

/** Instant typo-tolerant TV search connected straight to the Worker's /v3/search/catalogue edge engine. */
@Composable
fun TvSearchScreen(
    catalog: TvCatalogClient,
    onOpenDetail: (TvMedia) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<TvMedia>>(emptyList()) }
    var people by remember { mutableStateOf<List<TvPerson>>(emptyList()) }
    var corrected by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }

    LaunchedEffect(query) {
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            items = emptyList()
            people = emptyList()
            corrected = null
            loading = false
            return@LaunchedEffect
        }
        delay(140)
        loading = true
        runCatching { catalog.search(trimmed) }.onSuccess { (resItems, resPeople, corr) ->
            items = resItems
            people = resPeople
            corrected = corr
        }
        loading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvPalette.Background)
            .padding(top = 92.dp, start = TvPalette.SafeMargin, end = TvPalette.SafeMargin),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = { Text("Search movies, series, actors…", color = TvPalette.ContentTertiary) },
                leadingIcon = { Icon(Icons.Rounded.Search, null, tint = TvPalette.AccentFocus) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Rounded.Close, "Clear", tint = TvPalette.ContentSecondary)
                        }
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = TvPalette.AccentFocus,
                    unfocusedBorderColor = Color.Transparent,
                    focusedContainerColor = TvPalette.SurfaceElevated,
                    unfocusedContainerColor = TvPalette.SurfacePrimary,
                    focusedTextColor = TvPalette.ContentPrimary,
                    unfocusedTextColor = TvPalette.ContentPrimary,
                    cursorColor = TvPalette.AccentFocus,
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.weight(1f),
            )
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(26.dp),
                    strokeWidth = 2.5.dp,
                    color = TvPalette.AccentFocus,
                )
            }
        }
        if (corrected != null) {
            Text("→ $corrected", color = TvPalette.AccentFocus, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        if (people.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                items(people.take(10), key = { "p:${it.id}" }) { person ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(88.dp)) {
                        AsyncImage(
                            model = person.profileUrl,
                            contentDescription = person.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(68.dp).clip(CircleShape).background(TvPalette.SurfaceElevated),
                        )
                        Text(
                            person.name,
                            color = TvPalette.ContentSecondary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (items.isNotEmpty()) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(156.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = 48.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(items, key = TvMedia::key) { media ->
                    TvPosterCard(media = media, onClick = { onOpenDetail(media) })
                }
            }
        } else if (query.trim().length >= 2 && !loading) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("No results", color = TvPalette.ContentTertiary, fontSize = 18.sp)
            }
        }
    }
}
