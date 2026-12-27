package com.aliflix.app.tv

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import com.aliflix.app.AliflixApplication
import com.aliflix.app.account.AccountSyncState
import com.aliflix.app.account.LibrarySnapshot
import com.aliflix.app.account.RecentMediaEntry
import com.aliflix.app.data.PlaybackProgress
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.player.PreferredVideoQuality
import android.content.SharedPreferences
import com.aliflix.tvlink.TvClient
import com.aliflix.tvlink.TvDiscoveryClient
import com.aliflix.tvlink.TvEndpoint
import com.aliflix.tvlink.TvLibraryEntry
import com.aliflix.tvlink.TvProgressEntry
import com.aliflix.tvlink.TvSyncPayload
import com.aliflix.tvlink.TvSyncedPreferences
import com.aliflix.tvlink.tvCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

private const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

internal object TvBackgroundSyncMerge {
    fun mediaToTvEntry(media: Media, lastPlayedAt: Long = 0L): TvLibraryEntry = TvLibraryEntry(
        id = media.id,
        type = media.type.routeName,
        title = media.title,
        posterPath = media.posterPath.orEmpty(),
        backdropPath = media.backdropPath.orEmpty(),
        year = media.year,
        rating = media.imdbRating ?: media.rating,
        originalLanguage = media.originalLanguage,
        genres = media.genres.take(6),
        lastPlayedAt = lastPlayedAt.coerceAtLeast(0L),
    )

    fun tvEntryToMedia(entry: TvLibraryEntry): Media = Media(
        id = entry.id,
        type = MediaType.from(entry.type),
        title = entry.title,
        posterPath = entry.posterPath.ifBlank { null },
        backdropPath = entry.backdropPath.ifBlank { null },
        year = entry.year,
        rating = entry.rating,
        originalLanguage = entry.originalLanguage,
        genres = entry.genres,
    )

    fun payloadFingerprint(payload: TvSyncPayload): String {
        val canonical = payload.json().apply { remove("syncedAt") }.toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Merges strictly newer progress entries pulled from a linked TV back into the phone's progress list.
     * Returns null when the phone already has equal or newer state for every key.
     */
    fun mergeNewerProgressFromTv(
        phoneProgress: List<PlaybackProgress>,
        phoneRecent: List<RecentMediaEntry>,
        phoneMyList: List<Media>,
        phoneFavorites: List<Media>,
        tvProgress: List<TvProgressEntry>,
        tvRecent: List<TvLibraryEntry>,
    ): List<PlaybackProgress>? {
        if (tvProgress.isEmpty()) return null
        val knownMedia = buildMap<String, Media> {
            tvRecent.forEach { putIfAbsent("${it.type}:${it.id}", tvEntryToMedia(it)) }
            phoneRecent.forEach { put(it.media.key, it.media) }
            phoneMyList.forEach { put(it.key, it) }
            phoneFavorites.forEach { put(it.key, it) }
            phoneProgress.forEach { put(it.media.key, it.media) }
        }
        val byKey = LinkedHashMap<String, PlaybackProgress>(phoneProgress.size + tvProgress.size)
        phoneProgress.forEach { byKey[it.key] = it }
        var changed = false
        for (incoming in tvProgress) {
            if (incoming.durationMs <= 0L || incoming.positionMs < 0L || incoming.positionMs > incoming.durationMs) continue
            val existing = byKey[incoming.key]
            if (existing != null && incoming.updatedAt <= existing.updatedAtMillis) continue
            val mediaKey = if (incoming.key.startsWith("tv:")) {
                val parts = incoming.key.split(':')
                if (parts.size >= 2) "${parts[0]}:${parts[1]}" else incoming.key
            } else incoming.key
            val media = knownMedia[mediaKey] ?: existing?.media ?: continue
            val posSec = incoming.positionMs / 1000.0
            val durSec = incoming.durationMs / 1000.0
            val completed = posSec / durSec >= 0.8
            byKey[incoming.key] = PlaybackProgress(
                key = incoming.key,
                media = media,
                seasonNumber = incoming.season.takeIf { media.type == MediaType.TV && it > 0 } ?: existing?.seasonNumber,
                episodeNumber = incoming.episode.takeIf { media.type == MediaType.TV && it > 0 } ?: existing?.episodeNumber,
                episodeTitle = incoming.episodeTitle.ifBlank { existing?.episodeTitle.orEmpty() }.ifBlank { null },
                positionSeconds = posSec.coerceIn(0.0, durSec),
                durationSeconds = durSec,
                updatedAtMillis = incoming.updatedAt,
                completed = completed,
            )
            changed = true
        }
        return if (changed) byKey.values.sortedByDescending(PlaybackProgress::updatedAtMillis) else null
    }

    /**
     * Merges strictly newer recent plays from TV into the phone's recent list without dropping
     * phone-only history or overriding newer phone timestamps.
     */
    fun mergeNewerRecentFromTv(
        phoneRecent: List<RecentMediaEntry>,
        tvRecent: List<TvLibraryEntry>,
        maxRecent: Int = 100,
    ): List<RecentMediaEntry>? {
        if (tvRecent.isEmpty()) return null
        val byKey = LinkedHashMap<String, RecentMediaEntry>(phoneRecent.size + tvRecent.size)
        phoneRecent.forEach { byKey[it.media.key] = it }
        var changed = false
        for (incoming in tvRecent) {
            if (incoming.lastPlayedAt <= 0L) continue
            val key = "${incoming.type}:${incoming.id}"
            val existing = byKey[key]
            if (existing == null || incoming.lastPlayedAt > existing.lastPlayedAtMillis) {
                val baseMedia = existing?.media ?: tvEntryToMedia(incoming)
                val enriched = baseMedia.copy(
                    posterPath = baseMedia.posterPath ?: incoming.posterPath.ifBlank { null },
                    backdropPath = baseMedia.backdropPath ?: incoming.backdropPath.ifBlank { null },
                    year = baseMedia.year.ifBlank { incoming.year },
                    originalLanguage = baseMedia.originalLanguage.ifBlank { incoming.originalLanguage },
                    genres = baseMedia.genres.ifEmpty { incoming.genres },
                )
                byKey[key] = RecentMediaEntry(enriched, incoming.lastPlayedAt)
                changed = true
            }
        }
        return if (changed) {
            byKey.values.sortedByDescending(RecentMediaEntry::lastPlayedAtMillis).take(maxRecent)
        } else null
    }
}

/**
 * Always-on background bidirectional sync between the phone and its linked Aliflix TV.
 * Works identically for signed-in Firebase accounts AND guest (no-account) users because both
 * populate the exact same local stores.
 */
class TvBackgroundSync private constructor(private val app: AliflixApplication) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = TvLinkStore(app)
    private val syncMutex = Mutex()
    private val triggers = MutableSharedFlow<Boolean>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val startedActivities = AtomicInteger(0)

