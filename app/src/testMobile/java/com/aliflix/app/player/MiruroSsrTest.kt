package com.aliflix.app.player

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MiruroSsrTest {
    @Test
    fun sitemapPathsAndTitleRankingPickExactSlugFirst() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
              <url><loc>https://www.miruro.tv/info/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/attack-on-titan-junior-high</loc></url>
              <url><loc>https://www.miruro.tv/info/7oSZWutNHE2AGglkr7YdMEgEAPg9ZKjy/attack-on-titan</loc></url>
              <url><loc>https://www.miruro.tv/info/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB/one-piece</loc></url>
              <url><loc>https://evil.example/info/CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC/attack-on-titan</loc></url>
            </urlset>
        """.trimIndent()

        val paths = miruroSitemapInfoPaths(xml)
        assertEquals(3, paths.size)

        val ranked = miruroCandidateInfoPaths(listOf("Attack on Titan"), paths)
        assertEquals("/info/7oSZWutNHE2AGglkr7YdMEgEAPg9ZKjy/attack-on-titan", ranked.first())
        assertTrue("/info/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/attack-on-titan-junior-high" in ranked)
    }

    @Test
    fun extractsAnilistIdFromJsonLdSameAsAndEncodedSsrDataAndBuildsWatchUrl() {
        val jsonLdHtml = """
            <script type="application/ld+json">{"sameAs":["https://anilist.co/anime/16498","https://myanimelist.net/anime/16498"]}</script>
        """.trimIndent()
        assertEquals(setOf(16498), miruroInfoAnilistIds(jsonLdHtml))

        val payload = """{"external_ids":{"anilist":["21",21]}}""".toByteArray(Charsets.UTF_8)
        val gz = ByteArrayOutputStream().also { GZIPOutputStream(it).use { out -> out.write(payload) } }.toByteArray()
        val key = "miruro/catalog".toByteArray(Charsets.UTF_8)
        val masked = ByteArray(gz.size) { (gz[it].toInt() xor key[it % key.size].toInt()).toByte() }
        val encoded = Base64.encodeToString(masked, Base64.NO_WRAP)
        val ssrHtml = """<script>window.__SSR_DATA__="$encoded";</script>"""
        assertEquals(setOf(21), miruroInfoAnilistIds(ssrHtml))

        assertEquals(
            "https://www.miruro.tv/watch/7oSZWutNHE2AGglkr7YdMEgEAPg9ZKjy/attack-on-titan?ep=5",
            miruroWatchUrl("/info/7oSZWutNHE2AGglkr7YdMEgEAPg9ZKjy/attack-on-titan", 5),
        )
    }
}
