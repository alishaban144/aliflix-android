package com.aliflix.app.talk

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.model.MediaType
import com.aliflix.app.ui.theme.AliflixMobileTheme
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class TalkTitleCardsDeviceTest {
    @get:Rule val compose=createComposeRule()
    private val titles=listOf(TalkTitleCard(27205,MediaType.MOVIE,"Inception","2010","/9gk7adHYeDvHkCSEqAvQNLV5Uge.jpg"),TalkTitleCard(70523,MediaType.TV,"Dark","2017","/apbrbWs8M9lyOpJYU5WXrpFbk1Z.jpg"))
    @Test fun speakingKeepsCardsAndSelectingTheThirdCentersItThroughFollowups() {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val session=TalkVoiceSession(InstrumentationRegistry.getInstrumentation().targetContext,scope,restoreHistory=false)
        val third=TalkTitleCard(522627,MediaType.MOVIE,"The Gentlemen","2019")
        try {
            session.debugPreviewTitles(titles+third,false)
            compose.setContent{AliflixMobileTheme{TalkVoiceScreen(session,{}, {})}}
            compose.runOnIdle{session.debugPreviewUserQuestion("Could you tell me more?")}
            compose.onNodeWithTag("talk-title-movie:27205").assertIsDisplayed()
            compose.runOnIdle{session.debugPreviewUserQuestion("Tell me about The Gentlemen")}
            compose.waitForIdle()
            compose.onNodeWithTag("talk-title-movie:27205").assertDoesNotExist()
            compose.onNodeWithTag("talk-title-tv:70523").assertDoesNotExist()
            val card=compose.onNodeWithTag("talk-title-movie:522627").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val screen=compose.onNodeWithTag("talk-screen").fetchSemanticsNode().boundsInRoot
            assertEquals("The selected card must be centered in its retained stage",screen.center.x,card.center.x,2f)
            compose.runOnIdle{session.debugPreviewUserQuestion("Why would I enjoy it?")}
            compose.onNodeWithTag("talk-title-movie:522627").assertIsDisplayed()
            screenshot("talk-focused-179.png")
        } finally {session.close();scope.cancel()}
    }
    @Test fun voiceCardsFitBetweenTheOrbAndControls() {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val session=TalkVoiceSession(InstrumentationRegistry.getInstrumentation().targetContext,scope,restoreHistory=false)
        try {
            session.debugPreviewTitles(titles,false)
            compose.setContent{AliflixMobileTheme{TalkVoiceScreen(session,{}, {})}}
            compose.onNodeWithTag("talk-orb").assertIsDisplayed()
            compose.onNodeWithTag("talk-title-movie:27205").assertIsDisplayed()
            val orb=compose.onNodeWithTag("talk-orb").fetchSemanticsNode().boundsInRoot
            val controls=compose.onNodeWithContentDescription("End conversation").fetchSemanticsNode().boundsInRoot
            for(title in titles) {
                val card=compose.onNodeWithTag("talk-title-${title.key}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("Each card must sit below the orb",card.top>=orb.bottom)
                assertTrue("Each card must sit above the conversation controls",card.bottom<=controls.top)
                assertTrue("Card metadata must retain real height",card.height>100*InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density)
            }
            screenshot("talk-cards-voice-178.png")
        } finally {session.close();scope.cancel()}
    }
    @Test fun chatCardsStayWithTheReplyAndKeepTheCompanionOrb() {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val session=TalkVoiceSession(InstrumentationRegistry.getInstrumentation().targetContext,scope,restoreHistory=false)
        try {
            session.debugPreviewTitles(titles,true)
            compose.setContent{AliflixMobileTheme{TalkVoiceScreen(session,{}, {})}}
            compose.onNodeWithTag("talk-chat-orb").assertIsDisplayed()
            compose.onNodeWithTag("talk-title-movie:27205").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("talk-title-tv:70523").performScrollTo().assertIsDisplayed()
            screenshot("talk-cards-chat-178.png")
        } finally {session.close();scope.cancel()}
    }

    @Test fun chatAutoScrollsToTurnTwoAndThreeAfterTallPosterCollection() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val session = TalkVoiceSession(InstrumentationRegistry.getInstrumentation().targetContext, scope, restoreHistory = false)
        val twelveCards = (1..12).map { idx ->
            TalkTitleCard(
                id = 8000 + idx,
                type = MediaType.MOVIE,
                title = "Surreal Movie $idx",
                year = "${2005 + idx}",
                why = "Distinct surreal hook $idx",
            )
        }
        val sixSeries = (1..6).map { idx ->
            TalkTitleCard(
                id = 9000 + idx,
                type = MediaType.TV,
                title = "Mystery Series $idx",
                year = "${2018 + idx}",
                why = "Mystery hook $idx",
            )
        }
        try {
            val turn1 = listOf(
                TalkLine("user", "suggest some surreal scifi movies to watch"),
                TalkLine("assistant", "Turn one standout summary across surreal cinema.", titles = twelveCards),
            )
            compose.setContent { AliflixMobileTheme { TalkVoiceScreen(session, {}, {}) } }
            compose.runOnIdle { session.debugPreviewConversation(turn1, textMode = true) }
            compose.waitForIdle()
            compose.onNodeWithText("suggest some surreal scifi movies to watch").assertIsDisplayed()

            val hooksText = (1..12).joinToString(" ") { idx -> "$idx. *Surreal Movie $idx* — concrete visual hook number $idx." }
            val turn2 = turn1 + listOf(
                TalkLine("user", "tell me something about each one of the posters appearing the screen"),
                TalkLine("assistant", hooksText),
            )
            compose.runOnIdle { session.debugPreviewConversation(turn2, textMode = true) }
            compose.waitForIdle()
            compose.onNodeWithText("tell me something about each one of the posters appearing the screen").assertIsDisplayed()
            compose.onNodeWithText("1. Surreal Movie 1 — concrete visual hook number 1.", substring = true).assertIsDisplayed()
            compose.onNodeWithText("12. Surreal Movie 12 — concrete visual hook number 12.", substring = true).assertIsDisplayed()

            val turn3 = turn2 + listOf(
                TalkLine("user", "Empfiehl mir 6 düstere Mystery-Serien wie Dark"),
                TalkLine("assistant", "*Mystery Series 1* und *Mystery Series 2* fesseln sofort.", titles = sixSeries),
            )
            compose.runOnIdle { session.debugPreviewConversation(turn3, textMode = true) }
            compose.waitForIdle()
            compose.onNodeWithText("Empfiehl mir 6 düstere Mystery-Serien wie Dark").assertIsDisplayed()
            compose.onNodeWithText("Mystery Series 1 und Mystery Series 2 fesseln sofort.", substring = true).assertIsDisplayed()
        } finally { session.close(); scope.cancel() }
    }

    @Test fun eightVoiceCardsFitCompletelyWithoutClippingOrOrbOverlap() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val session = TalkVoiceSession(InstrumentationRegistry.getInstrumentation().targetContext, scope, restoreHistory = false)
        val eightCards = (1..8).map { idx ->
            TalkTitleCard(
                id = 7000 + idx,
                type = MediaType.MOVIE,
                title = "Eight Card Film $idx",
                year = "${2010 + idx}",
                rating = 7.8,
            )
        }
        try {
            session.debugPreviewTitles(eightCards, false)
            compose.setContent { AliflixMobileTheme { TalkVoiceScreen(session, {}, {}) } }
            compose.waitForIdle()
            compose.onNodeWithTag("talk-orb").assertIsDisplayed()
            val orb = compose.onNodeWithTag("talk-orb").fetchSemanticsNode().boundsInRoot
            val controls = compose.onNodeWithContentDescription("End conversation").fetchSemanticsNode().boundsInRoot
            val minCardHeight = 100f * InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
            for (card in eightCards) {
                val bounds = compose.onNodeWithTag("talk-title-${card.key}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("Card ${card.title} top (${bounds.top}) must sit below orb (${orb.bottom})", bounds.top >= orb.bottom)
                assertTrue("Card ${card.title} bottom (${bounds.bottom}) must sit above controls (${controls.top})", bounds.bottom <= controls.top)
                assertTrue("Card ${card.title} height (${bounds.height}) clipped", bounds.height > minCardHeight)
            }
        } finally { session.close(); scope.cancel() }
    }

    private fun screenshot(name:String){
        val i=InstrumentationRegistry.getInstrumentation();i.uiAutomation.takeScreenshot()?.let{bitmap->
            File(i.targetContext.getExternalFilesDir(null),name).outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
        }
    }
}
