package com.aliflix.app.data

import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.RatingSourceState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression coverage for the titles that previously lost their Rotten Tomatoes score.
 *
 * Each fixture is a real page captured from Rotten Tomatoes, so the assertions describe the actual
 * markup the site serves today rather than a simplified imitation of it.
 */
class RottenTomatoesVanityResolutionTest {
    private fun page(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream("rt/$name")) { "missing fixture $name" }
            .bufferedReader()
            .use { it.readText() }
            .removePrefix(RottenTomatoesClient.BYTE_ORDER_MARK)

    private fun movie(title: String, year: String) = Media(1, MediaType.MOVIE, title, year = year)
    private fun series(title: String, year: String) = Media(2, MediaType.TV, title, year = year)

    /** Serves the same captured page for every request and resolves candidates from a fixed list. */
    private fun client(html: String, vararg hits: RottenTomatoesSearchHit) = RottenTomatoesClient(
        RottenTomatoesTransport { url -> RtHttpResponse(url, url, 200, "text/html", html, 10) },
        {},
        offlineSearchIndex(*hits),
    )

    /** A search index that answers with fixed candidates and never reaches the network. */
    private fun offlineSearchIndex(vararg hits: RottenTomatoesSearchHit) = RottenTomatoesSearchIndex(
        object : RottenTomatoesSearchIndexTransport {
            override suspend fun query(
                credentials: RottenTomatoesSearchIndex.Credentials,
                body: String,
            ): String {
                val typeId = if (body.contains("typeId = 1")) 1 else 2
                val prefix = if (typeId == 1) "/m/" else "/tv/"
                val records = hits.joinToString(",") { hit ->
                    val rt = hit.criticsScore?.let { ""","rottenTomatoes":{"criticsScore":$it}""" }.orEmpty()
                    val aka = if (hit.aliases.isNotEmpty()) {
                        ""","aka":[${hit.aliases.joinToString(",") { "\"${it.replace("\"", "\\\"")}\"" }}]"""
                    } else ""
                    val cast = if (hit.castCrew.isNotEmpty()) {
                        ""","castCrew":[${hit.castCrew.joinToString(",") { "\"${it.replace("\"", "\\\"")}\"" }}]"""
                    } else ""
                    val pop = if (hit.popularity > 0.0) ""","pageViews_popularity":${hit.popularity}""" else ""
                    """{"vanity":"${hit.path.removePrefix(prefix)}","typeId":$typeId,""" +
                        """"title":"${hit.title.replace("\"", "\\\"")}","releaseYear":${hit.year ?: 0}$rt$aka$cast$pop}"""
                }
                return """{"hits":[$records]}"""
            }

            override suspend fun discoverCredentials(
                fallback: RottenTomatoesSearchIndex.Credentials,
            ): RottenTomatoesSearchIndex.Credentials? = null
        },
    )

    private fun hit(
        path: String,
        title: String,
        year: Int,
        type: MediaType = MediaType.MOVIE,
        criticsScore: Int? = null,
        aliases: List<String> = emptyList(),
        castCrew: List<String> = emptyList(),
        popularity: Double = 0.0,
    ) = RottenTomatoesSearchHit(path, title, year, type, criticsScore, aliases, castCrew, popularity)


    @Test fun `avatar resolves despite a page creation date from its re-release`() = runBlocking {
        val result = client(page("avatar_2009.html")).loadFetchResult(movie("Avatar", "2009"))
        assertEquals(81, (result as RottenTomatoesFetchResult.Verified).rating)
    }

    @Test fun `the avengers resolves through the vanity the website uses`() = runBlocking {
        val result = client(
            page("avengers_2012.html"),
            hit("/m/marvels_the_avengers", "Marvel's the Avengers", 2012),
        ).loadFetchResult(movie("The Avengers", "2012"))
        assertEquals(91, (result as RottenTomatoesFetchResult.Verified).rating)
    }

    @Test fun `wild tales keeps its score when the page creation year is later`() = runBlocking {
        val result = client(page("wild_tales_2014.html")).loadFetchResult(movie("Wild Tales", "2014"))
        assertEquals(94, (result as RottenTomatoesFetchResult.Verified).rating)
    }

    @Test fun `caveat resolves from a slugged page whose release year is the festival year`() = runBlocking {
        val result = client(
            page("caveat_2021.html"),
            hit("/m/caveat_2021", "Caveat", 2020),
        ).loadFetchResult(movie("Caveat", "2021"))
        assertEquals(82, (result as RottenTomatoesFetchResult.Verified).rating)
    }

