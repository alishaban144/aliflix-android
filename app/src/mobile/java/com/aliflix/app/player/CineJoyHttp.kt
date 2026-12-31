package com.aliflix.app.player

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Shared HTTP/2 OkHttp client for CineJoy catalogue & enc-dec requests.
 * Cancelling a losing server closes its socket immediately instead of delaying the winning stream.
 */
internal object CineJoyHttp {
    private val jsonMediaType = "application/json".toMediaType()
    private val formMediaType = "application/x-www-form-urlencoded".toMediaType()

    suspend fun request(url: String, userAgent: String, body: ByteArray? = null, json: Boolean = false): ByteArray {
        val config = NetworkPlaybackProfile.current()
        val isEncDec = url.startsWith("https://enc-dec.app/")
        val connectTimeout = if (isEncDec) config.httpConnectTimeoutMs.coerceAtMost(5_000) else config.httpConnectTimeoutMs
        val readTimeout = if (isEncDec) {
            if (config.tier == NetworkTier.SLOW) 8_000 else 5_500
        } else {
            config.httpReadTimeoutMs.coerceAtLeast(8_000)
        }
        val client = SharedCatalogueHttp.clientWithTimeouts(
            base = SharedCatalogueHttp.client,
            connectTimeoutMs = connectTimeout,
            readTimeoutMs = readTimeout,
        )
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Accept", "*/*")
            .header("Origin", CineJoyNativeCatalog.REFERER.trimEnd('/'))
            .header("Referer", CineJoyNativeCatalog.REFERER)
            .header("User-Agent", userAgent)
        if (body != null) {
            reqBuilder.post(body.toRequestBody(if (json) jsonMediaType else formMediaType))
        }
        return try {
            SharedCatalogueHttp.execute(
                request = reqBuilder.build(),
                okHttpClient = client,
                maxBytes = 8 * 1024 * 1024,
                onRttMs = NetworkPlaybackProfile::recordRtt,
                onTransfer = NetworkPlaybackProfile::recordTransfer,
            ).bytes
        } catch (http: SharedHttpStatusException) {
            error("CineJoy catalogue HTTP ${http.status}")
        }
    }
}
