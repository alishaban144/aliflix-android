package com.aliflix.app.livetv

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.app.ui.common.AliflixChip
import com.aliflix.app.ui.common.AliflixCorners
import com.aliflix.app.ui.common.AliflixInsets
import com.aliflix.app.ui.common.AliflixSurface
import com.aliflix.app.ui.common.AliflixSurfaceDefaults
import com.aliflix.app.ui.common.AliflixSurfaceLevel
import com.aliflix.app.ui.theme.*
import com.aliflix.tvlink.livetv.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class PhoneLiveTvMode {
    GLOBE,
    COUNTRY_CHANNELS,
    FAVORITES,
}

@Composable
internal fun MobileLiveTvScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()

    val repository = remember(context) { FamelackRepository(context.applicationContext) }
    val favStore = remember(context) { LiveTvFavoritesStore.get(context.applicationContext) }
    val favorites by favStore.favorites.collectAsState()
    val favoriteIds = remember(favorites) { favorites.mapTo(HashSet()) { it.channel.id } }

    var atlas by remember { mutableStateOf(GlobeAtlas(emptyMap(), emptyList(), emptyMap())) }
    var countries by remember { mutableStateOf<List<LiveTvCountry>>(emptyList()) }
    var loadingCountries by remember { mutableStateOf(true) }
    var countriesError by remember { mutableStateOf(false) }

    var mode by remember { mutableStateOf(PhoneLiveTvMode.GLOBE) }
    var countryQuery by remember { mutableStateOf("") }
    var channelQuery by remember { mutableStateOf("") }
    var selectedRegion by remember { mutableStateOf(LiveTvRegion.ALL) }
    var selectedCountry by remember { mutableStateOf<LiveTvCountry?>(null) }

    var targetLat by remember { mutableDoubleStateOf(26.0) }
    var targetLon by remember { mutableDoubleStateOf(14.0) }
    var focusVersion by remember { mutableIntStateOf(0) }

    var channels by remember { mutableStateOf<List<LiveTvChannel>>(emptyList()) }
    var loadingChannels by remember { mutableStateOf(false) }

    var activeChannel by remember { mutableStateOf<LiveTvChannel?>(null) }
    var activeChannelCountryName by remember { mutableStateOf("") }
    var activeChannelList by remember { mutableStateOf<List<LiveTvChannel>>(emptyList()) }

    fun loadAll(force: Boolean = false) {
        scope.launch {
            loadingCountries = true
            countriesError = false
            val loadedAtlas = withContext(Dispatchers.IO) { GlobeAtlas.load(context.applicationContext) }
            atlas = loadedAtlas
            val loaded = repository.loadCountries(forceRefresh = force)
            countries = loaded
            countriesError = loaded.isEmpty()
            loadingCountries = false
        }
    }

    LaunchedEffect(Unit) { loadAll() }

    fun flyTo(lat: Double, lon: Double) {
        targetLat = lat
        targetLon = lon
        focusVersion++
    }

    fun openCountry(country: LiveTvCountry) {
        selectedCountry = country
        channelQuery = ""
        flyTo(country.lat, country.lon)
        mode = PhoneLiveTvMode.COUNTRY_CHANNELS
        scope.launch {
            loadingChannels = true
            channels = repository.loadCountryChannels(country.code)
            loadingChannels = false
        }
    }

    fun playChannel(channel: LiveTvChannel, countryName: String, queue: List<LiveTvChannel>) {
        activeChannel = channel
        activeChannelCountryName = countryName
        activeChannelList = queue
    }

    fun toggleFav(channel: LiveTvChannel, countryName: String) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        favStore.toggle(channel, countryName)
    }

    val filteredCountries = remember(countries, selectedRegion, countryQuery) {
        val q = countryQuery.trim().lowercase()
        countries.filter { c ->
            (selectedRegion == LiveTvRegion.ALL || c.region == selectedRegion) &&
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

    // Automatically rotate globe to top matching country while typing in Search by country
    LaunchedEffect(countryQuery, filteredCountries) {
        if (countryQuery.trim().length >= 2) {
            filteredCountries.firstOrNull()?.let { top ->
                if (selectedCountry?.code != top.code) {
                    selectedCountry = top
                    flyTo(top.lat, top.lon)
                }
            }
        }
    }

    val filteredChannels = remember(channels, channelQuery) {
        val q = channelQuery.trim().lowercase()
        if (q.isEmpty()) channels else channels.filter { it.name.lowercase().contains(q) }
    }

    // Fullscreen / portrait Live TV player layer
    activeChannel?.let { playing ->
        MobileLiveTvPlayer(
            channel = playing,
            countryName = activeChannelCountryName,
            channels = activeChannelList,
            favoriteIds = favoriteIds,
            onToggleFavorite = ::toggleFav,
            onSelectChannel = { next ->
                val nextCountryName = if (mode == PhoneLiveTvMode.FAVORITES) {
                    favorites.firstOrNull { it.channel.id == next.id }?.countryName ?: activeChannelCountryName
                } else activeChannelCountryName
                activeChannel = next
                activeChannelCountryName = nextCountryName
            },
            onBack = { activeChannel = null },
        )
        return
    }

    BackHandler(enabled = mode != PhoneLiveTvMode.GLOBE) {
        mode = PhoneLiveTvMode.GLOBE
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(AliflixBackgroundBase)
            .windowInsetsPadding(AliflixInsets.Safe)
            .testTag("live-tv-screen"),
    ) {
        // Unified clean top header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(
                onClick = {
                    if (mode != PhoneLiveTvMode.GLOBE) mode = PhoneLiveTvMode.GLOBE else onBack()
                },
            ) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = AliflixContentPrimary)
            }
            Text(
                text = when (mode) {
                    PhoneLiveTvMode.GLOBE -> "TV"
                    PhoneLiveTvMode.COUNTRY_CHANNELS -> selectedCountry?.let { "${it.flagEmoji} ${it.name}" } ?: "TV"
                    PhoneLiveTvMode.FAVORITES -> "Favorites"
                },
                color = AliflixContentPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (mode == PhoneLiveTvMode.GLOBE && countries.isNotEmpty()) {
                IconButton(
                    onClick = {
                        scope.launch {
                            val pick = repository.pickRandomChannel(countries) ?: return@launch
                            playChannel(pick.second, pick.first.name, listOf(pick.second))
                        }
                    },
                ) {
                    Icon(Icons.Rounded.Shuffle, "Shuffle", tint = AliflixAccentSecondary)
                }
            }
            if (mode != PhoneLiveTvMode.FAVORITES) {
                FilledTonalButton(
                    onClick = { mode = PhoneLiveTvMode.FAVORITES },
                    shape = RoundedCornerShape(999.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = if (favorites.isNotEmpty()) Color(0xFFFF5C8A).copy(alpha = 0.16f) else Color.White.copy(alpha = 0.08f),
                        contentColor = if (favorites.isNotEmpty()) Color(0xFFFF5C8A) else AliflixContentPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.height(38.dp).testTag("live-tv-favorites-button"),
                ) {
                    Icon(
                        if (favorites.isNotEmpty()) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                        null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        if (favorites.isNotEmpty()) "${favorites.size}" else "Favorites",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        AnimatedContent(
            targetState = mode,
            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
            label = "live-tv-mode",
            modifier = Modifier.weight(1f),
        ) { currentMode ->
            when (currentMode) {
                PhoneLiveTvMode.GLOBE -> {
                    Column(Modifier.fillMaxSize()) {
                        // Search by country bar
                        OutlinedTextField(
                            value = countryQuery,
                            onValueChange = { countryQuery = it },
                            placeholder = { Text("Search by country", color = AliflixContentTertiary) },
                            leadingIcon = { Icon(Icons.Rounded.Search, null, tint = AliflixAccentSecondary, modifier = Modifier.size(20.dp)) },
                            trailingIcon = {
                                if (countryQuery.isNotEmpty()) {
                                    IconButton(onClick = { countryQuery = "" }) {
                                        Icon(Icons.Rounded.Close, "Clear", tint = AliflixContentSecondary, modifier = Modifier.size(18.dp))
                                    }
                                }
                            },
                            singleLine = true,
                            shape = AliflixCorners.Card,
                            colors = AliflixSurfaceDefaults.textFieldColors(),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(
                                onSearch = {
                                    keyboard?.hide()
                                    filteredCountries.firstOrNull()?.let(::openCountry)
                                },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp)
                                .testTag("live-tv-country-search"),
                        )

                        // Interactive 3D Globe
                        MobileLiveTvGlobe(
                            atlas = atlas,
                            countries = countries,
                            selectedCountry = selectedCountry,
                            targetLat = targetLat,
                            targetLon = targetLon,
                            focusVersion = focusVersion,
                            onSelectCountry = { country ->
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                selectedCountry = country
                                flyTo(country.lat, country.lon)
                            },
                            onOpenCountry = ::openCountry,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(280.dp)
                                .padding(vertical = 4.dp),
                        )

                        // Region filter pills
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(LiveTvRegion.entries) { region ->
                                val active = selectedRegion == region
                                AliflixChip(
                                    selected = active,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .clickable {
                                            selectedRegion = region
                                            selectedCountry = null
                                            flyTo(region.centerLat, region.centerLon)
                                        },
                                ) {
                                    Text(
                                        region.label,
                                        color = if (active) AliflixAccentSecondary else AliflixContentSecondary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }

                        // Countries list
                        when {
                            loadingCountries && countries.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = AliflixAccentSecondary, strokeWidth = 2.5.dp)
                            }
                            countriesError && countries.isEmpty() -> Column(
                                Modifier.weight(1f).fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                            ) {
                                Text("Unavailable", color = AliflixContentSecondary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                Button(
                                    onClick = { loadAll(force = true) },
                                    colors = ButtonDefaults.buttonColors(containerColor = AliflixAccentPrimary),
                                ) { Text("Retry", fontWeight = FontWeight.Bold) }
                            }
                            filteredCountries.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Text("No countries", color = AliflixContentTertiary, fontSize = 15.sp)
                            }
                            else -> LazyColumn(
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                items(filteredCountries, key = { it.code }) { country ->
                                    val isSel = selectedCountry?.code == country.code
                                    AliflixSurface(
                                        onClick = { openCountry(country) },
                                        level = if (isSel) AliflixSurfaceLevel.Selected else AliflixSurfaceLevel.Content,
                                        shape = AliflixCorners.Card,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            Text(country.flagEmoji, fontSize = 22.sp)
                                            Text(
                                                country.name,
                                                color = AliflixContentPrimary,
                                                fontSize = 15.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Box(
                                                Modifier
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .background(Color.White.copy(alpha = 0.08f))
                                                    .padding(horizontal = 9.dp, vertical = 3.dp),
                                            ) {
                                                Text(
                                                    "${country.channelCount}",
                                                    color = AliflixAccentSecondary,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold,
                                                )
                                            }
                                            Icon(Icons.Rounded.ChevronRight, null, tint = AliflixContentTertiary, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                PhoneLiveTvMode.COUNTRY_CHANNELS -> {
                    val country = selectedCountry
                    Column(Modifier.fillMaxSize()) {
                        OutlinedTextField(
                            value = channelQuery,
                            onValueChange = { channelQuery = it },
                            placeholder = { Text("Search channels", color = AliflixContentTertiary) },
                            leadingIcon = { Icon(Icons.Rounded.Search, null, tint = AliflixAccentSecondary, modifier = Modifier.size(20.dp)) },
                            trailingIcon = {
                                if (channelQuery.isNotEmpty()) {
                                    IconButton(onClick = { channelQuery = "" }) {
                                        Icon(Icons.Rounded.Close, "Clear", tint = AliflixContentSecondary, modifier = Modifier.size(18.dp))
                                    }
                                }
                            },
                            singleLine = true,
                            shape = AliflixCorners.Card,
                            colors = AliflixSurfaceDefaults.textFieldColors(),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        )

                        when {
                            loadingChannels -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = AliflixAccentSecondary, strokeWidth = 2.5.dp)
                            }
                            filteredChannels.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Text("No channels", color = AliflixContentTertiary, fontSize = 15.sp)
                            }
                            else -> LazyColumn(
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                items(filteredChannels, key = { it.id }) { ch ->
                                    val isFav = ch.id in favoriteIds
                                    LiveTvChannelRow(
                                        channel = ch,
                                        subtitle = ch.languageBadge,
                                        isFavorite = isFav,
                                        onPlay = { playChannel(ch, country?.name ?: ch.countryCode.uppercase(), filteredChannels) },
                                        onToggleFavorite = { toggleFav(ch, country?.name ?: ch.countryCode.uppercase()) },
                                    )
                                }
                            }
                        }
                    }
                }

                PhoneLiveTvMode.FAVORITES -> {
                    if (favorites.isEmpty()) {
                        Column(
                            Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                        ) {
                            Icon(Icons.Rounded.FavoriteBorder, null, tint = AliflixContentTertiary, modifier = Modifier.size(44.dp))
                            Text("No favorites", color = AliflixContentSecondary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        val favChannels = remember(favorites) { favorites.map { it.channel } }
                        LazyColumn(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(favorites, key = { it.channel.id }) { fav ->
                                LiveTvChannelRow(
                                    channel = fav.channel,
                                    subtitle = "${fav.channel.flagEmoji} ${fav.countryName}",
                                    isFavorite = true,
                                    onPlay = { playChannel(fav.channel, fav.countryName, favChannels) },
                                    onToggleFavorite = { toggleFav(fav.channel, fav.countryName) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveTvChannelRow(
    channel: LiveTvChannel,
    subtitle: String,
    isFavorite: Boolean,
    onPlay: () -> Unit,
    onToggleFavorite: () -> Unit,
) {
    AliflixSurface(
        onClick = onPlay,
        level = AliflixSurfaceLevel.Content,
        shape = AliflixCorners.Card,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(start = 14.dp, end = 6.dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(38.dp).clip(CircleShape).background(AliflixAccentPrimary.copy(alpha = 0.20f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.PlayArrow, null, tint = AliflixAccentSecondary, modifier = Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    channel.name,
                    color = AliflixContentPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (channel.hasDirectStream) AliflixSuccess.copy(alpha = 0.16f) else Color(0xFFFF5252).copy(alpha = 0.16f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(
                            if (channel.hasDirectStream) "LIVE" else "YT",
                            color = if (channel.hasDirectStream) AliflixSuccess else Color(0xFFFF6E6E),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 0.6.sp,
                        )
                    }
                    if (subtitle.isNotBlank()) {
                        Text(subtitle, color = AliflixContentSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            IconButton(
                onClick = onToggleFavorite,
                modifier = Modifier.size(44.dp),
            ) {
                Icon(
                    if (isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    if (isFavorite) "Remove favorite" else "Save favorite",
                    tint = if (isFavorite) Color(0xFFFF5C8A) else AliflixContentTertiary,
                    modifier = Modifier.size(21.dp),
                )
            }
        }
    }
}
