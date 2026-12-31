package com.aliflix.app.player

import com.aliflix.app.model.*
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class RamoflixNativeCatalogTest {
    private val movie = PlaybackSelection(Media(550, MediaType.MOVIE, "Fight Club"), source = PlaybackSource.ramoflix())
    private val tv = movie.copy(media = Media(1396, MediaType.TV, "Breaking Bad"), seasonNumber = 2, episodeNumber = 3)
    private val movieHtml = """<script id="servers-js-extra">var Servers = {"id":"550","embedru":"https://soap2night.cc/embed/movie/tt0137523","vidlink":"https://player.videasy.to/movie/550"};</script>
        <section id="servers"><li class="server" onclick="loadServer(embedru)">Vidsrc</li><li class="server" onclick="loadServer(vidlink)">Videasy</li></section>"""
    private val tvHtml = """<script id="episodes-js-extra">var Episodes = {"tvid":"1396","post_id":"468"};</script>
        <section id="servers"><li class="server" data-load-embed-host="Vidfast" data-load-season="1" data-load-episode="1">Vidsrc</li></section>"""

    @Test fun moviesUseOnlyAdvertisedServersForTheExactTmdbIdentity() {
        val embeds = fmoviePageEmbeds(Jsoup.parse(movieHtml), movie)
        assertEquals(listOf("Videasy", "Vidsrc"), embeds.map { it.first })
        assertEquals("https://player.videasy.to/movie/550", embeds.first().second)
        assertEquals("https://soap2night.cc/embed/movie/tt0137523", embeds[1].second)
        assertTrue(fmoviePageEmbeds(Jsoup.parse(movieHtml), movie.copy(media = movie.media.copy(id = 551))).isEmpty())
        assertTrue(fmoviePageEmbeds(Jsoup.parse(movieHtml), tv.copy(media = tv.media.copy(id = 550))).isEmpty())

        // Also expose hidden working keys (`superembed` / `vidsrc2`) and exclude dead `cinesrc.st`.
        val extraHtml = """<script id="servers-js-extra">var Servers = {"id":"14024","embedru":"https://furniturebeast.nl/embed/movie/tt0361696","superembed":"https://vidfast.pro/movie/14024","vidsrc2":"https://player.vidzee.wtf/embed/movie/tt0361696","vidsrc":"https://cinesrc.st/embed/movie/14024"};</script>
            <section id="servers"><li class="server" onclick="loadServer(embedru)">Vidsrc</li><li class="server" onclick="loadServer(vidsrc)">Cinesrc</li></section>"""
        val ryv = movie.copy(media = Media(14024, MediaType.MOVIE, "Raise Your Voice", year = "2004"))
        val extra = fmoviePageEmbeds(Jsoup.parse(extraHtml), ryv)
        assertEquals(listOf("VidFast", "VidZee", "Vidsrc"), extra.map { it.first })
        assertFalse(extra.any { it.second.contains("cinesrc.st") })
    }

    @Test fun exactEpisodeOverridesTheSitesDefaultAndPreservesTheConfiguredMirror() {
        val selection = tv.copy(source = PlaybackSource(PlaybackProviderId.RAMOFLIX, "https://mirror.example/"))
        assertEquals("https://mirror.example/?player_tv=468&s=2&e=3&sv=Vidfast&tv=true",
            fmoviePageEmbeds(Jsoup.parse(tvHtml), selection).single().second)
        assertTrue(fmoviePageEmbeds(Jsoup.parse(tvHtml), movie).isEmpty())
    }

    @Test fun searchIgnoresNavigationAdvertisingAndDuplicatePostLinks() {
        val page = Jsoup.parse("""<a href="/category/movies/">Fight Club</a><div class="filmlist"><div class="item">
            <a href="/fight-club/">Poster</a><a href="/fight-club/">Fight Club</a>
            <a href="https://ramoflix.org.attacker.test/wrong/">Fight Club</a></div></div>""", "https://ramoflix.org/")
        assertEquals(listOf("https://ramoflix.org/fight-club/"), fmovieTitleLinks(page, movie))
    }

    @Test fun searchesSelectedCatalogueMirrorWithoutSubstitutingAnotherOrigin() {
        val selection = movie.copy(
            media = movie.media.copy(title = "Amélie & Friends"),
            source = PlaybackSource.ramoflix(com.aliflix.app.data.RamoflixConfig("https://ramo-mirror.example/")),
        )
        assertEquals("https://ramo-mirror.example/?s=Am%C3%A9lie+%26+Friends", fmovieSearchUrl(selection))
        val page = Jsoup.parse(
            """<div class="filmlist"><div class="item"><a href="/different-canonical-slug/">Amélie</a>
            <a href="https://other.example/wrong/">Other source</a><a href="https://ramo-mirror.example.attacker.test/wrong/">Ad</a></div></div>""",
            selection.source.baseUrl,
        )
        assertEquals(listOf("https://ramo-mirror.example/different-canonical-slug/"), fmovieTitleLinks(page, selection))
    }

    @Test fun nativeHandoffPreservesRamoflixEpisodeAndResumeIdentity() {
        val restored = nativeSelection(tv.nativeJson())
        assertEquals(tv.key, restored.key)
        assertEquals(PlaybackProviderId.RAMOFLIX, restored.source.identity)
        assertEquals(2, restored.seasonNumber)
        assertEquals(3, restored.episodeNumber)
    }

    @Test fun permitsRamoflixAdvertisedEmbedOriginWithoutTrustingLookalikes() {
        val origins = nativePlaybackOriginRules("ramoflix.org")
        assertTrue(origins.contains("https://vidfast.pro"))
        assertFalse(origins.contains("https://vidfast.pro.attacker.test"))
    }
}
