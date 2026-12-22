package com.aliflix.tvlink

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** The QR carries the receiver certificate digest. Provider credentials never travel in cleartext. */
object TvClient {
    fun exchange(endpoint: TvEndpoint, command: JSONObject): JSONObject {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                throw CertificateException("Client certificates are not supported")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val certificate = chain?.firstOrNull() ?: throw CertificateException("Missing TV certificate")
                val actual = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).toHex()
                if (!secretsEqual(actual, endpoint.fingerprint)) throw CertificateException("TV identity changed")
            }
        }
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        Socket().use { transport ->
            transport.connect(InetSocketAddress(endpoint.address, endpoint.port), 4_000)
            val socket = context.socketFactory.createSocket(transport, endpoint.address, endpoint.port, true) as SSLSocket
            socket.use {
                it.soTimeout = 8_000
                it.enabledProtocols = it.supportedProtocols.filter { protocol -> protocol == "TLSv1.2" || protocol == "TLSv1.3" }.toTypedArray()
                it.startHandshake()
                writeTvFrame(DataOutputStream(it.outputStream), command)
                return readTvFrame(DataInputStream(it.inputStream))
            }
        }
    }
}
