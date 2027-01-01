package com.aliflix.app.player

import android.content.Context
import android.content.SharedPreferences
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.PlaybackProvider
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.isIndianCatalogue
import com.aliflix.app.model.isIndianTitle
import com.aliflix.app.model.isJapaneseAnime
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch

internal enum class ProviderResolutionTier {
    LIGHTWEIGHT_HTTP,
    DIRECT_EMBED,
    CATALOGUE_SCRAPE,
}

internal fun PlaybackProvider.resolutionTier(): ProviderResolutionTier = when (this) {
    MobilePlaybackProvider.VIXSRC,
    MobilePlaybackProvider.PUNKFLIX,
    PlaybackProviderId.CINEJOY,
    MobilePlaybackProvider.FILMO,
    MobilePlaybackProvider.SERIENSTREAM,
    MobilePlaybackProvider.ANIWORLD,
    PlaybackProviderId.MIRURO -> ProviderResolutionTier.LIGHTWEIGHT_HTTP

    MobilePlaybackProvider.ARROWTV,
    MobilePlaybackProvider.ATLANTIC,
    PlaybackProviderId.MOVIEPIRE,
    MobilePlaybackProvider.FLIXER,
    MobilePlaybackProvider.MOVY -> ProviderResolutionTier.DIRECT_EMBED

    MobilePlaybackProvider.HIMOVIES,
    MobilePlaybackProvider.CINEGO,
    PlaybackProviderId.RAMOFLIX -> ProviderResolutionTier.CATALOGUE_SCRAPE
}

internal data class ProviderHealthSnapshot(
    val ewmaMs: Long = 0L,
    val successes: Int = 0,
    val consecutiveFailures: Int = 0,
    val cooldownUntilMs: Long = 0L,
    val lastSuccessAtMs: Long = 0L,
)

internal interface ProviderHealthStorage {
    fun loadAll(): Map<String, String>
    fun save(key: String, encoded: String)
    fun clear()
}

internal class InMemoryHealthStorage : ProviderHealthStorage {
    private val map = ConcurrentHashMap<String, String>()
    override fun loadAll(): Map<String, String> = map.toMap()
    override fun save(key: String, encoded: String) {
        map[key] = encoded
    }

    override fun clear() {
        map.clear()
    }
}

internal class SharedPreferencesHealthStorage(private val prefs: SharedPreferences) : ProviderHealthStorage {
    override fun loadAll(): Map<String, String> = prefs.all.mapNotNull { (k, v) ->
        (v as? String)?.let { k to it }
    }.toMap()

    override fun save(key: String, encoded: String) {
        prefs.edit().putString(key, encoded).apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }
}

