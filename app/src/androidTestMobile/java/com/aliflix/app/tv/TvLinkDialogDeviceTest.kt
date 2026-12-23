package com.aliflix.app.tv

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.app.ui.theme.AliflixMobileTheme
import com.aliflix.tvlink.TV_DISCOVERY_PORT
import com.aliflix.tvlink.TvDiscoveryResponder
import com.aliflix.tvlink.readTvFrame
import com.aliflix.tvlink.secretsEqual
import com.aliflix.tvlink.toHex
import com.aliflix.tvlink.tvSecret
import com.aliflix.tvlink.writeTvFrame
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/** Tests auto-discovery + 6-digit PIN TLS pairing + zero descriptive prose in TvLinkDialog. */
class TvLinkDialogDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun discoversTvPairsWithSixDigitPinAndOmitsDescriptiveProse() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = TvLinkStore(context)
        store.clear()
        val lanIp = localLanIpv4()
        assertNotNull("Emulator must expose an RFC1918 IPv4 address for LAN discovery", lanIp)
        val pin = "482917"
        val issuedSecret = tvSecret()
        val pairedFlag = AtomicBoolean(false)
        MockTvServer(lanIp!!, pin, issuedSecret, pairedFlag).use { server ->
            TvDiscoveryResponder(
                nameProvider = { "Living Room TV" },
                addressProvider = { lanIp },
                port = server.port,
                fingerprint = server.fingerprint,
                isPairingProvider = { !pairedFlag.get() },
                bindPort = TV_DISCOVERY_PORT,
            ).use {
                try {
                    var dismissed = false
                    compose.setContent {
                        AliflixMobileTheme {
                            TvLinkDialog(onDismiss = { dismissed = true })
                        }
                    }

                    compose.waitUntil(timeoutMillis = 8_000L) {
                        runCatching {
                            compose.onNodeWithText("Living Room TV").assertIsDisplayed()
                            true
                        }.getOrDefault(false)
                    }
                    compose.onNodeWithText(lanIp).assertIsDisplayed()
                    compose.onNodeWithText("6-digit code").assertIsDisplayed()
                    compose.onNodeWithText("Scan QR").assertIsDisplayed()

                    // Verify zero descriptive prose.
                    val forbiddenPhrases = listOf(
                        "Open Aliflix on your phone",
                        "Keep both devices on the same network",
                        "Point your camera",
                        "Enter the code shown",
                    )
                    forbiddenPhrases.forEach { phrase ->
                        val found = runCatching {
                            compose.onNodeWithText(phrase, substring = true, ignoreCase = true).assertIsDisplayed()
                            true
                        }.getOrDefault(false)
                        assertFalse("Descriptive prose must not appear: $phrase", found)
                    }

                    captureScreenshot("phone-link-tv.png")

                    // Entering the 6-digit PIN auto-submits and completes pinned TLS pairing.
                    compose.onNodeWithText("6-digit code").performTextInput(pin)
                    compose.waitUntil(timeoutMillis = 8_000L) {
                        pairedFlag.get() && store.load() != null
                    }
                    val saved = requireNotNull(store.load())
                    assertEquals(lanIp, saved.address)
                    assertEquals(server.port, saved.port)
                    assertEquals(server.fingerprint, saved.fingerprint)
                    assertEquals(issuedSecret, saved.secret)
                    compose.onNodeWithText("Linked · $lanIp").assertIsDisplayed()
                    compose.onNodeWithText("Done").assertIsDisplayed()
                    assertFalse(dismissed)
                } finally {
                    store.clear()
                }
            }
        }
    }

    private fun captureScreenshot(name: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.takeScreenshot()?.let { bitmap ->
            val out = inst.targetContext.getExternalFilesDir(null)!!.resolve(name)
            out.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    private fun localLanIpv4(): String? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && isPrivateIpv4(addr.hostAddress.orEmpty())) {
                    return addr.hostAddress
                }
            }
        }
        return null
    }

    private fun isPrivateIpv4(host: String): Boolean {
        val parts = host.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return parts[0] == 10 ||
            (parts[0] == 192 && parts[1] == 168) ||
            (parts[0] == 172 && parts[1] in 16..31)
    }

    private class MockTvServer(
        private val bindHost: String,
        private val expectedPin: String,
        private val issuedSecret: String,
        private val paired: AtomicBoolean,
    ) : Closeable {
        val fingerprint: String
        val port: Int
        private val serverSocket: SSLServerSocket

        init {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val cert = buildSelfSignedX509(pair)
            fingerprint = MessageDigest.getInstance("SHA-256").digest(cert.encoded).toHex()
            val password = "test".toCharArray()
            val keyStore = KeyStore.getInstance("PKCS12").apply {
                load(null, password)
                setKeyEntry("tv", pair.private, password, arrayOf(cert))
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, password)
            }
            val sslContext = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
            serverSocket = (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                reuseAddress = true
                enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
                bind(InetSocketAddress(bindHost, 0))
            }
            port = serverSocket.localPort
            Thread({
                while (!serverSocket.isClosed) {
                    val socket = try { serverSocket.accept() as SSLSocket } catch (_: Exception) { break }
                    runCatching {
                        socket.use {
                            it.soTimeout = 5_000
                            it.startHandshake()
                            val cmd = readTvFrame(DataInputStream(it.inputStream))
                            val reply = if (cmd.optString("command") == "pair" &&
                                secretsEqual(cmd.optString("pin"), expectedPin) &&
                                paired.compareAndSet(false, true)
                            ) {
                                JSONObject().put("state", "paired").put("secret", issuedSecret)
                            } else {
                                JSONObject().put("state", "rejected")
                            }
                            writeTvFrame(DataOutputStream(it.outputStream), reply)
                        }
                    }
                }
            }, "mock-tv-server").apply { isDaemon = true; start() }
        }

        override fun close() {
            runCatching { serverSocket.close() }
        }
    }

    private companion object {
        fun buildSelfSignedX509(pair: java.security.KeyPair): X509Certificate {
            val sigAlg = derSeq(derOid(1, 2, 840, 113549, 1, 1, 11), byteArrayOf(0x05, 0x00)) // sha256WithRSAEncryption
            val cn = derSeq(derSet(derSeq(derOid(2, 5, 4, 3), derTag(0x0C, "AliflixTestTV".toByteArray(Charsets.UTF_8)))))
            val validity = derSeq(
                derTag(0x17, "240101000000Z".toByteArray(Charsets.US_ASCII)),
                derTag(0x17, "391231235959Z".toByteArray(Charsets.US_ASCII)),
            )
            val tbs = derSeq(
                derInt(BigInteger.valueOf(1L)),
                sigAlg,
                cn,
                validity,
                cn,
                pair.public.encoded,
            )
            val signer = Signature.getInstance("SHA256withRSA")
            signer.initSign(pair.private)
            signer.update(tbs)
            val signature = signer.sign()
            val certBytes = derSeq(tbs, sigAlg, derBitString(signature))
            return CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        }

        fun derSeq(vararg items: ByteArray): ByteArray = derTag(0x30, concat(*items))
        fun derSet(vararg items: ByteArray): ByteArray = derTag(0x31, concat(*items))
        fun derInt(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())
        fun derBitString(bytes: ByteArray): ByteArray = derTag(0x03, byteArrayOf(0x00) + bytes)
        fun derOid(vararg arcs: Int): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(arcs[0] * 40 + arcs[1])
            for (i in 2 until arcs.size) {
                var v = arcs[i]
                val buf = IntArray(5)
                var n = 0
                buf[n++] = v and 0x7F
                v = v ushr 7
                while (v > 0) {
                    buf[n++] = (v and 0x7F) or 0x80
                    v = v ushr 7
                }
                for (j in n - 1 downTo 0) out.write(buf[j])
            }
            return derTag(0x06, out.toByteArray())
        }

        fun derTag(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            when {
                len < 128 -> out.write(len)
                len < 256 -> { out.write(0x81); out.write(len) }
                len < 65536 -> { out.write(0x82); out.write(len ushr 8); out.write(len and 0xFF) }
                else -> { out.write(0x83); out.write(len ushr 16); out.write((len ushr 8) and 0xFF); out.write(len and 0xFF) }
            }
            out.write(content)
            return out.toByteArray()
        }

        fun concat(vararg arrays: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            arrays.forEach { out.write(it) }
            return out.toByteArray()
        }
    }
}
