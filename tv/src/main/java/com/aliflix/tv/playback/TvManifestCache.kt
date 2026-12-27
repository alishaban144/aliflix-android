package com.aliflix.tv.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.ByteArrayInputStream

/**
 * Bounded LRU in-memory cache holding recently pre-probed HLS manifests, init segments,
 * and AES-128 keys so Media3 starts playback in 0ms instead of re-fetching bytes discovery
 * just downloaded.
 *
 * Uses [System.nanoTime] by default so JVM unit tests run cleanly without Robolectric.
 */
internal class TvManifestCache(
    private val maxEntries: Int = 32,
    private val maxTotalBytes: Int = 4 * 1024 * 1024,
    private val ttlMs: Long = 60_000L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class Entry(
        val finalUrl: String,
        val bytes: ByteArray,
        val contentType: String,
        val expiresAtMs: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(maxEntries, 0.75f, true)
    private var totalBytes = 0

    fun put(requestedUrl: String, finalUrl: String, bytes: ByteArray, contentType: String = "") {
        if (requestedUrl.isBlank() || bytes.isEmpty() || bytes.size > maxTotalBytes) return
        val copy = bytes.copyOf()
        val expires = nowMs() + ttlMs
        synchronized(lock) {
            pruneExpiredLocked(nowMs())
            entries.remove(requestedUrl)?.let { old -> totalBytes -= old.bytes.size }
            while ((entries.size >= maxEntries || totalBytes + copy.size > maxTotalBytes) && entries.isNotEmpty()) {
                val it = entries.entries.iterator()
                val oldest = it.next()
                totalBytes -= oldest.value.bytes.size
                it.remove()
            }
            entries[requestedUrl] = Entry(finalUrl.ifBlank { requestedUrl }, copy, contentType, expires)
            totalBytes += copy.size
        }
    }

    fun get(requestedUrl: String): Entry? {
        if (requestedUrl.isBlank()) return null
        val now = nowMs()
        synchronized(lock) {
            val entry = entries[requestedUrl] ?: return null
            if (now >= entry.expiresAtMs) {
                entries.remove(requestedUrl)
                totalBytes -= entry.bytes.size
                return null
            }
            return entry
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            totalBytes = 0
        }
    }

    private fun pruneExpiredLocked(now: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            if (now >= entry.expiresAtMs) {
                totalBytes -= entry.bytes.size
                it.remove()
            }
        }
    }

    companion object {
        val shared = TvManifestCache()
    }
}

@UnstableApi
internal class CachedResourceDataSource(
    private val upstream: DataSource,
    private val cache: TvManifestCache,
) : DataSource {
    private var buffered: ByteArrayInputStream? = null
    private var resolvedUri: Uri? = null
    private var resolvedHeaders: Map<String, List<String>> = emptyMap()
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()) {
            val hit = cache.get(dataSpec.uri.toString())
            if (hit != null) {
                buffered = ByteArrayInputStream(hit.bytes)
                resolvedUri = Uri.parse(hit.finalUrl)
                resolvedHeaders = if (hit.contentType.isNotBlank()) {
                    mapOf("Content-Type" to listOf(hit.contentType))
                } else {
                    emptyMap()
                }
                return hit.bytes.size.toLong()
            }
        }
        upstreamOpen = true
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val stream = buffered
        if (stream != null) return stream.read(buffer, offset, length)
        return upstream.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = resolvedUri ?: upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (buffered != null) resolvedHeaders else upstream.responseHeaders

    override fun close() {
        buffered?.close()
        buffered = null
        resolvedUri = null
        resolvedHeaders = emptyMap()
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
    }
}