internal class ProviderHealthStore(
    @Volatile private var storage: ProviderHealthStorage = InMemoryHealthStorage(),
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val records = ConcurrentHashMap<String, ProviderHealthSnapshot>()
    private val embedHostCooldowns = ConcurrentHashMap<String, Long>()
    @Volatile private var loaded = false

    fun recordEmbedHostFailure(embedUrl: String, titleKey: String = "") {
        val host = runCatching { java.net.URI(embedUrl).host?.lowercase()?.removePrefix("www.") }.getOrNull().orEmpty()
        if (host.isBlank()) return
        val until = nowMs() + 180_000L // 3 min short cross-provider cooldown
        if (titleKey.isNotBlank()) embedHostCooldowns["$titleKey|$host"] = until
    }

    fun recordEmbedHostSuccess(embedUrl: String, titleKey: String = "") {
        val host = runCatching { java.net.URI(embedUrl).host?.lowercase()?.removePrefix("www.") }.getOrNull().orEmpty()
        if (host.isBlank()) return
        if (titleKey.isNotBlank()) embedHostCooldowns.remove("$titleKey|$host")
    }

    fun isEmbedHostInCooldown(embedUrl: String, titleKey: String = ""): Boolean {
        val host = runCatching { java.net.URI(embedUrl).host?.lowercase()?.removePrefix("www.") }.getOrNull().orEmpty()
        if (host.isBlank() || titleKey.isBlank()) return false
        val until = embedHostCooldowns["$titleKey|$host"] ?: return false
        return if (until > nowMs()) true else { embedHostCooldowns.remove("$titleKey|$host"); false }
    }

    fun attachStorageAsync(newStorage: ProviderHealthStorage) {
        if (storage === newStorage) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            attachStorage(newStorage)
        }
    }

    @Synchronized
    fun attachStorage(newStorage: ProviderHealthStorage) {
        if (storage === newStorage) return
        val existing = records.toMap()
        storage = newStorage
        loaded = false
        records.clear()
        ensureLoaded()
        existing.forEach { (k, mem) ->
            val disk = records[k]
            val merged = if (disk == null) mem else ProviderHealthSnapshot(
                ewmaMs = when {
                    mem.ewmaMs > 0L && disk.ewmaMs > 0L -> (disk.ewmaMs * 65L + mem.ewmaMs * 35L) / 100L
                    mem.ewmaMs > 0L -> mem.ewmaMs
                    else -> disk.ewmaMs
                },
                successes = disk.successes + mem.successes,
                consecutiveFailures = if (mem.lastSuccessAtMs >= disk.lastSuccessAtMs) mem.consecutiveFailures else disk.consecutiveFailures,
                cooldownUntilMs = maxOf(disk.cooldownUntilMs, mem.cooldownUntilMs),
                lastSuccessAtMs = maxOf(disk.lastSuccessAtMs, mem.lastSuccessAtMs),
            )
            records[k] = merged
            newStorage.save(k, encode(merged))
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            storage.loadAll().forEach { (key, value) ->
                decode(value)?.let { records[key] = it }
            }
            loaded = true
        }
    }

    fun snapshot(provider: PlaybackProvider, server: String = ""): ProviderHealthSnapshot? {
        ensureLoaded()
        return records[key(provider, server)]
    }

    fun isInCooldown(provider: PlaybackProvider, server: String = ""): Boolean {
        val entry = snapshot(provider, server) ?: return false
        return entry.cooldownUntilMs > nowMs()
    }

    fun hasRecordedHistory(): Boolean {
        ensureLoaded()
        return records.values.any { it.successes > 0 || it.consecutiveFailures > 0 }
    }

    fun recordSuccess(provider: PlaybackProvider, server: String = "", elapsedMs: Long) {
        ensureLoaded()
        val now = nowMs()
        val sample = elapsedMs.coerceAtLeast(1L)
        updateKey(key(provider, "")) { old ->
            old.copy(
                ewmaMs = if (old.ewmaMs <= 0L) sample else (old.ewmaMs * 65L + sample * 35L) / 100L,
                successes = old.successes + 1,
                consecutiveFailures = 0,
                cooldownUntilMs = 0L,
                lastSuccessAtMs = now,
            )
        }
        if (server.isNotBlank()) {
            updateKey(key(provider, server)) { old ->
                old.copy(
                    ewmaMs = if (old.ewmaMs <= 0L) sample else (old.ewmaMs * 65L + sample * 35L) / 100L,
                    successes = old.successes + 1,
                    consecutiveFailures = 0,
                    cooldownUntilMs = 0L,
                    lastSuccessAtMs = now,
                )
            }
        }
    }

    fun recordFailure(provider: PlaybackProvider, server: String = "", error: Throwable) {
        if (!countsAsProviderFailure(error)) return
        ensureLoaded()
        val now = nowMs()
        if (server.isNotBlank()) {
            updateKey(key(provider, server)) { old -> nextFailureState(old, now) }
            if (provider in SINGLE_ROUTE_PROVIDERS || server.equals(provider.displayName, ignoreCase = true)) {
                updateKey(key(provider, "")) { old -> nextFailureState(old, now) }
            }
        } else {
            updateKey(key(provider, "")) { old -> nextFailureState(old, now) }
        }
    }

    fun resetCooldowns() {
        ensureLoaded()
        embedHostCooldowns.clear()
        records.keys.toList().forEach { key ->
            updateKey(key) { old ->
                if (old.consecutiveFailures == 0 && old.cooldownUntilMs == 0L) old
                else old.copy(consecutiveFailures = 0, cooldownUntilMs = 0L)
            }
        }
    }

    fun clearAll() {
        records.clear()
        embedHostCooldowns.clear()
        loaded = true
        storage.clear()
    }

    fun rankCandidates(candidates: List<PlaybackSelection>, tier: NetworkTier): List<PlaybackSelection> {
        if (candidates.size <= 1) return candidates
        ensureLoaded()
        val hasHistory = hasRecordedHistory()
        if (!hasHistory && tier != NetworkTier.SLOW) return candidates

        val primary = candidates.first()
        val primaryCooldown = isInCooldown(primary.source.identity)
        val hasHealthyAlternative = candidates.drop(1).any { !isInCooldown(it.source.identity) }
        val pinPrimaryFirst = !primaryCooldown || !hasHealthyAlternative

        val animeSeries = primary.media.type == MediaType.TV && primary.media.isJapaneseAnime
        val indianTitle = primary.media.isIndianTitle
        val baselineOrder = candidates.withIndex().associate { it.value.source.identity to it.index }

        fun specialistGroup(provider: PlaybackProvider): Int = when {
            animeSeries -> if (provider.isAnimeNative) 0 else 1
            indianTitle -> when {
                provider.isIndianCatalogue -> 0
                provider == MobilePlaybackProvider.PUNKFLIX || provider == MobilePlaybackProvider.VIXSRC -> 0
                provider == MobilePlaybackProvider.FLIXER || provider == PlaybackProviderId.MOVIEPIRE ||
                    provider == PlaybackProviderId.CINEJOY -> 1
                else -> 2
            }
            else -> 0
        }

        fun latencyEstimate(provider: PlaybackProvider): Long {
            val measured = snapshot(provider)?.ewmaMs?.takeIf { it > 0L }
            if (measured != null) return measured
            return when (tier) {
                NetworkTier.SLOW -> when (provider.resolutionTier()) {
                    ProviderResolutionTier.LIGHTWEIGHT_HTTP -> 900L
                    ProviderResolutionTier.DIRECT_EMBED -> 2_200L
                    ProviderResolutionTier.CATALOGUE_SCRAPE -> 4_500L
                }
                NetworkTier.MODERATE, NetworkTier.FAST -> 2_500L
            }
        }

        val comparator = compareBy<PlaybackSelection>(
            { if (isInCooldown(it.source.identity)) 1 else 0 },
            { specialistGroup(it.source.identity) },
            { if (tier == NetworkTier.SLOW) it.source.identity.resolutionTier().ordinal else 0 },
            { latencyEstimate(it.source.identity) },
            { baselineOrder[it.source.identity] ?: Int.MAX_VALUE },
        )

        return if (pinPrimaryFirst) {
            listOf(primary) + candidates.drop(1).sortedWith(comparator)
        } else {
            candidates.sortedWith(comparator)
        }
    }

    fun rankServers(provider: PlaybackProvider, servers: List<String>): List<String> {
        if (servers.size <= 1) return servers
        ensureLoaded()
        val baseline = servers.withIndex().associate { it.value to it.index }
        return servers.sortedWith(
            compareBy<String>(
                { if (isInCooldown(provider, it)) 1 else 0 },
                { snapshot(provider, it)?.ewmaMs?.takeIf { ms -> ms > 0L } ?: 2_500L },
                { baseline[it] ?: Int.MAX_VALUE },
            ),
        )
    }

    private fun nextFailureState(old: ProviderHealthSnapshot, now: Long): ProviderHealthSnapshot {
        val nextFailures = old.consecutiveFailures + 1
        val cooldownDuration = when {
            nextFailures < 2 -> 0L
            nextFailures == 2 -> 30_000L
            nextFailures == 3 -> 120_000L
            else -> 300_000L
        }
        return old.copy(
            consecutiveFailures = nextFailures,
            cooldownUntilMs = if (cooldownDuration > 0L) now + cooldownDuration else old.cooldownUntilMs,
        )
    }

    private inline fun updateKey(key: String, crossinline transform: (ProviderHealthSnapshot) -> ProviderHealthSnapshot) {
        val updated = records.compute(key) { _, current -> transform(current ?: ProviderHealthSnapshot()) }
        if (updated != null) storage.save(key, encode(updated))
    }

    private fun key(provider: PlaybackProvider, server: String): String =
        if (server.isBlank()) provider.name else "${provider.name}|$server"

    private fun encode(snapshot: ProviderHealthSnapshot): String = listOf(
        snapshot.ewmaMs,
        snapshot.successes,
        snapshot.consecutiveFailures,
        snapshot.cooldownUntilMs,
        snapshot.lastSuccessAtMs,
    ).joinToString(",")

    private fun decode(raw: String): ProviderHealthSnapshot? {
        val parts = raw.split(',')
        if (parts.size != 5) return null
        return ProviderHealthSnapshot(
            ewmaMs = parts[0].toLongOrNull() ?: return null,
            successes = parts[1].toIntOrNull() ?: return null,
            consecutiveFailures = parts[2].toIntOrNull() ?: return null,
            cooldownUntilMs = parts[3].toLongOrNull() ?: return null,
            lastSuccessAtMs = parts[4].toLongOrNull() ?: return null,
        )
    }

    companion object {
        fun countsAsProviderFailure(error: Throwable): Boolean {
            if (error is ProviderItemUnavailable) return false
            if (error is SerienstreamVerificationRequired) return false
            if (error is DirectAudioLanguageMismatchException) return false
            if (error.message?.contains("Requested soundtrack unavailable", ignoreCase = true) == true) return false
            if (error is CancellationException && error !is TimeoutCancellationException) return false
            return true
        }
    }
}

internal object ProviderHealthTracker {
    @Volatile
    private var initialized = false

    val store = ProviderHealthStore()

    fun initialize(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            initialized = true
            val prefs = context.applicationContext.getSharedPreferences("provider-health-v1", Context.MODE_PRIVATE)
            store.attachStorageAsync(SharedPreferencesHealthStorage(prefs))
        }
    }

    fun recordSuccess(provider: PlaybackProvider, server: String = "", elapsedMs: Long) =
        store.recordSuccess(provider, server, elapsedMs)

    fun recordFailure(provider: PlaybackProvider, server: String = "", error: Throwable) =
        store.recordFailure(provider, server, error)

    fun resetCooldowns() = store.resetCooldowns()

    fun clearAll() = store.clearAll()

    fun rankCandidates(candidates: List<PlaybackSelection>, tier: NetworkTier): List<PlaybackSelection> =
        store.rankCandidates(candidates, tier)

    fun rankServers(provider: PlaybackProvider, servers: List<String>): List<String> =
        store.rankServers(provider, servers)
}
