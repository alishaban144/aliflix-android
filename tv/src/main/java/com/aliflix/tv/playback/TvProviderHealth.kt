package com.aliflix.tv.playback

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.net.URI
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

internal data class TvHealthSnapshot(
    val ewmaMs: Long = 0L,
    val successes: Int = 0,
    val consecutiveFailures: Int = 0,
    val cooldownUntilMs: Long = 0L,
)

internal interface TvHealthStorage {
    fun loadAll(): Map<String, String>
    fun save(key: String, value: String)
    fun clear()
}

internal class InMemoryTvHealthStorage : TvHealthStorage {
    private val map = ConcurrentHashMap<String, String>()
    override fun loadAll(): Map<String, String> = map.toMap()
    override fun save(key: String, value: String) {
        map[key] = value
    }

    override fun clear() {
        map.clear()
    }
}

private class PrefsTvHealthStorage(private val prefs: SharedPreferences) : TvHealthStorage {
    override fun loadAll(): Map<String, String> = prefs.all.mapNotNull { (k, v) ->
        (v as? String)?.let { k to it }
    }.toMap()

    override fun save(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }
}

/**
 * Persistent provider/server/embed-host health tracker for standalone TV playback.
 * Mirrors phone ProviderHealthStore with EWMA latency and exponential cooldowns (30s -> 120s -> 300s).
 */
internal class TvProviderHealthStore(
    @Volatile private var storage: TvHealthStorage = InMemoryTvHealthStorage(),
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val records = ConcurrentHashMap<String, TvHealthSnapshot>()
    private val embedCooldowns = ConcurrentHashMap<String, Long>()
    @Volatile private var loaded = false

    fun attachStorageAsync(newStorage: TvHealthStorage) {
        if (storage === newStorage) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            attachStorage(newStorage)
        }
    }

    @Synchronized
    fun attachStorage(newStorage: TvHealthStorage) {
        if (storage === newStorage) return
        val pending = records.toMap()
        storage = newStorage
        loaded = false
        records.clear()
        ensureLoaded()
        pending.forEach { (k, v) ->
            records[k] = v
            newStorage.save(k, encode(v))
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            storage.loadAll().forEach { (k, v) -> decode(v)?.let { records[k] = it } }
            loaded = true
        }
    }

    fun snapshot(label: String): TvHealthSnapshot? {
        ensureLoaded()
        return records[label]
    }

    fun isInCooldown(label: String): Boolean =
        (snapshot(label)?.cooldownUntilMs ?: 0L) > nowMs()

    fun recordSuccess(label: String, elapsedMs: Long, embedUrl: String = "", titleKey: String = "") {
        if (label.isBlank()) return
        ensureLoaded()
        val sample = elapsedMs.coerceAtLeast(1L)
        val updated = records.compute(label) { _, prev ->
            val old = prev ?: TvHealthSnapshot()
            old.copy(
                ewmaMs = if (old.ewmaMs <= 0L) sample else (old.ewmaMs * 65L + sample * 35L) / 100L,
                successes = old.successes + 1,
                consecutiveFailures = 0,
                cooldownUntilMs = 0L,
            )
        }
        if (updated != null) storage.save(label, encode(updated))
        if (embedUrl.isNotBlank() && titleKey.isNotBlank()) {
            hostOf(embedUrl)?.let { embedCooldowns.remove("$titleKey|$it") }
        }
    }

    fun recordFailure(label: String, error: Throwable? = null, embedUrl: String = "", titleKey: String = "") {
        if (label.isBlank()) return
        if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) return
        ensureLoaded()
        val now = nowMs()
        val updated = records.compute(label) { _, prev ->
            val old = prev ?: TvHealthSnapshot()
            val nextFailures = old.consecutiveFailures + 1
            val cooldown = when {
                nextFailures < 2 -> 0L
                nextFailures == 2 -> 30_000L
                nextFailures == 3 -> 120_000L
                else -> 300_000L
            }
            old.copy(
                consecutiveFailures = nextFailures,
                cooldownUntilMs = if (cooldown > 0L) now + cooldown else old.cooldownUntilMs,
            )
        }
        if (updated != null) storage.save(label, encode(updated))
        if (embedUrl.isNotBlank() && titleKey.isNotBlank()) {
            hostOf(embedUrl)?.let { embedCooldowns["$titleKey|$it"] = now + 180_000L }
        }
    }

    fun isEmbedInCooldown(embedUrl: String, titleKey: String): Boolean {
        if (embedUrl.isBlank() || titleKey.isBlank()) return false
        val host = hostOf(embedUrl) ?: return false
        val key = "$titleKey|$host"
        val until = embedCooldowns[key] ?: return false
        return if (until > nowMs()) true else {
            embedCooldowns.remove(key)
            false
        }
    }

    fun rankScore(label: String, preferred: String?, lastSuccess: String, embedUrl: String = "", titleKey: String = ""): Long {
        val cooldown = isInCooldown(label) || isEmbedInCooldown(embedUrl, titleKey)
        val snap = snapshot(label)
        val latency = snap?.ewmaMs?.takeIf { it > 0L } ?: 2_500L
        return when {
            cooldown -> 1_000_000L + latency
            label == lastSuccess -> latency.coerceAtMost(25_000L)
            !preferred.isNullOrBlank() && label.startsWith(preferred, ignoreCase = true) -> 50_000L + latency
            (snap?.successes ?: 0) > 0 && snap?.consecutiveFailures == 0 -> 75_000L + latency.coerceAtMost(20_000L)
            else -> 100_000L + latency
        }
    }

    fun resetCooldowns() {
        ensureLoaded()
        embedCooldowns.clear()
        records.keys.toList().forEach { key ->
            val updated = records.compute(key) { _, prev ->
                val old = prev ?: return@compute null
                if (old.consecutiveFailures == 0 && old.cooldownUntilMs == 0L) old
                else old.copy(consecutiveFailures = 0, cooldownUntilMs = 0L)
            }
            if (updated != null) storage.save(key, encode(updated))
        }
    }

    fun clearAll() {
        records.clear()
        embedCooldowns.clear()
        loaded = true
        storage.clear()
    }

    private fun hostOf(url: String): String? = runCatching {
        URI(url).host?.lowercase()?.removePrefix("www.")?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun encode(s: TvHealthSnapshot): String =
        "${s.ewmaMs},${s.successes},${s.consecutiveFailures},${s.cooldownUntilMs}"

    private fun decode(raw: String): TvHealthSnapshot? {
        val p = raw.split(',')
        if (p.size != 4) return null
        return TvHealthSnapshot(
            ewmaMs = p[0].toLongOrNull() ?: return null,
            successes = p[1].toIntOrNull() ?: return null,
            consecutiveFailures = p[2].toIntOrNull() ?: return null,
            cooldownUntilMs = p[3].toLongOrNull() ?: return null,
        )
    }
}

internal object TvProviderHealth {
    @Volatile private var initialized = false
    val store = TvProviderHealthStore()

    fun initialize(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            initialized = true
            val prefs = context.applicationContext.getSharedPreferences("tv-provider-health", Context.MODE_PRIVATE)
            store.attachStorageAsync(PrefsTvHealthStorage(prefs))
        }
    }
}
