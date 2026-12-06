@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player

import android.content.Intent
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.AliflixApplication
import com.aliflix.app.data.PlaybackProviderRepository
import com.aliflix.app.model.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Real film, original published captions, normal-speed selected decoded audio.
 * No injected VAD decisions, artificial speech annotations or generated audio.
 * Opt-in because it streams the public Blender film to the attached phone.
 */
class RealFilmQuickSyncDeviceTest {
    @Test fun realFilmSynchronizesFromItsSilentOpeningAndFromPlaybackHistory() = verify(false)
    @Test fun secondFilmWithEarlySubtitlesSynchronizes() = verify(true)
    @Test fun sintelCaptionsSynchronizeAcrossTheDialogue() = verify(false, sintel = true)
    @Test fun wrongFilmSubtitlesNeverReportSuccess() = verify(false, wrong = true)
    @Test fun repeatedSubtitlePatternsNeverReportSuccess() = verify(false, repetitive = true)
    @Test fun oneTapDownloadsVerifiedCaptionsFromAnEmptyPlayer() = verify(false, download = true)
    private fun verify(
        second: Boolean,
        wrong: Boolean = false,
        repetitive: Boolean = false,
        sintel: Boolean = false,
        download: Boolean = false,
    ) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("physicalQuickSync") == "true")
        grantNativeFixtureNetworkPermission()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = requireNotNull(context.getExternalFilesDir(null))
        val fixture = when {
            download -> Triple(2147482985, "Tears of Steel", "TOS-en.srt")
            sintel -> Triple(2147482986, "Sintel", "Sintel-en.srt")
            second -> Triple(2147482987, "Elephants Dream", "ED-en.srt")
            else -> Triple(2147482984, "Tears of Steel", "TOS-en.srt")
        }
        val truth = parseTimedTextSubtitleCues(File(root, fixture.third).readText())
        assertTrue(truth.size >= if (sintel) 25 else 70)
        val delay = InstrumentationRegistry.getArguments().getString("captionOffset")?.toDoubleOrNull()
            ?: when {
                download -> 0.0
                second -> -4.5
                else -> 7.25
            }
        val warmOnly = InstrumentationRegistry.getArguments().getString("warmOnly") == "true"
        val input = if (wrong) parseTimedTextSubtitleCues(File(root, "ED-en.srt").readText())
            else if (repetitive) (0..180).map { SubtitleCue(it * 3.0, it * 3.0 + 1.5, "Repeated dialogue") } else truth
        val target = input.map { it.copy(startSeconds = it.startSeconds + delay, endSeconds = it.endSeconds + delay) }
        val selection = PlaybackSelection(Media(fixture.first, MediaType.MOVIE, fixture.second+" — real film sync validation"))
        val localVideo = when {
            sintel -> "sintel-dialogue.mp4"
            second -> "ed-dialogue.mp4"
            else -> null
        }
        val secondServer = localVideo?.let { NativeBackgroundPlaybackTest.FixtureServer(File(root, it).readBytes()) }
        val captionOrigin = "https://download.blender.org/demo/movies/ToS/subtitles"
        val candidateCaptions = if (download) JSONArray().apply {
            for (file in listOf("missing-track.srt", "TOS-en.srt")) {
                put(JSONObject().put("language", "en").put("file", "$captionOrigin/$file"))
            }
        }.toString() else ""
        val request = NativePlaybackRequest(
            secondServer?.url ?: "https://download.blender.org/demo/movies/ToS/tears_of_steel_720p.mov",
            if (secondServer!=null) "video/mp4" else "video/quicktime",
            "https://mango.blender.org/", "Aliflix", "", selection.media.title, 0, true,
            if (download) "" else nativeSubtitlesVtt(subtitleCuesJson(target), 0.0),
            selectionJson = selection.nativeJson(), subtitleLanguage = "en", sourceSubtitleOptions = candidateCaptions,
        )
        val payload = File(context.cacheDir, "native-request-${java.util.UUID.randomUUID()}.json").apply { writeText(request.toJson()) }
        val report = File(root, when {
            download -> "quick-sync-download-device.txt"
            wrong -> "quick-sync-wrong-title-device.txt"
            repetitive -> "quick-sync-repeated-device.txt"
            second -> "quick-sync-second-film-device.txt"
            else -> "quick-sync-real-film-device.txt"
        })
        val preferences = context.getSharedPreferences(PlaybackProviderRepository.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        val autoDisplayKey = PlaybackProviderRepository.KEY_AUTO_DISPLAY_SUBTITLES
        val languageKey = PlaybackProviderRepository.KEY_PREFERRED_SUBTITLE_LANGUAGE
        val previousAutoDisplay = preferences.all[autoDisplayKey] as? Boolean
        val previousLanguage = preferences.getString(languageKey, null)
        val manualChoices = context.getSharedPreferences("native-subtitle-choice", android.content.Context.MODE_PRIVATE)
        val previousChoices = manualChoices.all
        try {
            if (download) preferences.edit().putBoolean(autoDisplayKey, false).putString(languageKey, "EN").commit()
            ActivityScenario.launch<NativePlayerActivity>(Intent(context, NativePlayerActivity::class.java)
                .putExtra("requestFile", payload.name), nativePhoneLaunchOptions()).use { scenario ->
                await("Real film playback ready", 60_000) { var ready = false; scenario.onActivity {
                    ready = it.playbackUiState.audioSyncAvailable && it.playbackController?.isPlaying == true
                }; ready }
                var original = NativePlaybackService.originalSubtitles()
                if (download) {
                    assertTrue(original.isNullOrBlank())
                    scenario.onActivity { assertNull(it.playbackUiState.activeSubtitleTrack) }
                } else {
                    assertEquals("Playback must have the injected subtitle file before sync",
                        parseTimedTextSubtitleCues(request.subtitlesVtt),
                        parseTimedTextSubtitleCues(nativeSubtitlesVtt(requireNotNull(original), 0.0)))
                }
                report.writeText("film=${fixture.second},offsetInjected=$delay,normalSpeed=true\n")
                fun checkSync(cold: Boolean, expectMatch: Boolean) {
                    var began = 0L
                    var discontinuities = 0
                    var buffers = 0
                    val listener = object : Player.Listener {
                        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) { discontinuities++ }
                        override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_BUFFERING) buffers++ }
                    }
                    scenario.onActivity {
                        val player = requireNotNull(it.playbackController)
                        if (cold && !second && !sintel && !warmOnly) assertTrue("Tap before the first spoken cue", player.currentPosition < truth.first().startSeconds * 1000)
                        it.resetSubtitleSync()
                        player.addListener(listener)
                        began = android.os.SystemClock.elapsedRealtime()
                        it.syncWithAudio()
                    }
                    await("Bounded real-film sync", if (cold || !expectMatch || kotlin.math.abs(delay)>30) 30_000 else 12_000) {
                        var done = false
                        scenario.onActivity { done = it.playbackUiState.audioSyncState in listOf("Synced", "No dialogue", "Retry") }
                        done
                    }
                    scenario.onActivity {
                        val elapsed = android.os.SystemClock.elapsedRealtime() - began
                        val status = it.playbackUiState.audioSyncState
                        report.appendText("cold=$cold,state=$status,elapsedMs=$elapsed,discontinuities=$discontinuities,buffers=$buffers\n")
                        if (expectMatch) {
                            assertEquals("Sync failed: ${NativePlaybackService.speechDiagnostics()}", "Synced", status)
                            assertTrue(it.playbackUiState.audioSyncApplied)
                            if (download && cold) {
                                assertEquals("$captionOrigin/TOS-en.srt", it.playbackUiState.activeSubtitleTrack?.downloadToken)
                                assertNull(it.playbackUiState.subtitleError)
                                original = NativePlaybackService.originalSubtitles()
                                val installed = parseTimedTextSubtitleCues(nativeSubtitlesVtt(original, 0.0))
                                assertEquals(truth, installed)
                                report.appendText("downloadedCues=${installed.size},language=en\n")
                            }
                            val key = subtitleCorrectionKey(requireNotNull(NativePlaybackService.activeRequest), selection.key, requireNotNull(original),
                                stableAudioTrackKey(NativePlaybackService.selectedAudioFingerprint()))
                            val correction = requireNotNull(it.appliedSubtitleCorrection)
                            val stored = SubtitleCorrectionStore(context).get(key)
                            if (correction.model in setOf("asr_fuzzy_local", "local_scene")) assertNull(stored)
                            else assertEquals(correction, stored)
                            assertEquals(-delay, correction.offset, .6)
                            assertEquals(1.0, correction.rate, .0001)
                            assertTrue(requireNotNull(it.playbackController).isPlaying)
                            assertEquals(0, discontinuities)
                            assertEquals(0, buffers)
                            report.appendText("offset=${correction.offset},rate=${correction.rate},score=${correction.confidence},model=${correction.model}\n")
                        } else {
                            assertNotEquals("Wrong/ambiguous dialogue was accepted", "Synced", status)
                            assertFalse(it.playbackUiState.audioSyncApplied)
                        }
                        requireNotNull(it.playbackController).removeListener(listener)
                        it.resetSubtitleSync()
                        assertEquals(original, NativePlaybackService.originalSubtitles())
                        assertFalse(it.playbackUiState.audioSyncApplied)
                    }
                }
                if (!wrong && !repetitive && !warmOnly) checkSync(cold = true, expectMatch = true)
                if (!download) {
                    val warmStart = if (sintel) 130_000L else 0L
                    if (warmStart>0L) scenario.onActivity { it.playbackController?.seekTo(warmStart) }
                    await("Real dialogue history arrives", 120_000) { var heard = false; scenario.onActivity {
                        heard = (it.playbackController?.currentPosition ?: 0) >= warmStart+85_000
                    }; heard }
                    checkSync(cold = false, expectMatch = !wrong && !repetitive)
                }
            }
        } finally {
            if (download) {
                val editor = preferences.edit().putString(languageKey, previousLanguage)
                if (previousAutoDisplay == null) editor.remove(autoDisplayKey) else editor.putBoolean(autoDisplayKey, previousAutoDisplay)
                editor.commit()
                val choices = manualChoices.edit()
                for (key in listOf("manual-owner", "manual-content", "enabled", "language")) {
                    when (val value = previousChoices[key]) {
                        is String -> choices.putString(key, value)
                        is Boolean -> choices.putBoolean(key, value)
                        else -> choices.remove(key)
                    }
                }
                choices.commit()
            }
            val observed = NativePlaybackService.quickSpeechEvidence()
            File(root, if (second) "quick-sync-second-film-evidence.json" else "quick-sync-real-film-evidence.json").writeText(org.json.JSONObject()
                .put("windows", org.json.JSONArray().apply { observed.forEach { window ->
                    put(org.json.JSONObject().put("start", window.start).put("bits", window.speech.joinToString("") { if (it >= .5) "1" else "0" }))
                } }).put("target", subtitleCuesJson(target)).put("truth", subtitleCuesJson(truth)).toString())
            secondServer?.close(); payload.delete(); context.stopService(Intent(context, NativePlaybackService::class.java))
            val app = context.applicationContext as AliflixApplication
            app.playbackProgressStore.removeMedia(selection.media); app.libraryStore.removeRecent(selection.media)
        }
    }
    private fun await(description: String, timeout: Long, condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeout
        while (android.os.SystemClock.elapsedRealtime() < deadline) { if (condition()) return; Thread.sleep(100) }
        fail("$description; ${NativePlaybackService.speechDiagnostics()}")
    }
}
