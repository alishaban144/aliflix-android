package com.aliflix.tv.playback

import com.aliflix.app.player.SharedCatalogueHttp
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared HTTP/2 + TLS connection pool for TV stream discovery and Media3 playback.
 * Reuses [SharedCatalogueHttp]'s pool and dispatcher for discovery while keeping Media3's
 * [streamingClient] on a dedicated 25 s idle pool so stale CDN keep-alives can be evicted cleanly.
 */
internal object TvPlaybackHttp {
    val pool: ConnectionPool = SharedCatalogueHttp.connectionPool

    fun evictStreamingConnections() = SharedCatalogueHttp.evictStreamingConnections()

    val dispatcher: Dispatcher = SharedCatalogueHttp.dispatcher

    val client: OkHttpClient = SharedCatalogueHttp.client.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    val streamingClient: OkHttpClient = SharedCatalogueHttp.streamingClient

    val cineJoyClient: OkHttpClient = client.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
}
