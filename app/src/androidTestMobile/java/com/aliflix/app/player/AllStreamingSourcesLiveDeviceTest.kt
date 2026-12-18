@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.exoplayer.offline.Download
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.AliflixApplication
import com.aliflix.app.MainActivity
import com.aliflix.app.data.playbackProgressKey
import com.aliflix.app.downloads.OfflineDownloads
import com.aliflix.app.downloads.closestDownloadQuality
import com.aliflix.app.downloads.downloadRequest
import com.aliflix.app.downloads.inspectDownload
import com.aliflix.app.downloads.prepareDownload
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.PlaybackSource
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Live end-to-end Pixel 7a verification covering every active streaming provider for both
 * native Media3 playback + seek and offline download inspection/transfer, plus cold startup
 * under fast and simulated slow network tiers.
 */
class AllStreamingSourcesLiveDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val reportDir
        get() = File(context.getExternalFilesDir(null), "all-sources-proof").apply { mkdirs() }

    private fun requireLiveEnabled() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveAllSources") == "true")
        grantNativeFixtureNetworkPermission()
    }

    @After
    fun cleanup() {
        NetworkPlaybackProfile.forcedTier = null
        NetworkPlaybackProfile.resetObservations()
        ProviderHealthTracker.clearAll()
        context.stopService(Intent(context, NativePlaybackService::class.java))
    }

    private val fightClub = Media(
        id = 550,
        type = MediaType.MOVIE,
        title = "Fight Club",
        year = "1999",
        imdbId = "tt0137523",
        originalLanguage = "en",
        runtime = "139 min",
    )

    private val breakingBad = Media(
        id = 1396,
        type = MediaType.TV,
        title = "Breaking Bad",
        year = "2008",
        imdbId = "tt0903747",
        originalLanguage = "en",
    )

    private val attackOnTitan = Media(
        id = 1429,
        type = MediaType.TV,
        title = "Attack on Titan",
        year = "2013",
        imdbId = "tt2560140",
        originalLanguage = "ja",
        genres = listOf("Animation"),
    )

    private val blackClover = Media(
        id = 73223,
        type = MediaType.TV,
        title = "Black Clover",
        year = "2017",
        imdbId = "tt7441658",
        originalLanguage = "ja",
        genres = listOf("Animation"),
    )

    private fun awaitCondition(timeoutMs: Long = 45_000L, label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition() && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(150)
        }
        assertTrue("Timed out ($timeoutMs ms) waiting for: $label", condition())
    }

    private fun <T> withHostActivity(block: suspend (MainActivity, FrameLayout) -> T): T =
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            lateinit var owner: MainActivity
            lateinit var host: FrameLayout
            scenario.onActivity { activity ->
                owner = activity
                host = FrameLayout(activity)
                activity.findViewById<ViewGroup>(android.R.id.content)
                    .addView(host, ViewGroup.LayoutParams(-1, -1))
            }
            try {
                runBlocking { withContext(Dispatchers.Main.immediate) { block(owner, host) } }
            } finally {
                scenario.onActivity {
                    (host.parent as? ViewGroup)?.removeView(host)
                }
            }
        }

    private fun clearSavedRoute(selection: PlaybackSelection) {
        instrumentation.runOnMainSync {
            val app = context.applicationContext as AliflixApplication
            app.playbackProgressStore.removeMedia(selection.media)
            File(
                context.noBackupFilesDir,
                "playback-routes/${playbackProgressKey(selection).replace(':', '_')}.json",
            ).delete()
            context.getSharedPreferences("native-resolver-performance", 0).edit().clear().commit()
        }
    }

    private fun verifyResolvedPlaybackAndSeek(selection: PlaybackSelection, request: NativePlaybackRequest): Long {
        context.stopService(Intent(context, NativePlaybackService::class.java))
        val started = SystemClock.elapsedRealtime()
        ActivityScenario.launch<NativePlayerActivity>(
            Intent(context, NativePlayerActivity::class.java)
                .putExtra(
                    "request",
                    request.copy(playing = true, positionMs = 0L, selectionJson = selection.nativeJson()).toJson(),
                )
                .putExtra("autoSubtitles", false),
        ).use { scenario ->
            var ready = false
            awaitCondition(45_000L, "${selection.source.identity.name} ${selection.media.type} playbackReady") {
                scenario.onActivity {
                    val failure = it.playbackUiState.error ?: NativePlaybackService.playbackFailure?.errorCodeName
                    if (failure != null) fail("Playback error for ${selection.source.identity.name}: $failure")
                    ready = NativePlaybackService.playbackReady && NativePlaybackService.renderedStreamUrl != null
                }
                ready
            }
            val readyElapsedMs = SystemClock.elapsedRealtime() - started
            assertTrue(
                "${selection.source.identity.name} expected audio selection",
                !selection.expectsAudio() || NativePlaybackService.hasSelectedAudio,
            )
            var durationMs = 0L
            scenario.onActivity {
                val player = checkNotNull(it.playbackController)
                assertNull(player.playerError)
                durationMs = player.duration
                assertTrue("${selection.source.identity.name} duration invalid: $durationMs", durationMs > 30_000L)
                player.seekTo(20_000L)
            }
            awaitCondition(20_000L, "${selection.source.identity.name} forward seek >= 20000ms") {
                var pos = 0L
                scenario.onActivity {
                    val player = it.playbackController
                    assertNull(player?.playerError)
                    pos = player?.currentPosition ?: 0L
                }
                pos >= 20_000L
            }
            Thread.sleep(1_200L)
            scenario.onActivity {
                val player = checkNotNull(it.playbackController)
                assertNull(player.playerError)
                assertTrue("Seek position regressed", player.currentPosition >= 19_500L)
            }
            return readyElapsedMs
        }
    }

    private fun verifyExactProviderPlaybackAndDownload(selection: PlaybackSelection): String {
        clearSavedRoute(selection)
        var resolvedServer = ""
        val resolveStart = SystemClock.elapsedRealtime()
        var resolveMs = 0L
        var downloadHeights = emptyList<Int>()
        val request = withHostActivity { activity, host ->
            val progress = (activity.application as AliflixApplication).playbackProgressStore
            val resolved = withTimeout(50_000L) {
                NativeStreamResolver(activity, progress, host).use { resolver ->
                    resolver.resolve(
                        selection = selection,
                        positionMs = 0L,
                        excluded = emptySet(),
                        strictPreferredServer = false,
                        validateSingle = true,
                        onServer = { resolvedServer = it },
                    )
                }
            }
            resolveMs = SystemClock.elapsedRealtime() - resolveStart
            assertEquals("Leaked WebView resolver slots after resolve", 0, WebViewResolverLimiter.activeCount())
            val prepared = withTimeout(30_000L) {
                inspectDownload(
                    selection,
                    resolved.copy(selectionJson = selection.nativeJson(), subtitleLanguage = "en", positionMs = 0L),
                    language = "en",
                )
            }
            assertTrue("No downloadable qualities for ${selection.source.identity.name}", prepared.qualities.isNotEmpty())
            downloadHeights = prepared.qualities.map { it.height }
            resolved
        }
        assertEquals("Leaked WebView resolver slots after host exit", 0, WebViewResolverLimiter.activeCount())
        val playMs = verifyResolvedPlaybackAndSeek(selection, request)
        val line = "${selection.source.identity.name} (${selection.media.type}): PASS server=$resolvedServer resolveMs=$resolveMs playMs=$playMs downloadHeights=$downloadHeights"
        Log.i("AliflixLiveMatrix", line)
        reportDir.resolve("matrix.log").appendText("$line\n")
        return line
    }

    @Test
    fun a_miruroAnimePlaybackAndDownload() {
        requireLiveEnabled()
        val selection = PlaybackSelection(attackOnTitan, 1, 1, source = PlaybackSource(PlaybackProviderId.MIRURO))
        verifyExactProviderPlaybackAndDownload(selection)
    }

    @Test
    fun b_allGeneralMovieAndEpisodeSourcesPlaybackAndDownload() {
        requireLiveEnabled()
        reportDir.resolve("matrix.log").writeText("")
        val cases = listOf(
            PlaybackSelection(fightClub, source = PlaybackSource(MobilePlaybackProvider.FLIXER)),
            PlaybackSelection(breakingBad, 1, 1, source = PlaybackSource(MobilePlaybackProvider.FLIXER)),
            PlaybackSelection(fightClub, source = PlaybackSource(PlaybackProviderId.CINEJOY)),
            PlaybackSelection(breakingBad, 1, 1, source = PlaybackSource(PlaybackProviderId.CINEJOY)),
            PlaybackSelection(fightClub, source = PlaybackSource(MobilePlaybackProvider.ARROWTV)),
            PlaybackSelection(breakingBad, 1, 1, source = PlaybackSource(MobilePlaybackProvider.ARROWTV)),
            PlaybackSelection(fightClub, source = PlaybackSource(MobilePlaybackProvider.ATLANTIC)),
            PlaybackSelection(breakingBad, 1, 1, source = PlaybackSource(MobilePlaybackProvider.ATLANTIC)),
            PlaybackSelection(fightClub, source = PlaybackSource(MobilePlaybackProvider.SEVEN_MOVIES)),
            PlaybackSelection(breakingBad, 1, 1, source = PlaybackSource(MobilePlaybackProvider.SEVEN_MOVIES)),
            PlaybackSelection(fightClub, source = PlaybackSource(PlaybackProviderId.MOVIEPIRE)),
            PlaybackSelection(breakingBad, 1, 1, source = PlaybackSource(PlaybackProviderId.MOVIEPIRE)),
            PlaybackSelection(fightClub, source = PlaybackSource(MobilePlaybackProvider.MOVY)),
            PlaybackSelection(breakingBad, 1, 1, source = PlaybackSource(MobilePlaybackProvider.MOVY)),
            PlaybackSelection(fightClub, source = PlaybackSource(PlaybackProviderId.RAMOFLIX)),
            PlaybackSelection(breakingBad, 1, 1, source = PlaybackSource(PlaybackProviderId.RAMOFLIX)),
            PlaybackSelection(fightClub, source = PlaybackSource(MobilePlaybackProvider.HIMOVIES)),
            PlaybackSelection(breakingBad, 1, 1, source = PlaybackSource(MobilePlaybackProvider.HIMOVIES)),
            PlaybackSelection(fightClub, source = PlaybackSource(MobilePlaybackProvider.CINEGO)),
            PlaybackSelection(breakingBad, 1, 1, source = PlaybackSource(MobilePlaybackProvider.CINEGO)),
            PlaybackSelection(fightClub, source = PlaybackSource(MobilePlaybackProvider.FILMO)),
            PlaybackSelection(breakingBad, 1, 1, source = PlaybackSource(MobilePlaybackProvider.SERIENSTREAM)),
        )
        val failures = mutableListOf<String>()
        for (selection in cases) {
            val outcome = runCatching { verifyExactProviderPlaybackAndDownload(selection) }
            outcome.exceptionOrNull()?.let { error ->
                val message = "${selection.source.identity.name} (${selection.media.type}): FAIL ${error.javaClass.simpleName}: ${error.message}"
                Log.e("AliflixLiveMatrix", message, error)
                reportDir.resolve("matrix.log").appendText("$message\n")
                failures.add(message)
            }
        }
        assertTrue("Source failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    @Test
    fun c_aniworldAnimePlaybackAndDownload() {
        requireLiveEnabled()
        val selection = PlaybackSelection(blackClover, 1, 1, source = PlaybackSource(MobilePlaybackProvider.ANIWORLD))
        verifyExactProviderPlaybackAndDownload(selection)
    }

    @Test
    fun d_cineJoyEndToEndOfflineDownloadTransfersBytes() {
        requireLiveEnabled()
        val syntheticTarget = PlaybackSelection(
            fightClub.copy(id = 2147482999),
            source = PlaybackSource(PlaybackProviderId.CINEJOY),
        )
        val resolveSelection = PlaybackSelection(fightClub, source = PlaybackSource(PlaybackProviderId.CINEJOY))
        val request = withHostActivity { activity, host ->
            val progress = (activity.application as AliflixApplication).playbackProgressStore
            // 1. Verify prepareDownload end-to-end succeeds with valid downloadable qualities.
            val endToEnd = withTimeout(50_000L) {
                prepareDownload(activity, host, resolveSelection, "en", browseSources = false)
            }
            assertTrue("prepareDownload returned no qualities", endToEnd.qualities.isNotEmpty())
            // 2. Resolve CineJoy directly so OfflineDownloads exercises CineJoyFragmentDataSource & CineJoyAudioPlaylistDataSource.
            val cineJoyRequest = withTimeout(50_000L) {
                NativeStreamResolver(activity, progress, host).use {
                    it.resolve(resolveSelection, 0L, emptySet(), validateSingle = true) {}
                }
            }
            assertEquals("Leaked WebView resolver after CineJoy resolve", 0, WebViewResolverLimiter.activeCount())
            val found = withTimeout(30_000L) {
                inspectDownload(
                    resolveSelection,
                    cineJoyRequest.copy(selectionJson = resolveSelection.nativeJson(), subtitleLanguage = "en", positionMs = 0L),
                    language = "en",
                )
            }
            assertEquals(PlaybackProviderId.CINEJOY, found.selection.source.identity)
            assertTrue(found.qualities.isNotEmpty())
            val quality = closestDownloadQuality(found.qualities, 480)
            found.copy(
                selection = syntheticTarget,
                playback = found.playback.copy(selectionJson = syntheticTarget.nativeJson()),
                options = emptyList(),
            ).downloadRequest(quality, "", autoSubtitles = false)
        }
        lateinit var store: OfflineDownloads
        instrumentation.runOnMainSync { store = OfflineDownloads.get(context) }
        try {
            runBlocking { withContext(Dispatchers.Main) { store.enqueue(listOf(request)) } }
            val deadline = SystemClock.elapsedRealtime() + 90_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                val item = store.manager.downloadIndex.getDownload(request.id)
                if ((item?.bytesDownloaded ?: 0L) > 100_000L || item?.state == Download.STATE_COMPLETED) break
                Thread.sleep(250)
            }
            val finalDownload = store.manager.downloadIndex.getDownload(request.id)
            assertTrue(
                "CineJoy offline download did not transfer bytes (state=${finalDownload?.state}, bytes=${finalDownload?.bytesDownloaded})",
                (finalDownload?.bytesDownloaded ?: 0L) > 100_000L,
            )
            Log.i("AliflixLiveMatrix", "CineJoy download transferred=${finalDownload?.bytesDownloaded} state=${finalDownload?.state}")
            reportDir.resolve("cinejoy-download.txt").writeText(
                "state=${finalDownload?.state}\nbytes=${finalDownload?.bytesDownloaded}\n",
            )
        } finally {
            instrumentation.runOnMainSync { store.remove(request.id) }
        }
    }

    @Test
    fun e_coldMultiSourceAndSlowNetworkTierStartup() {
        requireLiveEnabled()
        val movieSelection = PlaybackSelection(fightClub, source = PlaybackSource(MobilePlaybackProvider.FLIXER))
        for (tier in listOf<NetworkTier?>(null, NetworkTier.SLOW)) {
            context.stopService(Intent(context, NativePlaybackService::class.java))
            clearSavedRoute(movieSelection)
            ProviderHealthTracker.clearAll()
            NetworkPlaybackProfile.resetObservations()
            NetworkPlaybackProfile.forcedTier = tier
            if (tier == NetworkTier.SLOW) {
                val cfg = NetworkPlaybackProfile.current(context)
                assertEquals(1, cfg.maxWebViewResolvers)
                assertTrue(cfg.deferBackgroundWarmups)
                assertFalse(cfg.detailPreloadAllowWebView)
            }
            val began = SystemClock.elapsedRealtime()
            ActivityScenario.launch<NativePlayerActivity>(
                Intent(context, NativePlayerActivity::class.java)
                    .putExtra("selection", movieSelection.nativeJson())
                    .putExtra("autoSubtitles", false)
                    .putExtra("playTapElapsedMs", began),
            ).use { scenario ->
                var ready = false
                awaitCondition(60_000L, "Cold startup (${tier ?: "AUTO"})") {
                    scenario.onActivity {
                        val failure = it.playbackUiState.error
                        if (failure != null) fail("Cold startup error (${tier ?: "AUTO"}): $failure")
                        ready = it.playbackUiState.ready && NativePlaybackService.renderedStreamUrl != null
                    }
                    ready
                }
                val elapsed = SystemClock.elapsedRealtime() - began
                assertEquals("Leaked WebView resolver after cold start", 0, WebViewResolverLimiter.activeCount())
                assertTrue("Audio missing on cold start", NativePlaybackService.hasSelectedAudio)
                scenario.onActivity {
                    val controller = checkNotNull(it.playbackController)
                    assertNull(controller.playerError)
                    controller.seekTo(15_000L)
                }
                awaitCondition(20_000L, "Slow/Fast seek advance") {
                    var pos = 0L
                    scenario.onActivity { pos = it.playbackController?.currentPosition ?: 0L }
                    pos >= 15_000L
                }
                val summary = "coldStartup(${tier ?: "AUTO"})=${elapsed}ms provider=${NativePlaybackService.activeRequest?.selectionJson?.let { nativeSelection(it).source.identity.name }}"
                Log.i("AliflixLiveMatrix", summary)
                reportDir.resolve("startup.txt").appendText("$summary\n")
            }
        }
    }
}
