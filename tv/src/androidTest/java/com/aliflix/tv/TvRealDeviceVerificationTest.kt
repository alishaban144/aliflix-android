@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.player.FuzzyTranscriptAligner
import com.aliflix.app.player.SyncStatus
import com.aliflix.tv.data.TvCatalogClient
import com.aliflix.tv.data.TvLibraryStore
import com.aliflix.tv.data.TvMedia
import com.aliflix.tv.data.TvMediaType
import com.aliflix.tv.playback.TvStandaloneSubtitleSync
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * Live hardware verification suite executed ONLY on a real Android TV with `-e realTvVerify true`.
 * CI automatically skips every test here because `realTvVerify` is unset.
 */
@RunWith(AndroidJUnit4::class)
class TvRealDeviceVerificationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun requireRealTvRun() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue("Skipped unless -e realTvVerify true", args.getString("realTvVerify") == "true")
    }

    private data class TitleSpec(
        val label: String,
        val media: TvMedia,
        val season: Int = 0,
        val episode: Int = 0,
    )

    private val reportedTitles = listOf(
        // 0–8: Original user-reported titles
        TitleSpec("Harry Potter S1E1", TvMedia(224377, TvMediaType.TV, "Harry Potter", originalLanguage = "en"), 1, 1),
        TitleSpec("The Fantastic 4: First Steps", TvMedia(617126, TvMediaType.MOVIE, "The Fantastic 4: First Steps", year = "2025", originalLanguage = "en")),
        TitleSpec("Fantastic Beasts", TvMedia(259316, TvMediaType.MOVIE, "Fantastic Beasts and Where to Find Them", year = "2016", originalLanguage = "en", runtimeMinutes = 133)),
        TitleSpec("The Odyssey 2026", TvMedia(1368337, TvMediaType.MOVIE, "The Odyssey", year = "2026", originalLanguage = "en")),
        TitleSpec("Ebenezer 2026", TvMedia(1567605, TvMediaType.MOVIE, "Ebenezer", year = "2026", originalLanguage = "en")),
        TitleSpec("Dune: Part 1", TvMedia(438631, TvMediaType.MOVIE, "Dune", year = "2021", originalLanguage = "en")),
        TitleSpec("Game of Thrones S2E3", TvMedia(1399, TvMediaType.TV, "Game of Thrones", originalLanguage = "en"), 2, 3),
        TitleSpec("The Big Bang Theory S10E12", TvMedia(1418, TvMediaType.TV, "The Big Bang Theory", originalLanguage = "en"), 10, 12),
        TitleSpec("How I Met Your Mother S1E2", TvMedia(1100, TvMediaType.TV, "How I Met Your Mother", originalLanguage = "en"), 1, 2),
        // 9–14: Additional stress-test titles (dramas, sci-fi epics, sitcoms, classics)
        TitleSpec("Breaking Bad S1E1", TvMedia(1396, TvMediaType.TV, "Breaking Bad", originalLanguage = "en"), 1, 1),
        TitleSpec("Stranger Things S1E1", TvMedia(66732, TvMediaType.TV, "Stranger Things", originalLanguage = "en"), 1, 1),
        TitleSpec("Interstellar", TvMedia(157336, TvMediaType.MOVIE, "Interstellar", year = "2014", originalLanguage = "en")),
        TitleSpec("The Dark Knight", TvMedia(155, TvMediaType.MOVIE, "The Dark Knight", year = "2008", originalLanguage = "en")),
        TitleSpec("Friends S1E1", TvMedia(1668, TvMediaType.TV, "Friends", originalLanguage = "en"), 1, 1),
        TitleSpec("Inception", TvMedia(27205, TvMediaType.MOVIE, "Inception", year = "2010", originalLanguage = "en")),
    )

    @Test fun predictiveSearchUiFindsGenuineTitlesOnShortPrefixes() {
        requireRealTvRun()
        enableGuestMode()
        ActivityScenario.launch(TvActivity::class.java).use {
            await(20_000) { findNodeByText("Search") != null }
            clickText("Search")
            await(10_000) { findNodeByText("Trending") != null }

            val checks = listOf(
                "fanta" to listOf("Fantastic"),
                "eben" to listOf("Ebenezer"),
                "dun" to listOf("Dune"),
                "brea" to listOf("Breaking Bad"),
                "stran" to listOf("Stranger Things"),
                "gam" to listOf("Game of Thrones"),
                "ody" to listOf("Odyssey"),
            )
            for ((query, expectedSubstrings) in checks) {
                clickText("Clear")
                SystemClock.sleep(150)
                for (ch in query) {
                    clickText(ch.uppercaseChar().toString(), ignoreCase = false)
                    SystemClock.sleep(40)
                }
                val ok = waitFor(12_000) {
                    val allText = collectAllTexts()
                    expectedSubstrings.any { needle -> allText.any { it.contains(needle, ignoreCase = true) } }
                }
                val seen = collectAllTexts().take(25).joinToString(" | ")
                android.util.Log.i("AliflixTvVerify", "search query=$query ok=$ok texts=$seen")
                assertTrue("Search '$query' did not show any of $expectedSubstrings; saw: $seen", ok)
            }
        }
    }

    @Test fun subtitlesDrawerShowsSyncWithAudioAndRunsSync() {
        requireRealTvRun()
        val lang = InstrumentationRegistry.getArguments().getString("lang") ?: "en"
        val idx = InstrumentationRegistry.getArguments().getString("titleIndex")?.toIntOrNull() ?: 8 // HIMYM S1E2
        val spec = reportedTitles[idx]
        enableGuestMode(subtitleLang = lang)
        ActivityScenario.launch(TvActivity::class.java).use { scenario ->
            await(15_000) { findNodeByText("Home") != null }
            scenario.onActivity { it.startStandaloneMedia(spec.media, spec.season, spec.episode) }
            waitForPlaybackReady(scenario, 75_000)
            waitForCaptions(scenario, 45_000)

            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            await(8_000) { findNodeByText("Subtitles") != null }
            clickText("Subtitles")
            await(8_000) { findNodeByText("Sync with Audio") != null }
            var statusBeforeManual: String? = null
            scenario.onActivity { act -> statusBeforeManual = act.syncStatus }
            android.util.Log.i("AliflixTvVerify", "drawer_sync_row_present=true title='${spec.label}' lang=$lang statusBeforeManual=$statusBeforeManual")
            assertNull("Automatic background sync must stay silent (no Syncing badge); saw $statusBeforeManual", statusBeforeManual)
            val syncRow = requireNotNull(findNodeByText("Sync with Audio"))
            clickNode(syncRow)
            // Confirm manual sync finishes cleanly without hanging or staying stuck busy.
            val finished = waitFor(55_000) {
                var done = false
                scenario.onActivity { act ->
                    done = !act.syncBusy && (act.syncApplied || act.syncStatus != null)
                }
                done
            }
            var finalStatus: String? = null
            var applied = false
            scenario.onActivity { act ->
                finalStatus = act.syncStatus
                applied = act.syncApplied
            }
            android.util.Log.i("AliflixTvVerify", "drawer_sync_done=$finished applied=$applied status=$finalStatus")
            assertTrue("Sync with Audio should finish without getting stuck; status=$finalStatus", finished)
            assertTrue("Sync with Audio should apply sync instead of Retry; applied=$applied status=$finalStatus", applied && finalStatus?.startsWith("Synced") == true)
        }
    }

    private fun variedFractionsFor(titleIndex: Int): List<Double> {
        val presets = listOf(
            listOf(0.14, 0.47, 0.79),
            listOf(0.21, 0.54, 0.83),
            listOf(0.12, 0.43, 0.74),
            listOf(0.19, 0.58, 0.82),
            listOf(0.16, 0.51, 0.77),
        )
        return presets[titleIndex.coerceAtLeast(0) % presets.size]
    }

    private fun snapToDialogueCluster(
        cues: List<com.aliflix.app.player.SubtitleCue>,
        targetSec: Double,
        durationSec: Double,
    ): Double {
        if (cues.size < 20) return targetSec
        var bestStart = targetSec
        var bestCount = 0
        for (c in cues) {
            if (c.startSeconds < 30.0 || c.startSeconds > durationSec - 45.0) continue
            if (abs(c.startSeconds - targetSec) > 90.0) continue
            val count = cues.count { it.startSeconds in c.startSeconds..(c.startSeconds + 14.0) }
            if (count > bestCount || (count == bestCount && abs(c.startSeconds - targetSec) < abs(bestStart - targetSec))) {
                bestCount = count
                bestStart = (c.startSeconds - 1.0).coerceIn(30.0, (durationSec - 45.0).coerceAtLeast(30.0))
            }
        }
        return if (bestCount >= 3) bestStart else targetSec
    }

    @Test fun verifyTitlePlaybackAndSyncedSubtitles() {
        requireRealTvRun()
        val args = InstrumentationRegistry.getArguments()
        val idx = args.getString("titleIndex")?.toIntOrNull() ?: 0
        val lang = args.getString("lang") ?: "en"
        val fractions = args.getString("probeFractions")
            ?.split(',')?.mapNotNull { it.trim().toDoubleOrNull()?.takeIf { f -> f in 0.05..0.90 } }
            ?.takeIf { it.isNotEmpty() }
            ?: variedFractionsFor(idx)
        val excludedProviders = args.getString("excludeProviders")
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
            .orEmpty()
        val spec = reportedTitles[idx]
        val arabicRe = Regex("[\\u0600-\\u06FF]")
        val catalog = TvCatalogClient(instrumentation.targetContext)
        enableGuestMode(subtitleLang = lang)

        ActivityScenario.launch(TvActivity::class.java).use { scenario ->
            await(15_000) { findNodeByText("Home") != null }
            scenario.onActivity { act ->
                if (excludedProviders.isNotEmpty()) {
                    val origSources = act.sources
                    act.sources = { m, s, e, pref, low, failed, _ ->
                        origSources(m, s, e, pref, low, failed + excludedProviders)
                    }
                }
                act.startStandaloneMedia(spec.media, spec.season, spec.episode)
            }
            waitForPlaybackReady(scenario, 75_000)
            waitForCaptions(scenario, 45_000)

            var isExternal = false
            var durationMs = 0L
            scenario.onActivity { act ->
                isExternal = act.hasCaptions
                durationMs = act.engine.player?.duration?.coerceAtLeast(0L) ?: 0L
            }
            if (isExternal) {
                waitFor(65_000) {
                    var ok = false
                    scenario.onActivity { act -> ok = act.syncApplied && !act.syncBusy }
                    ok
                }
            } else {
                // Wait briefly for embedded watchdog fallback if cold open had no cues.
                waitFor(16_000) {
                    var switchedToExt = false
                    scenario.onActivity { act -> switchedToExt = act.hasCaptions }
                    switchedToExt
                }
                scenario.onActivity { act -> isExternal = act.hasCaptions }
                if (isExternal) {
                    waitFor(65_000) {
                        var ok = false
                        scenario.onActivity { act -> ok = act.syncApplied && !act.syncBusy }
                        ok
                    }
                }
            }

            var timestampsWithCue = 0
            var timestampsWithArabicCue = 0
            var acousticChecks = 0
            var maxAbsResidual = 0.0
            var width = 0
            var stayedPlaying = true
            var sawAnyStatus = false
            var lastStatus: String? = null
            val auditDetails = mutableListOf<String>()

            var initialCues: List<com.aliflix.app.player.SubtitleCue> = emptyList()
            scenario.onActivity { act -> initialCues = act.currentDisplayedCues() }
            val durationSec = (durationMs / 1000.0).coerceAtLeast(120.0)
            for (frac in fractions) {
                val baseTargetSec = snapToDialogueCluster(initialCues, durationMs * frac / 1000.0, durationSec)
                var targetMs = (baseTargetSec * 1000.0).toLong().coerceAtLeast(30_000L)
                var gotVerifiedAtFrac = false
                val maxNudge = if (isExternal) 1 else 2
                for (nudge in 0..maxNudge) {
                    val offsetMs = nudge * 45_000L
                    scenario.onActivity { act ->
                        val p = act.engine.player ?: return@onActivity
                        if (p.duration > 0L) durationMs = p.duration
                        targetMs = ((baseTargetSec * 1000.0).toLong() + offsetMs).coerceIn(30_000L, (durationMs - 45_000L).coerceAtLeast(30_000L))
                        p.seekTo(targetMs)
                        p.playWhenReady = true
                        act.engine.speech.reset()
                    }
                    waitFor(20_000) {
                        var ready = false
                        scenario.onActivity { act ->
                            val p = act.engine.player
                            ready = p != null && p.playbackState == Player.STATE_READY && p.isPlaying
                        }
                        ready
                    }

                    // Play for 18 s on external tracks (16 s embedded) so slow movies accumulate cues + PCM and silent post-seek live_relock completes.
                    var cueSample = ""
                    var frameStart = 0L
                    var frameEnd = 0L
                    var gotArabic = false
                    val endAt = SystemClock.elapsedRealtime() + if (isExternal) 18_000L else 16_000L
                    while (SystemClock.elapsedRealtime() < endAt) {
                        scenario.onActivity { act ->
                            val p = act.engine.player
                            if (p != null) {
                                width = maxOf(width, p.videoSize.width)
                                if (p.playbackState == Player.STATE_ENDED) stayedPlaying = false
                            }
                            if (frameStart == 0L) frameStart = act.engine.lastVideoFrameAtMs
                            frameEnd = act.engine.lastVideoFrameAtMs
                            if (act.syncStatus != null) {
                                sawAnyStatus = true
                                lastStatus = act.syncStatus
                            }
                            val texts = act.externalCaptionText()
                            val emb = act.lastEmbeddedCueText()
                            if (texts.isNotEmpty()) {
                                val joined = texts.joinToString(" / ").take(80)
                                if (cueSample.isEmpty()) cueSample = joined
                                if (arabicRe.containsMatchIn(joined)) gotArabic = true
                            } else if (emb.isNotEmpty() && act.hasEmbeddedCaptions()) {
                                if (cueSample.isEmpty()) cueSample = "[emb] ${emb.take(70)}"
                                if (arabicRe.containsMatchIn(emb)) gotArabic = true
                            }
                        }
                        SystemClock.sleep(350)
                    }
                    var switchedDuringWindow = false
                    scenario.onActivity { act ->
                        if (!isExternal && act.hasCaptions) {
                            switchedDuringWindow = true
                        }
                    }
                    if (switchedDuringWindow) {
                        isExternal = true
                        waitFor(65_000) {
                            var ok = false
                            scenario.onActivity { act -> ok = act.syncApplied && !act.syncBusy }
                            ok
                        }
                        scenario.onActivity { act ->
                            initialCues = act.currentDisplayedCues()
                            val p = act.engine.player ?: return@onActivity
                            p.seekTo(targetMs)
                            p.playWhenReady = true
                            act.engine.speech.reset()
                        }
                        waitFor(20_000) {
                            var ready = false
                            scenario.onActivity { act ->
                                val p = act.engine.player
                                ready = p != null && p.playbackState == Player.STATE_READY && p.isPlaying
                            }
                            ready
                        }
                        cueSample = ""
                        gotArabic = false
                        val resyncEndAt = SystemClock.elapsedRealtime() + 14_000L
                        while (SystemClock.elapsedRealtime() < resyncEndAt) {
                            scenario.onActivity { act ->
                                val p = act.engine.player
                                if (p != null) {
                                    width = maxOf(width, p.videoSize.width)
                                    if (p.playbackState == Player.STATE_ENDED) stayedPlaying = false
                                }
                                frameEnd = act.engine.lastVideoFrameAtMs
                                if (act.syncStatus != null) {
                                    sawAnyStatus = true
                                    lastStatus = act.syncStatus
                                }
                                val texts = act.externalCaptionText()
                                if (texts.isNotEmpty()) {
                                    val joined = texts.joinToString(" / ").take(80)
                                    if (cueSample.isEmpty()) cueSample = joined
                                    if (arabicRe.containsMatchIn(joined)) gotArabic = true
                                }
                            }
                            SystemClock.sleep(350)
                        }
                    }

                    if (nudge == 0) {
                        if (cueSample.isNotEmpty()) timestampsWithCue++
                        if (gotArabic) timestampsWithArabicCue++
                    } else if (cueSample.isNotEmpty()) {
                        // Replace only if initial spot was silent.
                        timestampsWithCue++
                        if (gotArabic) timestampsWithArabicCue++
                    }
                    val framesAdvanced = frameEnd >= frameStart && frameEnd > 0L

                    var clipWords = 0
                    var residualStr = "n/a"
                    if (lang == "en") {
                        var clip: Pair<Double, ByteArray>? = null
                        var activeCues: List<com.aliflix.app.player.SubtitleCue> = emptyList()
                        scenario.onActivity { act ->
                            clip = act.engine.speech.recentWavClip(10.5)
                            activeCues = act.currentDisplayedCues()
                        }
                        val captured = clip
                        if (captured != null && captured.second.size >= 160_044 && activeCues.size >= 4) {
                            val durSec = (captured.second.size - 44) / 32_000.0
                            val json = runBlocking { catalog.transcribeAudioTiming(captured.second, "en") }
                            if (json != null) {
                                val words = TvStandaloneSubtitleSync.parseWhisperWords(json, captured.first, durSec)
                                clipWords = words.size
                                if (words.size >= 6) {
                                    val check = FuzzyTranscriptAligner.alignWordsToCues(
                                        cues = activeCues,
                                        clips = listOf(words),
                                        currentPositionSeconds = captured.first + durSec / 2.0,
                                    )
                                    val corr = check?.takeIf { it.status == SyncStatus.SYNCED }?.correction
                                    if (corr != null) {
                                        acousticChecks++
                                        gotVerifiedAtFrac = true
                                        val absOff = abs(corr.offset)
                                        maxAbsResidual = maxOf(maxAbsResidual, absOff)
                                        residualStr = "%.2fs".format(java.util.Locale.US, corr.offset)
                                        android.util.Log.i(
                                            "AliflixTvAudit",
                                            "title='${spec.label}' frac=$frac posSec=${targetMs / 1000} words=$clipWords residual=$residualStr framesOk=$framesAdvanced cue='$cueSample'",
                                        )
                                        auditDetails += "f=$frac:w=$clipWords:res=$residualStr"
                                        assertTrue(
                                            "${spec.label} (en) at frac=$frac (${targetMs / 1000}s): subtitle residual $residualStr exceeds 0.90s tolerance!",
                                            absOff <= 0.90,
                                        )
                                    } else {
                                        residualStr = "unmatched"
                                        auditDetails += "f=$frac:w=$clipWords:unmatched"
                                        android.util.Log.i(
                                            "AliflixTvAudit",
                                            "title='${spec.label}' frac=$frac posSec=${targetMs / 1000} words=$clipWords residual=unmatched framesOk=$framesAdvanced cue='$cueSample'",
                                        )
                                    }
                                } else {
                                    android.util.Log.i(
                                        "AliflixTvAudit",
                                        "title='${spec.label}' frac=$frac posSec=${targetMs / 1000} whisper_few words=$clipWords cue='$cueSample'",
                                    )
                                }
                            } else {
                                android.util.Log.i(
                                    "AliflixTvAudit",
                                    "title='${spec.label}' frac=$frac posSec=${targetMs / 1000} whisper_few words=-1 cue='$cueSample'",
                                )
                            }
                        } else {
                            android.util.Log.i(
                                "AliflixTvAudit",
                                "title='${spec.label}' frac=$frac posSec=${targetMs / 1000} skip_audit pcmBytes=${captured?.second?.size ?: 0} cues=${activeCues.size} ext=$isExternal emb=${cueSample.startsWith("[emb]")}",
                            )
                        }
                        if (gotVerifiedAtFrac || nudge == maxNudge) break
                        if (cueSample.isNotEmpty()) timestampsWithCue--
                        if (gotArabic) timestampsWithArabicCue--
                    } else {
                        auditDetails += "f=$frac:ar=$gotArabic"
                        android.util.Log.i(
                            "AliflixTvAudit",
                            "title='${spec.label}' lang=ar frac=$frac posSec=${targetMs / 1000} gotAr=$gotArabic framesOk=$framesAdvanced cue='$cueSample'",
                        )
                        if (gotArabic || nudge == maxNudge) break
                    }
                }
            }

            // Verify pause & resume cycle stays healthy.
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_PAUSE)
            SystemClock.sleep(500)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_PLAY)
            val resumed = waitFor(10_000) {
                var ok = false
                scenario.onActivity { act -> ok = act.engine.player?.isPlaying == true }
                ok
            }
            var finalHasCaptions = false
            var finalHasEmbedded = false
            var finalAutoSynced = false
            scenario.onActivity { act ->
                finalHasCaptions = act.hasCaptions
                finalHasEmbedded = act.hasEmbeddedCaptions()
                finalAutoSynced = act.syncApplied
            }
            android.util.Log.i(
                "AliflixTvVerify",
                "title='${spec.label}' lang=$lang width=$width durMs=$durationMs ext=$finalHasCaptions emb=$finalHasEmbedded autoSynced=$finalAutoSynced cuesAt=$timestampsWithCue/${fractions.size} arAt=$timestampsWithArabicCue/${fractions.size} acoustic=$acousticChecks maxRes=${"%.2f".format(maxAbsResidual)}s sawStatus=$sawAnyStatus($lastStatus) resumed=$resumed stayedPlaying=$stayedPlaying [${auditDetails.joinToString(", ")}]",
            )
            assertTrue("${spec.label} ($lang): video frame width must be > 0 (got $width)", width > 0)
            assertTrue("${spec.label} ($lang): captions must load", finalHasCaptions || finalHasEmbedded)
            assertTrue("${spec.label} ($lang): playback ended prematurely", stayedPlaying)
            assertTrue("${spec.label} ($lang): failed to resume after pause", resumed)
            assertFalse("${spec.label} ($lang): automatic background sync must NOT show status in player (got $lastStatus)", sawAnyStatus)
            assertTrue("${spec.label} ($lang): expected visible cues at >= 2 timestamps (got $timestampsWithCue/${fractions.size})", timestampsWithCue >= 2)
            if (lang == "en") {
                assertTrue(
                    "${spec.label} (en): expected >= 2 acoustically verified timestamps (got $acousticChecks; ${auditDetails.joinToString(", ")})",
                    acousticChecks >= 2,
                )
            }
            if (lang == "ar") {
                if (finalHasCaptions) {
                    assertTrue(
                        "${spec.label} (ar): expected automatic sync to complete on external Arabic track (autoSynced=$finalAutoSynced)",
                        finalAutoSynced,
                    )
                }
                assertTrue("${spec.label} (ar): expected Arabic-script cues at >= 2 timestamps (got $timestampsWithArabicCue/${fractions.size})", timestampsWithArabicCue >= 2)
            }
        }
    }

    private fun enableGuestMode(subtitleLang: String = "en") {
        val ctx = instrumentation.targetContext
        ctx.getSharedPreferences("tv-link", 0).edit().clear().putBoolean("guestMode", true).commit()
        ctx.getSharedPreferences("tv-subtitle-sync", 0).edit().clear().commit()
        val libFile = ctx.filesDir.resolve("tv-library.json")
        if (libFile.exists()) libFile.delete()
        val store = TvLibraryStore(ctx)
        store.updatePreferences { it.copy(autoSubtitles = true, subtitleLanguage = subtitleLang) }
        store.close()
    }

    private fun waitForPlaybackReady(scenario: ActivityScenario<TvActivity>, timeoutMs: Long) {
        val ready = waitFor(timeoutMs) {
            var ok = false
            scenario.onActivity { act ->
                val p = runCatching { act.engine.player }.getOrNull()
                ok = p != null && act.engine.ready && p.videoSize.width > 0 && p.isPlaying
            }
            ok
        }
        assertTrue("Playback did not reach ready+playing with video frame within ${timeoutMs}ms", ready)
    }

    private fun waitForCaptions(scenario: ActivityScenario<TvActivity>, timeoutMs: Long) {
        val ok = waitFor(timeoutMs) {
            var loaded = false
            scenario.onActivity { act -> loaded = act.hasCaptions || act.hasEmbeddedCaptions() }
            loaded
        }
        if (!ok) {
            var diag = ""
            scenario.onActivity { act ->
                diag = "hasCaptions=${act.hasCaptions} hasEmbedded=${act.hasEmbeddedCaptions()} syncStatus=${act.syncStatus} err=${act.playbackError} ${act.activeTracksSummary()}"
            }
            fail("Captions did not load within ${timeoutMs}ms ($diag)")
        }
    }

    private fun await(timeoutMs: Long = 20_000L, check: () -> Boolean) {
        assertTrue("Timed out after ${timeoutMs}ms", waitFor(timeoutMs, check))
    }

    private fun waitFor(timeoutMs: Long, check: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (check()) return true
            SystemClock.sleep(250)
        }
        return false
    }

    private fun collectAllTexts(): List<String> {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it }
            node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        return out
    }

    private fun findNodeByText(target: String, ignoreCase: Boolean = true): AccessibilityNodeInfo? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.text?.toString()?.equals(target, ignoreCase = ignoreCase) == true ||
                node.contentDescription?.toString()?.equals(target, ignoreCase = ignoreCase) == true
            ) return node
            for (i in 0 until node.childCount) walk(node.getChild(i))?.let { return it }
            return null
        }
        return walk(root)
    }

    private fun clickText(target: String, ignoreCase: Boolean = true) {
        val node = findNodeByText(target, ignoreCase = ignoreCase) ?: error("UI node '$target' not found")
        clickNode(node)
    }

    private fun clickNode(node: AccessibilityNodeInfo) {
        var cur: AccessibilityNodeInfo? = node
        while (cur != null && !cur.isClickable) cur = cur.parent
        assertTrue("Node '${node.text}' was not clickable", cur?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
    }
}
