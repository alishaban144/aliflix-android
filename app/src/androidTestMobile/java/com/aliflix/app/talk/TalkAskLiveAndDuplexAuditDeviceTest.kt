package com.aliflix.app.talk

import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.ui.theme.AliflixMobileTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Live emulator audit for Duplex streaming cards (+ TMDB ratings) and Ask Live multi-turn UX. */
class TalkAskLiveAndDuplexAuditDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun duplexStreamingTranscriptResolvesEveryCardWithTmdbRatingWithoutCancelling() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val session = TalkVoiceSession(context, scope, restoreHistory = false)
        try {
            compose.setContent { AliflixMobileTheme { TalkVoiceScreen(session, onStart = {}, onClose = {}, onDuplex = {}) } }
            val startAt = SystemClock.elapsedRealtime()
            var firstCardAt = 0L

            // Simulate realistic streaming Duplex voice transcript deltas (250ms cadence).
            val chunks = listOf(
                "For tense modern sci-fi and mystery, start with Sinners, ",
                "then try Dune: Part Two, ",
                "Arrival, ",
                "Ex Machina, ",
                "and the series Dark.",
            )
            runBlocking {
                val txId = "duplex-audit-tx-1"
                session.recordDuplexTranscript("user-audit-1", "user", "Recommend great sci-fi and thriller titles", stopped = true)
                for ((i, chunk) in chunks.withIndex()) {
                    session.recordDuplexTranscript(txId, "assistant", chunk, stopped = false)
                    val waitEnd = SystemClock.elapsedRealtime() + 260L
                    while (SystemClock.elapsedRealtime() < waitEnd) {
                        if (firstCardAt == 0L && session.state.value.cards.visible.isNotEmpty()) {
                            firstCardAt = SystemClock.elapsedRealtime() - startAt
                        }
                        delay(40)
                    }
                    Log.i(
                        "TalkAudit",
                        "duplex chunk=$i visible=${session.state.value.cards.visible.map { "${it.title}:${it.rating}" }}",
                    )
                }
                session.recordDuplexTranscript(txId, "assistant", "", stopped = true)

                val expectedNames = listOf("Sinners", "Dune: Part Two", "Arrival", "Ex Machina", "Dark")
                val deadline = SystemClock.elapsedRealtime() + 14_000L
                while (SystemClock.elapsedRealtime() < deadline) {
                    val visible = session.state.value.cards.visible
                    if (firstCardAt == 0L && visible.isNotEmpty()) firstCardAt = SystemClock.elapsedRealtime() - startAt
                    val allPresent = expectedNames.all { name ->
                        visible.any { it.title.equals(name, ignoreCase = true) || it.title.contains(name, ignoreCase = true) }
                    }
                    val allRated = allPresent && expectedNames.all { name ->
                        val match = visible.first { it.title.equals(name, ignoreCase = true) || it.title.contains(name, ignoreCase = true) }
                        match.posterPath != null && (match.rating ?: 0.0) > 0.0
                    }
                    if (allRated) break
                    delay(150)
                }
            }

            val totalMs = SystemClock.elapsedRealtime() - startAt
            val cards = session.state.value.cards.visible
            val summary = cards.joinToString(" | ") { "${it.title} (${it.year}) poster=${it.posterPath != null} rating=${it.rating}" }
            Log.i("TalkAudit", "DUPLEX_SUMMARY firstCardMs=$firstCardAt totalMs=$totalMs count=${cards.size} cards=[$summary]")

            // Verify every single mentioned title got a card with poster + TMDB rating > 0.
            listOf("Sinners", "Dune: Part Two", "Arrival", "Ex Machina", "Dark").forEach { name ->
                val match = cards.firstOrNull { it.title.equals(name, ignoreCase = true) || it.title.contains(name, ignoreCase = true) }
                assertNotNull("Duplex missing card for '$name'. Got: $summary", match)
                assertNotNull("Duplex missing poster for '$name'", match!!.posterPath)
                assertTrue("Duplex missing positive TMDB rating for '$name': ${match.rating}", (match.rating ?: 0.0) > 0.0)
            }

            // Also verify exact 2026 Duplex routing & exclusion invariants.
            assertEquals(2026, talkRequestedExactYear("movies from this year", currentYear = 2026))
            assertEquals(2026, talkRequestedExactYear("display again movies from 2026", currentYear = 2026))
            assertTrue(talkDiscoveryQuestion("display again movies from 2026", hasRecommendations = true))
            assertFalse(talkDiscoveryQuestion("show the cards again", hasRecommendations = true))
            assertTrue(talkDiscoveryExclusions("display again movies from 2026", session.state.value.cards).isEmpty())
            assertNotNull(duplexFallbackIntent("movies from this year", hasActivePlayer = false, candidates = cards))
            assertNotNull(duplexFallbackIntent("display again movies from 2026", hasActivePlayer = false, candidates = cards))

            compose.onNodeWithTag("talk-mode-live").assertIsDisplayed()
            compose.onNodeWithTag("talk-mode-duplex").assertIsDisplayed()
            compose.waitUntil(timeoutMillis = 6_000L) {
                runCatching {
                    compose.onNodeWithTag("talk-title-${cards.first().key}").assertIsDisplayed()
                    compose.onNodeWithTag("talk-poster-${cards.first().key}-loaded", useUnmergedTree = true).assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }
            compose.waitForIdle()
            Thread.sleep(600) // Allow remaining Coil poster bitmaps to settle for screenshot inspection.
            compose.waitForIdle()
            captureScreenshot("talk-duplex-cards.png")
        } finally {
            session.close()
            scope.cancel()
        }
    }

    @Test fun comprehensiveAskLiveMultiTurnAudit() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val session = TalkVoiceSession(context, scope, restoreHistory = false)
        session.setTextMode(true)
        try {
            compose.setContent { AliflixMobileTheme { TalkVoiceScreen(session, onStart = {}, onClose = {}, onDuplex = {}) } }
            runBlocking {
                val prompts = listOf(
                    "discovery_scifi" to "Suggest 6 atmospheric sci-fi movies",
                    "refine_tv" to "Actually give me 4 mind-bending mystery series like Dark",
                    "compare_named" to "Compare Arrival and Interstellar in two lines",
                    "temporal_this_year" to "movies from this year",
                    "temporal_today" to "what is today's date",
                    "temporal_2026_again" to "display again movies from 2026",
                )
                for ((label, prompt) in prompts) {
                    val beforeLines = session.state.value.lines.count { it.role == "assistant" }
                    val beforeGen = session.debugReadyGeneration
                    val startedAt = SystemClock.elapsedRealtime()
                    var firstCardMs = -1L
                    var firstTextMs = -1L
                    var connectMs = -1L
                    session.sendText(prompt)
                    val deadline = startedAt + 35_000L
                    while (SystemClock.elapsedRealtime() < deadline) {
                        val st = session.state.value
                        if (connectMs < 0 && session.debugReadyGeneration > beforeGen) {
                            connectMs = SystemClock.elapsedRealtime() - startedAt
                        }
                        if (firstCardMs < 0 && st.lines.lastOrNull { it.role == "assistant" }?.titles?.isNotEmpty() == true &&
                            st.lines.count { it.role == "assistant" } > beforeLines
                        ) {
                            firstCardMs = SystemClock.elapsedRealtime() - startedAt
                        }
                        if (firstTextMs < 0 && st.lines.count { it.role == "assistant" } > beforeLines &&
                            st.lines.lastOrNull { it.role == "assistant" }?.text?.isNotBlank() == true
                        ) {
                            firstTextMs = SystemClock.elapsedRealtime() - startedAt
                        }
                        val settled = st.lines.count { it.role == "assistant" } > beforeLines &&
                            !st.sending && st.answerComplete
                        if (settled) break
                        delay(100)
                    }
                    val totalMs = SystemClock.elapsedRealtime() - startedAt
                    val st = session.state.value
                    val assistant = st.lines.lastOrNull { it.role == "assistant" }
                    val titles = assistant?.titles.orEmpty()
                    val rated = titles.count { (it.rating ?: 0.0) > 0.0 }
                    val postered = titles.count { it.posterPath != null }
                    val years = titles.map { it.year }.filter { it.isNotBlank() }
                    val detailList = titles.joinToString(",") { "${it.key}:${it.title}(${it.year}):${it.rating}" }
                    Log.i(
                        "TalkAudit",
                        "LIVE_TURN label=$label connectMs=$connectMs firstCardMs=$firstCardMs firstTextMs=$firstTextMs totalMs=$totalMs " +
                            "cards=${titles.size} postered=$postered/${titles.size} rated=$rated/${titles.size} years=$years items=[$detailList] " +
                            "tools=${session.debugToolCalls} recIssue=${session.debugRecommendationIssue} " +
                            "answer='${assistant?.text?.replace('\n', ' ')?.take(220)}'",
                    )
                    if (label == "discovery_scifi") {
                        assertTrue("Expected discovery cards for sci-fi prompt", titles.isNotEmpty())
                        assertEquals("All discovery cards must have TMDB ratings", titles.size, rated)
                        compose.waitUntil(timeoutMillis = 8_000L) {
                            runCatching {
                                compose.onNodeWithTag("talk-title-${titles.first().key}").assertIsDisplayed()
                                compose.onNodeWithTag("talk-poster-${titles.first().key}-loaded", useUnmergedTree = true).assertIsDisplayed()
                                true
                            }.getOrDefault(false)
                        }
                        compose.waitForIdle()
                        Thread.sleep(900)
                        compose.waitForIdle()
                        captureScreenshot("talk-live-cards.png")
                    }
                }
            }
        } finally {
            session.close()
            scope.cancel()
        }
    }

    private fun captureScreenshot(name: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.takeScreenshot()?.let { bitmap ->
            val out = inst.targetContext.getExternalFilesDir(null)!!.resolve(name)
            out.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
}
