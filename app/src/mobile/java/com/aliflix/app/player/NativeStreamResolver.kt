package com.aliflix.app.player

import android.os.SystemClock
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import com.aliflix.app.data.PlaybackProgressStore
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.PlaybackProvider
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.isIndianCatalogue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

internal class NoNativeServersException : Exception()

/**
 * CineJoy is a client-rendered single-page app: it boots its bundle, asks its own API for the
 * title, and only then requests the HLS manifest. A budget tuned for a server-rendered page cuts
 * that chain off mid-flight, so it gets a longer, still bounded window.
 */
internal fun resolveBudgetMillis(provider: PlaybackProvider): Long = when {
    provider == MobilePlaybackProvider.SERIENSTREAM -> 45_000
    provider == MobilePlaybackProvider.MOVY -> 14_000
    provider == PlaybackProviderId.CINEJOY || provider is MobilePlaybackProvider -> 30_000
    provider == PlaybackProviderId.MOVIEPIRE || provider == PlaybackProviderId.RAMOFLIX -> 18_000
    else -> 10_000
}

/** Bounded per-server discovery budget for multi-route hedged WebView providers (e.g. ArrowTV). */
internal fun perServerHedgeBudgetMillis(provider: PlaybackProvider, config: NetworkPlaybackConfig): Long =
    when (config.tier) {
        NetworkTier.SLOW -> 16_000L
        NetworkTier.MODERATE -> 12_000L
        NetworkTier.FAST -> 9_000L
    }.coerceAtMost(if (config.tier == NetworkTier.SLOW) 35_000L else resolveBudgetMillis(provider))

internal fun <T> selectNativeServer(
    servers: List<T>,
    preferredServer: String?,
    excluded: Set<String>,
    strictPreferredServer: Boolean = false,
    label: (T) -> String,
): T? {
    if (strictPreferredServer) {
        require(!preferredServer.isNullOrBlank()) { "A server is required for pinned preparation." }
        return servers.firstOrNull { label(it) == preferredServer && label(it) !in excluded }
            ?: throw IllegalStateException("Server '$preferredServer' is unavailable for this episode. Retry this episode.")
    }
    return preferredServer?.let { preferred -> servers.firstOrNull { label(it) !in excluded && label(it).equals(preferred, ignoreCase = true) } }
        ?: servers.firstOrNull { label(it) !in excluded }
}

internal object WebViewResolverLimiter {
    private val lock = Any()
    private var active = 0
    private var waiters = mutableListOf<kotlinx.coroutines.CompletableDeferred<Unit>>()

    internal fun activeCount(): Int = synchronized(lock) { active }

    suspend fun <T> withSlot(maxConcurrent: Int, block: suspend () -> T): T {
        val cap = maxConcurrent.coerceAtLeast(1)
        while (true) {
            currentCoroutineContext().ensureActive()
            val waiter = synchronized(lock) {
                if (active < cap) {
                    active++
                    null
                } else {
                    kotlinx.coroutines.CompletableDeferred<Unit>().also { waiters.add(it) }
                }
            } ?: break
            try {
                waiter.await()
            } finally {
                synchronized(lock) { waiters.remove(waiter) }
            }
        }
        try {
            return block()
        } finally {
            val next = synchronized(lock) {
                active = (active - 1).coerceAtLeast(0)
                if (waiters.isNotEmpty()) waiters.removeAt(0) else null
            }
            next?.complete(Unit)
        }
    }
}

