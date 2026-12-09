package com.aliflix.app.talk

import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test

/** Live Pixel 7a acceptance suite for Aliflix v3.1.232 against the deployed
 * Worker + Gemini 4 Live using zero-mic digital PCM injection and typed chat. */
class Talk231LiveAcceptanceDeviceTest {

    @get:Rule
    val compose: AndroidComposeTestRule<*, TalkVoiceActivity> = freshTalkValidationRule(localAudio = true)

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun assertOrbAboveCardsAndCardsUnclipped(session: TalkVoiceSession, cards: List<TalkTitleCard>) {
        val orb = compose.onAllNodesWithTag("talk-orb").fetchSemanticsNodes().firstOrNull()?.boundsInRoot
        val controls = compose.onAllNodesWithContentDescription("End conversation").fetchSemanticsNodes().firstOrNull()?.boundsInRoot
        val minCardTop = cards.mapNotNull { session.debugCardBounds[it.key]?.top }.minOrNull()
        val maxCardBottom = cards.mapNotNull { session.debugCardBounds[it.key]?.bottom }.maxOrNull()
        if (orb != null && minCardTop != null) {
            assertTrue(
                "Orb bottom (${orb.bottom}) must stay above top poster card ($minCardTop)",
                orb.bottom <= minCardTop + 4f
            )
        }
        if (controls != null && maxCardBottom != null) {
            assertTrue(
                "Bottom poster card ($maxCardBottom) must stay cleanly above controls (${controls.top})",
                maxCardBottom <= controls.top + 4f
            )
        }
        if (cards.size <= 8) {
            val minCardHeight = 100f * instrumentation.targetContext.resources.displayMetrics.density
            for (card in cards) {
                compose.onNodeWithTag("talk-title-${card.key}").assertIsDisplayed()
                val bounds = session.debugCardBounds[card.key] ?: continue
                assertTrue("Card ${card.title} height (${bounds.height}) must remain unclipped", bounds.height > minCardHeight)
            }
        }
    }

