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
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    val cineJoyClient: OkHttpClient = client.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
}
