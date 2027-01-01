package com.aliflix.app.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener

/**
 * Wraps an HTTP [DataSource.Factory] with automatic `403`/`429` Referer/Origin header fallback
 * (`FULL_REFERER` -> `ORIGIN_ONLY_REFERER` -> `NO_REFERER`) and per-host caching in
 * [PlaybackNavigationPolicy]. Callers should omit `Referer`/`Origin` from the underlying factory's
 * default request properties so each retry cleanly controls those two headers while retaining
 * `User-Agent`, `Cookie`, `Range`, and any other request headers.
 */
@UnstableApi
class AdaptiveHeaderHttpDataSource(
    private val upstreamFactory: DataSource.Factory,
    private val refererProvider: () -> String,
) : DataSource {
    private var activeUpstream: DataSource? = null
    private val listeners = linkedSetOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        if (listeners.add(transferListener)) {
            activeUpstream?.addTransferListener(transferListener)
        }
    }

    override fun open(dataSpec: DataSpec): Long {
        closeActive()
        val url = dataSpec.uri.toString()
        val referer = refererProvider().trim()
        val modes = PlaybackNavigationPolicy.fallbackStreamHeaderModes(url, referer)
        val baseHeaders = dataSpec.httpRequestHeaders.filterKeys {
            !it.equals("Referer", ignoreCase = true) && !it.equals("Origin", ignoreCase = true)
        }
        var firstAuthOrRateError: HttpDataSource.InvalidResponseCodeException? = null
        for ((index, mode) in modes.withIndex()) {
            val modeHeaders = PlaybackNavigationPolicy.streamRequestHeadersForMode(referer, mode)
            val attemptSpec = dataSpec.withRequestHeaders(baseHeaders + modeHeaders)
            val candidate = upstreamFactory.createDataSource()
            listeners.forEach(candidate::addTransferListener)
            try {
                val length = candidate.open(attemptSpec)
                activeUpstream = candidate
                if (index > 0) {
                    PlaybackNavigationPolicy.rememberStreamHeaderMode(url, mode, referer)
                    val finalUrl = candidate.uri?.toString().orEmpty()
                    if (finalUrl.isNotBlank() && finalUrl != url) {
                        PlaybackNavigationPolicy.rememberStreamHeaderMode(finalUrl, mode, referer)
                    }
                }
                return length
            } catch (error: HttpDataSource.InvalidResponseCodeException) {
                runCatching { candidate.close() }
                val hasRetryAfter = error.headerFields.entries.any { (k, v) ->
                    k.equals("Retry-After", ignoreCase = true) && v.any { it.isNotBlank() }
                }
                val retryable = error.responseCode == 403 || (error.responseCode == 429 && !hasRetryAfter)
                if (!retryable) {
                    // Never mask a downstream non-auth response (e.g., 502/503/504 after passing 403) with a stale 403.
                    throw error
                }
                if (firstAuthOrRateError == null) firstAuthOrRateError = error
                if (index == modes.lastIndex) {
                    throw firstAuthOrRateError
                }
            } catch (other: Throwable) {
                runCatching { candidate.close() }
                throw other
            }
        }
        throw firstAuthOrRateError ?: IllegalStateException("No stream header mode available")
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        checkNotNull(activeUpstream) { "DataSource is not open" }.read(buffer, offset, length)

    override fun getUri(): Uri? = activeUpstream?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        activeUpstream?.responseHeaders.orEmpty()

    override fun close() {
        closeActive()
    }

    private fun closeActive() {
        val prev = activeUpstream
        activeUpstream = null
        prev?.close()
    }

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val refererProvider: () -> String,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            AdaptiveHeaderHttpDataSource(upstreamFactory, refererProvider)
    }
}
