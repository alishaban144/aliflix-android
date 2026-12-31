package com.aliflix.app.player

import com.aliflix.app.model.*
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class PlaybackRouteStoreTest {
    @Test fun successfulMovieAndEpisodeRoutesSurviveNewStoreInstances() {
        val directory = Files.createTempDirectory("routes").toFile()
        try {
            val movie = PlaybackSelection(Media(17, MediaType.MOVIE, "Same Name"))
            val series = PlaybackSelection(Media(17, MediaType.TV, "Same Name"), seasonNumber = 2, episodeNumber = 4)
            val next = series.copy(episodeNumber = 5)
            val request = NativePlaybackRequest("https://video.example/movie.m3u8", "application/x-mpegURL",
                "https://video.example/", "test", "session=x", "Same Name", 0, true)
            PlaybackRouteStore(directory) { 1000 }.save(movie, "Vid", request)
            PlaybackRouteStore(directory) { 1000 }.save(series, "Mist", request.copy(url = "https://video.example/episode.m3u8"))
            val reloaded = PlaybackRouteStore(directory) { 2000 }
            assertEquals("Vid", reloaded.load(movie)?.server)
            assertEquals("Mist", reloaded.load(series)?.server)
            assertEquals("session=x", reloaded.load(series)?.request?.cookie)
            assertNull(reloaded.load(next))
            val expired = PlaybackRouteStore(directory) { PlaybackRouteStore.DIRECT_STREAM_MAX_AGE_MS + 2000 }
            assertEquals("Mist", expired.load(series)?.server)
            assertNull(expired.load(series)?.request)
            reloaded.invalidateStream(movie)
            assertNull(reloaded.load(movie)?.request)
            assertEquals("Vid", reloaded.load(movie)?.server)
        } finally { directory.deleteRecursively() }
    }

    @Test fun directStreamUrlRespectsShorterCapAndSignedTokenExpiryQueryParams() {
        assertEquals(20L * 60 * 1000, PlaybackRouteStore.DIRECT_STREAM_MAX_AGE_MS)
        val directory = Files.createTempDirectory("routes-ttl").toFile()
        try {
            val movie = PlaybackSelection(Media(14024, MediaType.MOVIE, "Raise Your Voice"))
            val savedAtMs = 1_800_000_000_000L
            val tokenExpirySec = 1_800_000_300L // +5 minutes
            val signedRequest = NativePlaybackRequest(
                "https://cdn.example/stream/master.m3u8?exp=$tokenExpirySec&e=1",
                "application/x-mpegURL",
                "https://flixer.gd/",
                "test",
                "",
                "Raise Your Voice",
                0,
                true,
            )
            PlaybackRouteStore(directory) { savedAtMs }.save(movie, "Flixer", signedRequest)

            // Before safety margin (3 minutes in): direct stream is still valid.
            val fresh = PlaybackRouteStore(directory) { savedAtMs + 180_000L }.load(movie)
            assertEquals("Flixer", fresh?.server)
            assertNotNull(fresh?.request)

            // Within 60s safety margin before token expiry: direct request expires, server hint stays.
            val nearExpiry = PlaybackRouteStore(directory) { savedAtMs + 250_000L }.load(movie)
            assertEquals("Flixer", nearExpiry?.server)
            assertNull(nearExpiry?.request)

            // Non-timestamp params like e=1 are ignored, while millis timestamps are parsed too.
            assertNull(PlaybackRouteStore.extractTokenExpiryMillis("https://cdn.example/m.m3u8?e=1&s=2"))
            assertEquals(
                1_800_000_600_000L,
                PlaybackRouteStore.extractTokenExpiryMillis("https://cdn.example/m.m3u8?expires=1800000600000"),
            )
        } finally { directory.deleteRecursively() }
    }

    @Test fun concurrentSaveInvalidateAndLoadNeverCorruptRouteFile() {
        val directory = Files.createTempDirectory("routes-concurrent").toFile()
        try {
            val movie = PlaybackSelection(Media(14024, MediaType.MOVIE, "Raise Your Voice"))
            val store = PlaybackRouteStore(directory) { 1_800_000_000_000L }
            val request = NativePlaybackRequest(
                "https://cdn.example/stream/master.m3u8",
                "application/x-mpegURL",
                "https://flixer.gd/",
                "test",
                "",
                "Raise Your Voice",
                0,
                true,
            )
            store.save(movie, "Flixer", request)
            val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
            val threads = (0 until 4).map { worker ->
                Thread {
                    runCatching {
                        repeat(50) { i ->
                            when ((worker + i) % 3) {
                                0 -> store.save(movie, "Flixer", request)
                                1 -> store.invalidateStream(movie)
                                else -> {
                                    val loaded = store.load(movie)
                                    assertNotNull("Route file corrupted during concurrent write", loaded)
                                    assertEquals("Flixer", loaded?.server)
                                }
                            }
                        }
                    }.onFailure { errors.add(it) }
                }
            }
            threads.forEach(Thread::start)
            threads.forEach(Thread::join)
            assertTrue("Concurrent route access errors: $errors", errors.isEmpty())
            val finalRoute = store.load(movie)
            assertNotNull(finalRoute)
            assertEquals("Flixer", finalRoute?.server)
        } finally { directory.deleteRecursively() }
    }

    @Test fun playerLevelGestureCoversPortraitAndFullscreenSurfaces() {
        fun allowed(x: Float, y: Float, width: Float, height: Float) =
            playerLevelGestureAllowed(x, y, width, height, 28f)

        assertFalse(allowed(28f, 500f, 1000f, 1800f))
        assertTrue(allowed(29f, 500f, 1000f, 1800f))
        assertTrue(allowed(500f, 900f, 1000f, 1800f))
        assertTrue(allowed(971f, 1700f, 1000f, 1800f))
        // Only the side margins are excluded; the gesture surface spans the full height.
        assertTrue(allowed(500f, 1772f, 1000f, 1800f))

        assertTrue(allowed(40f, 28f, 1800f, 1000f))
        assertTrue(allowed(40f, 29f, 1800f, 1000f))
        assertTrue(allowed(900f, 500f, 1800f, 1000f))
        assertTrue(allowed(1759f, 971f, 1800f, 1000f))
        assertFalse(allowed(1772f, 500f, 1800f, 1000f))
    }

    @Test fun playerLevelGestureRespectsSystemInsets() {
        assertTrue(playerLevelGestureAllowed(50f, 500f, 1000f, 1800f, 28f, leftInset = 48f))
        assertFalse(playerLevelGestureAllowed(47f, 500f, 1000f, 1800f, 28f, leftInset = 48f))
        assertTrue(playerLevelGestureAllowed(949f, 500f, 1000f, 1800f, 28f, rightInset = 48f))
        assertFalse(playerLevelGestureAllowed(965f, 500f, 1000f, 1800f, 28f, rightInset = 48f))
        // Vertical system insets no longer shrink the gesture surface.
        assertTrue(playerLevelGestureAllowed(500f, 60f, 1000f, 1800f, 28f, topInset = 48f))
        assertTrue(playerLevelGestureAllowed(500f, 47f, 1000f, 1800f, 28f, topInset = 48f))
        assertTrue(playerLevelGestureAllowed(500f, 1772f, 1000f, 1800f, 28f, bottomInset = 48f))
    }
}
