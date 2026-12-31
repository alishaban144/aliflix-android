package com.aliflix.app.player

import com.aliflix.app.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DetailPreloadStoreTest {
    private val selection = PlaybackSelection(Media(86340, MediaType.TV, "Undone"), 1, 1,
        availableEpisodes = listOf(Episode(1, 1, "First"), Episode(1, 2, "Next")),
        source = PlaybackSource(MobilePlaybackProvider.FLIXER))
    private fun session() = DetailPreloadStore.Session(selection, 0, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        .also { it.result = CompletableDeferred(); DetailPreloadStore.current = it }
    @After fun clear() {
        DetailPreloadStore.current?.cancel(); DetailPreloadStore.claimed?.cancel()
        DetailPreloadStore.current = null; DetailPreloadStore.claimed = null
    }
    @Test fun playTransfersUnfinishedWorkAndRetainsTheWinningProvidersMetadata() = runBlocking {
        val session = session()
        claimDetailPreload(selection)
        assertTrue(session.transferred)
        assertNull(DetailPreloadStore.current)
        val winner = selection.copy(source = PlaybackSource(PlaybackProviderId.CINEJOY))
        val request = NativePlaybackRequest("https://fixture.test/video.m3u8", "application/x-mpegURL",
            "https://fixture.test/", "fixture-agent", "session=winner", "Undone", 0, false,
            selectionJson = winner.nativeJson())
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { DetailPreloadStore.take(selection, 0) }
        assertFalse(awaiting.isCompleted)
        (session.result as CompletableDeferred).complete(DetailPreloadStore.Entry(winner, "Pinned", request))
        val result = requireNotNull(awaiting.await())
        assertEquals(winner.source, result.first.source)
        assertEquals("Pinned", result.second)
        assertEquals(request.cookie, result.third.cookie)
        assertEquals(request.referer, result.third.referer)
        assertEquals(selection.availableEpisodes, result.first.availableEpisodes)
        assertFalse(session.scope.isActive)
        assertNull(DetailPreloadStore.claimed)
    }
    @Test fun anotherEpisodeCannotClaimOrRetainItsRequests() {
        val session = session()
        claimDetailPreload(selection.copy(episodeNumber = 2))
        assertNull(DetailPreloadStore.claimed)
        assertFalse(session.scope.isActive)
    }
    @Test fun anotherProviderOrResumePositionCannotReuseStalePreparation() = runBlocking {
        val first = session()
        claimDetailPreload(selection.copy(source = PlaybackSource(PlaybackProviderId.CINEJOY)))
        assertFalse(first.scope.isActive)
        val second = session()
        claimDetailPreload(selection)
        assertNull(DetailPreloadStore.take(selection, 10_000))
        assertFalse(second.scope.isActive)
    }
    @Test fun cancellingForegroundPreparationReleasesTransferredResources() = runBlocking {
        val session = session()
        claimDetailPreload(selection)
        val awaiting = launch(start = CoroutineStart.UNDISPATCHED) { DetailPreloadStore.take(selection, 0) }
        awaiting.cancelAndJoin()
        assertFalse(session.scope.isActive)
        assertNull(DetailPreloadStore.claimed)
    }

    @Test fun offlineDownloadCheckAvoidsMainThreadInitAndHandlesColdStartRace() = runBlocking {
        // 1. Loaded in-memory store short-circuits with zero disk or DB access.
        var diskChecked = false
        var dbQueried = false
        assertTrue(
            isCompletedOfflineDownload(
                peekLoadedCompleted = { true },
                hasPotentialOnDisk = { diskChecked = true; true },
                queryDownloadIndexCompleted = { dbQueried = true; true },
            ),
        )
        assertFalse(diskChecked)
        assertFalse(dbQueried)

        // 2. Uninitialized store with empty downloads directory returns false without touching DB.
        assertFalse(
            isCompletedOfflineDownload(
                peekLoadedCompleted = { null },
                hasPotentialOnDisk = { diskChecked = true; false },
                queryDownloadIndexCompleted = { dbQueried = true; true },
            ),
        )
        assertTrue(diskChecked)
        assertFalse(dbQueried)

        // 3. Cold-start race (store exists, loaded=false -> peek returns null): queries DB and detects completed download.
        assertTrue(
            isCompletedOfflineDownload(
                peekLoadedCompleted = { null },
                hasPotentialOnDisk = { true },
                queryDownloadIndexCompleted = { dbQueried = true; true },
            ),
        )
        assertTrue(dbQueried)
    }

    @Test fun downloadHandoffReusesReadyPreloadAcrossSourcesAndCancelsInFlight() {
        // 1. Completed Detail preload hands off to Download even when Download's default source differs.
        val ready = session()
        val winner = selection.copy(source = PlaybackSource(MobilePlaybackProvider.FILMO))
        val request = NativePlaybackRequest(
            "https://cdn.example/hls/master.m3u8", "application/x-mpegURL", "https://filmo.to/",
            "agent", "", "Undone", 0, false, selectionJson = winner.nativeJson(),
        )
        (ready.result as CompletableDeferred).complete(DetailPreloadStore.Entry(winner, "VOE", request))
        val downloadSelection = selection.copy(source = PlaybackSource.ramoflix())
        val handedOff = DetailPreloadStore.takeReadyOrCancelForDownload(downloadSelection)
        assertNotNull(handedOff)
        assertEquals(MobilePlaybackProvider.FILMO, handedOff!!.selection.source.identity)
        // cancelRunningForMedia must preserve an already-completed preload.
        DetailPreloadStore.cancelRunningForMedia(selection.media.key)
        assertSame(ready, DetailPreloadStore.current)

        // 2. Expired token in completed preload must NOT be handed off to Download.
        val expiredSession = session()
        val expiredReq = request.copy(url = "https://cdn.example/hls/master.m3u8?exp=1700000000")
        (expiredSession.result as CompletableDeferred).complete(DetailPreloadStore.Entry(winner, "VOE", expiredReq))
        assertNull(DetailPreloadStore.takeReadyOrCancelForDownload(downloadSelection))

        // 3. In-flight Detail preload for same media is cancelled immediately to release WebView slots.
        val running = session()
        assertNull(DetailPreloadStore.takeReadyOrCancelForDownload(downloadSelection))
        assertNull(DetailPreloadStore.current)
        assertFalse(running.scope.isActive)

        // 4. Different media's in-flight preload is untouched.
        val otherRunning = session()
        val otherMovie = PlaybackSelection(Media(999, MediaType.MOVIE, "Other"))
        assertNull(DetailPreloadStore.takeReadyOrCancelForDownload(otherMovie))
        assertSame(otherRunning, DetailPreloadStore.current)
        assertTrue(otherRunning.scope.isActive)
        DetailPreloadStore.cancelRunningForMedia(otherMovie.media.key)
        assertTrue(otherRunning.scope.isActive)
        DetailPreloadStore.cancelRunningForMedia(selection.media.key)
        assertFalse(otherRunning.scope.isActive)
    }
}