    @Test fun `a series whose vanity differs from its title resolves to its real page`() = runBlocking {
        // Rotten Tomatoes files the 1996 anime as Case Closed and publishes no critic score for it,
        // so the correct answer is a resolved page reported as not rated rather than a failure.
        val result = client(
            page("detective_conan_1996.html"),
            hit("/tv/case_closed_1996", "Case Closed", 1996, MediaType.TV),
        ).loadFetchResult(series("Detective Conan", "1996"))
        assertEquals(RottenTomatoesFetchResult.ConfirmedNotRated, result)
    }

    @Test fun `a wrong-year page is still rejected after the release year change`() {
        val client = RottenTomatoesClient { "" }
        val item = movie("Same Name", "2024")
        fun html(year: String) = """<title>Same Name $year - Rotten Tomatoes</title>
            <link rel="canonical" href="https://www.rottentomatoes.com/m/same_name">"""
        assertTrue(!client.isIdentityVerified(html(""), item))
        assertTrue(!client.isIdentityVerified(html("(2023)"), item))
        assertTrue(client.isIdentityVerified(html("(2024)"), item))
    }

    @Test fun `an unrelated page can never satisfy a different title`() {
        val client = RottenTomatoesClient { "" }
        assertTrue(!client.isIdentityVerified(page("avengers_2012.html"), movie("Parasite", "2019")))
    }

    @Test fun `the critic score never falls back to the audience score`() {
        val client = RottenTomatoesClient { "" }
        val html = """
            <script type="application/json" data-json="reviewsData">
              {"audienceScore":{"score":"97"},"criticsScore":{"score":"41"}}
            </script>
        """.trimIndent()
        assertEquals(41, client.parseRating(html))
    }

    @Test fun `an index hit for the wrong media type is discarded`() {
        val index = RottenTomatoesSearchIndex(
            object : RottenTomatoesSearchIndexTransport {
                override suspend fun query(
                    credentials: RottenTomatoesSearchIndex.Credentials,
                    body: String,
                ): String = error("the parser test index must never be called")

                override suspend fun discoverCredentials(
                    fallback: RottenTomatoesSearchIndex.Credentials,
                ): RottenTomatoesSearchIndex.Credentials? = null
            },
        )
        val hits = index.parseHits(
            """{"hits":[{"vanity":"wrong","typeId":1,"title":"Wrong","releaseYear":1999}]}""",
            MediaType.TV,
        )
        assertTrue(hits.isEmpty())
    }

    @Test fun `an index hit must never turn a page into a different title`() = runBlocking {
        // The index can only propose a page for the title that was asked about, and the year on the
        // page still has to agree, so a proposal cannot smuggle in an unrelated title.
        val client = RottenTomatoesClient(
            RottenTomatoesTransport { url -> RtHttpResponse(url, url, 200, "text/html", page("wild_tales_2014.html"), 5) },
            {},
            offlineSearchIndex(hit("/m/wild_tales", "Wild Tales", 2014)),
        )
        val result = client.loadFetchResult(movie("The Shining", "1980"))
        assertTrue("a different title must not be accepted, got $result", result is RottenTomatoesFetchResult.Unavailable)
    }

    @Test fun `on the silver globe resolves despite TMDB 1989 vs RT 1987 offset`() = runBlocking {
        val result = client(
            page("on_the_silver_globe_1987.html"),
            hit("/m/on_the_silver_globe", "On the Silver Globe", 1987, criticsScore = 100),
        ).loadFetchResult(movie("On the Silver Globe", "1989"))
        assertEquals(100, (result as RottenTomatoesFetchResult.Verified).rating)
    }

    @Test fun `masters of horror resolves from real captured series page`() = runBlocking {
        val result = client(
            page("masters_of_horror_2005.html"),
            hit("/tv/masters_of_horror", "Masters of Horror", 2005, MediaType.TV, criticsScore = 63),
        ).loadFetchResult(series("Masters of Horror", "2005"))
        assertEquals(63, (result as RottenTomatoesFetchResult.Verified).rating)
    }

