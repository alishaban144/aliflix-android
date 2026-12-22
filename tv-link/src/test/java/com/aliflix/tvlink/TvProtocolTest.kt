package com.aliflix.tvlink

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class TvProtocolTest {
    @Test fun qrRoundTripAndInvalidDestinations() {
        val endpoint = TvEndpoint("192.168.10.8", TV_PORT, "a".repeat(64), "b".repeat(64))
        assertEquals(endpoint, TvEndpoint.parse(endpoint.encode()))
        listOf("127.0.0.1", "8.8.8.8", "192.168.0.999", "example.com").forEach { address ->
            assertThrows(IllegalArgumentException::class.java) { endpoint.copy(address = address) }
        }
        assertThrows(IllegalArgumentException::class.java) { TvEndpoint.parse(endpoint.encode().replace(":1:", ":2:")) }
        assertThrows(IllegalArgumentException::class.java) { endpoint.copy(secret = "short") }
        assertNotEquals(tvSecret(), tvSecret())
        assertTrue(secretsEqual(endpoint.secret, "b".repeat(64)))
        assertFalse(secretsEqual(endpoint.secret, "a".repeat(64)))
    }

    @Test fun playbackWirePreservesCorrectedCuesAndAllSettings() {
        val vtt = "WEBVTT\n\n00:00:12.100 --> 00:00:14.400\nSynced\n\n"
        val stream = TvStream("https://example.test/stream.m3u8", "application/x-mpegURL",
            "https://example.test/", "Agent", "cookie=value", """{"origin":{"enabled":false}}""", 1920, 1080)
        val audio = TvTrack("de", "German", "sound-2")
        val payload = TvPlayback(stream, "Episode", 9_876, audio = audio,
            subtitlesVtt = vtt, subtitleLanguage = "en", companion = stream.copy(url = "https://example.test/audio.m3u8"),
            companionOffsetMs = 180, speed = 1.25f, lowQuality = true, zoom = true,
            subtitleSize = 32f, subtitleOpacity = .5f, subtitleOffset = -30, boostAudio = true)
        val bytes = ByteArrayOutputStream()
        writeTvFrame(DataOutputStream(bytes), tvCommand("prepare", "a".repeat(64)).put("playback", payload.json()))
        val decoded = readTvFrame(DataInputStream(ByteArrayInputStream(bytes.toByteArray())))
        assertEquals(TV_PROTOCOL, decoded.getInt("version"))
        assertEquals(payload, TvPlayback.parse(decoded.getJSONObject("playback")))
        assertEquals(payload.captions(), TvCaptions.parse(payload.captions().json()))
        assertThrows(IllegalArgumentException::class.java) {
            TvCaptions("not webvtt", "en", 24f, 0f, 0)
        }
        val embedded = payload.copy(subtitlesVtt = "", embeddedSubtitle = TvTrack("ar", "Arabic", "text-3"))
        assertEquals(embedded, TvPlayback.parse(embedded.json()))
    }

    @Test fun rejectsUnsafeFramesAndPayloads() {
        assertThrows(IllegalArgumentException::class.java) { TvStream("file:///data/example") }
        assertThrows(IllegalArgumentException::class.java) { TvStream("https://example.test", cookie = "x\r\ny") }
        assertThrows(IllegalArgumentException::class.java) {
            TvPlayback(TvStream("https://example.test"), "Test", -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            readTvFrame(DataInputStream(ByteArrayInputStream(byteArrayOf(127, 0, 0, 0))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            writeTvFrame(DataOutputStream(ByteArrayOutputStream()), JSONObject().put("large", "a".repeat(8 * 1024 * 1024)))
        }
    }
}
