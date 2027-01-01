@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.exoplayer.offline.Download
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.AliflixApplication
import com.aliflix.app.MainActivity
import com.aliflix.app.data.playbackProgressKey
import com.aliflix.app.downloads.OfflineDownloads
import com.aliflix.app.downloads.closestDownloadQuality
import com.aliflix.app.downloads.downloadRequest
import com.aliflix.app.downloads.prepareDownload
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackPreferences
import com.aliflix.app.model.PlaybackSelection
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters

/**
 * Brand-new multi-dimensional exploratory & stress suite on Pixel 7a (`-e liveFreshExplore true`).
 * Covers 11 fresh, non-trivial edge-case titles (remakes, non-Latin originalTitle, Indian movie/TV,
 * French/Korean/German/Japanese original audio, Season 2 & Season 3 episodes, older 74-ep anime),
 * simultaneous subtitle/audio/duration/seek/speed/pause inspection, TV Next Provider cycling,
 * and live OkHttpDataSource offline download byte transfer.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class FreshMultiFeatureExploreDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val reportDir
        get() = File(context.getExternalFilesDir(null), "fresh-explore-proof").apply { mkdirs() }

    private fun requireEnabled() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveFreshExplore") == "true")
        grantNativeFixtureNetworkPermission()
    }

    @After
    fun cleanup() {
        NetworkPlaybackProfile.forcedTier = null
        NetworkPlaybackProfile.resetObservations()
        ProviderHealthTracker.clearAll()
        CineJoyNativeCatalog.resetCircuitBreaker()
        InMemoryManifestCache.shared.clear()
        context.stopService(Intent(context, NativePlaybackService::class.java))
    }

    private val predestination = Media(
        id = 206487,
        type = MediaType.MOVIE,
        title = "Predestination",
        originalTitle = "Predestination",
        year = "2014",
        imdbId = "tt2397535",
        originalLanguage = "en",
        runtime = "97 min",
    )

    private val manFromEarth = Media(
        id = 13363,
        type = MediaType.MOVIE,
        title = "The Man from Earth",
        originalTitle = "The Man from Earth",
        year = "2007",
        imdbId = "tt0756683",
        originalLanguage = "en",
        runtime = "87 min",
    )

    private val incendies = Media(
        id = 46738,
        type = MediaType.MOVIE,
        title = "Incendies",
        originalTitle = "Incendies",
        year = "2010",
        imdbId = "tt1255953",
        originalLanguage = "fr",
        runtime = "131 min",
    )

    private val tumbbad = Media(
        id = 538858,
        type = MediaType.MOVIE,
        title = "Tumbbad",
        originalTitle = "तुम्बाड",
        year = "2018",
        imdbId = "tt8239946",
        originalLanguage = "hi",
        originCountries = listOf("IN"),
        runtime = "104 min",
    )

    private val memoriesOfMurder = Media(
        id = 11423,
        type = MediaType.MOVIE,
        title = "Memories of Murder",
        originalTitle = "살인의 추억",
        year = "2003",
        imdbId = "tt0353969",
        originalLanguage = "ko",
        runtime = "131 min",
    )

    private val possession1981 = Media(
        id = 21484,
        type = MediaType.MOVIE,
        title = "Possession",
        originalTitle = "Possession",
        year = "1981",
        imdbId = "tt0082933",
        originalLanguage = "en",
        runtime = "124 min",
    )

    private val severance = Media(
        id = 95396,
        type = MediaType.TV,
        title = "Severance",
        originalTitle = "Severance",
        year = "2022",
        imdbId = "tt11280740",
        originalLanguage = "en",
    )

    private val mrRobot = Media(
        id = 62560,
        type = MediaType.TV,
        title = "Mr. Robot",
        originalTitle = "Mr. Robot",
        year = "2015",
        imdbId = "tt4158110",
        originalLanguage = "en",
    )

    private val monsterAnime = Media(
        id = 30981,
        type = MediaType.TV,
        title = "Monster",
        originalTitle = "モンスター",
        year = "2004",
        imdbId = "tt0434706",
        originalLanguage = "ja",
        genres = listOf("Animation", "Drama", "Mystery"),
    )

    private val babylonBerlin = Media(
        id = 66980,
        type = MediaType.TV,
        title = "Babylon Berlin",
        originalTitle = "Babylon Berlin",
        year = "2017",
        imdbId = "tt4378376",
        originalLanguage = "de",
        originCountries = listOf("DE"),
    )

    private val sacredGames = Media(
        id = 79352,
        type = MediaType.TV,
        title = "Sacred Games",
        originalTitle = "Sacred Games",
        year = "2018",
        imdbId = "tt6077448",
        originalLanguage = "hi",
        originCountries = listOf("IN"),
    )

    private fun awaitCondition(timeoutMs: Long = 55_000L, label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition() && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(150)
        }
        assertTrue("Timed out ($timeoutMs ms) waiting for: $label", condition())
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
            ProviderHealthTracker.clearAll()
            CineJoyNativeCatalog.resetCircuitBreaker()
            InMemoryManifestCache.shared.clear()
        }
    }

    private fun describeAudioTracks(player: androidx.media3.common.Player): String =
        player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
            (0 until group.length).map { i ->
                val f = group.getTrackFormat(i)
                val sel = if (group.isTrackSelected(i)) "*" else ""
                "${f.language.orEmpty()}:${f.label.orEmpty()}:${f.sampleMimeType.orEmpty()}$sel"
            }
        }.joinToString(",")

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
                scenario.onActivity { (host.parent as? ViewGroup)?.removeView(host) }
            }
        }

    private fun verifyRichColdPlayback(
        selection: PlaybackSelection,
        expectedMinRange: ClosedFloatingPointRange<Double>,
        enableAutoSubtitles: Boolean,
        exerciseTransportControls: Boolean = false,
    ): String {
        context.stopService(Intent(context, NativePlaybackService::class.java))
        clearSavedRoute(selection)
        val started = SystemClock.elapsedRealtime()
        lateinit var resultLine: String
        ActivityScenario.launch<NativePlayerActivity>(
            Intent(context, NativePlayerActivity::class.java)
                .putExtra("selection", selection.nativeJson())
                .putExtra("autoSubtitles", enableAutoSubtitles)
                .putExtra("playTapElapsedMs", started),
        ).use { scenario ->
            var ready = false
            awaitCondition(75_000L, "${selection.media.title} cold Play") {
                scenario.onActivity {
                    val err = it.playbackUiState.error
                    if (err != null) fail("Error on ${selection.media.title}: $err")
                    ready = it.playbackUiState.ready && NativePlaybackService.renderedStreamUrl != null
                }
                ready
            }
            val elapsed = SystemClock.elapsedRealtime() - started
            var winner = ""
            var server = ""
            var sourceAudioLang = ""
            var audio = ""
            var durMin = 0.0
            var subTrackCount = 0
            var selectedSub = ""
            var hostName = ""
            scenario.onActivity {
                val p = checkNotNull(it.playbackController)
                assertNull("Media3 playerError non-null", p.playerError)
                val activeReq = NativePlaybackService.activeRequest
                winner = activeReq?.selectionJson?.let { j -> nativeSelection(j).source.identity.name }.orEmpty()
                server = it.playbackUiState.server
                sourceAudioLang = activeReq?.sourceAudioLanguage.orEmpty()
                hostName = runCatching { java.net.URI(NativePlaybackService.renderedStreamUrl.orEmpty()).host }.getOrNull().orEmpty()
                audio = describeAudioTracks(p)
                durMin = p.duration / 60_000.0
                p.seekTo(35_000L)
            }
            awaitCondition(20_000L, "${selection.media.title} forward seek >= 35000ms") {
                var pos = 0L
                scenario.onActivity { pos = it.playbackController?.currentPosition ?: 0L }
                pos >= 35_000L
            }
            if (exerciseTransportControls) {
                // Backward seek, speed 1.5x -> 1.0x, pause -> resume.
                scenario.onActivity {
                    val p = checkNotNull(it.playbackController)
                    p.seekTo(12_000L)
                    p.setPlaybackSpeed(1.5f)
                }
                awaitCondition(15_000L, "${selection.media.title} backward seek <= 20000ms") {
                    var pos = Long.MAX_VALUE
                    scenario.onActivity { pos = it.playbackController?.currentPosition ?: Long.MAX_VALUE }
                    pos in 10_000L..22_000L
                }
                scenario.onActivity {
                    val p = checkNotNull(it.playbackController)
                    assertEquals(1.5f, p.playbackParameters.speed, 0.01f)
                    p.pause()
                }
                Thread.sleep(500L)
                scenario.onActivity {
                    val p = checkNotNull(it.playbackController)
                    p.setPlaybackSpeed(1.0f)
                    p.play()
                }
                Thread.sleep(600L)
                scenario.onActivity {
                    val p = checkNotNull(it.playbackController)
                    assertNull("Player error after transport checks", p.playerError)
                    assertEquals(1.0f, p.playbackParameters.speed, 0.01f)
                }
            }
            if (enableAutoSubtitles) {
                // Give AutomaticSubtitleLoader up to 6s to populate tracks/selection.
                val subDeadline = SystemClock.elapsedRealtime() + 6_000L
                while (SystemClock.elapsedRealtime() < subDeadline) {
                    scenario.onActivity {
                        subTrackCount = it.playbackUiState.subtitleTracks.size
                        selectedSub = it.playbackUiState.activeSubtitleTrack?.languageName.orEmpty()
                    }
                    if (subTrackCount > 0 && selectedSub.isNotBlank()) break
                    Thread.sleep(250L)
                }
            }
            val durOk = durMin in expectedMinRange
            resultLine = "${selection.media.title} (${selection.media.type}${selection.seasonNumber?.let { " S${it}E${selection.episodeNumber}" }.orEmpty()}): " +
                "${if (durOk) "PASS" else "DUR_MISMATCH"} winner=$winner server=$server host=$hostName elapsedMs=$elapsed " +
                "durMin=${"%.1f".format(durMin)} expected=$expectedMinRange srcAudio=$sourceAudioLang audio=[$audio] subs=$subTrackCount selSub=[$selectedSub]"
            Log.i("AliflixFreshExplore", resultLine)
            assertTrue("Duration out of expected range for ${selection.media.title}: $resultLine", durOk)
        }
        awaitCondition(5_000L, "WebView slots released after ${selection.media.title}") {
            WebViewResolverLimiter.activeCount() == 0
        }
        return resultLine
    }

    @Test
    fun a_freshSixDiverseMoviesWithTransportAndSubtitles() {
        requireEnabled()
        val logFile = reportDir.resolve("fresh-movies.log").apply { writeText("") }
        val prefs = PlaybackPreferences()
        val cases = listOf(
            Triple(PlaybackSelection(predestination, source = prefs.sourceFor(predestination)), 80.0..115.0, true),
            Triple(PlaybackSelection(manFromEarth, source = prefs.sourceFor(manFromEarth)), 72.0..105.0, false),
            Triple(PlaybackSelection(incendies, source = prefs.sourceFor(incendies)), 110.0..150.0, true),
            Triple(PlaybackSelection(tumbbad, source = prefs.sourceFor(tumbbad)), 88.0..122.0, true),
            Triple(PlaybackSelection(memoriesOfMurder, source = prefs.sourceFor(memoriesOfMurder)), 112.0..150.0, true),
            Triple(PlaybackSelection(possession1981, source = prefs.sourceFor(possession1981)), 105.0..145.0, false),
        )
        val failures = mutableListOf<String>()
        cases.forEachIndexed { idx, (selection, range, subs) ->
            val outcome = runCatching {
                verifyRichColdPlayback(selection, range, enableAutoSubtitles = subs, exerciseTransportControls = idx == 0)
            }
            val line = outcome.getOrElse { e ->
                val msg = "${selection.media.title}: FAIL ${e.javaClass.simpleName}: ${e.message?.take(220)}"
                failures.add(msg)
                Log.e("AliflixFreshExplore", msg, e)
                msg
            }
            logFile.appendText("$line\n")
        }
        assertTrue("Fresh movie failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    @Test
    fun b_freshFiveDiverseTvAndAnimeEpisodes() {
        requireEnabled()
        val logFile = reportDir.resolve("fresh-tv.log").apply { writeText("") }
        val prefs = PlaybackPreferences()
        val cases = listOf(
            Triple(PlaybackSelection(severance, 2, 1, source = prefs.sourceFor(severance)), 38.0..75.0, true),
            Triple(PlaybackSelection(mrRobot, 3, 5, source = prefs.sourceFor(mrRobot)), 36.0..60.0, true),
            Triple(PlaybackSelection(monsterAnime, 1, 4, source = prefs.sourceFor(monsterAnime)), 18.0..32.0, true),
            Triple(PlaybackSelection(babylonBerlin, 1, 2, source = prefs.sourceFor(babylonBerlin)), 36.0..60.0, true),
            Triple(PlaybackSelection(sacredGames, 1, 1, source = prefs.sourceFor(sacredGames)), 38.0..65.0, true),
        )
        val failures = mutableListOf<String>()
        for ((selection, range, subs) in cases) {
            val outcome = runCatching {
                verifyRichColdPlayback(selection, range, enableAutoSubtitles = subs, exerciseTransportControls = false)
            }
            val line = outcome.getOrElse { e ->
                val msg = "${selection.media.title} S${selection.seasonNumber}E${selection.episodeNumber}: FAIL ${e.javaClass.simpleName}: ${e.message?.take(220)}"
                failures.add(msg)
                Log.e("AliflixFreshExplore", msg, e)
                msg
            }
            logFile.appendText("$line\n")
        }
        assertTrue("Fresh TV/Anime failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    @Test
    fun c_tvNextProviderCyclingFourDistinctPreservesSeasonEpisode() {
        requireEnabled()
        val logFile = reportDir.resolve("fresh-tv-cycle.log").apply { writeText("") }
        val prefs = PlaybackPreferences()
        val initial = PlaybackSelection(mrRobot, 3, 5, source = prefs.sourceFor(mrRobot))
        clearSavedRoute(initial)
        context.stopService(Intent(context, NativePlaybackService::class.java))
        ActivityScenario.launch<NativePlayerActivity>(
            Intent(context, NativePlayerActivity::class.java)
                .putExtra("selection", initial.nativeJson())
                .putExtra("autoSubtitles", false),
        ).use { scenario ->
            var ready = false
            awaitCondition(70_000L, "Mr. Robot S3E5 initial ready") {
                scenario.onActivity {
                    val err = it.playbackUiState.error
                    if (err != null) fail("Initial TV cycle error: $err")
                    ready = it.playbackUiState.ready && NativePlaybackService.renderedStreamUrl != null
                }
                ready
            }
            val visited = mutableListOf<String>()
            var currentProvider = ""
            scenario.onActivity {
                currentProvider = it.playbackUiState.playbackSelection?.source?.identity?.name.orEmpty()
                visited.add(currentProvider)
            }
            for (step in 1..4) {
                val prev = currentProvider
                scenario.onActivity { it.tryAlternativeProvider() }
                awaitCondition(100_000L, "Mr. Robot S3E5 switch #$step settled") {
                    var done = false
                    scenario.onActivity {
                        if (!it.playbackUiState.checkingAlternativeProvider && it.playbackUiState.stage == null) done = true
                    }
                    done
                }
                var nextProvider = ""
                var nextSeason: Int? = null
                var nextEpisode: Int? = null
                var msg: String? = null
                scenario.onActivity {
                    val sel = it.playbackUiState.playbackSelection
                    nextProvider = sel?.source?.identity?.name.orEmpty()
                    nextSeason = sel?.seasonNumber
                    nextEpisode = sel?.episodeNumber
                    msg = it.playbackUiState.message
                }
                val line = "Mr. Robot S3E5 step=$step $prev -> $nextProvider S${nextSeason}E${nextEpisode} msg=$msg"
                Log.i("AliflixFreshExplore", line)
                logFile.appendText("$line\n")
                assertEquals("Season drifted on TV Next Provider", 3, nextSeason)
                assertEquals("Episode drifted on TV Next Provider", 5, nextEpisode)
                assertTrue(
                    "TV switch #$step repeated or failed (prev=$prev next=$nextProvider visited=$visited msg=$msg)",
                    nextProvider != prev && nextProvider !in visited,
                )
                visited.add(nextProvider)
                currentProvider = nextProvider
            }
            assertTrue("Expected >= 5 distinct TV providers, got $visited", visited.distinct().size >= 5)
        }
        awaitCondition(5_000L, "WebView slots released after TV cycle") { WebViewResolverLimiter.activeCount() == 0 }
    }

    @Test
    fun d_freshTitleOfflineDownloadWithOkHttpDataSource() {
        requireEnabled()
        val logFile = reportDir.resolve("fresh-download.log").apply { writeText("") }
        val prefs = PlaybackPreferences()
        val selection = PlaybackSelection(manFromEarth, source = prefs.sourceFor(manFromEarth))
        val syntheticTarget = PlaybackSelection(
            manFromEarth.copy(id = 2147482998),
            source = selection.source,
        )
        clearSavedRoute(selection)
        val t0 = SystemClock.elapsedRealtime()
        val request = withHostActivity { activity, host ->
            val prepared = withTimeout(65_000L) {
                prepareDownload(activity, host, selection, "en", browseSources = false)
            }
            assertTrue("No downloadable qualities for The Man from Earth", prepared.qualities.isNotEmpty())
            val quality = closestDownloadQuality(prepared.qualities, 480)
            logFile.appendText("prepared provider=${prepared.selection.source.identity.name} qualities=${prepared.qualities.map { it.label }} picked=${quality.label} ms=${SystemClock.elapsedRealtime() - t0}\n")
            val realRequest = prepared.downloadRequest(quality, "en", autoSubtitles = true)
            // Remap only the storage ID to a synthetic key so we never overwrite or delete a real user download.
            val dataJson = org.json.JSONObject(String(realRequest.data, Charsets.UTF_8))
            val savedPlayback = NativePlaybackRequest.fromJson(dataJson.getString("playback"))
                .copy(offlineDownloadId = com.aliflix.app.data.playbackProgressKey(syntheticTarget))
            assertTrue("Expected non-empty downloaded English subtitles for The Man from Earth",
                savedPlayback.subtitlesVtt.isNotBlank() || savedPlayback.preferEmbeddedSubtitles)
            dataJson.put("playback", savedPlayback.toJson())
            androidx.media3.exoplayer.offline.DownloadRequest.Builder(
                com.aliflix.app.data.playbackProgressKey(syntheticTarget),
                realRequest.uri,
            ).setMimeType(realRequest.mimeType)
                .setStreamKeys(realRequest.streamKeys)
                .setData(dataJson.toString().toByteArray(Charsets.UTF_8))
                .build()
        }
        assertNotNull("downloadRequest returned null", request)
        lateinit var store: OfflineDownloads
        instrumentation.runOnMainSync { store = OfflineDownloads.get(context) }
        try {
            runBlocking { withContext(Dispatchers.Main) { store.enqueue(listOf(request)) } }
            val deadline = SystemClock.elapsedRealtime() + 60_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                val item = store.manager.downloadIndex.getDownload(request.id)
                if ((item?.bytesDownloaded ?: 0L) > 150_000L || item?.state == Download.STATE_COMPLETED || item?.state == Download.STATE_FAILED) break
                Thread.sleep(250)
            }
            val finalDownload = store.manager.downloadIndex.getDownload(request.id)
            val line = "download state=${finalDownload?.state} bytes=${finalDownload?.bytesDownloaded} failReason=${finalDownload?.failureReason}"
            Log.i("AliflixFreshExplore", line)
            logFile.appendText("$line\n")
            assertTrue(
                "Fresh OkHttp download did not transfer bytes ($line)",
                (finalDownload?.bytesDownloaded ?: 0L) > 150_000L || finalDownload?.state == Download.STATE_COMPLETED,
            )
        } finally {
            instrumentation.runOnMainSync { store.remove(request.id) }
        }
    }
}
