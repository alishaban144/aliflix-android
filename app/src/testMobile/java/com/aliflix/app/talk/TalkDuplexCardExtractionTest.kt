package com.aliflix.app.talk

import com.aliflix.app.model.MediaType
import com.aliflix.app.recommendation.V3CatalogMedia
import org.junit.Assert.*
import org.junit.Test

class TalkDuplexCardExtractionTest {
    @Test fun extractsSingleMultiNumberedAndColonDigitTitlesWithoutFalsePositives() {
        val single = talkAnswerTitleNames("You should try Sinners, directed by Ryan Coogler.", emptyList())
        assertTrue("Expected Sinners in $single", single.any { it.equals("Sinners", ignoreCase = true) })
        assertFalse("Should not treat director as title in $single", single.any { it.contains("Ryan Coogler", ignoreCase = true) })

        val numbered = talkAnswerTitleNames("1. Dune: Part Two\n2. Blade Runner 2049\n3. 28 Years Later", emptyList())
        assertTrue("Expected Dune: Part Two in $numbered", numbered.any { it.contains("Dune: Part Two", ignoreCase = true) })
        assertTrue("Expected Blade Runner 2049 in $numbered", numbered.any { it.contains("Blade Runner 2049", ignoreCase = true) })
        assertTrue("Expected 28 Years Later in $numbered", numbered.any { it.contains("28 Years Later", ignoreCase = true) })

        val pair = talkAnswerTitleNames("How about Arrival and Ex Machina?", emptyList())
        assertTrue("Expected Arrival in $pair", pair.any { it.equals("Arrival", ignoreCase = true) })
        assertTrue("Expected Ex Machina in $pair", pair.any { it.equals("Ex Machina", ignoreCase = true) })

        val list = talkAnswerTitleNames("Here are Sinners, Mickey 17, Companion, Warfare, and Black Bag for this year.", emptyList())
        listOf("Sinners", "Mickey 17", "Companion", "Warfare", "Black Bag").forEach { title ->
            assertTrue("Expected $title in $list", list.any { it.equals(title, ignoreCase = true) })
        }

        val mixed = talkAnswerTitleNames("For tense modern sci-fi and mystery, start with Sinners, then try Dune: Part Two, Arrival, Ex Machina, and the series Dark.", emptyList())
        listOf("Sinners", "Dune: Part Two", "Arrival", "Ex Machina", "Dark").forEach { title ->
            assertTrue("Expected $title in $mixed", mixed.any { it.equals(title, ignoreCase = true) })
        }

        val bad = talkAnswerTitleNames("That is a Horror film on Netflix from Science Fiction, directed by Denis Villeneuve.", emptyList())
        assertTrue("Expected no false positives, got $bad", bad.isEmpty())
    }

    @Test fun preservesTmdbRatingAndMetadataInCatalogueMatches() {
        val rows = listOf(
            V3CatalogMedia(
                tmdbId = 693134,
                mediaType = "movie",
                title = "Dune: Part Two",
                originalTitle = "Dune: Part Two",
                overview = "Paul Atreides unites with the Fremen.",
                posterPath = "/dune2.jpg",
                backdropPath = "/dune2-bg.jpg",
                releaseDate = "2024-02-27",
                genres = listOf("Science Fiction", "Adventure"),
                originalLanguage = "en",
                originCountries = listOf("US"),
                runtimeMinutes = 166,
                tmdbRating = 8.2,
                tmdbVoteCount = 6500,
            ),
        )
        val matched = talkCatalogueMatches(rows, "Dune 2", "movie", 0)
        assertEquals(1, matched.size)
        val card = matched.single()
        assertEquals(693134, card.id)
        assertEquals(MediaType.MOVIE, card.type)
        assertEquals(8.2, card.rating!!, 0.001)
        assertEquals(166, card.runtimeMinutes)
        assertEquals("en", card.originalLanguage)
        assertEquals(listOf("Science Fiction", "Adventure"), card.genres)
    }

    @Test fun routesTemporalAndDisplayAgainYearQueriesToDiscoveryAndFallback() {
        assertEquals(2026, talkRequestedExactYear("movies from this year", 2026))
        assertEquals(2026, talkRequestedExactYear("display again movies from 2026", 2026))
        assertEquals(2025, talkRequestedExactYear("movies from last year", 2026))
        assertNull(talkRequestedExactYear("Only films from 2020 onward", 2026))

        assertTrue(talkDiscoveryQuestion("movies from this year"))
        assertTrue(talkDiscoveryQuestion("movies from 2026"))
        assertTrue(talkDiscoveryQuestion("2026 movies"))
        assertTrue(talkDiscoveryQuestion("display again movies from 2026"))
        assertFalse(talkDiscoveryQuestion("show the cards again"))

        val cards = TalkCardContext(known = listOf(TalkTitleCard(1, MediaType.MOVIE, "Old Film", "2023", "/p.jpg")))
        assertTrue(talkDiscoveryExclusions("display again movies from 2026", cards).isEmpty())
        assertTrue(talkDiscoveryExclusions("movies from this year", cards).isEmpty())

        assertEquals("recommendations", duplexFallbackIntent("movies from this year", false, emptyList())?.toolName)
        assertEquals("recommendations", duplexFallbackIntent("display again movies from 2026", false, emptyList())?.toolName)
        assertEquals("recommendations", duplexFallbackIntent("2026 horror movies", false, emptyList())?.toolName)
    }
}