    @Test fun `authoritative algolia criticsScore recovers when rottentomatoes html is 403 blocked or times out`() = runBlocking {
        val blockedClient = RottenTomatoesClient(
            RottenTomatoesTransport { url -> RtHttpResponse(url, url, 403, "text/html", "Access Denied", 40) },
            {},
            offlineSearchIndex(
                hit("/m/on_the_silver_globe", "On the Silver Globe", 1987, MediaType.MOVIE, criticsScore = 100),
            ),
        )
        val silverGlobe = blockedClient.loadFetchResult(movie("On the Silver Globe", "1989"))
        assertEquals(100, (silverGlobe as RottenTomatoesFetchResult.Verified).rating)

        val timeoutClient = RottenTomatoesClient(
            RottenTomatoesTransport { throw java.net.SocketTimeoutException("read timed out") },
            {},
            offlineSearchIndex(
                hit("/tv/masters_of_horror", "Masters of Horror", 2005, MediaType.TV, criticsScore = 63),
            ),
        )
        val masters = timeoutClient.loadFetchResult(series("Masters of Horror", "2005"))
        assertEquals(63, (masters as RottenTomatoesFetchResult.Verified).rating)
    }

    @Test fun `hyphenated page title matches compound title without losing identity`() {
        val client = RottenTomatoesClient { "" }
        val html = """
            <html><head><title>Hara-Kiri | Rotten Tomatoes</title>
            <link rel="canonical" href="https://www.rottentomatoes.com/m/harakiri"></head>
            <body><script type="application/json">{"releaseYear":"1962","criticsScore":{"scorePercent":"100%"}}</script></body></html>
        """.trimIndent()
        assertTrue(client.isIdentityVerified(html, movie("Harakiri", "1962")))
        assertEquals(100, client.parseRating(html))
    }

    @Test fun `perfect blue picks 1999 rated page over unrated 1997 homonym`() = runBlocking {
        val page1999 = """
            <html><head><title>Perfect Blue | Rotten Tomatoes</title>
            <link rel="canonical" href="https://www.rottentomatoes.com/m/perfect_blue_1999"></head>
            <body><media-hero><rt-text slot="metadata-prop">1999</rt-text></media-hero>
            <script type="application/json">{"criticsScore":{"scorePercent":"88%","ratingCount":59,"reviewCount":59}}</script></body></html>
        """.trimIndent()
        val unratedHomonym = """
            <html><head><title>The Perfect Blue | Rotten Tomatoes</title>
            <link rel="canonical" href="https://www.rottentomatoes.com/m/the_perfect_blue"></head>
            <body><media-hero><rt-text slot="metadata-prop">1997</rt-text></media-hero>
            <script type="application/json">{"criticsScore":{"ratingCount":0,"reviewCount":0}}</script></body></html>
        """.trimIndent()
        val rtClient = RottenTomatoesClient(
            RottenTomatoesTransport { url ->
                val body = if (url.endsWith("/m/perfect_blue_1999")) page1999 else unratedHomonym
                RtHttpResponse(url, url, 200, "text/html", body, 10)
            },
            {},
            offlineSearchIndex(
                hit("/m/the_perfect_blue", "The Perfect Blue", 1997, criticsScore = null, popularity = 10.0),
                hit("/m/perfect_blue_1999", "Perfect Blue", 1997, criticsScore = 88, popularity = 3054.0),
            ),
        )
        val result = rtClient.loadFetchResult(movie("Perfect Blue", "1997"))
        assertEquals(88, (result as RottenTomatoesFetchResult.Verified).rating)
    }

    @Test fun `tv year range metadata prop verifies premiere and end years and scorePercent parses zero percent`() {
        val client = RottenTomatoesClient { "" }
        val tvHtml = """
            <html><head><title>Masters of Horror | Rotten Tomatoes</title>
            <link rel="canonical" href="https://www.rottentomatoes.com/tv/masters_of_horror"></head>
            <body><media-hero><rt-text slot="metadata-prop">2005 - 2007</rt-text></media-hero>
            <script type="application/json">{"criticsScore":{"scorePercent":"63%","ratingCount":17,"reviewCount":17}}</script></body></html>
        """.trimIndent()
        assertTrue(client.isIdentityVerified(tvHtml, series("Masters of Horror", "2005")))
        assertEquals(63, client.parseRating(tvHtml))

        val zeroHtml = """
            <html><head><title>Gotti | Rotten Tomatoes</title>
            <link rel="canonical" href="https://www.rottentomatoes.com/m/gotti_2018"></head>
            <body><media-hero><rt-text slot="metadata-prop">2018</rt-text></media-hero>
            <script type="application/json">{"criticsScore":{"scorePercent":"0%","ratingCount":57,"reviewCount":57}}</script></body></html>
        """.trimIndent()
        assertEquals(0, client.parseRating(zeroHtml))
        val roundTripped = Media.fromJson(movie("Gotti", "2018").copy(rottenTomatoesRating = 0, rottenTomatoesState = RatingSourceState.VERIFIED).toJson())
        assertEquals(0, roundTripped.rottenTomatoesRating)
    }

