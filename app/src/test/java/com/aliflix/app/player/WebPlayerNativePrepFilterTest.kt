package com.aliflix.app.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebPlayerNativePrepFilterTest {
    @Test
    fun blocksDecorativeAssetsFontsAndTelemetryDuringNativePreparation() {
        val blocked = listOf(
            "https://image.tmdb.org/t/p/w500/poster.jpg" to emptyMap(),
            "https://fonts.googleapis.com/css2?family=Inter" to emptyMap(),
            "https://fonts.gstatic.com/s/inter/v18/font.woff2" to emptyMap(),
            "https://static.cloudflareinsights.com/beacon.min.js" to emptyMap(),
            "https://flagcdn.com/w40/us.png" to emptyMap(),
            "https://cdn.example/poster.webp" to mapOf("Sec-Fetch-Dest" to "image"),
            "https://cdn.example/font.ttf" to mapOf("sec-fetch-dest" to "FONT"),
            "https://cdn.example/site.webmanifest" to mapOf("Sec-Fetch-Dest" to "manifest"),
        )
        blocked.forEach { (url, headers) ->
            assertTrue(url, PlaybackNavigationPolicy.isNonEssentialNativePreparationRequest(url, headers))
        }
    }

    @Test
    fun neverBlocksVideoManifestsScriptsFetchOrDisguisedMediaSegments() {
        val allowed = listOf(
            "https://cdn.example/stream/master.m3u8" to mapOf("Sec-Fetch-Dest" to "empty"),
            "https://cdn.example/stream/seg001.ts" to mapOf("Sec-Fetch-Dest" to "empty"),
            "https://cdn.example/stream/chunk001.m4s" to emptyMap(),
            // Many HLS hosts disguise video transport segments as .png/.jpg/.webp via fetch/XHR.
            "https://cdn.example/stream/seg001.png" to mapOf("Sec-Fetch-Dest" to "empty"),
            "https://cdn.example/stream/seg002.jpg" to emptyMap(),
            "https://player.cinezo.live/assets/index.js" to mapOf("Sec-Fetch-Dest" to "script"),
            "https://api.wing.st/g?t=abc" to mapOf("Sec-Fetch-Dest" to "empty"),
        )
        allowed.forEach { (url, headers) ->
            assertFalse(url, PlaybackNavigationPolicy.isNonEssentialNativePreparationRequest(url, headers))
        }
    }
}
