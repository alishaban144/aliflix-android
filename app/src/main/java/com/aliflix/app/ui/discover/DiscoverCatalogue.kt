package com.aliflix.app.ui.discover

import com.aliflix.app.ui.common.AliflixChip
import com.aliflix.app.ui.common.AliflixCorners
import com.aliflix.app.ui.common.AliflixMediaCard
import com.aliflix.app.ui.common.AliflixSpacing

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.MediaCreator
import com.aliflix.app.model.HomeContent
import com.aliflix.app.recommendation.RecommendationAiClient
import com.aliflix.app.recommendation.V3CatalogMedia
import com.aliflix.app.ui.common.MobileTopSafeArea
import com.aliflix.app.ui.common.aliflixScreenBackground
import com.aliflix.app.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

internal val discoveryCategories = linkedMapOf(
    "trending" to "Trending", "new" to "New", "top-rated" to "Top Rated",
    "mind-bending" to "Mind-bending", "feel-good" to "Feel-good",
    "dark" to "Dark", "fast-paced" to "Fast-paced",
)

internal class CatalogueSession {
    var correctedTitle by mutableStateOf<String?>(null)
    var items by mutableStateOf<List<Media>>(emptyList())
    var people by mutableStateOf<List<MediaCreator>>(emptyList())
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var hasMore by mutableStateOf(true)
    var sections by mutableStateOf<List<Pair<String, String>>>(emptyList())
    var nextPage = 1
    var updatedAt = 0L
    var pendingRecovery = false
    var retryDelayMs = 0L
}

