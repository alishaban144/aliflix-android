package com.aliflix.tv

import android.content.Context
import android.util.AtomicFile
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.util.Date
import com.aliflix.tvlink.*
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.*

internal class TvReceiver(context: Context, private val handle: (JSONObject) -> JSONObject) : Closeable {
    val fingerprint: String
    private val listener: SSLServerSocket
    private val workers = ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4))
    private val connections = java.util.concurrent.ConcurrentHashMap.newKeySet<SSLSocket>()

    init {
        val identity = loadIdentity(context)
        val certificate = identity.store.getCertificate("receiver")
        fingerprint = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).toHex()
        val manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(identity.store, identity.password)
        }
        val context = SSLContext.getInstance("TLS").apply { init(manager.keyManagers, null, null) }
        listener = (context.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            bind(InetSocketAddress(TV_PORT))
        }
        Thread({
            while (!listener.isClosed) {
                val socket = try { listener.accept() as SSLSocket } catch (_: java.io.IOException) { break }
                connections.add(socket)
                try {
                    workers.execute {
                        try {
                            socket.use {
                                it.soTimeout = 8_000
                                it.startHandshake()
                                val request = readTvFrame(DataInputStream(it.inputStream))
                                val response = handle(request)
                                writeTvFrame(DataOutputStream(it.outputStream), response)
                            }
                        } catch (error: javax.net.ssl.SSLException) {
                            android.util.Log.w("AliflixTvReceiver", "TLS connection failed: " + error.message)
                        } catch (_: Exception) {
                            // Invalid connections and short-lived network failures do not affect playback.
                        } finally {
                            connections.remove(socket)
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    connections.remove(socket)
                    socket.close()
                }
            }
        }, "Aliflix TV receiver").apply { isDaemon = true; start() }
    }

    override fun close() {
        listener.close()
        connections.forEach { runCatching { it.close() } }
        workers.shutdownNow()
    }
}

/** Keep the TLS key in Android's private, excluded-from-backup storage. Software-backed
 * TLS works on Android 11 devices whose hardware keystore cannot sign TLS handshakes. */
private data class TvIdentity(val store: KeyStore, val password: CharArray)

private fun loadIdentity(context: Context): TvIdentity {
    val preferences = context.getSharedPreferences("tv-identity", Context.MODE_PRIVATE)
    val file = AtomicFile(context.noBackupFilesDir.resolve("tv-identity.p12"))
    val password = (preferences.getString("password", null) ?: tvSecret().also {
        check(preferences.edit().putString("password", it).commit())
    }).toCharArray()
    val keyStore = KeyStore.getInstance("PKCS12")
    if (file.baseFile.exists()) {
        file.openRead().use { keyStore.load(it, password) }
        return TvIdentity(keyStore, password)
    }
    val keys = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    val name = X500Name("CN=Aliflix TV")
    val now = System.currentTimeMillis()
    val certificate = JcaX509v3CertificateBuilder(name, BigInteger(128, SecureRandom()),
        Date(now - 86_400_000), Date(now + 10L * 365 * 86_400_000), name, keys.public)
        .build(JcaContentSignerBuilder("SHA256withECDSA").build(keys.private))
        .let { JcaX509CertificateConverter().getCertificate(it) }
    keyStore.load(null, password)
    keyStore.setKeyEntry("receiver", keys.private, password, arrayOf(certificate))
    val output = file.startWrite()
    try {
        keyStore.store(output, password)
        file.finishWrite(output)
    } catch (error: Exception) {
        file.failWrite(output)
        throw error
    }
    return TvIdentity(keyStore, password)
}