    @Volatile private var lastPushedEndpoint: String? = null
    @Volatile private var lastPushedHash: String? = null
    @Volatile private var backoffMs: Long = 0L
    @Volatile private var nextAllowedAttemptAt: Long = 0L
    private val subtitleChoiceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        backoffMs = 0L
        nextAllowedAttemptAt = 0L
        triggers.tryEmit(false)
    }

    init {
        registerForegroundHook()
        observeStores()
        observeSyncTriggers()
        startPeriodicForegroundSync()
        triggers.tryEmit(false)
    }

    private fun registerForegroundHook() {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (startedActivities.incrementAndGet() == 1) {
                    backoffMs = 0L
                    nextAllowedAttemptAt = 0L
                    triggers.tryEmit(false)
                }
            }
            override fun onActivityStopped(activity: Activity) {
                startedActivities.updateAndGet { (it - 1).coerceAtLeast(0) }
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun observeStores() {
        val library = app.libraryStore
        val progress = app.playbackProgressStore
        val settings = app.playerSettingsStore
        val providers = app.playbackProviderRepository
        scope.launch {
            merge(
                library.myList.drop(1),
                library.likes.drop(1),
                library.recentEntries.drop(1),
                progress.entries.drop(1),
                settings.settings.drop(1),
                providers.preferences.drop(1),
            ).collect {
                backoffMs = 0L
                nextAllowedAttemptAt = 0L
                triggers.tryEmit(false)
            }
        }
        scope.launch {
            runCatching {
                app.getSharedPreferences("native-subtitle-choice", Context.MODE_PRIVATE)
                    .registerOnSharedPreferenceChangeListener(subtitleChoiceListener)
            }
        }
        scope.launch {
            val accountServices = runCatching { app.accountServices }.getOrNull() ?: return@launch
            merge(
                accountServices.accountRepository.state.drop(1),
                accountServices.syncRepository.state.drop(1),
            ).collect { state ->
                if (state !is AccountSyncState.Syncing) {
                    backoffMs = 0L
                    nextAllowedAttemptAt = 0L
                    triggers.tryEmit(true)
                }
            }
        }
    }

    private fun startPeriodicForegroundSync() {
        scope.launch {
            while (true) {
                delay(30_000L)
                if (startedActivities.get() > 0) {
                    triggers.tryEmit(false)
                }
            }
        }
    }

    private fun observeSyncTriggers() {
        scope.launch {
            triggers.collectLatest { force ->
                if (!force) delay(DEBOUNCE_MS)
                val now = System.currentTimeMillis()
                if (!force && now < nextAllowedAttemptAt) return@collectLatest
                val endpoint = withContext(Dispatchers.IO) { store.load() } ?: return@collectLatest
                syncEndpointInternal(endpoint, forcePush = force)
            }
        }
    }

    fun triggerNow(force: Boolean = true) {
        backoffMs = 0L
        nextAllowedAttemptAt = 0L
        triggers.tryEmit(force)
    }

    private fun hasNetworkAccess(): Boolean =
        Build.VERSION.SDK_INT < 37 || app.checkSelfPermission(LOCAL_NETWORK_PERMISSION) == PackageManager.PERMISSION_GRANTED

    private suspend fun syncEndpointInternal(endpoint: TvEndpoint, forcePush: Boolean) {
        if (!hasNetworkAccess()) return
        syncMutex.withLock {
            val endpointKey = "${endpoint.address}:${endpoint.port}:${endpoint.fingerprint}"
            if (lastPushedEndpoint != endpointKey) {
                lastPushedEndpoint = endpointKey
                lastPushedHash = null
            }
            try {
                // 1. Pull TV state first so any TV-side playback progress / recent play merges cleanly back to phone.
                val pulled = runCatching {
                    TvClient.exchange(endpoint, tvCommand("pull-state", endpoint.secret))
                }.getOrElse { error ->
                    if (error is IOException) throw error
                    null
                }
                if (pulled?.optString("state") == "unlinked") {
                    store.clear()
                    lastPushedEndpoint = null
                    lastPushedHash = null
                    return@withLock
                }
                val tvPayload = pulled
                    ?.takeIf { it.optString("state") == "ok" }
                    ?.optJSONObject("data")
                    ?.let { runCatching { TvSyncPayload.parse(it) }.getOrNull() }

                if (tvPayload != null) {
                    if (tvPayload.liveTvFavorites.isNotEmpty()) {
                        runCatching { com.aliflix.tvlink.livetv.LiveTvFavoritesStore.get(app).mergeJson(tvPayload.liveTvFavorites) }
                    }
                    applyNewerTvStateToPhone(tvPayload)
                }

                // 2. Push canonical phone state to TV (works identically for signed-in accounts & guest users).
                val outgoing = buildPayload(app)
                val hash = TvBackgroundSyncMerge.payloadFingerprint(outgoing)
                if (!forcePush && hash == lastPushedHash) {
                    backoffMs = 0L
                    nextAllowedAttemptAt = 0L
                    return@withLock
                }
                val reply = TvClient.exchange(
                    endpoint,
                    tvCommand("sync-state", endpoint.secret).put("state", outgoing.json()),
                )
                if (reply.optString("state") == "unlinked") {
                    store.clear()
                    lastPushedEndpoint = null
                    lastPushedHash = null
                } else if (reply.optString("state") == "accepted") {
                    lastPushedHash = hash
                    backoffMs = 0L
                    nextAllowedAttemptAt = 0L
                }
            } catch (_: IOException) {
                // Self-heal DHCP IP changes by discovering the matching pinned TV fingerprint on LAN.
                val rediscovered = runCatching {
                    TvDiscoveryClient.discover(timeoutMs = 1_200)
                        .firstOrNull { it.fingerprint == endpoint.fingerprint }
                }.getOrNull()
                if (rediscovered != null && (rediscovered.address != endpoint.address || rediscovered.port != endpoint.port)) {
                    val updated = endpoint.copy(address = rediscovered.address, port = rediscovered.port)
                    runCatching { store.save(updated) }
                    lastPushedEndpoint = "${updated.address}:${updated.port}:${updated.fingerprint}"
                    lastPushedHash = null
                    backoffMs = 0L
                    nextAllowedAttemptAt = 0L
                    runCatching {
                        val outgoing = buildPayload(app)
                        val reply = TvClient.exchange(
                            updated,
                            tvCommand("sync-state", updated.secret).put("state", outgoing.json()),
                        )
                        if (reply.optString("state") == "accepted") {
                            lastPushedHash = TvBackgroundSyncMerge.payloadFingerprint(outgoing)
                        }
                    }
                    return@withLock
                }
                backoffMs = when {
                    backoffMs <= 0L -> 15_000L
                    backoffMs < 30_000L -> 30_000L
                    else -> 60_000L
                }
                nextAllowedAttemptAt = System.currentTimeMillis() + backoffMs
            } catch (_: Exception) {
                // Silent background sync; never disrupt phone UX.
            }
        }
    }

    private suspend fun applyNewerTvStateToPhone(tvPayload: TvSyncPayload) {
        val libSnapshot = app.libraryStore.snapshot()
        val progressSnapshot = app.playbackProgressStore.snapshot()
        val mergedProgress = TvBackgroundSyncMerge.mergeNewerProgressFromTv(
            phoneProgress = progressSnapshot,
            phoneRecent = libSnapshot.recent,
            phoneMyList = libSnapshot.myList,
            phoneFavorites = libSnapshot.favorites,
            tvProgress = tvPayload.progress,
            tvRecent = tvPayload.recent,
        )
        val mergedRecent = TvBackgroundSyncMerge.mergeNewerRecentFromTv(
            phoneRecent = libSnapshot.recent,
            tvRecent = tvPayload.recent,
        )
        if (mergedProgress != null || mergedRecent != null) {
            withContext(Dispatchers.Main.immediate) {
                if (mergedProgress != null) {
                    app.playbackProgressStore.applySyncedEntries(mergedProgress)
                }
                if (mergedRecent != null) {
                    app.libraryStore.applySyncedSnapshot(
                        app.libraryStore.snapshot().copy(recent = mergedRecent),
                    )
                }
            }
        }
    }

    companion object {
        private const val DEBOUNCE_MS = 1_800L

        @Volatile private var instance: TvBackgroundSync? = null

        fun get(context: Context): TvBackgroundSync =
            instance ?: synchronized(this) {
                val app = context.applicationContext as AliflixApplication
                instance ?: TvBackgroundSync(app).also { instance = it }
            }

        fun buildPayload(context: Context): TvSyncPayload {
            val app = context.applicationContext as? AliflixApplication ?: return TvSyncPayload()
            val lib = app.libraryStore.snapshot()
            val settings = app.playerSettingsStore.settings.value
            val providerPrefs = app.playbackProviderRepository.preferences.value
            val subtitlePrefs = context.getSharedPreferences("native-subtitle-choice", Context.MODE_PRIVATE)
            val preferredLang = subtitlePrefs.getString("language", null)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: providerPrefs.preferredSubtitleLanguage.code
            val autoSub = if (subtitlePrefs.contains("enabled")) {
                subtitlePrefs.getBoolean("enabled", providerPrefs.autoDisplaySubtitles)
            } else providerPrefs.autoDisplaySubtitles
            val now = System.currentTimeMillis()
            val prefsUpdatedAt = app.playbackProviderRepository.updatedAtMillis.value
            return TvSyncPayload(
                myList = lib.myList.map { TvBackgroundSyncMerge.mediaToTvEntry(it) },
                favorites = lib.favorites.map { TvBackgroundSyncMerge.mediaToTvEntry(it) },
                recent = lib.recent
                    .sortedByDescending(RecentMediaEntry::lastPlayedAtMillis)
                    .map { TvBackgroundSyncMerge.mediaToTvEntry(it.media, it.lastPlayedAtMillis) },
                progress = app.playbackProgressStore.snapshot().map { p ->
                    TvProgressEntry(
                        key = p.key,
                        positionMs = (p.positionSeconds * 1000.0).toLong().coerceAtLeast(0L),
                        durationMs = (p.durationSeconds * 1000.0).toLong().coerceAtLeast(0L),
                        updatedAt = p.updatedAtMillis,
                        season = p.seasonNumber ?: 0,
                        episode = p.episodeNumber ?: 0,
                        episodeTitle = p.episodeTitle.orEmpty(),
                    )
                },
                preferences = TvSyncedPreferences(
                    subtitleLanguage = preferredLang,
                    subtitleSize = settings.subtitleFontSizeSp,
                    subtitleOpacity = settings.subtitleBackgroundOpacity,
                    subtitleOffset = 0, // TV subtitles always start in Normal position.
                    lowQuality = settings.preferredVideoQuality == PreferredVideoQuality.LOW,
                    playNextEpisode = settings.playNextEpisode,
                    autoSubtitles = autoSub,
                    playbackSpeed = settings.playbackSpeed,
                    boostAudio = settings.boostAudio,
                    preferredProvider = providerPrefs.effectiveGeneralProvider.name,
                    updatedAt = prefsUpdatedAt,
                ),
                syncedAt = now,
                liveTvFavorites = runCatching { com.aliflix.tvlink.livetv.LiveTvFavoritesStore.get(context).exportJson() }.getOrDefault(emptyList()),
            )
        }
    }
}
