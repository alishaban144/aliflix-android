package com.aliflix.app.player

import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Cancelling a losing server closes its socket instead of delaying the winning stream. */
internal object CineJoyHttp {
    private val executor = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "cinejoy-catalogue").apply { isDaemon = true }
    }

    suspend fun request(url: String, userAgent: String, body: ByteArray? = null, json: Boolean = false): ByteArray =
        suspendCancellableCoroutine { continuation ->
            val config = NetworkPlaybackProfile.current()
            val isEncDec = url.startsWith("https://enc-dec.app/")
            val startedNs = System.nanoTime()
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = if (body == null) "GET" else "POST"
                connectTimeout = if (isEncDec) config.httpConnectTimeoutMs.coerceAtMost(5_000) else config.httpConnectTimeoutMs
                readTimeout = if (isEncDec) {
                    if (config.tier == NetworkTier.SLOW) 8_000 else 5_500
                } else {
                    config.httpReadTimeoutMs.coerceAtLeast(8_000)
                }
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Origin", CineJoyNativeCatalog.REFERER.trimEnd('/'))
                setRequestProperty("Referer", CineJoyNativeCatalog.REFERER)
                setRequestProperty("User-Agent", userAgent)
                if (json) setRequestProperty("Content-Type", "application/json")
                doOutput = body != null
            }
            val task = executor.submit {
                try {
                    if (!continuation.isActive) return@submit
                    body?.let { connection.outputStream.use { output -> output.write(it) } }
                    val code = connection.responseCode
                    NetworkPlaybackProfile.recordRtt((System.nanoTime() - startedNs) / 1_000_000L)
                    check(code in 200..299) { "CineJoy catalogue HTTP $code" }
                    val bodyStartNs = System.nanoTime()
                    val bytes = connection.inputStream.use { it.readBytes() }
                    NetworkPlaybackProfile.recordTransfer(bytes.size.toLong(), (System.nanoTime() - bodyStartNs) / 1_000_000L)
                    continuation.resume(bytes)
                } catch (error: Exception) {
                    continuation.resumeWithException(error)
                } finally {
                    connection.disconnect()
                }
            }
            continuation.invokeOnCancellation {
                task.cancel(true)
                connection.disconnect()
            }
        }
}
