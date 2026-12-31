package com.aliflix.app.player

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Shared HTTP/2 + TLS connection pool for pure-HTTP provider catalogues across Phone (`:app`) and TV (`:tv`).
 *
 * Replaces per-catalogue raw `HttpURLConnection` fixed thread pools with one bounded OkHttp [Dispatcher]
 * and [ConnectionPool], ensuring:
 *  - HTTP/2 multiplexing & TLS session reuse across concurrent provider races
 *  - Cooperative coroutine cancellation via `call.cancel()` so losing races drop sockets immediately
 *  - Strict response body closing and bounded byte ceilings so stalled/oversized responses never OOM
 */
data class SharedHttpResponse(
    val status: Int,
    val finalUrl: String,
    val contentType: String,
    val bytes: ByteArray,
    val locationHeader: String? = null,
    val setCookies: List<String> = emptyList(),
)

class SharedHttpStatusException(
    val status: Int,
    val host: String,
) : IOException("Provider HTTP $status on $host")

/** Thread-safe bounded in-memory [CookieJar] for origin-scoped CSRF/session cookies (TV & JVM). */
class InMemorySessionCookieJar(private val maxCookies: Int = 256) : CookieJar {
    private val store = LinkedHashMap<String, Cookie>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val now = System.currentTimeMillis()
        val it = store.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.expiresAt < now) it.remove()
        }
        for (cookie in cookies) {
            val key = "${cookie.domain}|${cookie.path}|${cookie.name}"
            store.remove(key)
            if (cookie.expiresAt >= now) {
                store[key] = cookie
            }
        }
        while (store.size > maxCookies) {
            val oldest = store.entries.firstOrNull()?.key ?: break
            store.remove(oldest)
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        val matched = mutableListOf<Cookie>()
        val it = store.entries.iterator()
        while (it.hasNext()) {
            val cookie = it.next().value
            if (cookie.expiresAt < now) {
                it.remove()
            } else if (cookie.matches(url)) {
                matched += cookie
            }
        }
        return matched
    }

    @Synchronized
    fun clear() {
        store.clear()
    }
}

object SharedCatalogueHttp {
    val connectionPool = ConnectionPool(16, 5, TimeUnit.MINUTES)

    val dispatcher = Dispatcher().apply {
        maxRequests = 48
        maxRequestsPerHost = 12
    }

    /** Primary HTTP/2 catalogue client with standard redirect following. */
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(connectionPool)
        .dispatcher(dispatcher)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    /** Redirect-manual client sharing the exact same [connectionPool] and [dispatcher] for strict origin-validated redirects. */
    val noRedirectClient: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun clientWithTimeouts(
        base: OkHttpClient = client,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        callTimeoutMs: Int = 0,
    ): OkHttpClient = base.newBuilder()
        .connectTimeout(connectTimeoutMs.coerceAtLeast(1_000).toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs.coerceAtLeast(1_000).toLong(), TimeUnit.MILLISECONDS)
        .callTimeout(callTimeoutMs.coerceAtLeast(0).toLong(), TimeUnit.MILLISECONDS)
        .build()

    /**
     * Executes [request] asynchronously on OkHttp's shared dispatcher and wires coroutine cancellation
     * directly to [Call.cancel]. Always closes the underlying [Response] cleanly.
     */
    suspend fun execute(
        request: Request,
        okHttpClient: OkHttpClient = client,
        maxBytes: Int = 8 * 1024 * 1024,
        allowRedirectStatus: Boolean = false,
        onRttMs: ((Long) -> Unit)? = null,
        onTransfer: ((bytes: Long, elapsedMs: Long) -> Unit)? = null,
    ): SharedHttpResponse = suspendCancellableCoroutine { continuation ->
        val startedNs = System.nanoTime()
        val call = okHttpClient.newCall(request)
        continuation.invokeOnCancellation {
            call.cancel()
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                if (call.isCanceled()) {
                    continuation.resumeWithException(CancellationException("HTTP call cancelled", e))
                } else {
                    continuation.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { res ->
                        onRttMs?.invoke((System.nanoTime() - startedNs) / 1_000_000L)
                        val status = res.code
                        val finalUrl = res.request.url.toString()
                        val setCookies = res.headers("Set-Cookie")
                        val location = res.header("Location")
                        val contentType = res.header("Content-Type").orEmpty()
                        if (allowRedirectStatus && status in 300..399) {
                            if (continuation.isActive) {
                                continuation.resume(
                                    SharedHttpResponse(
                                        status = status,
                                        finalUrl = finalUrl,
                                        contentType = contentType,
                                        bytes = ByteArray(0),
                                        locationHeader = location,
                                        setCookies = setCookies,
                                    ),
                                )
                            }
                            return
                        }
                        if (status !in 200..299) {
                            throw SharedHttpStatusException(status, res.request.url.host)
                        }
                        val bodyStartNs = System.nanoTime()
                        val body = res.body
                        val bytes = if (body == null) {
                            ByteArray(0)
                        } else {
                            body.byteStream().use { input ->
                                val out = ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                while (true) {
                                    if (!continuation.isActive) {
                                        call.cancel()
                                        return
                                    }
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (out.size() + count > maxBytes) {
                                        throw IOException("HTTP response exceeds $maxBytes byte limit")
                                    }
                                    out.write(buffer, 0, count)
                                }
                                out.toByteArray()
                            }
                        }
                        onTransfer?.invoke(bytes.size.toLong(), (System.nanoTime() - bodyStartNs) / 1_000_000L)
                        if (continuation.isActive) {
                            continuation.resume(
                                SharedHttpResponse(
                                    status = status,
                                    finalUrl = finalUrl,
                                    contentType = contentType,
                                    bytes = bytes,
                                    locationHeader = location,
                                    setCookies = setCookies,
                                ),
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    if (continuation.isActive) continuation.resumeWithException(cancelled)
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        })
    }
}
