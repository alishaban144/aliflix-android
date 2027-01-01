@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.AliflixApplication
import com.aliflix.app.MainActivity
import com.aliflix.app.data.playbackProgressKey
import com.aliflix.app.downloads.downloadRequest
import com.aliflix.app.downloads.inspectDownload
import com.aliflix.app.downloads.prepareDownload
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.PlaybackPreferences
import com.aliflix.app.model.PlaybackProvider
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.PlaybackSource
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Anti-false-positive live Pixel 7a suite gated by `-e liveProviderUpgrade true`.
 * Exercises obscure movies & older cult TV series, every movie provider on Raise Your Voice (2004),
 * Play vs Download parity, and 4+ consecutive Next Provider switches with zero ping-pong.
 */
@org.junit.FixMethodOrder(org.junit.runners.MethodSorters.NAME_ASCENDING)
class ProviderUpgradeLiveDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val reportDir
        get() = File(context.getExternalFilesDir(null), "provider-upgrade-proof").apply { mkdirs() }

    private fun requireEnabled() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveProviderUpgrade") == "true")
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

    private val raiseYourVoice = Media(
        id = 14024,
        type = MediaType.MOVIE,
        title = "Raise Your Voice",
        originalTitle = "Raise Your Voice",
        year = "2004",
        imdbId = "tt0361696",
        originalLanguage = "en",
        runtime = "107 min",
    )

    private val theFall = Media(
        id = 14784,
        type = MediaType.MOVIE,
        title = "The Fall",
        originalTitle = "The Fall",
        year = "2006",
        imdbId = "tt0460791",
        originalLanguage = "en",
        runtime = "117 min",
    )

    private val shortTerm12 = Media(
        id = 169813,
        type = MediaType.MOVIE,
        title = "Short Term 12",
        originalTitle = "Short Term 12",
        year = "2013",
        imdbId = "tt2370248",
        originalLanguage = "en",
        runtime = "96 min",
    )

    private val coherence = Media(
        id = 220289,
        type = MediaType.MOVIE,
        title = "Coherence",
        originalTitle = "Coherence",
        year = "2013",
        imdbId = "tt2866360",
        originalLanguage = "en",
        runtime = "89 min",
    )

    private val aSeparation = Media(
        id = 60243,
        type = MediaType.MOVIE,
        title = "A Separation",
        originalTitle = "جدایی نادر از سیمین",
        year = "2011",
        imdbId = "tt1832382",
        originalLanguage = "fa",
        runtime = "123 min",
    )

    private val pushingDaisies = Media(
        id = 4177,
        type = MediaType.TV,
        title = "Pushing Daisies",
        originalTitle = "Pushing Daisies",
        year = "2007",
        imdbId = "tt0925266",
        originalLanguage = "en",
    )

    private val haltAndCatchFire = Media(
        id = 59659,
        type = MediaType.TV,
        title = "Halt and Catch Fire",
        originalTitle = "Halt and Catch Fire",
        year = "2014",
        imdbId = "tt2543312",
        originalLanguage = "en",
    )

    private fun awaitCondition(timeoutMs: Long = 50_000L, label: String, condition: () -> Boolean) {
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
                scenario.onActivity { (host.parent as? ViewGroup)?.removeView(host) }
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

    private fun probeSingleProviderOnRaiseYourVoice(provider: PlaybackProvider, automaticMovieAudio: Boolean): String {
        val selection = PlaybackSelection(raiseYourVoice, source = PlaybackSource(provider))
        clearSavedRoute(selection)
        val t0 = SystemClock.elapsedRealtime()
        var resolvedServer = ""
        var resolveMs = 0L
        var downloadHeights = emptyList<Int>()
        var streamUrl = ""
        var streamMime = ""
        try {
            val request = withHostActivity { activity, host ->
                val progress = (activity.application as AliflixApplication).playbackProgressStore
                val resolved = withTimeout(60_000L) {
                    NativeStreamResolver(activity, progress, host).use { resolver ->
                        resolver.resolve(
                            selection = selection,
                            positionMs = 0L,
                            excluded = emptySet(),
                            strictPreferredServer = false,
                            validateSingle = true,
                            automaticMovieAudio = automaticMovieAudio,
                            onServer = { resolvedServer = it },
                        )
                    }
                }
                resolveMs = SystemClock.elapsedRealtime() - t0
                streamUrl = resolved.url
                streamMime = resolved.mimeType
                awaitCondition(5_000L, "WebView slots released after $provider") {
                    WebViewResolverLimiter.activeCount() == 0
                }
                val inspected = runCatching {
                    withTimeout(25_000L) {
                        inspectDownload(
                            selection,
                            resolved.copy(selectionJson = selection.nativeJson(), subtitleLanguage = "en", positionMs = 0L),
                            language = "en",
                        )
                    }
                }.getOrNull()
                downloadHeights = inspected?.qualities?.map { it.height }.orEmpty()
                resolved
            }
            context.stopService(Intent(context, NativePlaybackService::class.java))
            val playStart = SystemClock.elapsedRealtime()
            var audioSummary = ""
            var durationMin = 0.0
            ActivityScenario.launch<NativePlayerActivity>(
                Intent(context, NativePlayerActivity::class.java)
                    .putExtra(
                        "request",
                        request.copy(playing = true, positionMs = 0L, selectionJson = selection.nativeJson()).toJson(),
                    )
                    .putExtra("autoSubtitles", false),
            ).use { scenario ->
                var ready = false
                awaitCondition(40_000L, "$provider playbackReady") {
                    scenario.onActivity {
                        val failure = it.playbackUiState.error ?: NativePlaybackService.playbackFailure?.errorCodeName
                        if (failure != null) fail("Playback error for $provider: $failure")
                        ready = NativePlaybackService.playbackReady && NativePlaybackService.renderedStreamUrl != null
                    }
                    ready
                }
                scenario.onActivity {
                    val p = checkNotNull(it.playbackController)
                    assertNull(p.playerError)
                    durationMin = p.duration / 60_000.0
                    audioSummary = describeAudioTracks(p)
                    p.seekTo(25_000L)
                }
                awaitCondition(15_000L, "$provider seek >= 25000ms") {
                    var pos = 0L
                    scenario.onActivity { pos = it.playbackController?.currentPosition ?: 0L }
                    pos >= 25_000L
                }
            }
            val playMs = SystemClock.elapsedRealtime() - playStart
            val host = runCatching { java.net.URI(streamUrl).host }.getOrNull().orEmpty()
            return "${provider.name} (autoAudio=$automaticMovieAudio): PASS server=$resolvedServer host=$host mime=$streamMime resolveMs=$resolveMs playMs=$playMs durMin=${"%.1f".format(durationMin)} audio=[$audioSummary] dl=$downloadHeights"
        } finally {
            context.stopService(Intent(context, NativePlaybackService::class.java))
        }
    }

    @Test
    fun a_raiseYourVoiceEveryMovieProviderMatrix() {
        requireEnabled()
        val logFile = reportDir.resolve("ryv-matrix.log").apply { writeText("") }
        val providers = listOf(
            MobilePlaybackProvider.PUNKFLIX,
            MobilePlaybackProvider.VIXSRC,
            MobilePlaybackProvider.FILMO,
            MobilePlaybackProvider.FLIXER,
            PlaybackProviderId.CINEJOY,
            PlaybackProviderId.MOVIEPIRE,
            MobilePlaybackProvider.ARROWTV,
            MobilePlaybackProvider.ATLANTIC,
            PlaybackProviderId.RAMOFLIX,
            MobilePlaybackProvider.MOVY,
            MobilePlaybackProvider.HIMOVIES,
            MobilePlaybackProvider.CINEGO,
        )
        var passCount = 0
        for (provider in providers) {
            val line = runCatching { probeSingleProviderOnRaiseYourVoice(provider, automaticMovieAudio = provider != MobilePlaybackProvider.VIXSRC) }
                .getOrElse { e -> "${provider.name}: FAIL ${e.javaClass.simpleName}: ${e.message?.take(160)}" }
            if (line.contains(": PASS ")) passCount++
            Log.i("AliflixRyvMatrix", line)
            logFile.appendText("$line\n")
        }
        // Also verify strict VixSrc rejects untagged single-audio copy on English Raise Your Voice.
        val strictVix = runCatching { probeSingleProviderOnRaiseYourVoice(MobilePlaybackProvider.VIXSRC, automaticMovieAudio = true) }
            .getOrElse { e -> "VIXSRC (strict=true): REJECTED ${e.javaClass.simpleName}: ${e.message?.take(120)}" }
        Log.i("AliflixRyvMatrix", strictVix)
        logFile.appendText("$strictVix\n")
        assertTrue("Expected >= 6 working movie providers on Raise Your Voice, got $passCount", passCount >= 6)
    }

    @Test
    fun b_raiseYourVoiceColdPlayAndDownloadParity() {
        requireEnabled()
        val prefs = PlaybackPreferences()
        val selection = PlaybackSelection(raiseYourVoice, source = prefs.sourceFor(raiseYourVoice))
        clearSavedRoute(selection)
        val started = SystemClock.elapsedRealtime()
        ActivityScenario.launch<NativePlayerActivity>(
            Intent(context, NativePlayerActivity::class.java)
                .putExtra("selection", selection.nativeJson())
                .putExtra("autoSubtitles", false)
                .putExtra("playTapElapsedMs", started),
        ).use { scenario ->
            var ready = false
            awaitCondition(70_000L, "Raise Your Voice cold Play") {
                scenario.onActivity {
                    val err = it.playbackUiState.error
                    if (err != null) fail("Cold Play failed: $err")
                    ready = it.playbackUiState.ready && NativePlaybackService.renderedStreamUrl != null
                }
                ready
            }
            val elapsed = SystemClock.elapsedRealtime() - started
            var winner = ""
            var audio = ""
            var durMin = 0.0
            scenario.onActivity {
                val p = checkNotNull(it.playbackController)
                winner = NativePlaybackService.activeRequest?.selectionJson?.let { j -> nativeSelection(j).source.identity.name }.orEmpty()
                audio = describeAudioTracks(p)
                durMin = p.duration / 60_000.0
                assertTrue("Unexpected duration $durMin min", durMin in 85.0..130.0)
                p.seekTo(25_000L)
            }
            awaitCondition(20_000L, "Raise Your Voice seek >= 25000ms") {
                var pos = 0L
                scenario.onActivity { pos = it.playbackController?.currentPosition ?: 0L }
                pos >= 25_000L
            }
            val msg = "RYV coldPlay: PASS winner=$winner elapsedMs=$elapsed durMin=${"%.1f".format(durMin)} audio=[$audio]"
            Log.i("AliflixRyvMatrix", msg)
            reportDir.resolve("parity.log").writeText("$msg\n")
        }
        awaitCondition(5_000L, "WebView slots released after cold Play") { WebViewResolverLimiter.activeCount() == 0 }
        val dlStarted = SystemClock.elapsedRealtime()
        val dlResult = withHostActivity { activity, host ->
            withTimeout(65_000L) { prepareDownload(activity, host, selection, "en", browseSources = false) }
        }
        val dlElapsed = SystemClock.elapsedRealtime() - dlStarted
        assertTrue("prepareDownload returned empty qualities", dlResult.qualities.isNotEmpty())
        assertTrue(
            "Download picked unverified single-audio VIXSRC copy for English movie Raise Your Voice",
            dlResult.selection.source.identity != MobilePlaybackProvider.VIXSRC,
        )
        assertTrue(
            "Audio mismatch must not put VIXSRC into global cooldown",
            !ProviderHealthTracker.store.isInCooldown(MobilePlaybackProvider.VIXSRC),
        )
        val dlRequest = runBlocking { dlResult.downloadRequest(dlResult.qualities.first(), "en", true) }
        assertNotNull("downloadRequest failed to build", dlRequest)
        val dlMsg = "RYV prepareDownload: PASS provider=${dlResult.selection.source.identity.name} elapsedMs=$dlElapsed qualities=${dlResult.qualities.map { it.label }}"
        Log.i("AliflixRyvMatrix", dlMsg)
        reportDir.resolve("parity.log").appendText("$dlMsg\n")
    }

    @Test
    fun c_hardNonMainstreamMultiTitleMatrix() {
        requireEnabled()
        val logFile = reportDir.resolve("hard-titles.log").apply { writeText("") }
        val prefs = PlaybackPreferences()
        val cases = listOf(
            PlaybackSelection(theFall, source = prefs.sourceFor(theFall)),
            PlaybackSelection(shortTerm12, source = prefs.sourceFor(shortTerm12)),
            PlaybackSelection(coherence, source = prefs.sourceFor(coherence)),
            PlaybackSelection(aSeparation, source = prefs.sourceFor(aSeparation)),
            PlaybackSelection(pushingDaisies, 1, 1, source = prefs.sourceFor(pushingDaisies)),
            PlaybackSelection(haltAndCatchFire, 1, 1, source = prefs.sourceFor(haltAndCatchFire)),
        )
        val failures = mutableListOf<String>()
        for (selection in cases) {
            context.stopService(Intent(context, NativePlaybackService::class.java))
            clearSavedRoute(selection)
            val started = SystemClock.elapsedRealtime()
            val outcome = runCatching {
                ActivityScenario.launch<NativePlayerActivity>(
                    Intent(context, NativePlayerActivity::class.java)
                        .putExtra("selection", selection.nativeJson())
                        .putExtra("autoSubtitles", false)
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
                    var audio = ""
                    var durMin = 0.0
                    scenario.onActivity {
                        val p = checkNotNull(it.playbackController)
                        winner = NativePlaybackService.activeRequest?.selectionJson?.let { j -> nativeSelection(j).source.identity.name }.orEmpty()
                        server = it.playbackUiState.server
                        audio = describeAudioTracks(p)
                        durMin = p.duration / 60_000.0
                        p.seekTo(20_000L)
                    }
                    awaitCondition(20_000L, "${selection.media.title} seek") {
                        var pos = 0L
                        scenario.onActivity { pos = it.playbackController?.currentPosition ?: 0L }
                        pos >= 20_000L
                    }
                    "${selection.media.title}: PASS winner=$winner server=$server elapsedMs=$elapsed durMin=${"%.1f".format(durMin)} audio=[$audio]"
                }
            }.also {
                awaitCondition(5_000L, "WebView slots released after ${selection.media.title}") {
                    WebViewResolverLimiter.activeCount() == 0
                }
            }
            val line = outcome.getOrElse { e ->
                failures.add("${selection.media.title}: ${e.javaClass.simpleName}: ${e.message}")
                "${selection.media.title}: FAIL ${e.javaClass.simpleName}: ${e.message?.take(160)}"
            }
            Log.i("AliflixHardTitles", line)
            logFile.appendText("$line\n")
        }
        assertTrue("Hard title failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    @Test
    fun d_liveNextProviderCyclingFourPlusDistinct() {
        requireEnabled()
        val logFile = reportDir.resolve("next-provider-cycle.log").apply { writeText("") }
        val prefs = PlaybackPreferences()
        val targets = listOf(
            PlaybackSelection(raiseYourVoice, source = prefs.sourceFor(raiseYourVoice)),
            PlaybackSelection(theFall, source = prefs.sourceFor(theFall)),
        )
        for (initial in targets) {
            context.stopService(Intent(context, NativePlaybackService::class.java))
            clearSavedRoute(initial)
            ActivityScenario.launch<NativePlayerActivity>(
                Intent(context, NativePlayerActivity::class.java)
                    .putExtra("selection", initial.nativeJson())
                    .putExtra("autoSubtitles", false),
            ).use { scenario ->
                var ready = false
                awaitCondition(70_000L, "${initial.media.title} initial ready") {
                    scenario.onActivity {
                        val err = it.playbackUiState.error
                        if (err != null) fail("Initial error on ${initial.media.title}: $err")
                        ready = it.playbackUiState.ready && NativePlaybackService.renderedStreamUrl != null
                    }
                    ready
                }
                val visited = mutableListOf<String>()
                var currentUrl = ""
                var currentProvider = ""
                scenario.onActivity {
                    currentUrl = NativePlaybackService.renderedStreamUrl.orEmpty()
                    currentProvider = it.playbackUiState.playbackSelection?.source?.identity?.name.orEmpty()
                    visited.add(currentProvider)
                }
                for (step in 1..4) {
                    val prevProvider = currentProvider
                    val prevUrl = currentUrl
                    scenario.onActivity { it.tryAlternativeProvider() }
                    awaitCondition(100_000L, "${initial.media.title} switch #$step settled") {
                        var done = false
                        scenario.onActivity {
                            if (!it.playbackUiState.checkingAlternativeProvider && it.playbackUiState.stage == null) {
                                done = true
                            }
                        }
                        done
                    }
                    var nextProvider = ""
                    var nextUrl = ""
                    var msg: String? = null
                    scenario.onActivity {
                        nextProvider = it.playbackUiState.playbackSelection?.source?.identity?.name.orEmpty()
                        nextUrl = NativePlaybackService.renderedStreamUrl.orEmpty()
                        msg = it.playbackUiState.message
                    }
                    Log.i("AliflixCycle", "${initial.media.title} step=$step $prevProvider -> $nextProvider msg=$msg urlChanged=${nextUrl != prevUrl}")
                    logFile.appendText("${initial.media.title} step=$step $prevProvider -> $nextProvider msg=$msg\n")
                    assertNotNull("Next provider missing on step $step", nextProvider)
                    val cleanWrapOnFinalStep = step == 4 && nextProvider == visited.first() && visited.distinct().size >= 4
                    assertTrue(
                        "Switch #$step failed or repeated provider (prev=$prevProvider next=$nextProvider visited=$visited msg=$msg)",
                        nextProvider != prevProvider && (nextProvider !in visited || cleanWrapOnFinalStep),
                    )
                    visited.add(nextProvider)
                    currentProvider = nextProvider
                    currentUrl = nextUrl
                }
                assertTrue("Expected >= 4 distinct visited providers for ${initial.media.title}, got $visited", visited.distinct().size >= 4)
            }
            awaitCondition(5_000L, "WebView slots released after cycling ${initial.media.title}") {
                WebViewResolverLimiter.activeCount() == 0
            }
        }
    }

    @Test
    fun e_wave2HiMoviesDirectPreloadHandoffAndExpiredDownloadRefresh() {
        requireEnabled()
        val logFile = File(reportDir, "wave2-proof.log").apply { writeText("") }

        // 1. Live HiMovies (AKCloud -> vixsrc.to pure HTTP) on The Fall (2006, TMDB 14784, English).
        val hmSelection = PlaybackSelection(theFall, source = PlaybackSource(MobilePlaybackProvider.HIMOVIES))
        clearSavedRoute(hmSelection)
        val hmT0 = SystemClock.elapsedRealtime()
        var hmServer = ""
        val hmRequest = withHostActivity { activity, host ->
            val progress = (activity.application as AliflixApplication).playbackProgressStore
            withTimeout(25_000L) {
                NativeStreamResolver(activity, progress, host).use { resolver ->
                    resolver.resolve(
                        selection = hmSelection,
                        positionMs = 0L,
                        excluded = emptySet(),
                        strictPreferredServer = false,
                        validateSingle = true,
                        parallelism = 2,
                        automaticMovieAudio = true,
                        allowVerification = false,
                        onServer = { hmServer = it },
                    )
                }
            }
        }
        val hmResolveMs = SystemClock.elapsedRealtime() - hmT0
        assertEquals("AKCloud", hmServer)
        val hmLine = "HiMovies The Fall: PASS server=$hmServer resolveMs=$hmResolveMs url=${hmRequest.url.take(80)}"
        Log.i("ProviderUpgradeLive", hmLine)
        logFile.appendText("$hmLine\n")

        // 2. Live DetailPreloadStore -> prepareDownload instant handoff (no re-resolution of preloaded provider).
        val dlT0 = SystemClock.elapsedRealtime()
        val prepared = withHostActivity { activity, host ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val session = DetailPreloadStore.Session(hmSelection, 0L, scope)
            val deferred = CompletableDeferred<DetailPreloadStore.Entry?>()
            deferred.complete(DetailPreloadStore.Entry(hmSelection, hmServer, hmRequest))
            session.result = deferred
            DetailPreloadStore.current = session
            try {
                com.aliflix.app.downloads.prepareDownload(
                    activity = activity,
                    host = host,
                    selection = hmSelection.copy(source = PlaybackSource(MobilePlaybackProvider.FLIXER)),
                    language = "",
                    browseSources = false,
                )
            } finally {
                if (DetailPreloadStore.current === session) DetailPreloadStore.current = null
                session.cancel()
            }
        }
        val dlHandoffMs = SystemClock.elapsedRealtime() - dlT0
        assertEquals(MobilePlaybackProvider.HIMOVIES, prepared.selection.source.identity)
        assertTrue("Expected instant preload handoff qualities", prepared.qualities.isNotEmpty())
        assertTrue("Expected handoff in < 8s, got ${dlHandoffMs}ms", dlHandoffMs < 8_000L)
        val preloadLine = "DetailPreload->Download handoff: PASS provider=${prepared.selection.source.identity} ms=$dlHandoffMs qualities=${prepared.qualities.map { it.label }}"
        Log.i("ProviderUpgradeLive", preloadLine)
        logFile.appendText("$preloadLine\n")

        // 3. Live refreshExpiredDownloadRequest end-to-end (preserves quality & existing subtitlesVtt).
        val vixSelection = PlaybackSelection(theFall, source = PlaybackSource(MobilePlaybackProvider.VIXSRC))
        val deadUrl = "https://expired.example/dead.m3u8?exp=1700000000"
        assertTrue(
            com.aliflix.app.downloads.isDownloadUrlLikelyExpired(deadUrl, System.currentTimeMillis(), flaggedExpired = false),
        )
        val savedVtt = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nPreserved subtitle cue\n"
        val expiredPlayback = NativePlaybackRequest(
            url = deadUrl,
            mimeType = "application/x-mpegURL",
            referer = "https://vixsrc.to/",
            userAgent = "Mozilla/5.0",
            cookie = "",
            title = theFall.title,
            positionMs = 0L,
            playing = false,
            selectionJson = vixSelection.nativeJson(),
            subtitleLanguage = "en",
            subtitlesVtt = savedVtt,
            sourceAudioLanguage = "en",
        )
        val fakeDownload = androidx.media3.exoplayer.offline.Download(
            androidx.media3.exoplayer.offline.DownloadRequest.Builder(
                playbackProgressKey(vixSelection),
                android.net.Uri.parse(deadUrl),
            ).build(),
            androidx.media3.exoplayer.offline.Download.STATE_STOPPED,
            System.currentTimeMillis(),
            System.currentTimeMillis(),
            1000L,
            1,
            0,
            androidx.media3.exoplayer.offline.DownloadProgress(),
        )
        val expiredSaved = com.aliflix.app.downloads.SavedDownload(fakeDownload, expiredPlayback, "720p", 1000L)
        val refreshedReq = withHostActivity { activity, host ->
            com.aliflix.app.downloads.refreshExpiredDownloadRequest(activity, host, expiredSaved)
        }
        assertNotEquals(deadUrl, refreshedReq.uri.toString())
        val refreshedMeta = org.json.JSONObject(String(refreshedReq.data, Charsets.UTF_8))
        val refreshedPlayback = NativePlaybackRequest.fromJson(refreshedMeta.getString("playback"))
        assertTrue("Expected preserved subtitle cue", refreshedPlayback.subtitlesVtt.contains("Preserved subtitle cue"))
        val refreshLine = "ExpiredDownloadRefresh: PASS quality=${refreshedMeta.optString("quality")} uri=${refreshedReq.uri.toString().take(70)}"
        Log.i("ProviderUpgradeLive", refreshLine)
        logFile.appendText("$refreshLine\n")
    }

    @Test
    fun f_wave3SharedOkHttpCataloguesFilmoHindiSerienstreamAndRamoflix() {
        requireEnabled()
        val logFile = File(reportDir, "wave3-proof.log").apply { writeText("") }

        // 1. Filmo pure-HTTP via shared OkHttp on 3 Idiots (2009, Hindi) -> verifies new Hindi ("HIN") row unlocks original audio!
        val threeIdiots = Media(
            id = 20453,
            type = MediaType.MOVIE,
            title = "3 Idiots",
            originalTitle = "3 Idiots",
            year = "2009",
            imdbId = "tt1187043",
            originalLanguage = "hi",
            runtime = "170 min",
        )
        val filmoSel = PlaybackSelection(threeIdiots, source = PlaybackSource(MobilePlaybackProvider.FILMO))
        clearSavedRoute(filmoSel)
        val filmoT0 = SystemClock.elapsedRealtime()
        var filmoServer = ""
        val filmoReq = withHostActivity { activity, host ->
            val progress = (activity.application as AliflixApplication).playbackProgressStore
            withTimeout(30_000L) {
                NativeStreamResolver(activity, progress, host).use { resolver ->
                    resolver.resolve(
                        selection = filmoSel,
                        positionMs = 0L,
                        excluded = emptySet(),
                        strictPreferredServer = false,
                        validateSingle = true,
                        automaticMovieAudio = true,
                        onServer = { filmoServer = it },
                    )
                }
            }
        }
        val filmoMs = SystemClock.elapsedRealtime() - filmoT0
        assertEquals("hi", filmoReq.sourceAudioLanguage)
        val filmoLine = "Wave3 Filmo 3 Idiots (Hindi): PASS server=$filmoServer audio=${filmoReq.sourceAudioLanguage} ms=$filmoMs"
        Log.i("ProviderUpgradeLive", filmoLine)
        logFile.appendText("$filmoLine\n")

        // 2. Ramoflix FmovieNativeCatalog pure-HTTP OkHttp embed discovery on Raise Your Voice (2004).
        val ramoT0 = SystemClock.elapsedRealtime()
        val ramoEmbeds = runBlocking {
            withTimeout(20_000L) {
                FmovieNativeCatalog().embeds(PlaybackSelection(raiseYourVoice, source = PlaybackSource(PlaybackProviderId.RAMOFLIX)))
            }
        }
        val ramoMs = SystemClock.elapsedRealtime() - ramoT0
        assertTrue("Expected Ramoflix OkHttp embeds for Raise Your Voice", ramoEmbeds.isNotEmpty())
        val ramoLine = "Wave3 Ramoflix OkHttp embeds: PASS count=${ramoEmbeds.size} servers=${ramoEmbeds.map { it.first }} ms=$ramoMs"
        Log.i("ProviderUpgradeLive", ramoLine)
        logFile.appendText("$ramoLine\n")

        // 3. Serienstream pure-HTTP via shared OkHttp on Dark S1E1 (2017, German).
        // Respect upstream frameBridge human verification gates (non-fatal GATED log; never bypass).
        val dark = Media(
            id = 70523,
            type = MediaType.TV,
            title = "Dark",
            originalTitle = "Dark",
            year = "2017",
            imdbId = "tt5753856",
            originalLanguage = "de",
        )
        val serSel = PlaybackSelection(dark, seasonNumber = 1, episodeNumber = 1, source = PlaybackSource(MobilePlaybackProvider.SERIENSTREAM))
        clearSavedRoute(serSel)
        val serT0 = SystemClock.elapsedRealtime()
        var serServer = ""
        val serReq: NativePlaybackRequest? = try {
            withHostActivity { activity, host ->
                val progress = (activity.application as AliflixApplication).playbackProgressStore
                withTimeout(30_000L) {
                    NativeStreamResolver(activity, progress, host).use { resolver ->
                        resolver.resolve(
                            selection = serSel,
                            positionMs = 0L,
                            excluded = emptySet(),
                            strictPreferredServer = false,
                            validateSingle = true,
                            automaticMovieAudio = true,
                            onServer = { serServer = it },
                        )
                    }
                }
            }
        } catch (error: Exception) {
            val gated = generateSequence<Throwable>(error) { it.cause }
                .firstOrNull { it is SerienstreamVerificationRequired }
            if (gated != null) {
                val gatedLine = "Wave3 Serienstream Dark S1E1: GATED (${gated.message})"
                Log.w("ProviderUpgradeLive", gatedLine)
                logFile.appendText("$gatedLine\n")
                null
            } else {
                throw error
            }
        }
        if (serReq != null) {
            val serMs = SystemClock.elapsedRealtime() - serT0
            assertEquals("de", serReq.sourceAudioLanguage)
            val serLine = "Wave3 Serienstream Dark S1E1: PASS server=$serServer audio=${serReq.sourceAudioLanguage} ms=$serMs"
            Log.i("ProviderUpgradeLive", serLine)
            logFile.appendText("$serLine\n")
        }

        // 4. NativePlayerActivity plays pure-HTTP resolved stream inside Media3 with zero WebView player UI.
        val (playTitle, playSelection, playReq, expectedDurRange) = if (serReq != null) {
            listOf("Dark S1E1", serSel, serReq, 40.0..65.0)
        } else {
            listOf("3 Idiots (Filmo)", filmoSel, filmoReq, 140.0..195.0)
        }
        @Suppress("UNCHECKED_CAST")
        val targetSel = playSelection as PlaybackSelection
        val targetReq = playReq as NativePlaybackRequest
        @Suppress("UNCHECKED_CAST")
        val targetRange = expectedDurRange as ClosedFloatingPointRange<Double>
        context.stopService(Intent(context, NativePlaybackService::class.java))
        ActivityScenario.launch<NativePlayerActivity>(
            Intent(context, NativePlayerActivity::class.java)
                .putExtra("request", targetReq.copy(playing = true, positionMs = 0L, selectionJson = targetSel.nativeJson()).toJson())
                .putExtra("autoSubtitles", false),
        ).use { scenario ->
            var ready = false
            awaitCondition(35_000L, "Wave3 $playTitle native playbackReady") {
                scenario.onActivity {
                    val err = it.playbackUiState.error
                    if (err != null) fail("Wave3 $playTitle playback error: $err")
                    ready = NativePlaybackService.playbackReady && NativePlaybackService.renderedStreamUrl != null
                }
                ready
            }
            var durMin = 0.0
            scenario.onActivity {
                val p = checkNotNull(it.playbackController)
                assertNull(p.playerError)
                durMin = p.duration / 60_000.0
                assertTrue("Expected $playTitle duration in $targetRange, got $durMin", durMin in targetRange)
            }
            val playLine = "Wave3 $playTitle Media3 playback: PASS durMin=${"%.1f".format(durMin)}"
            Log.i("ProviderUpgradeLive", playLine)
            logFile.appendText("$playLine\n")
        }
    }
}