/** A short-lived, muted provider adapter. The browser never owns user playback. */
internal class NativeStreamResolver(
    private val activity: ComponentActivity,
    private val progress: PlaybackProgressStore,
    private val host: FrameLayout,
) : AutoCloseable {
    private var web: WebPlayerController? = null
    private var view: FrameLayout? = null
    private var closed = false
    private var miruro: MiruroNativeCatalog? = null
    private var startupAudioLanguage = ""
    private var reportServers: (List<String>) -> Unit = {}
    private val children = java.util.Collections.synchronizedList(mutableListOf<NativeStreamResolver>())

    suspend fun resolve(
        selection: PlaybackSelection,
        positionMs: Long,
        excluded: Set<String>,
        preferredServer: String? = null,
        onServers: (List<String>) -> Unit = {},
        strictPreferredServer: Boolean = false,
        validateSingle: Boolean = true,
        parallelism: Int = 2,
        forceLowQuality: Boolean = false,
        audioLanguage: String? = null,
        automaticMovieAudio: Boolean = false,
        allowVerification: Boolean = true,
        respectPlaybackQualityPreference: Boolean = true,
        onServer: (String) -> Unit,
    ): NativePlaybackRequest {
        val networkConfig = NetworkPlaybackProfile.current(activity)
        reportServers = onServers
        val origLang = normalizedAudioLanguage(selection.media.originalLanguage)
        startupAudioLanguage = if (automaticMovieAudio) {
            if (selection.media.type == com.aliflix.app.model.MediaType.MOVIE) filmoStartupLanguage(selection.media)
            else origLang
        } else ""
        if (selection.source.identity == MobilePlaybackProvider.VIXSRC) {
            if ("VixSrc" in excluded) throw NoNativeServersException()
            onServers(listOf("VixSrc")); onServer("VixSrc")
            return VixSrcNativeCatalog.resolve(
                selection = selection,
                positionMs = positionMs,
                requireOriginalAudio = automaticMovieAudio,
            ).also {
                close()
                if (validateSingle) validateStream(selection, it)
            }
        }
        if (selection.source.identity == MobilePlaybackProvider.PUNKFLIX) {
            if ("Punkflix" in excluded) throw NoNativeServersException()
            onServers(listOf("Punkflix")); onServer("Punkflix")
            return PunkflixNativeCatalog.resolve(
                selection = selection,
                positionMs = positionMs,
                requireOriginalAudio = automaticMovieAudio,
            ).also {
                close()
                if (validateSingle) validateStream(selection, it)
            }
        }
        if (selection.source.identity.isIndianCatalogue) {
            val servers = try { IndianPlaybackCatalogue.resolveServers(selection) } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                android.util.Log.d("AliflixSite", "${selection.source.identity.name}: catalogue ${error.javaClass.simpleName}")
                throw error
            }
            android.util.Log.d("AliflixSite", "${selection.source.identity.name}: ${servers.size} listed servers")
            onServers(servers.map { it.server })
            val titleKey = selection.key
            val candidates = servers.filter { it.server !in excluded && (!strictPreferredServer || it.server == preferredServer) }
                .sortedWith(
                    compareBy<SitePlaybackLink>(
                        { it.server != preferredServer },
                        { if (ProviderHealthTracker.store.isInCooldown(selection.source.identity, it.server)) 1 else 0 },
                    ),
                )
            if (candidates.isEmpty()) throw NoNativeServersException()
            val (winner, request) = withTimeout(if (networkConfig.tier == NetworkTier.SLOW) 36_000 else 28_000) {
                firstSuccessful(candidates.mapIndexed { index, link -> suspend {
                    if (index > 0 && !strictPreferredServer) delay(350)
                    val child = NativeStreamResolver(activity, progress, host)
                    children.add(child)
                    var resolvedTarget = ""
                    try {
                        withTimeout(if (networkConfig.tier == NetworkTier.SLOW) 22_000 else 16_000) {
                            val target = IndianPlaybackCatalogue.playerUrl(link)
                            resolvedTarget = target
                            val targetHost = runCatching { java.net.URI(target).host?.lowercase()?.removePrefix("www.") }.getOrNull()
                            val resolved = if (targetHost == "vixsrc.to") {
                                try {
                                    VixSrcNativeCatalog.resolve(
                                        selection = selection,
                                        positionMs = positionMs,
                                        requireOriginalAudio = automaticMovieAudio,
                                        embedUrlOverride = target,
                                    )
                                } catch (directError: Exception) {
                                    currentCoroutineContext().ensureActive()
                                    if (directError is DirectAudioLanguageMismatchException) throw directError
                                    child.resolveSingle(selection, positionMs, emptySet(), link.server,
                                        listOf(link.server to target), true) {}
                                }
                            } else {
                                child.resolveSingle(selection, positionMs, emptySet(), link.server,
                                    listOf(link.server to target), true) {}
                            }
                            child.close()
                            if (validateSingle) validateStream(selection, resolved)
                            ProviderHealthTracker.store.recordEmbedHostSuccess(target, titleKey)
                            link.server to resolved
                        }
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (resolvedTarget.isNotBlank() && error !is DirectAudioLanguageMismatchException) {
                            ProviderHealthTracker.store.recordEmbedHostFailure(resolvedTarget, titleKey)
                        }
                        android.util.Log.d("AliflixSite", "${selection.source.identity.name}: ${link.server} ${error.javaClass.simpleName}")
                        throw error
                    } finally {
                        child.close()
                        children.remove(child)
                    }
                } }, parallelism = minOf(parallelism.coerceAtLeast(1), 2))
            }
            onServer(winner)
            return request
        }
        if (selection.source.identity in setOf(MobilePlaybackProvider.FILMO, MobilePlaybackProvider.ANIWORLD)) {
            val requestedAudio = if (automaticMovieAudio && selection.source.identity == MobilePlaybackProvider.FILMO)
                filmoStartupLanguage(selection.media) else audioLanguage
            return try { LinkedSiteCatalog(activity).resolve(selection, positionMs, excluded, preferredServer, strictPreferredServer,
                requestedAudio, onServers, onServer) { label, target ->
                val child = NativeStreamResolver(activity, progress, host)
                children.add(child)
                try { child.resolveSingle(selection, positionMs, emptySet(), label, listOf(label to target), true) {} }
                finally { child.close(); children.remove(child) }
            } } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                android.util.Log.w("AliflixSite", "${selection.source.identity.name}: ${error.javaClass.simpleName}: ${error.message.orEmpty().replace(Regex("https?://\\S+"), "[url]").take(160)}")
                throw error
            }
        }
        if (selection.source.identity == MobilePlaybackProvider.SERIENSTREAM) {
            SerienstreamNativeCatalog.restoreSession(activity)
            val strictOriginalAudio = automaticMovieAudio && audioLanguage == null && preferredServer == null
            suspend fun resolveCatalogue() = SerienstreamNativeCatalog.resolve(
                selection = selection,
                positionMs = positionMs,
                excluded = excluded,
                preferredServer = preferredServer,
                strict = strictPreferredServer,
                onServers = onServers,
                onServer = onServer,
                audioLanguage = audioLanguage,
                requireOriginalAudio = strictOriginalAudio,
                validate = { request ->
                    if (validateSingle) {
                        StartupStreamCache.awaitPlayable(
                            activity,
                            request,
                            expectedDuration = nativeDurationRange(selection),
                        )
                    }
                },
            )
            return try { resolveCatalogue() } catch (gate: SerienstreamVerificationRequired) {
                if (!allowVerification) throw gate
                if (!SerienstreamBrowserSession.approve(activity, host, gate)) throw gate
                resolveCatalogue()
            }
        }
        if (strictPreferredServer) require(!preferredServer.isNullOrBlank()) { "A server is required for pinned preparation." }
        if (selection.source.identity == PlaybackProviderId.MIRURO) {
            val adapter = MiruroNativeCatalog(activity).also { miruro = it }
            return try {
                adapter.resolve(selection, positionMs, excluded, preferredServer, strictPreferredServer, onServers, onServer, validateSingle) { label, target ->
                    val child = NativeStreamResolver(activity, progress, host)
                    children.add(child)
                    try {
                        child.resolveSingle(selection, positionMs, emptySet(), label, listOf(label to target), true) {}
                    } finally {
                        child.close()
                        children.remove(child)
                    }
                }
            } finally { adapter.close(); miruro = null }
        }
        if (selection.source.identity == PlaybackProviderId.CINEJOY) {
            return try {
                CineJoyNativeCatalog.resolve(
                    selection, positionMs, excluded, preferredServer,
                    onServers, strictPreferredServer,
                    lowQuality = forceLowQuality || (respectPlaybackQualityPreference &&
                        (activity.application as com.aliflix.app.AliflixApplication).playerSettingsStore.settings.value.preferredVideoQuality == PreferredVideoQuality.LOW),
                    validate = { request -> if (validateSingle && !strictPreferredServer) validateStream(selection, request) },
                    onServer = onServer,
                ).also { close() }
            } catch (apiDown: CineJoyApiUnavailableException) {
                if (strictPreferredServer || "CineJoy" in excluded) throw apiDown
                android.util.Log.w("AliflixSite", "CineJoy API unavailable; falling back to direct WebView route")
                val fallback = listOf("CineJoy" to checkNotNull(selection.entryUrl))
                onServers(listOf("CineJoy"))
                resolveSingle(
                    selection = selection,
                    positionMs = positionMs,
                    excluded = excluded,
                    preferredServer = "CineJoy",
                    allDirect = fallback,
                    strictPreferredServer = false,
                    budgetOverrideMs = if (networkConfig.tier == NetworkTier.SLOW) 28_000L else 20_000L,
                    onServer = onServer,
                ).also {
                    close()
                    if (validateSingle) validateStream(selection, it)
                }
            }
        }
        if (selection.source.identity == MobilePlaybackProvider.FLIXER) {
            if ("Flixer" in excluded) throw NoNativeServersException()
            onServers(listOf("Flixer")); onServer("Flixer")
            return resolveFlixer(selection, positionMs).also { close() }
        }
        val catalogueProvider = selection.source.identity == PlaybackProviderId.RAMOFLIX
        val embeds = when {
            selection.source.identity in setOf(MobilePlaybackProvider.MOVY, MobilePlaybackProvider.ATLANTIC) ->
                listOf(selection.source.identity.displayName to checkNotNull(selection.entryUrl))
            catalogueProvider -> FmovieNativeCatalog().embeds(selection)
            else -> preferredNativeEmbeds(selection)
        }
        if (embeds.isNotEmpty()) onServers(embeds.map { it.first })
        val history = activity.getSharedPreferences("native-resolver-performance", android.content.Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val serverCooldowns = ProviderHealthTracker.store
        val titleKey = selection.key
        val candidates = embeds.filter { it.first !in excluded }.sortedWith(compareBy<Pair<String, String>> {
            if (it.first.equals(preferredServer, ignoreCase = true)) 0 else 1
        }.thenBy { (name, url) ->
            if (serverCooldowns.isInCooldown(selection.source.identity, name) ||
                serverCooldowns.isEmbedHostInCooldown(url, titleKey)) 1 else 0
        }.thenBy { (name, _) ->
            val measured = serverCooldowns.snapshot(selection.source.identity, name)?.ewmaMs?.takeIf { ms -> ms > 0L }
            if (measured != null) measured
            else {
                val key = "${selection.source.identity}:$name"
                if (now - history.getLong("$key:at", 0) < 30 * 60_000) history.getLong("$key:ms", 5_000) else 5_000L
            }
        })
        if (strictPreferredServer && (catalogueProvider || embeds.any { it.first == preferredServer })) {
            selectNativeServer(embeds, preferredServer, excluded, true) { it.first }
        }
        if (embeds.isNotEmpty() && candidates.isEmpty()) throw NoNativeServersException()
        if (strictPreferredServer || candidates.size < 2) {
            val singleRaceCap = if (!strictPreferredServer &&
                selection.source.identity in SINGLE_ROUTE_PROVIDERS && parallelism == 1) {
                when (networkConfig.tier) {
                    NetworkTier.SLOW -> 28_000L
                    NetworkTier.MODERATE -> 22_000L
                    NetworkTier.FAST -> 18_000L
                }
            } else null
            return resolveSingle(selection, positionMs, excluded, preferredServer, embeds, strictPreferredServer, budgetOverrideMs = singleRaceCap, onServer = onServer)
                .also { close(); if (validateSingle) validateStream(selection, it) }
        }
        // Respect caller parallelism during multi-provider races so one provider never starves siblings of WebView slots.
        val effectiveParallelism = minOf(parallelism.coerceAtLeast(1), networkConfig.maxWebViewResolvers)
        val hedgeMultiRoute = effectiveParallelism >= 2 && candidates.size > 1
        val perServerBudget = if (candidates.size > 1 && !strictPreferredServer) {
            perServerHedgeBudgetMillis(selection.source.identity, networkConfig)
        } else null
        val winner = try {
            firstSuccessful(candidates.mapIndexed { index, (name, embedUrl) ->
                suspend {
                    if (index > 0 && hedgeMultiRoute) delay(600L * index.coerceAtMost(2))
                    val child = NativeStreamResolver(activity, progress, host)
                    children.add(child)
                    val started = SystemClock.elapsedRealtime()
                    val key = "${selection.source.identity}:$name"
                    try {
                        val request = child.resolveSingle(selection, positionMs, excluded, name, embeds, budgetOverrideMs = perServerBudget) {}
                        child.close()
                        validateStream(selection, request)
                        val elapsed = SystemClock.elapsedRealtime() - started
                        history.edit().putLong("$key:ms", elapsed).putLong("$key:at", now).apply()
                        ProviderHealthTracker.recordSuccess(selection.source.identity, name, elapsed)
                        ProviderHealthTracker.store.recordEmbedHostSuccess(embedUrl, titleKey)
                        name to request
                    } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        history.edit().putLong("$key:ms", 20_000).putLong("$key:at", now).apply()
                        ProviderHealthTracker.recordFailure(selection.source.identity, name, error)
                        ProviderHealthTracker.store.recordEmbedHostFailure(embedUrl, titleKey)
                        throw error
                    } finally {
                        child.close()
                        children.remove(child)
                    }
                }
            }, parallelism = effectiveParallelism, awaitLoserCleanup = false)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            // Skip redundant 5th fallback loop if all embeds (including the site's own entryUrl) already failed.
            if (catalogueProvider || embeds.any { it.second == selection.entryUrl }) throw error
            return resolveSingle(selection, positionMs, excluded + candidates.map { it.first }, null, embeds, onServer = onServer)
                .also { close(); validateStream(selection, it) }
        }
        onServer(winner.first)
        return winner.second
    }

    private suspend fun validateStream(selection: PlaybackSelection, request: NativePlaybackRequest) {
        val original = normalizedAudioLanguage(selection.media.originalLanguage)
        val enforceAudio = startupAudioLanguage.isNotBlank() &&
            original.isNotBlank() &&
            original != "und" &&
            startupAudioLanguage == original
        StartupStreamCache.awaitPlayable(
            activity,
            request,
            audioLanguage = startupAudioLanguage,
            expectedDuration = nativeDurationRange(selection),
            requireAudioLanguage = enforceAudio,
        )
    }

    /** Keep Flixer's own live server queue running while native Media3 validates each selected URL. */
    private suspend fun resolveFlixer(selection: PlaybackSelection, positionMs: Long): NativePlaybackRequest {
        val config = NetworkPlaybackProfile.current(activity)
        val budget = if (config.tier == NetworkTier.SLOW) 40_000L else 30_000L
        val staleTimeoutMs = if (config.tier == NetworkTier.SLOW) 18_000L else 12_000L
        val queueCapMs = if (config.tier == NetworkTier.SLOW) 75_000L else 55_000L
        return withTimeout(queueCapMs) {
            WebViewResolverLimiter.withSlot(config.maxWebViewResolvers) {
                withTimeout(budget) {
                val controller = WebPlayerController(activity, progress, nativePreparation = true)
                web = controller
                view = controller.viewFor(selection)
                host.addView(view, FrameLayout.LayoutParams(-1, -1))
                controller.setVisible(true)
                try {
                    val rejected = mutableSetOf<String>()
                    var lastProgressAt = SystemClock.elapsedRealtime()
                    while (true) {
                        if (controller.nativeLoadFailed) throw NoNativeServersException()
                        controller.probeNativeStreamUrl()
                        val request = controller.preparedNativeRequest(0, positionMs, allowUnready = true)
                        if (request != null && request.url !in rejected) {
                            lastProgressAt = SystemClock.elapsedRealtime()
                            try {
                                android.util.Log.i("AliflixFlixer", "Validating selected Flixer stream")
                                validateStream(selection, request)
                                return@withTimeout request
                            } catch (error: Exception) {
                                currentCoroutineContext().ensureActive()
                                rejected.add(request.url)
                                controller.clearRejectedNativeStream(request.url)
                                lastProgressAt = SystemClock.elapsedRealtime()
                                android.util.Log.w("AliflixFlixer", "Flixer stream failed; awaiting its next selected server", error)
                                if (rejected.size >= 4) throw NoNativeServersException()
                            }
                        } else if (SystemClock.elapsedRealtime() - lastProgressAt >= staleTimeoutMs) {
                            throw NoNativeServersException()
                        }
                        delay(150)
                    }
                    @Suppress("UNREACHABLE_CODE") error("Flixer servers unavailable")
                } finally {
                    close()
                }
                }
            }
        }
    }

    private suspend fun resolveSingle(
        selection: PlaybackSelection,
        positionMs: Long,
        excluded: Set<String>,
        preferredServer: String?,
        allDirect: List<Pair<String, String>>,
        strictPreferredServer: Boolean = false,
        budgetOverrideMs: Long? = null,
        onServer: (String) -> Unit,
    ): NativePlaybackRequest {
        val config = NetworkPlaybackProfile.current(activity)
        val baseBudget = budgetOverrideMs
            ?: if (selection.source.identity == PlaybackProviderId.MIRURO) maxOf(resolveBudgetMillis(selection.source.identity), 25_000L)
            else resolveBudgetMillis(selection.source.identity)
        val budget = if (budgetOverrideMs == null && config.tier == NetworkTier.SLOW) maxOf(baseBudget, 35_000L) else baseBudget
        val queueCapMs = if (config.tier == NetworkTier.SLOW) 75_000L else 55_000L
        return withTimeout(queueCapMs) {
            WebViewResolverLimiter.withSlot(config.maxWebViewResolvers) {
                withTimeout(budget) {
                val direct = if (strictPreferredServer) {
                    allDirect.firstOrNull { it.first == preferredServer && it.first !in excluded }
                } else if (preferredServer != null) {
                    allDirect.firstOrNull { it.first.equals(preferredServer, ignoreCase = true) }
                } else {
                    allDirect.firstOrNull { it.first !in excluded }
                }
                // Site-owned players need their top-level route to initialize their own playback session.
                val embedUrl = direct?.second?.takeUnless { it == selection.entryUrl }?.let(::normalizeNativeEmbedUrl)
                val web = WebPlayerController(activity, progress, nativePreparation = true, nativeEmbedUrl = embedUrl)
                this@NativeStreamResolver.web = web
                view = web.viewFor(selection)
                host.addView(view, FrameLayout.LayoutParams(-1, -1))
                web.setVisible(true)
                try {
                    if (direct != null) {
                        onServer(direct.first)
                        while (true) {
                            if (web.nativeLoadFailed) throw NoNativeServersException()
                            web.preparedNativeRequest(0, positionMs)?.let { return@withTimeout it }
                            web.probeNativeStreamUrl()
                            delay(75)
                        }
                    }
                    val discoveryDeadline = SystemClock.elapsedRealtime() + 4_000
                    while (web.moviepireServers.value.isEmpty() && SystemClock.elapsedRealtime() < discoveryDeadline) {
                        if (web.nativeLoadFailed) throw NoNativeServersException()
                        web.refreshNativeServers()
                        if (!selection.source.identity.usesMoviepire && web.preparedNativeRequest(0, positionMs) != null) break
                        delay(400)
                    }
                    val servers = orderedNativeServers(web.moviepireServers.value)
                    if (servers.isNotEmpty()) reportServers(servers.map { it.label })
                    val server = selectNativeServer(servers, preferredServer, excluded, strictPreferredServer) { it.label }
                    if (servers.isNotEmpty() && server == null && preferredServer == null) throw NoNativeServersException()
                    val label = server?.label ?: preferredServer ?: selection.source.identity.name.lowercase().replaceFirstChar { it.uppercase() }
                    if (preferredServer == null && label in excluded) throw NoNativeServersException()
                    onServer(label)
                    val after = SystemClock.elapsedRealtime() + if (server != null && !server.selected) 2_000 else 0
                    if (server != null && !server.selected) {
                        web.selectMoviepireServer(server)
                        while (web.moviepireServers.value.none { it.key == server.key && it.selected }) {
                            if (web.nativeLoadFailed) throw NoNativeServersException()
                            delay(300); web.refreshNativeServers()
                        }
                    }
                    while (true) {
                        if (web.nativeLoadFailed) throw NoNativeServersException()
                        web.preparedNativeRequest(after, positionMs)?.let { return@withTimeout it }
                        delay(200)
                    }
                    @Suppress("UNREACHABLE_CODE") error("No playable stream")
                } finally {
                    close()
                }
                }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        miruro?.close(); miruro = null
        val snapshot = synchronized(children) {
            children.toList().also { children.clear() }
        }
        snapshot.forEach { it.close() }
        web?.destroy(); web = null; view?.let { host.removeView(it) }; view = null
    }
}
