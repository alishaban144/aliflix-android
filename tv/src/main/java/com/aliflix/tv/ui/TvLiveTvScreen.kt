@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.aliflix.tv.ui

import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.tvlink.livetv.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TvLiveTvPanel {
    COUNTRIES,
    CHANNELS,
    FAVORITES,
}

class TvLiveTvState {
    var panel by mutableStateOf(TvLiveTvPanel.COUNTRIES)
    var countryQuery by mutableStateOf("")
    var selectedRegion by mutableStateOf(LiveTvRegion.ALL)
    var selectedCountry by mutableStateOf<LiveTvCountry?>(null)
    var countries by mutableStateOf<List<LiveTvCountry>>(emptyList())
    var channels by mutableStateOf<List<LiveTvChannel>>(emptyList())
}

@Composable
internal fun TvLiveTvScreen(
    state: TvLiveTvState,
    repository: FamelackRepository,
    favorites: List<LiveTvFavorite>,
    navFocusRequester: FocusRequester,
    contentFocusRequester: FocusRequester,
    onToggleFavorite: (LiveTvChannel, String) -> Unit,
    onPlayChannel: (LiveTvChannel, String, List<LiveTvChannel>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val favoriteIds = remember(favorites) { favorites.mapTo(HashSet()) { it.channel.id } }

    var atlas by remember { mutableStateOf(GlobeAtlas(emptyMap(), emptyList(), emptyMap())) }
    var loadingCountries by remember { mutableStateOf(state.countries.isEmpty()) }
    var countriesError by remember { mutableStateOf(false) }
    var loadingChannels by remember { mutableStateOf(false) }
    var searchKeyboardOpen by remember { mutableStateOf(false) }

    var targetLat by remember { mutableDoubleStateOf(state.selectedCountry?.lat ?: 28.0) }
    var targetLon by remember { mutableDoubleStateOf(state.selectedCountry?.lon ?: 12.0) }
    var focusVersion by remember { mutableIntStateOf(0) }

    val panelFirstFocus = remember { FocusRequester() }
    val searchBarFocus = remember { FocusRequester() }
    val keyA = remember { FocusRequester() }

    fun flyTo(lat: Double, lon: Double) {
        targetLat = lat
        targetLon = lon
        focusVersion++
    }

    fun loadCountries(force: Boolean = false) {
        scope.launch {
            loadingCountries = true
            countriesError = false
            atlas = withContext(Dispatchers.IO) { GlobeAtlas.load(context.applicationContext) }
            val loaded = repository.loadCountries(forceRefresh = force)
            state.countries = loaded
            if (state.selectedCountry == null && loaded.isNotEmpty()) {
                val start = loaded.firstOrNull { it.code == "DE" } ?: loaded.first()
                state.selectedCountry = start
                flyTo(start.lat, start.lon)
            }
            countriesError = loaded.isEmpty()
            loadingCountries = false
        }
    }

    LaunchedEffect(Unit) {
        atlas = withContext(Dispatchers.IO) { GlobeAtlas.load(context.applicationContext) }
        if (state.countries.isEmpty()) loadCountries()
        else loadingCountries = false
    }

    fun openCountry(country: LiveTvCountry) {
        state.selectedCountry = country
        flyTo(country.lat, country.lon)
        state.panel = TvLiveTvPanel.CHANNELS
        scope.launch {
            loadingChannels = true
            state.channels = repository.loadCountryChannels(country.code)
            loadingChannels = false
            kotlinx.coroutines.delay(40)
            runCatching { panelFirstFocus.requestFocus() }
        }
    }

    val filteredCountries = remember(state.countries, state.selectedRegion, state.countryQuery) {
        val q = state.countryQuery.trim().lowercase()
        state.countries.filter { c ->
            (state.selectedRegion == LiveTvRegion.ALL || c.region == state.selectedRegion) &&
                (q.isEmpty() || c.name.lowercase().contains(q) || c.code.lowercase() == q)
        }.let { list ->
            if (q.isEmpty()) list else list.sortedWith(
                compareBy<LiveTvCountry> { c ->
                    val n = c.name.lowercase()
                    when {
                        c.code.lowercase() == q || n == q -> 0
                        n.startsWith(q) -> 1
                        n.contains(" $q") -> 2
                        else -> 3
                    }
                }.thenBy { it.name.lowercase() },
            )
        }
    }

    LaunchedEffect(state.countryQuery, filteredCountries) {
        if (state.countryQuery.trim().length >= 2) {
            filteredCountries.firstOrNull()?.let { match ->
                if (state.selectedCountry?.code != match.code) {
                    state.selectedCountry = match
                    flyTo(match.lat, match.lon)
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(40)
        runCatching { contentFocusRequester.requestFocus() }
    }

    BackHandler(enabled = searchKeyboardOpen || state.panel != TvLiveTvPanel.COUNTRIES) {
        when {
            searchKeyboardOpen -> searchKeyboardOpen = false
            state.panel != TvLiveTvPanel.COUNTRIES -> {
                state.panel = TvLiveTvPanel.COUNTRIES
                scope.launch {
                    kotlinx.coroutines.delay(30)
                    runCatching { contentFocusRequester.requestFocus() }
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(TvPalette.Background)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = TvPalette.SafeMargin, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Top Controls Bar: Search by country + Favorites + Shuffle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .focusGroup()
                    .focusProperties { up = navFocusRequester },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TvCardSurface(
                    onClick = { searchKeyboardOpen = true },
                    containerColor = TvPalette.SurfaceSecondary,
                    shape = RoundedCornerShape(12.dp),
                    focusedScale = 1.02f,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .focusRequester(contentFocusRequester)
                        .focusRequester(searchBarFocus),
                ) {
                    Row(
                        Modifier.fillMaxSize().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(Icons.Rounded.Search, null, tint = TvPalette.AccentFocus, modifier = Modifier.size(20.dp))
                        Text(
                            text = state.countryQuery.ifBlank { "Search by country" },
                            color = if (state.countryQuery.isBlank()) TvPalette.ContentTertiary else TvPalette.ContentPrimary,
                            fontSize = 15.sp,
                            fontWeight = if (state.countryQuery.isBlank()) FontWeight.Medium else FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (state.countryQuery.isNotBlank()) {
                            Text(
                                "${filteredCountries.size}",
                                color = TvPalette.AccentFocus,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Black,
                            )
                        }
                    }
                }
                if (state.countryQuery.isNotBlank()) {
                    TvActionButton(
                        label = "Clear",
                        icon = Icons.Rounded.Close,
                        onClick = { state.countryQuery = "" },
                    )
                }
                TvActionButton(
                    label = if (favorites.isNotEmpty()) "Favorites · ${favorites.size}" else "Favorites",
                    icon = if (favorites.isNotEmpty()) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    selected = state.panel == TvLiveTvPanel.FAVORITES,
                    onClick = {
                        state.panel = if (state.panel == TvLiveTvPanel.FAVORITES) {
                            TvLiveTvPanel.COUNTRIES
                        } else {
                            TvLiveTvPanel.FAVORITES
                        }
                    },
                )
                TvActionButton(
                    label = "Shuffle",
                    icon = Icons.Rounded.Shuffle,
                    onClick = {
                        scope.launch {
                            val pick = repository.pickRandomChannel(state.countries) ?: return@launch
                            onPlayChannel(pick.second, pick.first.name, listOf(pick.second))
                        }
                    },
                )
            }

            // Main Split: 3D D-Pad Globe (left) + Context Panel (right)
            Row(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                // LEFT: Revamped 3D Globe + Region Filter Strip
                Column(
                    modifier = Modifier.weight(0.52f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TvLiveTvGlobe(
                        atlas = atlas,
                        countries = state.countries,
                        focusedCountry = state.selectedCountry,
                        targetLat = targetLat,
                        targetLon = targetLon,
                        focusVersion = focusVersion,
                        onStepCountry = { next ->
                            state.selectedCountry = next
                            flyTo(next.lat, next.lon)
                        },
                        onOpenCountry = ::openCountry,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.fillMaxWidth().focusGroup(),
                    ) {
                        items(LiveTvRegion.entries) { region ->
                            TvUnderlineTab(
                                label = region.label,
                                selected = state.selectedRegion == region,
                                horizontalPadding = 9.dp,
                                fontSizeSp = 13f,
                                onClick = {
                                    state.selectedRegion = region
                                    if (state.panel == TvLiveTvPanel.CHANNELS) state.panel = TvLiveTvPanel.COUNTRIES
                                    flyTo(region.centerLat, region.centerLon)
                                },
                            )
                        }
                    }
                }

                // RIGHT: Countries / Country Channels / Dedicated Favorites Page
                Column(
                    modifier = Modifier.weight(0.48f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    when (state.panel) {
                        TvLiveTvPanel.COUNTRIES -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    if (state.selectedRegion == LiveTvRegion.ALL) "Countries" else state.selectedRegion.label,
                                    color = TvPalette.ContentPrimary,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    "${filteredCountries.size}",
                                    color = TvPalette.AccentFocus,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Black,
                                )
                            }
                            when {
                                loadingCountries && state.countries.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(color = TvPalette.AccentFocus)
                                }
                                countriesError && state.countries.isEmpty() -> Column(
                                    Modifier.weight(1f).fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                                ) {
                                    Text("Unavailable", color = TvPalette.ContentSecondary, fontSize = 18.sp)
                                    TvActionButton("Retry", icon = Icons.Rounded.Refresh, primary = true, onClick = { loadCountries(true) })
                                }
                                filteredCountries.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    Text("No countries", color = TvPalette.ContentTertiary, fontSize = 16.sp)
                                }
                                else -> LazyColumn(
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    contentPadding = PaddingValues(bottom = 24.dp),
                                    modifier = Modifier.weight(1f).focusGroup(),
                                ) {
                                    itemsIndexed(filteredCountries, key = { _, c -> c.code }) { idx, country ->
                                        val isSel = state.selectedCountry?.code == country.code
                                        TvCardSurface(
                                            onClick = { openCountry(country) },
                                            onFocused = {
                                                state.selectedCountry = country
                                                flyTo(country.lat, country.lon)
                                            },
                                            containerColor = if (isSel) TvPalette.AccentContainer else TvPalette.SurfaceSecondary,
                                            shape = RoundedCornerShape(12.dp),
                                            focusedScale = 1.02f,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .then(if (idx == 0) Modifier.focusRequester(panelFirstFocus) else Modifier),
                                        ) {
                                            Row(
                                                Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            ) {
                                                Text(country.flagEmoji, fontSize = 20.sp)
                                                Text(
                                                    country.name,
                                                    color = TvPalette.ContentPrimary,
                                                    fontSize = 15.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                Text(
                                                    "${country.channelCount}",
                                                    color = TvPalette.AccentFocus,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Black,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        TvLiveTvPanel.CHANNELS -> {
                            val country = state.selectedCountry
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                TvActionButton(
                                    label = "Back",
                                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                                    onClick = { state.panel = TvLiveTvPanel.COUNTRIES },
                                )
                                Text(country?.flagEmoji.orEmpty(), fontSize = 20.sp)
                                Text(
                                    country?.name ?: "Channels",
                                    color = TvPalette.ContentPrimary,
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    "${state.channels.size}",
                                    color = TvPalette.AccentFocus,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Black,
                                )
                            }
                            when {
                                loadingChannels -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(color = TvPalette.AccentFocus)
                                }
                                state.channels.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    Text("No channels", color = TvPalette.ContentTertiary, fontSize = 16.sp)
                                }
                                else -> LazyColumn(
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    contentPadding = PaddingValues(bottom = 24.dp),
                                    modifier = Modifier.weight(1f).focusGroup(),
                                ) {
                                    itemsIndexed(state.channels, key = { _, ch -> ch.id }) { idx, ch ->
                                        val isFav = ch.id in favoriteIds
                                        TvLiveTvChannelRow(
                                            channel = ch,
                                            subtitle = ch.languageBadge,
                                            isFavorite = isFav,
                                            onPlay = { onPlayChannel(ch, country?.name ?: ch.countryCode.uppercase(), state.channels) },
                                            onToggleFavorite = { onToggleFavorite(ch, country?.name ?: ch.countryCode.uppercase()) },
                                            modifier = if (idx == 0) Modifier.focusRequester(panelFirstFocus) else Modifier,
                                        )
                                    }
                                }
                            }
                        }

                        TvLiveTvPanel.FAVORITES -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                TvActionButton(
                                    label = "Back",
                                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                                    onClick = { state.panel = TvLiveTvPanel.COUNTRIES },
                                )
                                Icon(Icons.Rounded.Favorite, null, tint = Color(0xFFFF5C8A), modifier = Modifier.size(20.dp))
                                Text(
                                    "Favorites",
                                    color = TvPalette.ContentPrimary,
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    "${favorites.size}",
                                    color = TvPalette.AccentFocus,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Black,
                                )
                            }
                            if (favorites.isEmpty()) {
                                Column(
                                    Modifier.weight(1f).fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                                ) {
                                    Icon(Icons.Rounded.FavoriteBorder, null, tint = TvPalette.ContentTertiary, modifier = Modifier.size(40.dp))
                                    Text("No favorites", color = TvPalette.ContentSecondary, fontSize = 17.sp)
                                }
                            } else {
                                val favQueue = remember(favorites) { favorites.map { it.channel } }
                                LazyColumn(
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    contentPadding = PaddingValues(bottom = 24.dp),
                                    modifier = Modifier.weight(1f).focusGroup(),
                                ) {
                                    itemsIndexed(favorites, key = { _, f -> f.channel.id }) { idx, fav ->
                                        TvLiveTvChannelRow(
                                            channel = fav.channel,
                                            subtitle = "${fav.channel.flagEmoji} ${fav.countryName}",
                                            isFavorite = true,
                                            onPlay = { onPlayChannel(fav.channel, fav.countryName, favQueue) },
                                            onToggleFavorite = { onToggleFavorite(fav.channel, fav.countryName) },
                                            modifier = if (idx == 0) Modifier.focusRequester(panelFirstFocus) else Modifier,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Fast inline D-pad country search keyboard overlay
        if (searchKeyboardOpen) {
            LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(40)
                runCatching { keyA.requestFocus() }
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.72f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .width(660.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(TvPalette.SurfaceElevated)
                        .padding(28.dp)
                        .focusGroup(),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Rounded.Search, null, tint = TvPalette.AccentFocus)
                        Text(
                            state.countryQuery.ifBlank { "Search by country" },
                            color = if (state.countryQuery.isBlank()) TvPalette.ContentTertiary else TvPalette.ContentPrimary,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                        TvActionButton("Done", primary = true, onClick = {
                            searchKeyboardOpen = false
                            if (filteredCountries.size == 1) openCountry(filteredCountries.first())
                            else scope.launch {
                                kotlinx.coroutines.delay(30)
                                runCatching { panelFirstFocus.requestFocus() }
                            }
                        })
                    }
                    val rows = listOf("ABCDEFG", "HIJKLMN", "OPQRSTU", "VWXYZ")
                    rows.forEachIndexed { rIdx, rowChars ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            rowChars.forEachIndexed { cIdx, ch ->
                                TvActionButton(
                                    label = ch.toString(),
                                    onClick = { state.countryQuery += ch.lowercaseChar() },
                                    modifier = Modifier
                                        .weight(1f)
                                        .then(if (rIdx == 0 && cIdx == 0) Modifier.focusRequester(keyA) else Modifier),
                                )
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        TvActionButton("Space", onClick = { state.countryQuery += " " }, modifier = Modifier.weight(1f))
                        TvActionButton("Delete", onClick = { if (state.countryQuery.isNotEmpty()) state.countryQuery = state.countryQuery.dropLast(1) }, modifier = Modifier.weight(1f))
                        TvActionButton("Clear", onClick = { state.countryQuery = "" }, modifier = Modifier.weight(1f))
                        TvActionButton("Close", onClick = { searchKeyboardOpen = false }, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun TvLiveTvChannelRow(
    channel: LiveTvChannel,
    subtitle: String,
    isFavorite: Boolean,
    onPlay: () -> Unit,
    onToggleFavorite: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TvCardSurface(
            onClick = onPlay,
            containerColor = TvPalette.SurfaceSecondary,
            shape = RoundedCornerShape(12.dp),
            focusedScale = 1.02f,
            modifier = Modifier
                .weight(1f)
                .onPreviewKeyEvent { ev ->
                    if (ev.type == KeyEventType.KeyDown && ev.nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_MENU) {
                        onToggleFavorite()
                        true
                    } else false
                },
        ) {
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier.size(32.dp).clip(CircleShape).background(TvPalette.AccentContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, tint = TvPalette.AccentFocus, modifier = Modifier.size(18.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        channel.name,
                        color = TvPalette.ContentPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (channel.hasDirectStream) TvPalette.Success.copy(alpha = 0.18f) else Color(0xFFFF5252).copy(alpha = 0.20f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        ) {
                            Text(
                                if (channel.hasDirectStream) "LIVE" else "YT",
                                color = if (channel.hasDirectStream) TvPalette.Success else Color(0xFFFF7A7A),
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Black,
                            )
                        }
                        if (subtitle.isNotBlank()) {
                            Text(subtitle, color = TvPalette.ContentSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        TvCardSurface(
            onClick = onToggleFavorite,
            containerColor = if (isFavorite) Color(0xFFFF5C8A).copy(alpha = 0.20f) else TvPalette.SurfaceSecondary,
            shape = RoundedCornerShape(12.dp),
            focusedScale = 1.06f,
            modifier = Modifier.size(54.dp),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(
                    if (isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    if (isFavorite) "Remove favorite" else "Favorite",
                    tint = if (isFavorite) Color(0xFFFF5C8A) else TvPalette.ContentSecondary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}
