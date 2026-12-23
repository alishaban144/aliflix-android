package com.aliflix.tvlink

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress

class TvProtocolTest {
    @Test fun qrRoundTripCompactAlphanumericAndLegacyCompatibility() {
        val endpoint = TvEndpoint("192.168.178.31", TV_PORT, "a".repeat(64), tvPairingSecret())
        val compact = endpoint.encodeQr()
        assertTrue("Compact QR must stay in alphanumeric mode", compact.matches(Regex("[0-9A-Z $%*+\\-./:]+")))
        assertTrue("Compact QR must fit QR Version 4-L (<=114 alphanumeric chars), got ${compact.length}", compact.length <= 105)
        assertEquals(endpoint, TvEndpoint.parse(compact))
        assertEquals(endpoint, TvEndpoint.parse(endpoint.encode()))

        val customPort = TvEndpoint("192.168.10.8", 48123, "c".repeat(64), "b".repeat(64))
        assertEquals(customPort, TvEndpoint.parse(customPort.encodeQr()))
        assertEquals(customPort, TvEndpoint.parse(customPort.encode()))

        val pin = tvPairingPin()
        assertTrue(pin.matches(Regex("[0-9]{6}")))
        assertNotEquals(tvSecret(), tvSecret())
        assertEquals(32, tvPairingSecret().length)
        assertTrue(secretsEqual(customPort.secret, "b".repeat(64)))
        assertFalse(secretsEqual(customPort.secret, "a".repeat(64)))

        listOf("127.0.0.1", "8.8.8.8", "192.168.0.999", "example.com").forEach { address ->
            assertThrows(IllegalArgumentException::class.java) { customPort.copy(address = address) }
        }
        assertThrows(IllegalArgumentException::class.java) { TvEndpoint.parse(customPort.encode().replace(":1:", ":2:")) }
        assertThrows(IllegalArgumentException::class.java) { customPort.copy(secret = "short") }
        assertThrows(IllegalArgumentException::class.java) { TvEndpoint.parse("ALIFLIX2:192.168.1.1::INVALID:ABC") }
    }

    @Test fun discoveredDeviceValidationAndUdpExchange() {
        val fp = "d".repeat(64)
        val device = TvDiscoveredDevice("Living Room TV", "192.168.178.31", TV_PORT, fp, pairing = true)
        assertEquals(device, TvDiscoveredDevice.parse(device.json()))
        assertThrows(IllegalArgumentException::class.java) {
            TvDiscoveredDevice("Bad", "8.8.8.8", TV_PORT, fp, true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TvDiscoveredDevice("Bad", "192.168.1.5", TV_PORT, "short", true)
        }
        val responder = TvDiscoveryResponder(
            nameProvider = { "Living Room TV" },
            addressProvider = { "192.168.178.31" },
            port = TV_PORT,
            fingerprint = fp,
            isPairingProvider = { true },
            bindPort = 0,
        )
        responder.use {
            val found = TvDiscoveryClient.discover(
                timeoutMs = 800,
                port = it.boundPort,
                targets = listOf(InetAddress.getByName("127.0.0.1")),
            )
            assertEquals(listOf(device), found)
        }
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
