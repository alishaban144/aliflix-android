package com.aliflix.app.talk

import com.aliflix.app.model.MediaType
import com.aliflix.app.recommendation.V3CatalogMedia
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TalkTitleMatcherTest {
    private val exMachina = TalkTitleCard(264660, MediaType.MOVIE, "Ex Machina", "2014", "/ex.jpg")
    private val sicario = TalkTitleCard(273481, MediaType.MOVIE, "Sicario", "2015", "/sic.jpg")
    private val mulholland = TalkTitleCard(1018, MediaType.MOVIE, "Mulholland Drive", "2001", "/mul.jpg")
    private val inception = TalkTitleCard(27205, MediaType.MOVIE, "Inception", "2010", "/inc.jpg")
    private val arrival = TalkTitleCard(329865, MediaType.MOVIE, "Arrival", "2016", "/arr.jpg")
    private val dark = TalkTitleCard(70523, MediaType.TV, "Dark", "2017", "/dark.jpg")
    private val visible = listOf(exMachina, sicario, mulholland, inception, arrival, dark)

    @Test
    fun resolvesMispronouncedTitlesOnScreen() {
        val ctx = TalkCardContext().show(visible, replaceGroup = true)
        assertEquals(listOf("movie:264660"), ctx.references("tell me about ex makina").map { it.key })
        assertEquals(listOf("movie:273481"), ctx.references("what about sika rio").map { it.key })
        assertEquals(listOf("movie:1018"), ctx.references("explain mull holland").map { it.key })
        assertEquals(listOf("movie:27205"), ctx.references("open in sepshon").map { it.key })
        assertEquals(listOf("movie:329865"), ctx.resolve("arival").map { it.key })
        assertEquals(listOf("movie:264660"), ctx.references("tell me about machina").map { it.key })
        assertEquals(listOf("movie:264660"), ctx.references("open makina").map { it.key })
        assertEquals(listOf("movie:1018"), ctx.references("what about holland").map { it.key })
        val withShawshank = TalkCardContext().show(
            visible + TalkTitleCard(278, MediaType.MOVIE, "The Shawshank Redemption", "1994", "/sh.jpg"),
            replaceGroup = true,
        )
        assertEquals(listOf("movie:278"), withShawshank.references("play shawshank").map { it.key })
    }

    @Test
    fun mispronouncedFollowUpPreservesAndFocusesOnScreenCard() {
        val ctx = TalkCardContext().show(visible, replaceGroup = true)
        val next = ctx.question("tell me about ex makina")
        assertEquals(listOf("movie:264660"), next.visible.map { it.key })
    }

    @Test
    fun ignoresGenericNonCinemaPhrases() {
        val ctx = TalkCardContext().show(visible, replaceGroup = true)
        assertTrue(ctx.references("What is the capital of France?").isEmpty())
        assertTrue(ctx.references("tell me about that movie").isEmpty())
        assertNull(TalkTitleMatcher.matchBestCard("the movie", visible, visible.map { it.key }.toSet()))
        assertNull(TalkTitleMatcher.matchBestCard("something good", visible, visible.map { it.key }.toSet()))
        val synthetic = listOf(
            TalkTitleCard(1, MediaType.MOVIE, "A choice"),
            TalkTitleCard(3, MediaType.MOVIE, "C choice"),
        )
        assertTrue(TalkCardContext().show(synthetic, replaceGroup = true).references("What did I ask in my first question?").isEmpty())
    }

    @Test
    fun turnContextIncludesLikelyReferencedTitlesForFuzzySpeech() {
        val ctx = TalkCardContext().show(visible, replaceGroup = true)
        val lines = listOf(
            TalkLine("assistant", "Here are six picks.", titles = visible),
            TalkLine("user", "tell me about ex makina"),
        )
        val text = talkTurnContext(lines, ctx).getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue("Expected likelyReferencedTitles in turn context: $text", text.contains("likelyReferencedTitles"))
        assertTrue(text.contains("Ex Machina"))
    }

    @Test
    fun catalogueMatchesUsesPhoneticFallbackConservatively() {
        val rows = listOf(
            V3CatalogMedia(
                tmdbId = 264660,
                mediaType = "movie",
                title = "Ex Machina",
                originalTitle = null,
                overview = null,
                posterPath = null,
                backdropPath = null,
                releaseDate = "2014-01-21",
                genres = emptyList(),
                originalLanguage = "en",
                originCountries = listOf("US"),
                runtimeMinutes = null,
                tmdbRating = null,
                tmdbVoteCount = 12000,
            ),
            V3CatalogMedia(
                tmdbId = 550,
                mediaType = "movie",
                title = "Fight Club",
                originalTitle = null,
                overview = null,
                posterPath = null,
                backdropPath = null,
                releaseDate = "1999-10-15",
                genres = emptyList(),
                originalLanguage = "en",
                originCountries = listOf("US"),
                runtimeMinutes = null,
                tmdbRating = null,
                tmdbVoteCount = 28000,
            ),
        )
        val hit = talkCatalogueMatches(rows, "ex makina", "movie", 0)
        assertEquals(1, hit.size)
        assertEquals(264660, hit.single().id)

        val miss = talkCatalogueMatches(rows, "completely unrelated", "movie", 0)
        assertTrue(miss.isEmpty())
        assertNotNull(TalkTitleMatcher.matchBestCard("ex makina", visible, visible.map { it.key }.toSet()))
    }

    @Test
    fun multiAccentNoisyAndFillerWrappedSweepResolvesAccurately() {
        val catalog = listOf(
            TalkTitleCard(264660, MediaType.MOVIE, "Ex Machina", "2014", "/ex.jpg"),
            TalkTitleCard(273481, MediaType.MOVIE, "Sicario", "2015", "/sic.jpg"),
            TalkTitleCard(1018, MediaType.MOVIE, "Mulholland Drive", "2001", "/mul.jpg"),
            TalkTitleCard(27205, MediaType.MOVIE, "Inception", "2010", "/inc.jpg"),
            TalkTitleCard(329865, MediaType.MOVIE, "Arrival", "2016", "/arr.jpg"),
            TalkTitleCard(70523, MediaType.TV, "Dark", "2017", "/dark.jpg"),
            TalkTitleCard(335984, MediaType.MOVIE, "Blade Runner 2049", "2017", "/br.jpg"),
            TalkTitleCard(496243, MediaType.MOVIE, "Parasite", "2019", "/par.jpg", originalTitle = "Gisaengchung"),
            TalkTitleCard(129, MediaType.MOVIE, "Spirited Away", "2001", "/sa.jpg", originalTitle = "Sen to Chihiro no Kamikakushi"),
            TalkTitleCard(9323, MediaType.MOVIE, "Ghost in the Shell", "1995", "/gits.jpg", originalTitle = "Kokaku Kidotai"),
            TalkTitleCard(10494, MediaType.MOVIE, "Perfect Blue", "1997", "/pb.jpg"),
            TalkTitleCard(670, MediaType.MOVIE, "Oldboy", "2003", "/old.jpg"),
            TalkTitleCard(157336, MediaType.MOVIE, "Interstellar", "2014", "/int.jpg"),
            TalkTitleCard(194, MediaType.MOVIE, "Amélie", "2001", "/ame.jpg", originalTitle = "Le Fabuleux Destin d'Amélie Poulain"),
            TalkTitleCard(95396, MediaType.TV, "Severance", "2022", "/sev.jpg"),
            TalkTitleCard(1429, MediaType.TV, "Attack on Titan", "2013", "/aot.jpg", originalTitle = "Shingeki no Kyojin"),
            TalkTitleCard(37854, MediaType.TV, "One Piece", "1999", "/op.jpg"),
            TalkTitleCard(6977, MediaType.MOVIE, "No Country for Old Men", "2007", "/nc.jpg"),
            TalkTitleCard(475557, MediaType.MOVIE, "Joker", "2019", "/jok.jpg"),
            TalkTitleCard(120467, MediaType.MOVIE, "The Grand Budapest Hotel", "2014", "/gbh.jpg"),
            TalkTitleCard(1124, MediaType.MOVIE, "The Prestige", "2006", "/pre.jpg"),
            TalkTitleCard(77, MediaType.MOVIE, "Memento", "2000", "/mem.jpg"),
            TalkTitleCard(141, MediaType.MOVIE, "Donnie Darko", "2001", "/dd.jpg"),
            TalkTitleCard(185, MediaType.MOVIE, "A Clockwork Orange", "1971", "/aco.jpg"),
            TalkTitleCard(155, MediaType.MOVIE, "The Dark Knight", "2008", "/tdk.jpg"),
            TalkTitleCard(244786, MediaType.MOVIE, "Whiplash", "2014", "/whi.jpg"),
            TalkTitleCard(38, MediaType.MOVIE, "Eternal Sunshine of the Spotless Mind", "2004", "/es.jpg"),
            TalkTitleCard(207, MediaType.MOVIE, "Dead Poets Society", "1989", "/dps.jpg"),
            TalkTitleCard(637, MediaType.MOVIE, "Life Is Beautiful", "1997", "/lib.jpg", originalTitle = "La Vita è Bella"),
        )
        val ctx = TalkCardContext().show(catalog, replaceGroup = true, limit = 24)
        val fullKeys = catalog.map { it.key }.toSet()

        val positiveCases = listOf(
            // Hesitation & filler wrappers
            "um uh wait tell me about like ex makina please" to "movie:264660",
            "hmm well actually open ex mashina" to "movie:264660",
            "uh hey what about inter stelar" to "movie:157336",
            "wait play severens please" to "tv:95396",
            // Arabic / German / French / Spanish / Indian-accented English ASR distortions
            "ex mah kee nah" to "movie:264660",
            "eks makina" to "movie:264660",
            "sika rio" to "movie:273481",
            "zikario" to "movie:273481",
            "mull holland" to "movie:1018",
            "mulholand drive" to "movie:1018",
            "in sepshon" to "movie:27205",
            "inseption" to "movie:27205",
            "arival" to "movie:329865",
            "arrefal" to "movie:329865",
            "barasite" to "movie:496243",
            "parasit" to "movie:496243",
            "bade runner 2049" to "movie:335984",
            "bled runner" to "movie:335984",
            "old boi" to "movie:670",
            "interstellar" to "movie:157336",
            "intersteler" to "movie:157336",
            "amelie" to "movie:194",
            "ameli" to "movie:194",
            "sevrance" to "tv:95396",
            "severanse" to "tv:95396",
            "spiritid away" to "movie:129",
            "spirited a way" to "movie:129",
            "goast in the shell" to "movie:9323",
            "perfekt blue" to "movie:10494",
            "grand budabest hotel" to "movie:120467",
            "presteege" to "movie:1124",
            "mamento" to "movie:77",
            "doni darko" to "movie:141",
            "donny darko" to "movie:141",
            "wiplash" to "movie:244786",
            "whiplsh" to "movie:244786",
            // Original foreign titles
            "gisaengchung" to "movie:496243",
            "shingeki no kyojin" to "tv:1429",
            "la vita e bella" to "movie:637",
            // Conversational multilingual lead-ins
            "erzähl mir über intersteller" to "movie:157336",
            "öffne severanse bitte" to "tv:95396",
            "tell me more about wiplash" to "movie:244786",
            "explain mamento please" to "movie:77",
            "play perfec blue" to "movie:10494",
        )
        val misses = mutableListOf<String>()
        for ((utterance, expectedKey) in positiveCases) {
            val hits = ctx.references(utterance).map { it.key }
            val fallback = TalkTitleMatcher.matchBestCard(utterance, catalog, fullKeys)?.key
            if (expectedKey !in hits && fallback != expectedKey) {
                misses.add("'$utterance' -> expected=$expectedKey got=$hits fallback=$fallback")
            }
        }
        assertTrue("Missed phonetic/accent cases (${misses.size}):\n${misses.joinToString("\n")}", misses.isEmpty())

        val negativeTraps = listOf(
            "make it darker",
            "what time is it",
            "give me five comedies",
            "don't play anything",
            "something bright and funny",
            "how is the weather today",
            "tell me a joke please",
            "find me romantic movies",
            "pause the video",
            "turn up the volume",
            "switch to German",
            "show me something new",
        )
        val falsePositives = negativeTraps.mapNotNull { trap ->
            val ref = ctx.references(trap).map { it.title }
            val best = TalkTitleMatcher.matchBestCard(trap, catalog, fullKeys)?.title
            if (ref.isNotEmpty() || best != null) "$trap (ref=$ref, best=$best)" else null
        }
        assertTrue("Unexpected false positives on negative traps: $falsePositives", falsePositives.isEmpty())
    }

    @Test
    fun blockingToolResponseOmitsSchedulingAndWillContinue() {
        val response = talkFunctionResponse(
            id = "call-1",
            name = "recommendations",
            result = org.json.JSONObject().put("status", "displayed_on_screen"),
            scheduling = null,
        )
        assertFalse(response.has("scheduling"))
        assertFalse(response.has("willContinue"))
        assertEquals("displayed_on_screen", response.getJSONObject("response").getString("status"))
    }
}
