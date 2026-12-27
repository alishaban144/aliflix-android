package com.aliflix.app.tv

import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey

class TvCompanionInstallerTest {
    @Test fun validatesOfficialTvManifestAndRejectsTamperedUrls() {
        val validJson = """
            {
              "versionCode": 9,
              "versionName": "2.5.0",
              "apkUrl": "https://github.com/alishaban144/aliflix-android/releases/download/v3.1.249/aliflix-tv.apk",
              "sha256": "${"a".repeat(64)}",
              "sizeBytes": 12345678,
              "minimumSdk": 29
            }
        """.trimIndent()
        val info = TvCompanionInfo.parse(validJson)
        assertEquals(9L, info.versionCode)
        assertEquals("2.5.0", info.versionName)
        assertEquals(12345678L, info.sizeBytes)

        val badHost = validJson.replace("github.com", "evil.example")
        assertThrows(IllegalArgumentException::class.java) { TvCompanionInfo.parse(badHost) }

        val badScheme = validJson.replace("https://", "http://")
        assertThrows(IllegalArgumentException::class.java) { TvCompanionInfo.parse(badScheme) }
    }

    @Test fun lanHttpServerServesLandingPageAndExactApkBytes() {
        val tmp = Files.createTempFile("aliflix-tv-test", ".apk").toFile()
        val payload = ByteArray(256 * 1024) { (it * 31).toByte() }
        tmp.writeBytes(payload)
        var completed = false
        try {
            TvApkLanServer(
                apkFile = tmp,
                bindIp = "127.0.0.1",
                preferredPort = 0,
                onTransferComplete = { completed = true },
            ).use { server ->
                val landingConn = URL(server.landingUrl).openConnection() as HttpURLConnection
                assertEquals(200, landingConn.responseCode)
                val html = landingConn.inputStream.bufferedReader().readText()
                assertTrue(html.contains("/tv.apk"))
                landingConn.disconnect()

                val apkConn = URL(server.downloadUrl).openConnection() as HttpURLConnection
                assertEquals(200, apkConn.responseCode)
                assertEquals("application/vnd.android.package-archive", apkConn.contentType)
                val received = apkConn.inputStream.readBytes()
                apkConn.disconnect()
                assertArrayEquals(payload, received)
                assertTrue(completed)

                val expectedSha = MessageDigest.getInstance("SHA-256").digest(payload)
                    .joinToString("") { "%02x".format(it) }
                assertTrue(TvCompanionInstaller.verifySha256(tmp, expectedSha))
            }
        } finally {
            tmp.delete()
        }
    }

    @Test fun adbFrameAndRsaPublicKeyEncodingMatchProtocolSpec() {
        val frame = AdbLanInstaller.buildFrame(0x4E584E43, 0x01000000, 262144, "host::\u0000".toByteArray(Charsets.US_ASCII))
        assertEquals(24 + 7, frame.size)

        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val encoded = AdbLanInstaller.encodeAdbPublicKey(pair.public as RSAPublicKey)
        val text = String(encoded, Charsets.US_ASCII)
        assertTrue(text.endsWith(" aliflix@phone\u0000"))
        val b64 = text.substringBefore(' ')
        // Base64 of 524 bytes = 700 chars
        assertEquals(700, b64.length)
    }
}
