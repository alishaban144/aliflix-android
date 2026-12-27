package com.aliflix.tv.playback

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared HTTP/2 + TLS connection pool for TV stream discovery and Media3 playback.
 * Media3 uses [streamingClient] with `callTimeout = 0` so long segments/MP4s never abort mid-read
 * while still reusing warm connections created during discovery and pre-probing.
 */
internal object TvPlaybackHttp {
    val pool = ConnectionPool(16, 5, TimeUnit.MINUTES)

    // Evict idle streaming sockets after 25s so stale CDN keep-alive connections never cause EOF stalls.
    private val streamingPool = ConnectionPool(8, 25, TimeUnit.SECONDS)

    fun evictStreamingConnections() {
        dispatcher.executorService.execute {
            runCatching { streamingPool.evictAll() }
        }
    }

    val dispatcher = Dispatcher().apply {
        maxRequests = 48
        maxRequestsPerHost = 12
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(pool)
        .dispatcher(dispatcher)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    val streamingClient: OkHttpClient = client.newBuilder()
        .connectionPool(streamingPool)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    val cineJoyClient: OkHttpClient = client.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
}
