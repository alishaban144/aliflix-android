package com.aliflix.app.player

import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.Request

/**
 * Shared HTTP/2 OkHttp client for anime catalogue requests.
 * A losing catalogue request closes immediately via `call.cancel()`, so the winning video's
 * startup never waits for a blocked mirror's read timeout. No cookies/accounts.
 */
internal object AnimeCatalogueHttp {
    data class Response(val bytes: ByteArray, val contentType: String, val finalUrl: String = "")

    suspend fun get(url: String, userAgent: String, referer: String): Response {
        try {
            return request(url, userAgent, referer)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!animeCatalogueShouldRetry(error)) throw error
            // One bounded retry recovers a transient catalogue failure without
            // discarding every server or asking the viewer to start again.
            android.util.Log.d(
                "AliflixAnime",
                "catalogue_retry:${error.javaClass.simpleName}:${(error as? AnimeCatalogueHttpException)?.status ?: 0}",
            )
            delay(200)
            return request(url, userAgent, referer)
        }
    }

    private suspend fun request(url: String, userAgent: String, referer: String): Response {
        val config = NetworkPlaybackProfile.current()
        val client = SharedCatalogueHttp.clientWithTimeouts(
            base = SharedCatalogueHttp.client,
            connectTimeoutMs = config.httpConnectTimeoutMs,
            readTimeoutMs = config.httpReadTimeoutMs.coerceAtLeast(8_000),
        )
        val req = Request.Builder()
            .url(url)
            .header("Accept", "*/*")
            .header("Referer", referer)
            .header("User-Agent", userAgent)
            .build()
        return try {
            val res = SharedCatalogueHttp.execute(
                request = req,
                okHttpClient = client,
                maxBytes = 8 * 1024 * 1024,
                onRttMs = NetworkPlaybackProfile::recordRtt,
                onTransfer = NetworkPlaybackProfile::recordTransfer,
            )
            Response(res.bytes, res.contentType, res.finalUrl.ifBlank { url })
        } catch (http: SharedHttpStatusException) {
            throw AnimeCatalogueHttpException(http.status)
        }
    }
}

internal class AnimeCatalogueHttpException(val status: Int) : IOException("Anime catalogue HTTP $status")
internal fun animeCatalogueShouldRetry(error: Exception): Boolean = when (error) {
    is AnimeCatalogueHttpException -> error.status == 408 || error.status == 429 || error.status in 500..599
    is IOException -> true
    else -> false
}
