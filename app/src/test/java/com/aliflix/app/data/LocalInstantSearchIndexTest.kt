package com.aliflix.app.data

import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import org.junit.Assert.*
import org.junit.Test

class LocalInstantSearchIndexTest {
    @Test fun matchesPrefixesAcronymsTyposAndOriginalTitlesInstantly() {
        val index = LocalInstantSearchIndex()
        val corpus = listOf(
            Media(155, MediaType.MOVIE, "The Dark Knight", tmdbVoteCount = 32000),
            Media(120, MediaType.MOVIE, "The Lord of the Rings: The Fellowship of the Ring", tmdbVoteCount = 24000),
            Media(157336, MediaType.MOVIE, "Interstellar", tmdbVoteCount = 35000),
            Media(71446, MediaType.TV, "Money Heist", originalTitle = "La Casa de Papel", tmdbVoteCount = 17000),
            Media(1100, MediaType.TV, "How I Met Your Mother", tmdbVoteCount = 5000),
        )
        index.record(corpus)
        assertEquals(155, index.search("dark nite", "All").firstOrNull()?.id)
        assertEquals(120, index.search("lotr", "All").firstOrNull()?.id)
        assertEquals(157336, index.search("interstllar", "Movies").firstOrNull()?.id)
        assertTrue(index.search("interstllar", "Series").isEmpty())
        assertEquals(71446, index.search("la casa de papel", "All").firstOrNull()?.id)
        assertEquals(1100, index.search("himym", "Series").firstOrNull()?.id)
        assertTrue(index.search("i", "Movies").any { it.id == 157336 })
        assertTrue(index.suggest("da", "Movies").contains("The Dark Knight"))
    }
}