    @Test fun `json-ld AudienceScore never leaks as Tomatometer and under-five critic reviews is not rated`() = runBlocking {
        val audienceOnlyHtml = """
            <html><head><title>A Dog's Will | Rotten Tomatoes</title>
            <link rel="canonical" href="https://www.rottentomatoes.com/m/o_auto_da_compadecida"></head>
            <body>
            <media-hero><rt-text slot="metadata-prop">2000</rt-text></media-hero>
            <script type="application/ld+json">
              {"@type":"Movie","name":"A Dog's Will","aggregateRating":{"@type":"AggregateRating","name":"AudienceScore","ratingValue":"94","description":"The Audience Score"}}
            </script>
            <script type="application/json">
              {"criticsScore":{"ratingCount":1,"reviewCount":1,"title":"Tomatometer"},"audienceScore":{"scorePercent":"94%"}}
            </script>
            <p>Tomatometer 1 Reviews 94% Popcornmeter</p>
            </body></html>
        """.trimIndent()
        val rtClient = client(
            audienceOnlyHtml,
            hit("/m/o_auto_da_compadecida", "A Dog's Will", 2000, criticsScore = null),
        )
        assertEquals(null, rtClient.parseRating(audienceOnlyHtml))
        assertTrue(rtClient.hasConfirmedNoCriticRating(audienceOnlyHtml))
        assertEquals(RottenTomatoesFetchResult.ConfirmedNotRated, rtClient.loadFetchResult(movie("A Dog's Will", "2000")))
    }

    @Test fun `algolia uses bundled key immediately and refreshes only on 401 or 403`() = runBlocking {
        var discoverCalls = 0
        var queryCalls = 0
        val index = RottenTomatoesSearchIndex(
            object : RottenTomatoesSearchIndexTransport {
                override suspend fun query(credentials: RottenTomatoesSearchIndex.Credentials, body: String): String = ""
                override suspend fun queryWithStatus(
                    credentials: RottenTomatoesSearchIndex.Credentials,
                    body: String,
                ): RottenTomatoesSearchResponse {
                    queryCalls++
                    return if (credentials.searchKey == RottenTomatoesSearchCredentials.BUNDLED.searchKey) {
                        RottenTomatoesSearchResponse(403, "")
                    } else {
                        RottenTomatoesSearchResponse(
                            200,
                            """{"hits":[{"vanity":"on_the_silver_globe","typeId":1,"title":"On the Silver Globe","releaseYear":1987,"rottenTomatoes":{"criticsScore":100}}]}""",
                        )
                    }
                }
                override suspend fun discoverCredentials(
                    fallback: RottenTomatoesSearchIndex.Credentials,
                ): RottenTomatoesSearchIndex.Credentials {
                    discoverCalls++
                    return fallback.copy(searchKey = "rotated-key")
                }
            },
        )
        val hits = index.resolve(movie("On the Silver Globe", "1989"))
        assertEquals(1, discoverCalls)
        assertTrue(queryCalls >= 2)
        assertEquals("/m/on_the_silver_globe", hits.single().path)
        assertEquals(100, hits.single().criticsScore)
    }

    @Test fun `cast and originalTitle disambiguate same-title same-year films`() {
        val rtClient = RottenTomatoesClient { "" }
        val hunt = Media(
            id = 103663,
            type = MediaType.MOVIE,
            title = "The Hunt",
            originalTitle = "Jagten",
            year = "2012",
            cast = listOf("Mads Mikkelsen"),
        )
        val ranked = rtClient.rankSearchHits(
            listOf(
                hit("/m/the_hunt_2012", "The Hunt", 2012, criticsScore = 83, aliases = listOf("La Caza"), popularity = 500.0),
                hit("/m/the_hunt_2013", "The Hunt", 2012, criticsScore = 92, aliases = listOf("Jagten"), castCrew = listOf("Mads Mikkelsen"), popularity = 100.0),
            ),
            hunt,
        )
        assertEquals("/m/the_hunt_2013", ranked.first().hit.path)
        assertEquals(92, ranked.first().hit.criticsScore)
    }
}