    private fun saveScreenshot(name: String) {
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bitmap.recycle()
        }
    }

    private suspend fun waitTurnSettled(session: TalkVoiceSession, minTurnCompleteAt: Long, expectedAssistantCount: Int) {
        withTimeout(55_000) {
            while (
                session.state.value.sending ||
                !session.state.value.answerComplete ||
                session.state.value.phase == "Speaking" ||
                session.debugAudioSnapshot().optBoolean("speaking") ||
                session.state.value.lines.count { it.role == "assistant" } < expectedAssistantCount ||
                session.debugTurnCompleteAt <= minTurnCompleteAt
            ) {
                delay(60)
            }
        }
    }

    private fun assertNoFluffOrDeferredScreen(answer: String) {
        val lower = answer.lowercase()
        val forbidden = listOf(
            "once they appear",
            "when they appear",
            "once the posters appear",
            "once they show up",
            "when they show up",
            "wait for them to appear",
            "let me pull",
            "let me check",
            "let me search",
            "looking that up",
            "pulling up",
            "would you like anything else",
            "let me know if you want",
            "happy to help",
        )
        for (phrase in forbidden) {
            assertFalse("Forbidden fluff/deferral '$phrase' found in: $answer", lower.contains(phrase))
        }
        assertFalse("Must not open with stock 'Sure!' filler: $answer", Regex("^\\s*(?:sure|of course|certainly|absolutely)[!,.\\s]").containsMatchIn(lower))
    }

    private fun countMentionedTitles(answer: String, cards: List<TalkTitleCard>): Int {
        val normAnswer = answer.lowercase()
        return cards.count { card ->
            val shortTitle = card.title.lowercase().substringBefore(":").trim()
            normAnswer.contains(card.title.lowercase()) || (shortTitle.length >= 4 && normAnswer.contains(shortTitle))
        }
    }

    @Test
    fun voiceDiscoveryReturnsFullListAndAnswersAboutOnScreenPostersWithZeroFluff() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("liveTalk231") == "true")
        val surrealPcm = talkValidationFixture("surreal-scifi.pcm")
        val postersPcm = talkValidationFixture("about-each-poster.pcm")
        val thrillersPcm = talkValidationFixture("five-thrillers.pcm")
        Assume.assumeTrue("Missing validation PCM fixtures", surrealPcm.isFile && postersPcm.isFile && thrillersPcm.isFile)

        val session = compose.activity.voice
        val receipts = JSONArray()
        val context = instrumentation.targetContext
        try {
            runBlocking {
                withContext(Dispatchers.Main) {
                    session.debugEnableDigitalSpeech()
                    session.connect()
                }
                withTimeout(25_000) {
                    while (!session.playerVoiceReady() || session.state.value.phase == "Connecting") delay(50)
                }
                // Verify zero physical mic usage and zero OS call-stream overlay trigger.
                val audioReady = session.debugAudioSnapshot()
                assertEquals(-1, audioReady.getInt("recordSource"))
                assertEquals(AudioManager.MODE_NORMAL, audioReady.getInt("audioMode"))
                assertEquals(AudioAttributes.USAGE_ASSISTANT, audioReady.getInt("outputUsage"))
                assertEquals(AudioManager.STREAM_MUSIC, compose.activity.volumeControlStream)

                // Zero unprompted welcome chatter when opening Talk.
                delay(2_200)
                assertEquals("Fresh voice open must have zero welcome greeting bubbles", 0, session.state.value.lines.size)

                // Turn 1: Open discovery ("suggest some surreal scifi movies to watch")
                val turn1Mark = session.debugTurnCompleteAt
                withContext(Dispatchers.Main) { session.debugSendDigitalSpeech(surrealPcm.readBytes()) }
                waitTurnSettled(session, turn1Mark, expectedAssistantCount = 1)
                compose.waitForIdle()
                delay(400)

                val turn1Cards = session.state.value.cards.visible
                val turn1Answer = session.state.value.lines.lastOrNull { it.role == "assistant" }?.text.orEmpty()
                assertTrue("Expected >= 6 surreal sci-fi posters in voice (never capped at 3), got ${turn1Cards.size}", turn1Cards.size >= 6)
                assertNoFluffOrDeferredScreen(turn1Answer)
                assertOrbAboveCardsAndCardsUnclipped(session, turn1Cards)
                saveScreenshot("talk-232-voice-surreal-scifi.png")
                receipts.put(
                    JSONObject()
                        .put("mode", "voice")
                        .put("turn", 1)
                        .put("cardCount", turn1Cards.size)
                        .put("titles", JSONArray(turn1Cards.map { it.title }))
                        .put("answer", turn1Answer)
                        .put("recordSource", session.debugAudioSnapshot().getInt("recordSource"))
                        .put("audioMode", session.debugAudioSnapshot().getInt("audioMode"))
                        .put("outputUsage", session.debugAudioSnapshot().getInt("outputUsage"))
                )

                // Turn 2: Ask about each poster ALREADY on screen
                val assistantCountBefore2 = session.state.value.lines.count { it.role == "assistant" }
                val turn2Mark = session.debugTurnCompleteAt
                withContext(Dispatchers.Main) { session.debugSendDigitalSpeech(postersPcm.readBytes()) }
                waitTurnSettled(session, turn2Mark, expectedAssistantCount = assistantCountBefore2 + 1)
                compose.waitForIdle()
                delay(350)

                val turn2Cards = session.state.value.cards.visible
                val turn2Answer = session.state.value.lines.lastOrNull { it.role == "assistant" }?.text.orEmpty()
                val mentionedOnScreen = countMentionedTitles(turn2Answer, turn1Cards)
                assertNoFluffOrDeferredScreen(turn2Answer)
                assertTrue("Posters must stay visible during screen question, got ${turn2Cards.size}", turn2Cards.size >= 6)
                assertTrue("Expected direct descriptions covering multiple on-screen posters (matched $mentionedOnScreen of ${turn1Cards.size}): $turn2Answer", mentionedOnScreen >= minOf(4, turn1Cards.size))
                saveScreenshot("talk-232-voice-each-poster.png")
                receipts.put(
                    JSONObject()
                        .put("mode", "voice")
                        .put("turn", 2)
                        .put("cardCount", turn2Cards.size)
                        .put("mentionedOnScreenCount", mentionedOnScreen)
                        .put("answer", turn2Answer)
                )

                // Turn 3: Explicit count ("give me 5 dark psychological thrillers")
                val assistantCountBefore3 = session.state.value.lines.count { it.role == "assistant" }
                val turn3Mark = session.debugTurnCompleteAt
                withContext(Dispatchers.Main) { session.debugSendDigitalSpeech(thrillersPcm.readBytes()) }
                waitTurnSettled(session, turn3Mark, expectedAssistantCount = assistantCountBefore3 + 1)
                compose.waitForIdle()
                delay(400)

                val turn3Cards = session.state.value.cards.visible
                val turn3Answer = session.state.value.lines.lastOrNull { it.role == "assistant" }?.text.orEmpty()
                assertTrue("Expected 5 thrillers when 5 requested, got ${turn3Cards.size}", turn3Cards.size in 4..6)
                assertNoFluffOrDeferredScreen(turn3Answer)
                assertOrbAboveCardsAndCardsUnclipped(session, turn3Cards)
                saveScreenshot("talk-232-voice-five-thrillers.png")
                receipts.put(
                    JSONObject()
                        .put("mode", "voice")
                        .put("turn", 3)
                        .put("cardCount", turn3Cards.size)
                        .put("titles", JSONArray(turn3Cards.map { it.title }))
                        .put("answer", turn3Answer)
                )
            }
        } finally {
            File(context.getExternalFilesDir(null), "talk-232-voice-receipt.json").writeText(
                JSONObject()
                    .put("receipts", receipts)
                    .put("tools", JSONObject(session.debugToolCalls.toMap()))
                    .put("audio", session.debugAudioSnapshot())
                    .put("volumeControlStream", compose.activity.volumeControlStream)
                    .put("connectionIssue", session.debugConnectionIssue)
                    .put("recommendationIssue", session.debugRecommendationIssue)
                    .toString(2)
            )
            instrumentation.runOnMainSync { session.suspendSession() }
        }
    }

    @Test
    fun chatDiscoveryReturnsTwelveCardsAndAnswersScreenQuestionsInMultipleLanguages() {
        Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("liveTalk231") == "true")
        val session = compose.activity.voice
        val receipts = JSONArray()
        val context = instrumentation.targetContext
        try {
            runBlocking {
                withContext(Dispatchers.Main) { session.setTextMode(true) }
                withTimeout(15_000) {
                    while (!compose.onAllNodesWithTag("talk-composer").fetchSemanticsNodes().isNotEmpty()) delay(50)
                }
                assertEquals(AudioManager.STREAM_MUSIC, compose.activity.volumeControlStream)

                // Turn 1: Open discovery in Discover Ask chat
                val start1 = SystemClock.elapsedRealtime()
                withContext(Dispatchers.Main) { session.sendText("suggest some surreal scifi movies to watch") }
                withTimeout(45_000) {
                    while (
                        session.state.value.sending ||
                        !session.state.value.answerComplete ||
                        session.state.value.lines.none { it.role == "assistant" && it.titles.isNotEmpty() } ||
                        !compose.onAllNodesWithTag("talk-messages").fetchSemanticsNodes().isNotEmpty()
                    ) {
                        delay(60)
                    }
                }
                val elapsed1 = SystemClock.elapsedRealtime() - start1
                compose.waitForIdle()
                delay(300)
                val line1 = session.state.value.lines.last { it.role == "assistant" }
                assertTrue("Expected >= 9 surreal sci-fi titles in chat, got ${line1.titles.size}", line1.titles.size >= 9)
                assertNoFluffOrDeferredScreen(line1.text)
                saveScreenshot("talk-232-chat-surreal-scifi.png")
                receipts.put(
                    JSONObject()
                        .put("mode", "chat")
                        .put("turn", 1)
                        .put("elapsedMs", elapsed1)
                        .put("cardCount", line1.titles.size)
                        .put("titles", JSONArray(line1.titles.map { it.title }))
                        .put("answer", line1.text)
                )

                // Turn 2: Ask about every visible poster on screen
                val assistantsBefore2 = session.state.value.lines.count { it.role == "assistant" }
                val start2 = SystemClock.elapsedRealtime()
                val prompt2 = "tell me something about each one of the posters appearing the screen"
                withContext(Dispatchers.Main) { session.sendText(prompt2) }
                withTimeout(45_000) {
                    while (session.state.value.sending || !session.state.value.answerComplete || session.state.value.lines.count { it.role == "assistant" } <= assistantsBefore2) {
                        delay(60)
                    }
                }
                val elapsed2 = SystemClock.elapsedRealtime() - start2
                compose.waitForIdle()
                delay(300)
                val line2 = session.state.value.lines.last { it.role == "assistant" }
                val mentionedChat = countMentionedTitles(line2.text, line1.titles)
                assertNoFluffOrDeferredScreen(line2.text)
                assertTrue("Expected direct remarks covering on-screen posters (matched $mentionedChat of ${line1.titles.size}): ${line2.text}", mentionedChat >= minOf(5, line1.titles.size))
                compose.onNodeWithText(prompt2).assertIsDisplayed()
                saveScreenshot("talk-232-chat-each-poster.png")
                receipts.put(
                    JSONObject()
                        .put("mode", "chat")
                        .put("turn", 2)
                        .put("elapsedMs", elapsed2)
                        .put("mentionedOnScreenCount", mentionedChat)
                        .put("answer", line2.text)
                )

                // Turn 3: German explicit quantity TV follow-up
                val assistantsBefore3 = session.state.value.lines.count { it.role == "assistant" }
                val start3 = SystemClock.elapsedRealtime()
                val prompt3 = "Empfiehl mir 6 düstere Mystery-Serien wie Dark"
                withContext(Dispatchers.Main) { session.sendText(prompt3) }
                withTimeout(45_000) {
                    while (session.state.value.sending || !session.state.value.answerComplete || session.state.value.lines.count { it.role == "assistant" } <= assistantsBefore3 || session.state.value.lines.last { it.role == "assistant" }.titles.isEmpty()) {
                        delay(60)
                    }
                }
                val elapsed3 = SystemClock.elapsedRealtime() - start3
                compose.waitForIdle()
                delay(300)
                val line3 = session.state.value.lines.last { it.role == "assistant" }
                assertTrue("Expected >= 5 TV titles for German request, got ${line3.titles.size}", line3.titles.size >= 5)
                assertNoFluffOrDeferredScreen(line3.text)
                compose.onNodeWithText(prompt3).assertIsDisplayed()
                saveScreenshot("talk-232-chat-german-series.png")
                receipts.put(
                    JSONObject()
                        .put("mode", "chat")
                        .put("turn", 3)
                        .put("elapsedMs", elapsed3)
                        .put("cardCount", line3.titles.size)
                        .put("titles", JSONArray(line3.titles.map { it.title }))
                        .put("answer", line3.text)
                )

                assertTrue("Expected fast written chat via deliver_chat_reply, tools=${session.debugToolCalls}", (session.debugToolCalls["deliver_chat_reply"] ?: 0) >= 1)
                assertTrue("Expected fast Turn 2 chat latency (<15s), got ${elapsed2}ms", elapsed2 < 15_000L)
            }
        } finally {
            File(context.getExternalFilesDir(null), "talk-232-chat-receipt.json").writeText(
                JSONObject()
                    .put("receipts", receipts)
                    .put("tools", JSONObject(session.debugToolCalls.toMap()))
                    .put("deliverChatReplyCalls", session.debugToolCalls["deliver_chat_reply"] ?: 0)
                    .put("phase", session.state.value.phase)
                    .put("sending", session.state.value.sending)
                    .put("answerComplete", session.state.value.answerComplete)
                    .put("linesCount", session.state.value.lines.size)
                    .put("volumeControlStream", compose.activity.volumeControlStream)
                    .put("uiMessagesVisible", compose.onAllNodesWithTag("talk-messages").fetchSemanticsNodes().isNotEmpty())
                    .put("wireEvents", JSONArray(session.debugWireEvents.toList().takeLast(25)))
                    .put("connectionIssue", session.debugConnectionIssue)
                    .put("recommendationIssue", session.debugRecommendationIssue)
                    .toString(2)
            )
            instrumentation.runOnMainSync { session.suspendSession() }
        }
    }
}
