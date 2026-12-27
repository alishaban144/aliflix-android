package com.aliflix.tvlink.livetv

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs

class LiveTvCoreTest {
    @Test fun parsesFamelackCountriesAndChannelsIncludingYoutubeOnly() {
        val atlas = GlobeAtlas.parse(
            """{"c":{"DE":[51.0,10.0],"UK":[54.0,-2.5],"AE":[24.0,54.0]},"p":{}}""",
        )
        val countriesJson = """
            {
              "DE": {"country": "Germany", "capital": "Berlin", "timeZone": "Europe/Berlin", "hasChannels": true, "channelCount": 140},
              "UK": {"country": "United Kingdom", "capital": "London", "timeZone": "Europe/London", "hasChannels": true, "channelCount": 90},
              "AE": {"country": "United Arab Emirates", "capital": "Abu Dhabi", "timeZone": "Asia/Dubai", "hasChannels": true, "channelCount": 32},
              "AQ": {"country": "Antarctica", "capital": "", "timeZone": "", "hasChannels": false, "channelCount": 0}
            }
        """.trimIndent()
        val countries = FamelackRepository.parseCountriesMetadata(countriesJson, atlas)
        assertEquals(3, countries.size)
        assertEquals(listOf("Germany", "United Arab Emirates", "United Kingdom"), countries.map { it.name })
        assertEquals(LiveTvRegion.EUROPE, countries[0].region)
        assertEquals(LiveTvRegion.MENA, countries[1].region)
        assertEquals("🇬🇧", countries[2].flagEmoji)

        val channelsJson = """
            [
              {"nanoid":"yt1","name":"News YT","sources":{"youtube":["https://www.youtube-nocookie.com/embed/abc"]},"languages":["eng"],"country":"uk","isGeoBlocked":false},
              {"nanoid":"s1","name":"ZDF","sources":{"streams":["https://zdf.test/master.m3u8","https://bak.test/master.m3u8"]},"languages":["deu"],"country":"de","isGeoBlocked":true},
              {"nanoid":"dead","name":"Empty","sources":{},"languages":[],"country":"de","isGeoBlocked":false}
            ]
        """.trimIndent()
        val channels = FamelackRepository.parseCountryChannels(channelsJson, "de")
        assertEquals(2, channels.size)
        assertEquals("ZDF", channels[0].name) // direct stream ranked first
        assertTrue(channels[0].hasDirectStream)
        assertEquals(2, channels[0].streamUrls.size)
        assertEquals("News YT", channels[1].name)
        assertFalse(channels[1].hasDirectStream)
        assertEquals("https://www.youtube-nocookie.com/embed/abc", channels[1].primaryYoutubeUrl)
    }

    @Test fun mirrorFallbackAndDiskCacheWorkCleanly() {
        val dir = Files.createTempDirectory("famelack-test").toFile()
        try {
            val atlas = GlobeAtlas(mapOf("DE" to (51.0 to 10.0)), emptyList(), emptyMap())
            val calls = mutableListOf<String>()
            val repo = FamelackRepository(dir, { atlas }) { url ->
                calls.add(url)
                if (url.contains("data.famelack.com")) null
                else if (url.contains("countries_metadata.json")) {
                    """{"DE":{"country":"Germany","capital":"Berlin","timeZone":"Europe/Berlin","hasChannels":true,"channelCount":10}}"""
                } else null
            }
            val list = kotlinx.coroutines.runBlocking { repo.loadCountries() }
            assertEquals(1, list.size)
            assertEquals("Germany", list[0].name)
            assertTrue(calls.any { it.contains("data.famelack.com") })
            assertTrue(calls.any { it.contains("jsdelivr.net") })
            assertTrue(File(dir, "countries_metadata.json").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun projectionUnprojectionRoundTripsAndAntimeridianTakesShortestArc() {
        val lat = 35.68
        val lon = 139.77
        val unit = FloatArray(3)
        GlobeMath.latLonToUnit(lat, lon, unit)
        val rot = GlobeMath.rotation(yawDeg = lon.toFloat(), pitchDeg = lat.toFloat())
        val out = FloatArray(3)
        GlobeMath.rotateUnit(unit[0], unit[1], unit[2], rot, out)
        assertEquals(0f, out[0], 0.001f)
        assertEquals(0f, out[1], 0.001f)
        assertEquals(1f, out[2], 0.001f)

        val unproj = requireNotNull(GlobeMath.unproject(0f, 0f, 200f, lon.toFloat(), lat.toFloat()))
        assertEquals(lat, unproj.first, 0.05)
        assertEquals(lon, unproj.second, 0.05)

        val delta = GlobeMath.shortestYawDelta(170f, -170f)
        assertEquals(20f, delta, 0.01f)
        val deltaBack = GlobeMath.shortestYawDelta(-170f, 170f)
        assertEquals(-20f, deltaBack, 0.01f)
    }

    @Test fun cardinalNeighborSelectsGeographicDirectionForTvDpad() {
        val de = LiveTvCountry("DE", "Germany", lat = 51.0, lon = 10.0, channelCount = 100)
        val fr = LiveTvCountry("FR", "France", lat = 46.5, lon = 2.0, channelCount = 90)
        val pl = LiveTvCountry("PL", "Poland", lat = 52.0, lon = 19.0, channelCount = 40)
        val it = LiveTvCountry("IT", "Italy", lat = 42.5, lon = 12.5, channelCount = 80)
        val no = LiveTvCountry("NO", "Norway", lat = 61.5, lon = 8.5, channelCount = 20)
        val all = listOf(de, fr, pl, it, no)

        assertEquals("PL", GlobeMath.findCardinalNeighbor(de, all, dirX = 1f, dirY = 0f)?.code)
        assertEquals("FR", GlobeMath.findCardinalNeighbor(de, all, dirX = -1f, dirY = 0f)?.code)
        assertEquals("NO", GlobeMath.findCardinalNeighbor(de, all, dirX = 0f, dirY = -1f)?.code)
        assertEquals("IT", GlobeMath.findCardinalNeighbor(de, all, dirX = 0f, dirY = 1f)?.code)
    }

    @Test fun bundledWorldAtlasLoadsAllMajorCountries() {
        val asset = File("src/main/assets/world_globe_v1.json")
        assertTrue("world_globe_v1.json must exist at ${asset.absolutePath}", asset.isFile)
        val atlas = GlobeAtlas.parse(asset.readText(Charsets.UTF_8))
        assertTrue("Expected >150 country polygons", atlas.ringsByCountry.size > 150)
        assertNotNull(atlas.centroidFor("DE"))
        assertNotNull(atlas.centroidFor("US"))
        assertNotNull(atlas.centroidFor("UK"))
        assertNotNull(atlas.centroidFor("AE"))
        assertNotNull(atlas.centroidFor("JP"))
        assertNotNull(atlas.ringsByCountry["UK"])
    }
}
