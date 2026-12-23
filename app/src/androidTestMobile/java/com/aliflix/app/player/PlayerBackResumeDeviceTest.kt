@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.AliflixApplication
import com.aliflix.app.model.Episode
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies real movie and real TV episode Back -> Detail -> Resume instant session reuse. */
class PlayerBackResumeDeviceTest {
    @Test fun inceptionMovieBackAndResumeReusesSessionWithoutReload() {
        val media = Media(27205, MediaType.MOVIE, "Inception", year = "2010", imdbId = "tt1375666")
        verifyBackAndResume(media, episode = null, episodes = emptyList())
    }

    @Test fun darkEpisodeBackAndResumeReusesSessionWithoutReload() {
        val media = Media(70523, MediaType.TV, "Dark", year = "2017", imdbId = "tt5753856")
        val episodes = listOf(Episode(1, 1, "Secrets"), Episode(1, 2, "Lies"))
        verifyBackAndResume(media, episode = episodes.first(), episodes = episodes)
    }

    private fun verifyBackAndResume(media: Media, episode: Episode?, episodes: List<Episode>) {
        grantNativeFixtureNetworkPermission()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as AliflixApplication
        context.stopService(Intent(context, NativePlaybackService::class.java))
        Thread.sleep(300)
        val initialSelection = PlaybackSelection(
            media = media,
            seasonNumber = episode?.seasonNumber,
            episodeNumber = episode?.number,
            episodeTitle = episode?.title,
            availableEpisodes = episodes,
        )
        try {
            var preloadedSelection: PlaybackSelection? = null
            val openAt = SystemClock.elapsedRealtime()
            ActivityScenario.launch<ComponentActivity>(
                Intent(context, ComponentActivity::class.java),
                nativePhoneLaunchOptions(),
            ).use { details ->
                details.onActivity {
                    it.setContent { DetailPlaybackPreload(media, episode, episodes, enabled = true) }
                }
                val preloadDeadline = openAt + 20_000L
                while (preloadedSelection == null && SystemClock.elapsedRealtime() < preloadDeadline) {
                    details.onActivity { preloadedSelection = DetailPreloadStore.current?.selection }
                    Thread.sleep(100)
                }
                val selected = preloadedSelection ?: initialSelection
                Log.i(
                    "PlayerBackResumeTest",
                    "${media.title} initial preload=${preloadedSelection != null} afterMs=${SystemClock.elapsedRealtime() - openAt}",
                )
                details.onActivity {
                    claimDetailPreload(selected, explicitProvider = false)
                    it.setContent { }
                }
            }

            val firstRequestId: String
            val firstStreamUrl: String
            val firstServer: String
            var pausedAtMs: Long
            val tap1 = SystemClock.elapsedRealtime()
            ActivityScenario.launch<NativePlayerActivity>(
                Intent(context, NativePlayerActivity::class.java)
                    .putExtra("selection", (preloadedSelection ?: initialSelection).nativeJson())
                    .putExtra("playTapElapsedMs", tap1)
                    .putExtra("autoSubtitles", false)
                    .putExtra("explicitProvider", false),
                nativePhoneLaunchOptions(),
            ).use { player ->
                var ready = false
                val playDeadline = tap1 + 60_000L
                while (!ready && SystemClock.elapsedRealtime() < playDeadline) {
                    player.onActivity { activity ->
                        val p = activity.playbackController
                        val err = activity.playbackUiState.error
                        if (err != null) throw AssertionError("${media.title} playback failed: $err")
                        ready = activity.playbackUiState.ready &&
                            activity.playbackUiState.stage == null &&
                            p != null && p.isPlaying && p.currentPosition >= 800L
                    }
                    Thread.sleep(150)
                }
                assertTrue("${media.title} did not reach playing state within 60s", ready)
                var reqId = ""
                var url = ""
                var srv = ""
                var pos = 0L
                var firstPrepareCount = 0
                player.onActivity { activity ->
                    reqId = NativePlaybackService.activeRequestId.orEmpty()
                    url = NativePlaybackService.activeStreamUrl.orEmpty()
                    srv = activity.playbackUiState.server
                    pos = activity.playbackController?.currentPosition ?: 0L
                    firstPrepareCount = activity.debugPrepareSelectionCount
                    activity.pauseAndLeavePlayer()
                }
                firstRequestId = reqId
                firstStreamUrl = url
                firstServer = srv
                pausedAtMs = pos
                assertTrue("${media.title} activeRequestId missing", firstRequestId.isNotBlank())
                assertTrue("${media.title} activeStreamUrl missing", firstStreamUrl.isNotBlank())
                Log.i(
                    "PlayerBackResumeTest",
                    "${media.title} firstPlayMs=${SystemClock.elapsedRealtime() - tap1} reqId=$firstRequestId server=$firstServer pos=$pausedAtMs prepareCount=$firstPrepareCount",
                )
            }

            // Simulate returning to DetailScreen and sitting there for 2.5s.
            var reusable = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                reusable = NativePlaybackService.canReuseSession(initialSelection, explicitProvider = false)
            }
            assertTrue("${media.title} session must be reusable after Back", reusable)
            ActivityScenario.launch<ComponentActivity>(
                Intent(context, ComponentActivity::class.java),
                nativePhoneLaunchOptions(),
            ).use { detailsAgain ->
                detailsAgain.onActivity {
                    it.setContent { DetailPlaybackPreload(media, episode, episodes, enabled = true) }
                }
                Thread.sleep(2_500L)
                detailsAgain.onActivity {
                    assertNull("DetailPlaybackPreload must NOT restart while session is reusable", DetailPreloadStore.current)
                    assertEquals("Active request must stay intact on DetailScreen", firstRequestId, NativePlaybackService.activeRequestId)
                    claimDetailPreload(initialSelection, explicitProvider = false)
                    assertNull("claimDetailPreload must not claim anything for reusable session", DetailPreloadStore.claimed)
                    it.setContent { }
                }
            }

            // Tap Resume using the same title selection (even with default/different source provider!).
            val tap2 = SystemClock.elapsedRealtime()
            ActivityScenario.launch<NativePlayerActivity>(
                Intent(context, NativePlayerActivity::class.java)
                    .putExtra("selection", initialSelection.nativeJson())
                    .putExtra("playTapElapsedMs", tap2)
                    .putExtra("autoSubtitles", false)
                    .putExtra("explicitProvider", false)
                    .putExtra("autoResume", true),
                nativePhoneLaunchOptions(),
            ).use { resumed ->
                var playingAgain = false
                val resumeDeadline = tap2 + 8_000L
                while (!playingAgain && SystemClock.elapsedRealtime() < resumeDeadline) {
                    resumed.onActivity { activity ->
                        val p = activity.playbackController
                        assertNull("Resume error: ${activity.playbackUiState.error}", activity.playbackUiState.error)
                        assertEquals("Resume must not call prepareSelection()", 0, activity.debugPrepareSelectionCount)
                        playingAgain = activity.playbackUiState.ready &&
                            activity.playbackUiState.stage == null &&
                            p != null && p.isPlaying
                    }
                    Thread.sleep(100)
                }
                assertTrue("${media.title} did not resume instantaneously within 8s", playingAgain)
                resumed.onActivity { activity ->
                    val resumeMs = SystemClock.elapsedRealtime() - tap2
                    val resumedPos = activity.playbackController?.currentPosition ?: 0L
                    assertEquals("Resume must keep exact requestId", firstRequestId, NativePlaybackService.activeRequestId)
                    assertEquals("Resume must keep exact stream URL", firstStreamUrl, NativePlaybackService.activeStreamUrl)
                    assertEquals("Resume must preserve server label", firstServer, activity.playbackUiState.server)
                    assertEquals("Resume must never re-prepare", 0, activity.debugPrepareSelectionCount)
                    assertTrue("Resume must preserve position (was $pausedAtMs, now $resumedPos)", resumedPos >= (pausedAtMs - 1_500L).coerceAtLeast(0L))
                    assertNotNull("Active stream metadata kept", NativePlaybackService.activeRequest)
                    Log.i(
                        "PlayerBackResumeTest",
                        "${media.title} instantResumeMs=$resumeMs resumedPos=$resumedPos pausedAtMs=$pausedAtMs server=$firstServer",
                    )
                    activity.pauseAndLeavePlayer()
                }
            }
        } finally {
            DetailPreloadStore.current?.cancel()
            DetailPreloadStore.current = null
            DetailPreloadStore.claimed?.cancel()
            DetailPreloadStore.claimed = null
            context.stopService(Intent(context, NativePlaybackService::class.java))
            app.playbackProgressStore.removeMedia(media)
            app.libraryStore.removeRecent(media)
        }
    }
}
