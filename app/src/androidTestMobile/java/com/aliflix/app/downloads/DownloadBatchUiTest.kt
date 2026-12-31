@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.downloads

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onLast
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadProgress
import androidx.media3.exoplayer.offline.DownloadRequest
import com.aliflix.app.data.playbackProgressKey
import com.aliflix.app.model.Episode
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.Season
import com.aliflix.app.player.NativePlaybackRequest
import com.aliflix.app.player.nativeJson
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DownloadBatchUiTest {
    @get:Rule val compose = createComposeRule()

    private class FakeUi : DownloadUiDependencies {
        override val entries = MutableStateFlow<List<SavedDownload>>(emptyList())
        override var preferredTier = DownloadQualityTier.MEDIUM
        override val requestNotifications = false
        var audioForPrepared: (String) -> List<DownloadAudioTrack> = { emptyList() }
        var heightsForPrepared: (String) -> List<Int> = { listOf(1080, 720, 480) }
        val enqueued = mutableListOf<List<Pair<String, String>>>()
        val enqueuedUris = mutableListOf<String>()
        val paused = mutableListOf<String>()
        val resumed = mutableListOf<String>()
        val refreshed = mutableListOf<String>()
        var expiredIds: Set<String> = emptySet()
        var refreshResult: Boolean = true
        var refreshError: Throwable? = null
        var discoveryGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var progressiveGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var siblingGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var preparations = 0
        var discoveries = 0
        var unavailable: (String) -> Boolean = { false }
        override suspend fun discover(activity: ComponentActivity, host: android.widget.FrameLayout,
            selection: PlaybackSelection, language: String, onUpdate: (DownloadDiscovery) -> Unit): PreparedDownload {
            discoveries++
            val gate = progressiveGate ?: return super<DownloadUiDependencies>.discover(activity, host, selection, language, onUpdate)
            // Quality discovery is local: avoid Flixer's real subtitle lookup on enqueue.
            val fixtureSelection = selection.copy(source = com.aliflix.app.model.PlaybackSource(com.aliflix.app.model.PlaybackProviderId.RAMOFLIX))
            fun source(server: String, vararg heights: Int) = PreparedDownload(fixtureSelection,
                request(fixtureSelection).let { it.copy(url = "${it.url}?server=$server") },
                heights.map { DownloadQuality("${it}p", it, if (it == 320) 2_000_000 else 1_000_000, true, emptyList()) },
                true, server)
            val early = source("Early", 560, 320)
            val options = early.qualities.map { DownloadOption(it, early) }.toMutableList()
            onUpdate(DownloadDiscovery(options.toList()))
            gate.await()
            val later = source("Later", 1080, 930, 720, 560)
            options += later.qualities.map { DownloadOption(it, later) }
            return DownloadDiscovery(options, true).also(onUpdate).prepared()
        }
        override suspend fun seasons(media: Media) = listOf(Season(1, "Season 1"))
        override suspend fun episodes(media: Media, season: Int) = (1..3).map { Episode(1, it, "Episode $it") }
        override suspend fun prepare(activity: ComponentActivity, host: android.widget.FrameLayout,
            selections: List<Pair<String, PlaybackSelection>>, language: String, cached: Map<String, PreparedDownload>,
            onPrepared: (String, PreparedDownload) -> Unit, onError: (String, String) -> Unit) {
            preparations++
            if (cached.isEmpty()) discoveryGate?.await()
            else siblingGate?.await()
            selections.forEach { (key, selection) ->
                if (unavailable(key)) { onError(key, "Episode unavailable"); return@forEach }
                onPrepared(key, cached[key] ?: PreparedDownload(selection.copy(source = com.aliflix.app.model.PlaybackSource(com.aliflix.app.model.PlaybackProviderId.RAMOFLIX)), request(selection),
                    heightsForPrepared(key).map { height -> DownloadQuality("${height}p", height, 1_000_000, true, emptyList(), "audio") },
                    true, "Vid", audioTracks = audioForPrepared(key)))
            }
        }
        override fun blockedIds() = emptySet<String>()
        override suspend fun enqueue(requests: List<DownloadRequest>) {
            enqueuedUris.addAll(requests.map { it.uri.toString() })
            enqueued.add(requests.map { it.id to JSONObject(String(it.data, Charsets.UTF_8)).getString("quality") })
        }
        override fun pause(id: String) { paused.add(id) }
        override fun resume(saved: SavedDownload) { resumed.add(saved.id) }
        override fun needsUrlRefresh(saved: SavedDownload): Boolean = saved.id in expiredIds
        override suspend fun refreshAndResume(activity: ComponentActivity, host: android.widget.FrameLayout, saved: SavedDownload): Boolean {
            refreshed.add(saved.id)
            refreshError?.let { throw it }
            return refreshResult
        }
        private fun request(selection: PlaybackSelection) = NativePlaybackRequest(
            "https://fixture.example/${selection.media.id}/${selection.seasonNumber}/${selection.episodeNumber}.m3u8",
            "application/x-mpegURL", "https://fixture.example/", "test", "", selection.episodeTitle.orEmpty(), 0, false,
            selectionJson = selection.nativeJson())
    }

    private fun saved(id: String, selection: PlaybackSelection, state: Int, percent: Int, contentLength: Long = 10_000_000): SavedDownload {
        val request = DownloadRequest.Builder(id, android.net.Uri.parse("https://fixture.example/v.m3u8"))
            .setMimeType("application/x-mpegURL").build()
        val progress = DownloadProgress().apply {
            bytesDownloaded = contentLength * percent / 100
            percentDownloaded = percent.toFloat()
        }
        val reason = if (state == Download.STATE_FAILED) Download.FAILURE_REASON_UNKNOWN else Download.FAILURE_REASON_NONE
        val download = Download(request, state, 0, 0, contentLength, 0, reason, progress)
        val playback = NativePlaybackRequest("https://fixture.example/v.m3u8", "application/x-mpegURL", "", "test", "",
            "Episode 1", 0, false, selectionJson = selection.nativeJson())
        return SavedDownload(download, playback, "720p", contentLength)
    }

    private fun openPicker(fake: FakeUi, episode: Episode?, readyLabel: String = "${fake.heightsForPrepared("").first()}p") {
        compose.setContent { com.aliflix.app.ui.theme.AliflixMobileTheme { DownloadButton(Media(1396, MediaType.TV, "Series"), episode, dependencies = fake) } }
        val description = if (episode == null) "Download, Series" else
            "Download, Series, season ${episode.seasonNumber}, episode ${episode.number}"
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(description)
            .fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(description).performClick()
        if (episode == null) compose.onNodeWithText("Episodes").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(if (episode == null) "Clear" else readyLabel).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun lowPreferenceActuallyEnqueuesTheSmallestDetectedResolutionByDefault() {
        val fake = FakeUi().apply {
            preferredTier = DownloadQualityTier.LOW
            heightsForPrepared = { listOf(930,560,320) }
        }
        openPicker(fake,Episode(1,1,"Episode 1"))
        compose.onAllNodesWithText("Download").onLast().performClick()
        compose.waitUntil(5_000) { fake.enqueued.isNotEmpty() }
        assertEquals("320p",fake.enqueued.single().single().second)
    }

    @Test fun highPreferenceActuallyEnqueuesTheBestDetectedResolutionByDefault() {
        val fake = FakeUi().apply {
            preferredTier = DownloadQualityTier.HIGH
            heightsForPrepared = { listOf(930,560,320) }
        }
        openPicker(fake,Episode(1,1,"Episode 1"))
        compose.onAllNodesWithText("Download").onLast().performClick()
        compose.waitUntil(5_000) { fake.enqueued.isNotEmpty() }
        assertEquals("930p",fake.enqueued.single().single().second)
    }

    @Test fun mediumPreferenceWithTwoDetectedQualitiesActuallyEnqueuesLower() {
        val fake = FakeUi().apply { heightsForPrepared = { listOf(930,320) } }
        openPicker(fake,Episode(1,1,"Episode 1"))
        compose.onAllNodesWithText("Download").onLast().performClick()
        compose.waitUntil(5_000) { fake.enqueued.isNotEmpty() }
        assertEquals("320p",fake.enqueued.single().single().second)
    }

    private fun selectAll() {
        // Opening the batch picker selects all eligible episodes automatically.
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("Download 3 episodes") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun largeTextKeepsDownloadVisibleAndEpisodesReachable() {
        val fake = FakeUi()
        compose.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(density.density, 1.6f)) {
                com.aliflix.app.ui.theme.AliflixMobileTheme {
                    DownloadButton(Media(1396, MediaType.TV, "Series"), dependencies = fake)
                }
            }
        }
        compose.onNodeWithContentDescription("Download, Series").performClick()
        selectAll()
        compose.onNodeWithText("Download 3 episodes").assertIsDisplayed()
        compose.onNodeWithText("Episodes").performClick()
        compose.onNodeWithText("Clear").performScrollTo()
        // Index zero is Select all/Clear. Reveal the nested list's bottom in
        // the outer sheet before checking its third episode at large text.
        compose.onAllNodes(androidx.compose.ui.test.hasScrollAction()).onLast().performScrollToIndex(3)
        compose.onNodeWithTag("download-episodes-list").performScrollTo()
        compose.onNodeWithText("E3 · Episode 3").assertIsDisplayed()
        compose.onNodeWithText("Download 3 episodes").assertIsDisplayed()
    }

    @Test fun initialSkeletonDisablesDownloadUntilAChoiceExists() {
        val fake = FakeUi()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        fake.discoveryGate = gate
        compose.setContent { com.aliflix.app.ui.theme.AliflixMobileTheme {
            DownloadButton(Media(2147482001, MediaType.MOVIE, "Loading fixture"), dependencies = fake)
        } }
        compose.onNodeWithContentDescription("Download, Loading fixture").performClick()
        compose.onNodeWithText("Finding download options…").assertIsDisplayed()
        compose.onAllNodesWithText("Download").onLast().assertIsNotEnabled()
        gate.complete(Unit)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("720p").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("720p").assertIsDisplayed()
        compose.onNodeWithText("Finding download options…").assertDoesNotExist()
    }

    @Test fun downloadStartsWhileAnotherSourceIsStillBeingChecked() {
        val fake = FakeUi()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        fake.progressiveGate = gate
        compose.setContent { com.aliflix.app.ui.theme.AliflixMobileTheme {
            DownloadButton(Media(2147482002, MediaType.MOVIE, "Progressive fixture"), dependencies = fake)
        } }
        compose.onNodeWithContentDescription("Download, Progressive fixture").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("560p").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("560p").performClick()
        compose.onNodeWithText("Checking more sources…").assertIsDisplayed()
        compose.onAllNodesWithText("Download").onLast().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { fake.enqueued.isNotEmpty() }
        assertEquals("560p", fake.enqueued.single().single().second)
        assertTrue(fake.enqueuedUris.single().endsWith("server=Early"))
        assertTrue(!gate.isCompleted)
    }

    @Test fun sameResolutionOnAnotherServerCanBeSelectedWithoutReplacingTheEarlyChoice() {
        val fake = FakeUi()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        fake.progressiveGate = gate
        compose.setContent { com.aliflix.app.ui.theme.AliflixMobileTheme {
            DownloadButton(Media(2147482003, MediaType.MOVIE, "Server fixture"), dependencies = fake)
        } }
        compose.onNodeWithContentDescription("Download, Server fixture").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("560p").fetchSemanticsNodes().isNotEmpty() }
        val provider = com.aliflix.app.model.PlaybackProviderId.RAMOFLIX.displayName
        val early = compose.onNodeWithTag("download-option:$provider · Early:560p")
        early.performClick()
        gate.complete(Unit)
        val laterTag = "download-option:$provider · Later:560p"
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(laterTag).fetchSemanticsNodes().isNotEmpty() }
        early.assertIsSelected()
        compose.onNodeWithText("Smaller file").assertDoesNotExist()
        compose.onNodeWithTag(laterTag).performScrollTo().performClick().assertIsSelected()
        compose.onAllNodesWithText("Download").onLast().performClick()
        compose.waitUntil(5_000) { fake.enqueued.isNotEmpty() }
        assertTrue(fake.enqueuedUris.single().endsWith("server=Later"))
    }

    @Test fun changingSubtitleLanguageKeepsTheVerifiedSourceReady() {
        val fake = FakeUi()
        openPicker(fake, Episode(1, 1, "Episode 1"))
        compose.onNodeWithText("Subtitles:", substring = true).performClick()
        compose.onNodeWithText("Arabic").performClick()
        compose.onNodeWithText("Subtitles: Arabic").assertExists()
        compose.onAllNodesWithText("Download").onLast().assertIsEnabled()
        assertEquals(1, fake.discoveries)
    }

    @Test fun readySeasonEpisodeCanStartAndTheRemainingSelectionStaysOpen() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val fake = FakeUi().apply { siblingGate = gate }
        openPicker(fake, null)
        compose.onNodeWithText("Download 1 of 3").assertIsEnabled().performClick()
        compose.waitUntil(5_000) { fake.enqueued.flatten().size == 1 }
        assertEquals("tv:1396:s1:e1", fake.enqueued.flatten().single().first)
        gate.complete(Unit)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Download 2 episodes") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Download 2 episodes").performClick()
        compose.waitUntil(5_000) { fake.enqueued.flatten().size == 3 }
        assertEquals(listOf("tv:1396:s1:e1", "tv:1396:s1:e2", "tv:1396:s1:e3"), fake.enqueued.flatten().map { it.first }.sorted())
    }
    @Test fun retryingOneUnavailableEpisodePreservesTheSeasonAnchorDiscovery() {
        val fake = FakeUi()
        fake.unavailable = { it.contains(":e2:") }
        openPicker(fake, null)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Unavailable").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Download 2 of 3").assertIsEnabled()
        val discoveries = fake.discoveries
        fake.unavailable = { false }
        // Reveal the nested episode list in the outer sheet before injecting a tap.
        compose.onNodeWithTag("download-episodes-list").performScrollTo()
        compose.onNodeWithText("Retry").performScrollTo().performClick()
        selectAll()
        assertEquals(discoveries, fake.discoveries)
        compose.onNodeWithText("Download 3 episodes").performClick()
        compose.waitUntil(5_000) { fake.enqueued.flatten().size == 3 }
        assertTrue(fake.enqueued.flatten().all { it.second == "720p" })
    }
    @Test fun sharedQualityMenuReplacesPerEpisodeMenusAndAppliesToAllEpisodes() {
        val fake = FakeUi()
        openPicker(fake, null)
        selectAll()
        compose.onNodeWithText("720p").assertExists()
        assertEquals(0, compose.onAllNodes(hasContentDescription("Quality for E", true)).fetchSemanticsNodes().size)
        val provider = com.aliflix.app.model.PlaybackProviderId.RAMOFLIX.displayName
        val high = compose.onNodeWithTag("download-option:$provider · Vid:1080p")
        high.performScrollTo().assertIsDisplayed().performClick().assertIsSelected()
        selectAll()
        compose.onNodeWithText("Download 3 episodes").performClick()
        compose.waitUntil(10_000) { fake.enqueued.flatten().size == 3 }
        val requests = fake.enqueued.flatten().sortedBy { it.first }
        assertEquals(listOf("tv:1396:s1:e1", "tv:1396:s1:e2", "tv:1396:s1:e3"), requests.map { it.first })
        assertEquals(listOf("1080p", "1080p", "1080p"), requests.map { it.second })
        assertTrue(fake.paused.isEmpty())
    }

    @Test fun differingEpisodeResolutionsStillHaveOneSeasonTierAndNoPerEpisodeMenus() {
        val fake = FakeUi()
        fake.heightsForPrepared = { key -> if (key.contains(":e1:")) listOf(930, 560, 320) else listOf(640, 480, 320) }
        openPicker(fake, null)
        selectAll()
        assertEquals(0, compose.onAllNodes(hasContentDescription("Quality for E", true)).fetchSemanticsNodes().size)
        compose.waitUntil(10_000) { !compose.onNodeWithText("Download 3 episodes").fetchSemanticsNode().config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled) }
        compose.onNodeWithText("Download 3 episodes").performClick()
        compose.waitUntil(10_000) { fake.enqueued.flatten().size == 3 }
        assertEquals(listOf("560p", "480p", "480p"), fake.enqueued.flatten().sortedBy { it.first }.map { it.second })
    }

    @Test fun identicalEpisodeAudioAppearsOnceBesideSharedQuality() {
        val fake = FakeUi()
        fake.audioForPrepared = { listOf(DownloadAudioTrack("Track 1", null, "audio", 0)) }
        openPicker(fake, null)
        selectAll()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Audio: Track 1").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, compose.onAllNodesWithText("Audio: Track 1").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodes(hasContentDescription("Quality for E", true)).fetchSemanticsNodes().size)
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val output = java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "flixer-validation").apply { mkdirs() }
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            java.io.File(output, "download-episodes.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }; bitmap.recycle()
        }
    }

    @Test fun downloadingRingShowsDeterminateProgressAndClickPauses() {
        val fake = FakeUi()
        val selection = PlaybackSelection(Media(1396, MediaType.TV, "Series"), 1, 1, "Episode 1")
        fake.entries.value = listOf(saved(playbackProgressKey(selection), selection, Download.STATE_DOWNLOADING, 40))
        compose.setContent { DownloadButton(Media(1396, MediaType.TV, "Series"), Episode(1, 1, "Episode 1"), dependencies = fake) }
        compose.onNodeWithContentDescription("Pause download, Series, season 1, episode 1").assertExists()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.4f, 0f..1f))).assertExists()
        compose.onNodeWithContentDescription("Pause download, Series, season 1, episode 1").performClick()
        compose.waitUntil(5_000) { fake.paused.isNotEmpty() }
        assertEquals(listOf(playbackProgressKey(selection)), fake.paused)
    }

    @Test fun queuedStateShowsIndeterminateRing() {
        val fake = FakeUi()
        val selection = PlaybackSelection(Media(1396, MediaType.TV, "Series"), 1, 1, "Episode 1")
        fake.entries.value = listOf(saved(playbackProgressKey(selection), selection, Download.STATE_QUEUED, -1))
        compose.setContent { DownloadButton(Media(1396, MediaType.TV, "Series"), Episode(1, 1, "Episode 1"), dependencies = fake) }
        compose.onNodeWithContentDescription("Pause download, Series, season 1, episode 1").assertExists()
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertExists()
    }

    @Test fun pausedStateResumesAndCompletedShowsDoneWithoutOpeningPicker() {
        val fake = FakeUi()
        val selection = PlaybackSelection(Media(1396, MediaType.TV, "Series"), 1, 1, "Episode 1")
        fake.entries.value = listOf(saved(playbackProgressKey(selection), selection, Download.STATE_STOPPED, 40))
        compose.setContent { DownloadButton(Media(1396, MediaType.TV, "Series"), Episode(1, 1, "Episode 1"), dependencies = fake) }
        compose.onNodeWithContentDescription("Resume download, Series, season 1, episode 1").performClick()
        compose.waitUntil(5_000) { fake.resumed.isNotEmpty() }
        fake.entries.value = listOf(saved(playbackProgressKey(selection), selection, Download.STATE_COMPLETED, 100))
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Downloaded, Series, season 1, episode 1")
            .fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Downloaded, Series, season 1, episode 1").performClick()
        assertTrue(fake.paused.isEmpty() && fake.resumed.size == 1 && fake.preparations == 0)
    }

    @Test fun failedStateOffersRetryThroughPicker() {
        val fake = FakeUi()
        val selection = PlaybackSelection(Media(1396, MediaType.TV, "Series"), 1, 1, "Episode 1")
        fake.entries.value = listOf(saved(playbackProgressKey(selection), selection, Download.STATE_FAILED, 10))
        compose.setContent { DownloadButton(Media(1396, MediaType.TV, "Series"), Episode(1, 1, "Episode 1"), dependencies = fake) }
        compose.onNodeWithContentDescription("Retry download, Series, season 1, episode 1").performClick()
        compose.waitUntil(10_000) { fake.preparations >= 1 }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Download", true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun expiredPausedDownloadRefreshesLinkAndFailedRefreshFallsBackToPicker() {
        val fake = FakeUi()
        val selection = PlaybackSelection(Media(1396, MediaType.TV, "Series"), 1, 1, "Episode 1")
        val id = playbackProgressKey(selection)
        fake.expiredIds = setOf(id)
        fake.refreshResult = true
        fake.entries.value = listOf(saved(id, selection, Download.STATE_STOPPED, 35))
        compose.setContent { DownloadButton(Media(1396, MediaType.TV, "Series"), Episode(1, 1, "Episode 1"), dependencies = fake) }
        compose.onNodeWithContentDescription("Resume download, Series, season 1, episode 1").performClick()
        compose.waitUntil(5_000) { fake.refreshed.size == 1 }
        assertEquals(listOf(id), fake.refreshed)
        assertTrue("Expired paused item must refresh instead of raw resume", fake.resumed.isEmpty())
        assertEquals("Successful refresh must not open picker", 0, fake.preparations)

        // When auto-refresh fails on a failed expired download, picker opens as fallback.
        fake.refreshResult = false
        fake.entries.value = listOf(saved(id, selection, Download.STATE_FAILED, 35))
        compose.waitUntil(5_000) {
            compose.onAllNodesWithContentDescription("Retry download, Series, season 1, episode 1")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Retry download, Series, season 1, episode 1").performClick()
        compose.waitUntil(10_000) { fake.refreshed.size == 2 && fake.preparations >= 1 }
    }

    @Test fun expiredPausedDownloadStorageLimitDoesNotOpenPicker() {
        val fake = FakeUi()
        val selection = PlaybackSelection(Media(1396, MediaType.TV, "Series"), 1, 1, "Episode 1")
        val id = playbackProgressKey(selection)
        fake.expiredIds = setOf(id)
        fake.refreshError = DownloadStorageException()
        fake.entries.value = listOf(saved(id, selection, Download.STATE_STOPPED, 35))
        compose.setContent { DownloadButton(Media(1396, MediaType.TV, "Series"), Episode(1, 1, "Episode 1"), dependencies = fake) }
        compose.onNodeWithContentDescription("Resume download, Series, season 1, episode 1").performClick()
        compose.waitUntil(5_000) { fake.refreshed.size == 1 }
        Thread.sleep(300)
        assertEquals("Storage limit failure must NOT open download picker", 0, fake.preparations)
    }
}