/** ViewModel-owned results survive tab/destination changes; bounded cache and one request per session. */
internal class DiscoverCatalogueStore(
    private val client: RecommendationAiClient,
    private val titleSearch: com.aliflix.app.data.TypoTolerantTitleSearch? = null,
    private val homeContent: () -> HomeContent? = { null },
    private val pageRequest: suspend (String?, String, String, Int, Set<Int>) -> org.json.JSONObject = client::cataloguePage,
) {
    val appliedFilterState=mutableStateOf<com.aliflix.app.recommendation.CatalogDiscoverySpec?>(null)
    val filters=DiscoverFilterStore(client)
    suspend fun categories() = client.categories()
    private val requests = Semaphore(3)
    private val sessions = linkedMapOf<String, CatalogueSession>()
    fun session(category: String?, query: String, filter: String): CatalogueSession {
        val key = "$category:${query.trim()}:$filter"
        return sessions.getOrPut(key) {
            if (sessions.size >= 40) sessions.remove(sessions.keys.first())
            CatalogueSession()
        }
    }
    suspend fun load(
        category: String?,
        query: String,
        filter: String,
        more: Boolean = false,
        force: Boolean = false,
        excludedTmdbIds: Set<Int> = emptySet(),
    ) {
        val session = session(category, query, filter)
        if (session.loading || (more && !session.hasMore)) return
        val freshness = if (session.items.isEmpty() && session.people.isEmpty()) 15_000L else 900_000L
        if (!more && !force && !session.pendingRecovery && System.currentTimeMillis() - session.updatedAt in 0 until freshness) return
        session.loading = true
        session.error = null
        try {
            val json = requests.withPermit {
                pageRequest(category, query, filter, if (more) session.nextPage else 1, excludedTmdbIds)
            }
            val definitions = json.optJSONArray("sections")
            session.sections = (0 until (definitions?.length() ?: 0)).map { definitions!!.getJSONObject(it).let { it.getString("id") to it.getString("name") } }
            val results = json.getJSONArray("results")
            val page = json.getInt("page")
            val items = (0 until results.length()).mapNotNull { index ->
                val item = runCatching { V3CatalogMedia.fromJson(results.getJSONObject(index)) }.getOrNull()
                    ?.takeIf { it.tmdbId > 0 && it.title.isNotBlank() && it.mediaType in setOf("movie", "tv") }
                    ?: return@mapNotNull null
                Media(
                    id = item.tmdbId, type = MediaType.from(item.mediaType), title = item.title,
                    overview = item.overview.orEmpty(), posterPath = item.posterPath,
                    backdropPath = item.backdropPath, year = item.releaseDate?.take(4).orEmpty(),
                    rating = item.tmdbRating ?: 0.0, tmdbVoteCount = item.tmdbVoteCount,
                    genres = item.genres, originalLanguage = item.originalLanguage.orEmpty(), originCountries = item.originCountries,
                )
            }
            val rawPeople = json.optJSONArray("people")
            val people = (0 until (rawPeople?.length() ?: 0)).mapNotNull { index ->
                rawPeople!!.optJSONObject(index)?.takeIf { it.optInt("tmdbId") > 0 && it.optString("name").isNotBlank() }?.let {
                    MediaCreator(
                        it.getInt("tmdbId"), it.getString("name"),
                        it.optString("profilePath").takeIf { value -> value.startsWith("/") },
                    )
                }
            }
            check(results.length() == 0 || items.isNotEmpty())
            val recovered = if (category == null && (items.isNotEmpty() || people.isEmpty()) &&
                filter != "People" && !more && titleSearch != null) titleSearch.search(query, items,
                    cacheScope = if (filter in setOf("Movies", "Series")) filter else "") else null
            val visible = recovered?.items?.filter { item ->
                item.id !in excludedTmdbIds && when (filter) {
                    "Movies" -> item.type == MediaType.MOVIE
                    "Series" -> item.type == MediaType.TV
                    else -> true
                }
            } ?: items.filter { filter != "People" && it.id !in excludedTmdbIds }
            session.items = if (more)
                (session.items + visible).distinctBy(Media::key) else visible
            if (!more) session.correctedTitle = recovered?.correctedTitle?.takeIf { visible.isNotEmpty() }
            session.people = if (more)
                (session.people + people).distinctBy(MediaCreator::tmdbId) else people
            session.nextPage = page + 1
            session.hasMore = json.optBoolean("hasMore") && session.correctedTitle == null
            session.updatedAt = System.currentTimeMillis()
            session.pendingRecovery = false
            session.retryDelayMs = 0
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val reason = failure as? com.aliflix.app.recommendation.RecommendationAiClientException
            session.pendingRecovery = !more && (reason?.retryable != false ||
                reason.code in setOf("TMDB_AUTH_FAILED", "TMDB_UNAVAILABLE", "TMDB_RATE_LIMITED", "NETWORK_ERROR", "WORKER_ERROR"))
            session.retryDelayMs = when (reason?.code) {
                "RATE_LIMITED" -> 15_000L
                "TMDB_RATE_LIMITED" -> 5_000L
                else -> if (session.retryDelayMs <= 0L) 1_500L else (session.retryDelayMs * 2).coerceIn(1_500L, 30_000L)
            }
            if (session.items.isEmpty() && session.people.isEmpty() && !more) {
                val rails = homeContent()?.rails.orEmpty()
                val source = when (category) {
                    null -> rails.flatMap { it.items }.filter { it.title.contains(query.trim(), ignoreCase = true) }
                    "trending" -> rails.firstOrNull()?.items.orEmpty()
                    else -> emptyList()
                }
                session.items = source.asSequence()
                    .filter { it.id !in excludedTmdbIds }
                    .filter { item ->
                        when (filter) {
                            "Movies" -> item.type == MediaType.MOVIE
                            "Series" -> item.type == MediaType.TV
                            "People" -> false
                            else -> true
                        }
                    }.distinctBy(Media::key).toList()
                if (session.items.isNotEmpty()) session.hasMore = false
                if (category == null && filter != "People" && titleSearch != null) {
                    val recovered = try {
                        withTimeoutOrNull(3_500) {
                            titleSearch.search(query, cacheScope = if (filter in setOf("Movies","Series")) filter else "")
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                    val matches = recovered?.items.orEmpty().filter { it.id !in excludedTmdbIds }
                    if (matches.isNotEmpty()) {
                        session.items = matches
                        session.correctedTitle = recovered?.correctedTitle
                        session.hasMore = false
                    }
                }
            }
            if (session.items.isEmpty() && session.people.isEmpty()) session.error = "Catalogue unavailable"
        } finally {
            session.loading = false
        }
    }

    suspend fun loadVisibleSearch(category: String?, query: String, filter: String, force: Boolean = false) {
        val active = session(category, query, filter)
        load(category, query, filter, force = force)
        while (active.pendingRecovery) {
            delay(active.retryDelayMs)
            if (active.pendingRecovery && active === session(category, query, filter)) load(category, query, filter)
            else break
        }
    }
}

@Composable
internal fun DiscoverCatalogueContent(
    store: DiscoverCatalogueStore,
    query: String,
    filter: String,
    onOpen: (Media) -> Unit,
    onPerson: (MediaCreator) -> Unit,
    onCategory: (String) -> Unit,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit = {},
    showMoodPills: Boolean = true,
    submitNonce: Int = 0,
) {
    val category = if (query.isBlank()) "trending" else null
    val session = store.session(category, query, filter)
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var consumedSubmit by remember(store) { mutableIntStateOf(0) }
    LaunchedEffect(store, lifecycle, query, filter, submitNonce) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // A submit forces one refresh. Later keystrokes still need their
            // debounce and a lifecycle restart should reuse a healthy page.
            val submitted = submitNonce != consumedSubmit
            consumedSubmit = submitNonce
            if (query.isNotBlank() && !submitted) delay(280)
            store.loadVisibleSearch(category, query, filter, force = submitted)
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(112.dp),
        modifier = modifier,
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("header", span = { GridItemSpan(maxLineSpan) }) { header() }
        session.correctedTitle?.let { title ->
            item("correction", span = { GridItemSpan(maxLineSpan) }) {
                Text("Showing results for $title", style = MaterialTheme.typography.labelSmall,
                    color = AliflixContentTertiary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
        }
        if (query.isBlank()) {
            if (showMoodPills) item("mood-pills", span = { GridItemSpan(maxLineSpan) }) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().testTag("discover-mood-pills"),
                ) {
                    items(discoveryCategories.entries.toList(), key = { it.key }) { (slug, label) ->
                        AliflixChip(
                            selected = slug == "trending",
                            contentPadding = PaddingValues(horizontal = 13.dp, vertical = 9.dp),
                            modifier = Modifier.clickable { onCategory(slug) },
                        ) {
                            Text(
                                text = label,
                                color = if (slug == "trending") AliflixAccentSecondary else AliflixContentPrimary,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }
            item("explore", span = { GridItemSpan(maxLineSpan) }) {
                Row(
                    Modifier.fillMaxWidth().clickable { onCategory("trending") }.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Explore", style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
                    )
                    Icon(Icons.AutoMirrored.Rounded.ArrowForward, "Explore", tint = AliflixAccentSecondary)
                }
            }
            item("explore-posters", span = { GridItemSpan(maxLineSpan) }) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth().testTag("discover-explore-posters"),
                ) {
                    if (session.loading && session.items.isEmpty()) {
                        items(5, key = { "explore-skeleton:$it" }) {
                            ShimmerBox(
                                Modifier.width(120.dp).aspectRatio(2f / 3f).clip(AliflixCorners.Card),
                            )
                        }
                    } else {
                        items(session.items.take(18), key = Media::key) { item ->
                            AliflixMediaCard(
                                modifier = Modifier
                                    .width(120.dp)
                                    .aspectRatio(2f / 3f)
                                    .clickable { onOpen(item) },
                            ) {
                                AsyncImage(
                                    model = item.posterUrl,
                                    contentDescription = item.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                val cardRating = item.imdbRating ?: item.rating.takeIf { it > 0.0 }
                                if (cardRating != null && cardRating > 0.0) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .padding(6.dp)
                                            .clip(AliflixCorners.Small)
                                            .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.78f))
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = String.format(java.util.Locale.US, "★ %.1f", cardRating),
                                            color = AliflixAccentSecondary,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            items(session.items, key = Media::key) { item ->
                DiscoverPosterCard(item, onOpen, Modifier.padding(horizontal = 8.dp))
            }
            items(session.people, key = { "person:${it.tmdbId}" }) { person ->
                Column(Modifier.padding(horizontal = 8.dp).clickable { onPerson(person) }) {
                    AsyncImage(
                        person.profileUrl, null, contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(CircleShape),
                    )
                    Text(person.name, maxLines = 2, style = MaterialTheme.typography.labelLarge)
                }
            }
            if (session.hasMore && session.items.isNotEmpty()) {
                item("more", span = { GridItemSpan(maxLineSpan) }) {
                    TextButton(
                        onClick = { scope.launch { store.load(null, query, filter, more = true) } },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Load more") }
                }
            }
        }
        if (session.loading || session.error != null ||
            (session.updatedAt > 0 && session.items.isEmpty() && session.people.isEmpty())
        ) {
            item("status", span = { GridItemSpan(maxLineSpan) }) {
                CatalogueStatus(session) { store.load(category, query, filter, force = true) }
            }
        }
    }
}

@Composable
private fun CatalogueStatus(session: CatalogueSession, onRetry: suspend () -> Unit) {
    val scope = rememberCoroutineScope()
    Row(
        Modifier.fillMaxWidth().padding(16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (session.loading) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        else if (session.error != null) {
            Text(session.error!!, color = AliflixContentSecondary)
            TextButton(onClick = { scope.launch { onRetry() } }) { Text("Retry") }
        } else if (session.items.isEmpty() && session.people.isEmpty()) {
            Text("No results", color = AliflixContentSecondary)
        }
    }
}

@Composable
internal fun CatalogueGrid(
    store: DiscoverCatalogueStore,
    category: String?,
    query: String,
    filter: String,
    onOpen: (Media) -> Unit,
    onPerson: (MediaCreator) -> Unit,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit = {},
) {
    val session = store.session(category, query, filter)
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    var waiting by remember(session) { mutableStateOf(session.updatedAt == 0L) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(store, lifecycle, category, query, filter) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                if (category == null) delay(280)
                store.load(category, query, filter)
            } finally {
                waiting = false
            }
            while (session.pendingRecovery) {
                delay(session.retryDelayMs)
                if (session.pendingRecovery && session === store.session(category, query, filter)) {
                    store.load(category, query, filter)
                } else break
            }
        }
    }
    Column(modifier) {
        if (!waiting && session.items.isEmpty() && session.people.isEmpty()) {
            CatalogueStatus(session) { store.load(category, query, filter, force = true) }
        }
        LazyVerticalGrid(
            state = grid,
            columns = GridCells.Adaptive(112.dp),
            modifier = Modifier.weight(1f).testTag("discover-catalogue-results"),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            item("header", span = { GridItemSpan(maxLineSpan) }) { header() }
            if ((waiting || session.loading) && session.items.isEmpty() && session.people.isEmpty()) {
                items(9, key = { "skeleton:$it" }) {
                    ShimmerBox(Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(AliflixCorners.Card))
                }
            }
            if (session.items.isNotEmpty()) {
                item("titles-label", span = { GridItemSpan(maxLineSpan) }) {
                    Text("Titles", color = AliflixContentPrimary, style = MaterialTheme.typography.titleMedium)
                }
            }
            items(session.items, key = Media::key) { item -> DiscoverPosterCard(item, onOpen) }
            if (session.people.isNotEmpty()) {
                item("people-label", span = { GridItemSpan(maxLineSpan) }) {
                    Text("People", color = AliflixContentPrimary, style = MaterialTheme.typography.titleMedium)
                }
                items(session.people, key = { "person:${it.tmdbId}" }) { person ->
                    Column(Modifier.clickable { onPerson(person) }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AsyncImage(
                            person.profileUrl, null, contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(CircleShape)
                                .background(AliflixSurfaceSecondary),
                        )
                        Text(
                            person.name, color = AliflixContentPrimary, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
            if (session.items.isNotEmpty() || session.people.isNotEmpty()) {
                item("next", span = { GridItemSpan(maxLineSpan) }) {
                    if (session.error != null || session.loading) {
                        CatalogueStatus(session) { store.load(category, query, filter, more = true) }
                    } else if (session.hasMore) {
                        TextButton(
                            onClick = { scope.launch { store.load(category, query, filter, more = true) } },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text("Load more") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DiscoverCategoryScreen(
    category: String,
    filter: String,
    title: String = "",
    store: DiscoverCatalogueStore,
    onBack: () -> Unit,
    onOpen: (Media) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().aliflixScreenBackground()) {
        MobileTopSafeArea()
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = AliflixContentPrimary)
            }
            Text(
                title.ifBlank { discoveryCategories[category].orEmpty() }, color = AliflixContentPrimary,
                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
            )
        }
        CatalogueGrid(store, category, "", filter, onOpen, {}, Modifier.weight(1f))
    }
}
