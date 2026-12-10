package com.aliflix.app.talk

import com.aliflix.app.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Talk231ScreenAwarenessTest {

    private fun sampleCards(count: Int, type: MediaType = MediaType.MOVIE): List<TalkTitleCard> =
        (1..count).map { i ->
            TalkTitleCard(
                id = 1000 + i,
                type = type,
                title = "Sample Film $i",
                year = "${2010 + i}",
                posterPath = "/poster$i.jpg",
                why = "Reason $i",
                genres = listOf("Sci-Fi"),
                runtimeMinutes = 100 + i,
                rating = 7.5,
            )
        }

    @Test
    fun showKeepsEightToSixteenCardsAndPopulatesVisibleOnScreen() {
        val cards = sampleCards(10)
        val context = TalkCardContext().show(cards, replaceGroup = true)

        assertEquals(10, context.visible.size)
        val snapshot = context.snapshot()
        assertEquals(10, snapshot.getInt("displayedCount"))
        val visibleOnScreen = snapshot.getJSONArray("visibleOnScreen")
        assertEquals(10, visibleOnScreen.length())
        assertEquals(1, visibleOnScreen.getJSONObject(0).getInt("position"))
        assertEquals(10, visibleOnScreen.getJSONObject(9).getInt("position"))
        assertTrue(snapshot.getString("instruction").contains("ALREADY DISPLAYED"))
        assertTrue(snapshot.getString("instruction").contains("once they appear"))
    }

    @Test
    fun posterOnScreenQuestionsPreserveVisibleCardsAndResolveAllTitles() {
        val cards = sampleCards(8)
        val context = TalkCardContext().show(cards, replaceGroup = true)

        val query = "tell me something about each one of the posters appearing the screen"
        assertFalse(talkDiscoveryQuestion(query, hasRecommendations = true))
        assertFalse(talkDiscoveryQuestion(query, hasRecommendations = false))
        assertFalse(talkCanDismissCards(query, context.visible))

        val next = context.question(query)
        assertEquals(8, next.visible.size)
        assertEquals(cards.map { it.key }, context.references(query).map { it.key })

        val nonMovie = context.question("What is the capital of France?")
        assertTrue(nonMovie.visible.isEmpty())
    }

    @Test
    fun ordinalReferencesResolveAcrossEightPlusCardsAndLanguages() {
        val cards = sampleCards(12)
        val context = TalkCardContext().show(cards, replaceGroup = true)

        val picked = context.references("compare the 3rd and 10th movies")
        assertEquals(listOf("movie:1003", "movie:1010"), picked.map { it.key })

        val german = context.references("erzähl mir mehr über den zweiten")
        assertEquals(listOf("movie:1002"), german.map { it.key })
    }

    @Test
    fun recommendationArgsDetectSingularShowAndInheritTvGroup() {
        val showArgs = talkRecommendationArgs("recommend a surreal miniseries to watch")
        assertEquals("tv", showArgs.getString("mediaType"))

        val tvContext = TalkCardContext().show(sampleCards(8, MediaType.TV), replaceGroup = true)
        val followUpArgs = talkRecommendationArgs("more like these", tvContext)
        assertEquals("tv", followUpArgs.getString("mediaType"))
    }

    @Test
    fun voiceCardStagePlacesUpToTwentyFourCardsInThreeColumns() {
        val twelve = talkVoiceCardPlacements(width = 360f, count = 12, fontScale = 1f)
        assertEquals(12, twelve.size)
        assertEquals(4, twelve.map { it.y }.distinct().size)

        val eight = talkVoiceCardPlacements(width = 371f, count = 8, fontScale = 1f)
        assertEquals(8, eight.size)
        assertEquals(3, eight.map { it.y }.distinct().size)
        assertTrue(eight.all { it.height > 150f })
        assertTrue(eight.maxOf { it.y + it.height } <= 545f)

        assertEquals(94f, talkVoiceCardPlacements(width = 371f, count = 5, fontScale = 1f).first().width, 0.01f)
        assertEquals(98f, talkVoiceCardPlacements(width = 371f, count = 2, fontScale = 1f).first().width, 0.01f)
        assertEquals(116f, talkVoiceCardPlacements(width = 371f, count = 1, fontScale = 1f).first().width, 0.01f)

        val capped = talkVoiceCardPlacements(width = 360f, count = 30, fontScale = 1f)
        assertEquals(24, capped.size)
    }

    @Test
    fun providerQuotaRecognizesHttp429() {
        assertTrue(talkProviderQuotaFailure(429, ""))
        assertTrue(talkProviderQuotaFailure(4429, "quota"))
    }

    @Test
    fun turnContextAndSnapshotStayCompactWithTwelveRichCards() {
        val richCards = (1..12).map { i ->
            TalkTitleCard(
                id = 2000 + i,
                type = MediaType.MOVIE,
                title = "Rich Surreal Film $i",
                year = "${2000 + i}",
                posterPath = "/verylongposterpath_$i.jpg",
                originalTitle = "Original Title $i",
                why = "Hypnotic atmospheric journey number $i with richly detailed world-building",
                genres = listOf("Science Fiction", "Mystery", "Drama"),
                runtimeMinutes = 115 + i,
                originalLanguage = "en",
                status = "Released",
                rating = 8.1,
            )
        }
        val context = TalkCardContext().show(richCards, replaceGroup = true)
        val lines = listOf(
            TalkLine("user", "suggest some surreal scifi movies to watch"),
            TalkLine("assistant", "Three standouts plus the full list.", titles = richCards),
        )
        val wireText = talkTurnContext(lines, context).getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue("Expected compact talkTurnContext (< 11500 chars), got ${wireText.length}", wireText.length < 11_500)

        val snapshot = context.snapshot()
        assertEquals(12, snapshot.getInt("displayedCount"))
        val visibleOnScreen = snapshot.getJSONArray("visibleOnScreen")
        assertEquals(12, visibleOnScreen.length())
        assertEquals(1, visibleOnScreen.getJSONObject(0).getInt("position"))
        assertEquals(12, visibleOnScreen.getJSONObject(11).getInt("position"))
        assertEquals(12, snapshot.getJSONArray("visible").length())
        assertEquals(12, snapshot.getJSONArray("recommendationGroup").length())
        assertEquals(12, snapshot.getJSONArray("recent").length())
    }
}
