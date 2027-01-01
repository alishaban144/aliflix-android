@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.aliflix.app.downloads

import androidx.media3.common.StreamKey
import com.aliflix.app.model.*
import com.aliflix.app.player.NativePlaybackRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class DownloadDiscoveryTest {
    private fun source(id: Int, vararg heights: Int): PreparedDownload {
        val selection = PlaybackSelection(Media(id, MediaType.MOVIE, "Fixture"))
        return PreparedDownload(selection, NativePlaybackRequest("https://source$id.test/master.m3u8",
            "application/x-mpegURL", "https://source$id.test", "fixture$id", "cookie$id", "Fixture", 0, false),
            heights.map { DownloadQuality("${it}p", it, it * 1000L, true, listOf(StreamKey(0, id)), "audio$id") },
            true, "server$id", listOf(DownloadAudioTrack("Audio$id", "en", "audio$id", id)))
    }
    @Test fun racesFourSourcesAndKeepsIndependentOwnersForDynamicResolutions() = runTest {
        val gate = CompletableDeferred<Unit>()
        var active = 0; var peak = 0; var cancelled = 0
        val updates = mutableListOf<DownloadDiscovery>()
        val job = async { discoverDownloadOptions((1..7).toList(), { id ->
            active++; peak = maxOf(peak, active)
            try { gate.await(); when (id) {
                1 -> source(id, 560)
                2 -> { delay(10); source(id, 320) }
                3 -> { delay(20); source(id, 930) }
                else -> { awaitCancellation() }
            } } finally { active--; if (id >= 4) cancelled++ }
        }, updates::add) }
        runCurrent(); assertEquals(4, active)
        gate.complete(Unit); val result = job.await()
        assertEquals(4, peak); assertTrue(cancelled > 0); assertEquals(0, active)
        assertEquals(listOf(930, 560, 320), result.choices.map { it.quality.height })
        assertEquals(560, selectedDownloadOption(result, DownloadQualityTier.MEDIUM, null)?.quality?.height)
        assertTrue(result.finished); assertTrue(updates.any { !it.finished && it.options.size == 1 })
        val aggregate = result.prepared()
        result.choices.forEach { option ->
            val owner = aggregate.owner(option.quality)
            assertSame(option.source, owner)
            assertEquals("cookie${owner.selection.media.id}", owner.playback.cookie)
            assertEquals(option.quality.keys, owner.qualities.single().keys)
            assertEquals("Audio${owner.selection.media.id}", aggregate.audioTracksFor(option.quality).single().label)
        }
    }
    @Test fun laterProvidersRetainSameResolutionOptionsAndTheirExactOwners() {
        val early = source(1, 560, 320)
        val later = source(2, 1080, 930, 720, 560)
        val options = early.qualities.map { DownloadOption(it, early) } + later.qualities.map { DownloadOption(it, later) }
        val discovery = DownloadDiscovery(options, true)
        assertEquals(listOf(560, 320, 1080, 930, 720, 560), discovery.options.map { it.quality.height })
        assertSame(early, selectedDownloadOption(discovery, DownloadQualityTier.HIGH, null)?.source)
        assertSame(later, selectedDownloadOption(discovery, DownloadQualityTier.HIGH, options.last().id)?.source)
        assertEquals("cookie2", selectedDownloadOption(discovery, DownloadQualityTier.HIGH, options.last().id)?.source?.playback?.cookie)
    }

    @Test fun threeQualitiesDoNotStopProviderDiscoveryOrNamedServerProbes() = runTest {
        val more = CompletableDeferred<Unit>()
        val updates = mutableListOf<DownloadDiscovery>()
        val job = async {
            discoverDownloadOptions(listOf(1, 2), attempt = { id ->
                if (id == 2) more.await()
                if (id == 1) source(id, 1080, 720, 480) else source(id, 720)
            }, onUpdate = updates::add, alternates = { id -> if (id == 1) listOf(3) else emptyList() })
        }
        runCurrent()
        assertFalse(job.isCompleted)
        assertEquals(listOf(1080, 720, 480), updates.first().options.map { it.quality.height })
        assertFalse(updates.first().finished)
        assertTrue(updates.last().options.any { it.source.server == "server3" })
        more.complete(Unit)
        assertEquals(setOf("server1", "server2", "server3"), job.await().options.map { it.source.server }.toSet())
    }
    @Test fun duplicatesAndUnknownsDoNotPrematurelyCompleteDiscovery() = runTest {
        var completed = 0
        val result = discoverDownloadOptions(listOf(1, 2, 3), { id -> completed++; source(id, if (id == 3) 0 else 560) })
        assertEquals(3, completed); assertEquals(listOf(560), result.choices.map { it.quality.height })
        assertEquals(3, result.options.size)
        val unknown = DownloadDiscovery(listOf(DownloadOption(source(1, 0).qualities.single(), source(1, 0))), true)
        assertEquals(0, unknown.choices.single().quality.height)
    }
    @Test fun deadlineKeepsPartialResultsAndCancelsBlockedProviders() = runTest {
        var closed = 0
        val result = discoverDownloadOptions(listOf(1, 2, 3), { id ->
            if (id == 1) source(id, 320) else try { awaitCancellation() } finally { closed++ }
        }, budgetMs = 500)
        assertEquals(500, testScheduler.currentTime); assertEquals(2, closed)
        assertTrue(result.finished); assertEquals(320, result.choices.single().quality.height)
    }
    @Test fun parentCancellationDoesNotBecomeSuccessfulDiscovery() = runTest {
        var completed = false
        val job = launch { discoverDownloadOptions(listOf(1, 2), { awaitCancellation() }); completed = true }
        runCurrent(); job.cancelAndJoin(); assertFalse(completed)
    }
    @Test fun wideManifestUsesExtremesAndNearestMidpointWithSmallerTieBreak() {
        val manifest = source(1, 320, 480, 560, 640, 930)
        val choices = relativeDownloadOptions(manifest.qualities.map { DownloadOption(it, manifest) })
        assertEquals(listOf(930, 640, 320), choices.map { it.quality.height })
        assertEquals(560, closestDownloadQuality(source(1, 560, 640).qualities, 600).height)
        val two = DownloadDiscovery(source(1, 930, 320).let { item -> item.qualities.map { DownloadOption(it, item) } }, true)
        assertEquals(320, selectedDownloadOption(two, DownloadQualityTier.MEDIUM, null)?.quality?.height)
    }
    @Test fun animeRacesBothDedicatedCataloguesEvenWhenStartingFromAGeneralSource() {
        val anime = Media(21, MediaType.TV, "One Piece", originalLanguage = "ja", genres = listOf("Animation"))
        val order = downloadProviderOrder(PlaybackSelection(anime, 1, 1, source = PlaybackSource(MobilePlaybackProvider.FLIXER)))
        assertEquals(MobilePlaybackProvider.ANIWORLD, order.first())
        assertTrue(order.contains(PlaybackProviderId.MIRURO))
        assertTrue(order.take(4).contains(MobilePlaybackProvider.FLIXER))
        assertEquals(order.size, order.distinct().size)
        assertFalse(downloadProviderOrder(PlaybackSelection(Media(218, MediaType.MOVIE, "The Terminator"))).any { it.isAnimeNative })
    }

    @Test fun richDownloadTagLineFormatsAllProvidersWithStandardResolutionAndDeduplicatesCdnMirrors() = runTest {
        val atlanticSelection = PlaybackSelection(
            Media(438631, MediaType.MOVIE, "Dune", year = "2021"),
            source = PlaybackSource(MobilePlaybackProvider.ATLANTIC),
        )
        val release = com.aliflix.app.player.VideoReleaseInfo(
            title = "Dune",
            year = 2021,
            resolution = "2160p",
            sourceType = "WEB",
            videoCodec = "HEVC",
            bitDepth = "10bit",
            dynamicRange = "HDR10",
            audioCodec = "DD+",
            audioChannels = "5.1",
            releaseGroup = "FLUX",
            confidence = com.aliflix.app.player.ReleaseConfidence.EXACT_SOURCE,
            rawReleaseName = "Dune.2021.2160p.WEB.HEVC.10bit.HDR10.DDP5.1-FLUX",
        )
        val atlanticQuality = DownloadQuality(
            label = "2160p",
            height = 2160,
            bytes = 29_300_000_000L,
            estimated = true,
            keys = listOf(StreamKey(0, 0)),
            audioGroupId = "aud",
            width = 3840,
            releaseInfo = release,
            containerLabel = "HLS",
        )
        val atlanticPrepared = PreparedDownload(
            selection = atlanticSelection,
            playback = NativePlaybackRequest(
                url = "https://cdn.totallyacdn.fun/movies/438631/master.m3u8?token=abc",
                mimeType = "application/x-mpegURL",
                referer = "https://atlantic.bz/",
                userAgent = "ua",
                cookie = "",
                title = "Dune",
                positionMs = 0L,
                playing = false,
                sourceAudioLanguage = "en",
            ),
            qualities = listOf(atlanticQuality),
            hasOriginalSubtitles = false,
            server = "Atlantic",
            audioTracks = listOf(DownloadAudioTrack("English", "en", "aud", 0)),
        )
        val duplicateBare = PreparedDownload(
            selection = atlanticSelection.copy(source = PlaybackSource(MobilePlaybackProvider.ARROWTV)),
            playback = atlanticPrepared.playback.copy(
                url = "https://cdn.totallyacdn.fun/movies/438631/master.m3u8?token=xyz",
            ),
            qualities = listOf(DownloadQuality("2160p", 2160, 29_300_000_000L, true, listOf(StreamKey(0, 0)))),
            hasOriginalSubtitles = false,
            server = "ArrowTV",
            audioTracks = emptyList(),
        )
        val option = DownloadOption(atlanticQuality, atlanticPrepared)
        assertTrue(option.displayTagLine.contains("Atlantic"))
        assertTrue(option.displayTagLine.contains("English"))
        assertTrue(option.displayTagLine.contains("HEVC"))
        assertTrue(option.displayTagLine.contains("10bit"))
        assertTrue(option.displayTagLine.contains("HDR10"))
        assertTrue(option.displayTagLine.contains("DD+ 5.1"))
        assertTrue(option.displayTagLine.contains("FLUX"))
        assertEquals("Dune.2021.2160p.WEB.HEVC.10bit.HDR10.DDP5.1-FLUX", option.exactReleaseName)

        // Duplicate CDN URLs across two providers collapse to the richer metadata copy.
        val deduped = discoverDownloadOptions(listOf(1, 2), attempt = { id ->
            if (id == 1) duplicateBare else atlanticPrepared
        })
        assertEquals(1, deduped.options.size)
        assertEquals(MobilePlaybackProvider.ATLANTIC, deduped.options.single().source.selection.source.identity)
        assertEquals(2160, com.aliflix.app.player.VideoReleaseParser.standardResolutionHeight(3840, 1608))
        assertEquals(1080, com.aliflix.app.player.VideoReleaseParser.standardResolutionHeight(1920, 804))
        assertEquals(720, com.aliflix.app.player.VideoReleaseParser.standardResolutionHeight(1280, 536))
    }

}
