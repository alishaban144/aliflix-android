@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player

import android.content.Intent
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.AliflixApplication
import com.aliflix.app.model.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Real film, original published captions, normal-speed selected decoded audio.
 * No injected VAD decisions, artificial speech annotations or generated audio.
 * Opt-in because it streams the public Blender film to the attached phone.
 */
class RealFilmQuickSyncDeviceTest {
    @Test fun realFilmSynchronizesFromItsSilentOpeningAndFromPlaybackHistory() = verify(false)
    @Test fun secondFilmWithEarlySubtitlesSynchronizes() = verify(true)
    @Test fun wrongFilmSubtitlesNeverReportSuccess() = verify(false, wrong = true)
    @Test fun repeatedSubtitlePatternsNeverReportSuccess() = verify(false, repetitive = true)
    private fun verify(second: Boolean, wrong: Boolean = false, repetitive: Boolean = false) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("physicalQuickSync") == "true")
        grantNativeFixtureNetworkPermission()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = requireNotNull(context.getExternalFilesDir(null))
        val truth = parseTimedTextSubtitleCues(File(root, if (second) "ED-en.srt" else "TOS-en.srt").readText())
        assertTrue(truth.size >= 70)
        val delay = if (second) -4.5 else 7.25
        val input = if (wrong) parseTimedTextSubtitleCues(File(root, "ED-en.srt").readText())
            else if (repetitive) (0..180).map { SubtitleCue(it * 3.0, it * 3.0 + 1.5, "Repeated dialogue") } else truth
        val target = input.map { it.copy(startSeconds = it.startSeconds + delay, endSeconds = it.endSeconds + delay) }
        val selection = PlaybackSelection(Media(if (second) 2147482987 else 2147482988, MediaType.MOVIE, if (second) "Elephants Dream — real film sync validation" else "Tears of Steel — real film sync validation"))
        val secondServer = if (second) NativeBackgroundPlaybackTest.FixtureServer(File(root, "ed-dialogue.mp4").readBytes()) else null
        val request = NativePlaybackRequest(
            if (second) requireNotNull(secondServer).url else "https://download.blender.org/demo/movies/ToS/tears_of_steel_720p.mov", if (second) "video/mp4" else "video/quicktime",
            "https://mango.blender.org/", "Aliflix", "", selection.media.title, 0, true,
            nativeSubtitlesVtt(subtitleCuesJson(target), 0.0), selectionJson = selection.nativeJson(), subtitleLanguage = "en",
        )
        val payload = File(context.cacheDir, "native-request-${java.util.UUID.randomUUID()}.json").apply { writeText(request.toJson()) }
        val report = File(root, if (wrong) "quick-sync-wrong-title-device.txt" else if (repetitive) "quick-sync-repeated-device.txt" else if (second) "quick-sync-second-film-device.txt" else "quick-sync-real-film-device.txt")
        try {
            ActivityScenario.launch<NativePlayerActivity>(Intent(context, NativePlayerActivity::class.java)
                .putExtra("requestFile", payload.name), nativePhoneLaunchOptions()).use { scenario ->
                await("Real film playback ready", 60_000) { var ready = false; scenario.onActivity {
                    ready = it.playbackUiState.audioSyncAvailable && it.playbackController?.isPlaying == true
                }; ready }
                val original = requireNotNull(NativePlaybackService.originalSubtitles())
                report.writeText("film=${if (second) "Elephants Dream" else "Tears of Steel"},normalSpeed=true\n")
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
                        if (cold && !second) assertTrue("Tap before the first spoken cue", player.currentPosition < truth.first().startSeconds * 1000)
                        it.resetSubtitleSync()
                        player.addListener(listener)
                        began = android.os.SystemClock.elapsedRealtime()
                        it.syncWithAudio()
                    }
                    await("Bounded real-film sync", if (cold || !expectMatch) 30_000 else 12_000) {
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
                            val key = subtitleCorrectionKey(requireNotNull(NativePlaybackService.activeRequest), selection.key, original,
                                stableAudioTrackKey(NativePlaybackService.selectedAudioFingerprint()))
                            val correction = requireNotNull(SubtitleCorrectionStore(context).get(key))
                            assertEquals(-delay, correction.offset, .6)
                            assertEquals(1.0, correction.rate, .0001)
                            assertTrue(requireNotNull(it.playbackController).isPlaying)
                            assertEquals(0, discontinuities)
                            assertEquals(0, buffers)
                            report.appendText("offset=${correction.offset},rate=${correction.rate},score=${correction.confidence}\n")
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
                if (!wrong && !repetitive) checkSync(cold = true, expectMatch = true)
                await("Real dialogue history arrives", 100_000) { var heard = false; scenario.onActivity {
                    heard = (it.playbackController?.currentPosition ?: 0) >= 85_000
                }; heard }
                checkSync(cold = false, expectMatch = !wrong && !repetitive)
            }
        } finally {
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
