package com.aliflix.app.downloads

import com.aliflix.app.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMediaFilenameParserTest {
    @Test
    fun parsesStandardMovieReleasesAndQualityTags() {
        val parsed = LocalMediaFilenameParser.parse("Inception.2010.1080p.BluRay.x264-YIFY.mkv")
        assertEquals("Inception", parsed.cleanTitle)
        assertEquals(MediaType.MOVIE, parsed.mediaType)
        assertEquals("2010", parsed.year)
        assertEquals("1080p", parsed.qualityTag)
        assertNull(parsed.seasonNumber)
        assertNull(parsed.episodeNumber)
    }

    @Test
    fun preservesYearsInsideMovieTitlesWhenReleaseYearFollows() {
        val ww1 = LocalMediaFilenameParser.parse("1917.2019.2160p.UHD.BluRay.HDR.x265-GROUP.mkv")
        assertEquals("1917", ww1.cleanTitle)
        assertEquals("2019", ww1.year)
        assertEquals("4K", ww1.qualityTag)

        val bladeRunner = LocalMediaFilenameParser.parse("Blade.Runner.2049.2017.IMAX.1080p.WEB-DL.mkv")
        assertEquals("Blade Runner 2049", bladeRunner.cleanTitle)
        assertEquals("2017", bladeRunner.year)

        val odyssey = LocalMediaFilenameParser.parse("2001.A.Space.Odyssey.1968.REMASTERED.1080p.mp4")
        assertEquals("2001 A Space Odyssey", odyssey.cleanTitle)
        assertEquals("1968", odyssey.year)
    }

    @Test
    fun stripsWebsitePrefixesBracketNoiseAndKeepsIntraWordHyphens() {
        val dune = LocalMediaFilenameParser.parse("www.UIndex.org - Dune Part Two (2024) [2160p] [4K] [WEB] [5.1] [YTS.MX].mp4")
        assertEquals("Dune Part Two", dune.cleanTitle)
        assertEquals("2024", dune.year)
        assertEquals("4K", dune.qualityTag)

        val spidey = LocalMediaFilenameParser.parse("Spider-Man.No.Way.Home.2021.1080p.BluRay.mkv")
        assertEquals("Spider-Man No Way Home", spidey.cleanTitle)
        assertEquals("2021", spidey.year)
    }

    @Test
    fun parsesStandardXNotationVerboseAndMultiEpisodeTvPatterns() {
        val bb = LocalMediaFilenameParser.parse("Breaking.Bad.S01E02.Cat's.in.the.Bag.720p.BluRay.mkv")
        assertEquals("Breaking Bad", bb.cleanTitle)
        assertEquals(MediaType.TV, bb.mediaType)
        assertEquals(1, bb.seasonNumber)
        assertEquals(2, bb.episodeNumber)
        assertEquals("Cat's in the Bag", bb.episodeTitleHint)
        assertEquals("720p", bb.qualityTag)

        val friends = LocalMediaFilenameParser.parse("Friends 1x05 The One With The East German Laundry Detergent.mp4")
        assertEquals("Friends", friends.cleanTitle)
        assertEquals(MediaType.TV, friends.mediaType)
        assertEquals(1, friends.seasonNumber)
        assertEquals(5, friends.episodeNumber)
        assertEquals("The One With The East German Laundry Detergent", friends.episodeTitleHint)

        val verbose = LocalMediaFilenameParser.parse("Game of Thrones Season 2 Episode 05 - Hardhome.mkv")
        assertEquals("Game of Thrones", verbose.cleanTitle)
        assertEquals(MediaType.TV, verbose.mediaType)
        assertEquals(2, verbose.seasonNumber)
        assertEquals(5, verbose.episodeNumber)
        assertEquals("Hardhome", verbose.episodeTitleHint)

        val multi = LocalMediaFilenameParser.parse("Stranger.Things.S01E01-E02.1080p.NF.WEB-DL.mkv")
        assertEquals("Stranger Things", multi.cleanTitle)
        assertEquals(1, multi.seasonNumber)
        assertEquals(1, multi.episodeNumber)
        assertEquals("", multi.episodeTitleHint)
    }

    @Test
    fun parsesFansubAndFolderAssistedEpisodes() {
        val anime = LocalMediaFilenameParser.parse("[SubsPlease] Attack on Titan - 12 (1080p) [ABCDEF12].mkv")
        assertEquals("Attack on Titan", anime.cleanTitle)
        assertEquals(MediaType.TV, anime.mediaType)
        assertEquals(1, anime.seasonNumber)
        assertEquals(12, anime.episodeNumber)
        assertEquals("1080p", anime.qualityTag)

        val folderEp = LocalMediaFilenameParser.parse("E04.mkv", relativePath = "Download/Severance/S01/")
        assertEquals("Severance", folderEp.cleanTitle)
        assertEquals(MediaType.TV, folderEp.mediaType)
        assertEquals(1, folderEp.seasonNumber)
        assertEquals(4, folderEp.episodeNumber)

        val folderVerbose = LocalMediaFilenameParser.parse(
            "Season 2 Episode 05 - Hardhome.mkv",
            relativePath = "Movies/Game of Thrones/Season 2/",
        )
        assertEquals("Game of Thrones", folderVerbose.cleanTitle)
        assertEquals(2, folderVerbose.seasonNumber)
        assertEquals(5, folderVerbose.episodeNumber)
    }

    @Test
    fun flagsCameraAndScreenRecordingsAsPersonalFiles() {
        assertTrue(LocalMediaFilenameParser.isLikelyPersonalRecording("IMG_20250412_183022.mp4", "IMG 20250412 183022"))
        assertTrue(LocalMediaFilenameParser.isLikelyPersonalRecording("PXL_20240811_120000.mp4", "PXL 20240811 120000"))
        assertTrue(LocalMediaFilenameParser.isLikelyPersonalRecording("Screen_Recording_20250101.mp4", "Screen Recording 20250101"))
        assertTrue(LocalMediaFilenameParser.isLikelyPersonalRecording("20250101_143022.mp4", "20250101 143022"))
        assertFalse(LocalMediaFilenameParser.isLikelyPersonalRecording("Inception.2010.mkv", "Inception"))
    }
}
