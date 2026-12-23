package com.aliflix.tvlink

import org.json.JSONObject
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

const val TV_DISCOVERY_PROBE = "ALIFLIX_TV_DISCOVER_V1"

/** Responds to LAN UDP discovery probes with public device identity (never sends PIN or secret). */
class TvDiscoveryResponder(
    private val nameProvider: () -> String,
    private val addressProvider: () -> String?,
    private val port: Int = TV_PORT,
    private val fingerprint: String,
    private val isPairingProvider: () -> Boolean,
    bindPort: Int = TV_DISCOVERY_PORT,
) : Closeable {
    private val socket = DatagramSocket(null).apply {
        reuseAddress = true
        broadcast = true
        bind(InetSocketAddress(bindPort))
    }

    val boundPort: Int get() = socket.localPort

    private val thread = Thread({
        val buffer = ByteArray(512)
        val probe = TV_DISCOVERY_PROBE.toByteArray(Charsets.US_ASCII)
        while (!socket.isClosed) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                if (packet.length != probe.size) continue
                var match = true
                for (i in probe.indices) {
                    if (buffer[i] != probe[i]) {
                        match = false
                        break
                    }
                }
                if (!match) continue
                val address = addressProvider() ?: continue
                if (!isLanIpv4(address)) continue
                val payload = TvDiscoveredDevice(
                    name = nameProvider().trim().ifBlank { "Android TV" }.take(64),
                    address = address,
                    port = port,
                    fingerprint = fingerprint,
                    pairing = isPairingProvider(),
                ).json().toString().toByteArray(Charsets.UTF_8)
                socket.send(DatagramPacket(payload, payload.size, packet.address, packet.port))
            } catch (_: Exception) {
                if (socket.isClosed) break
            }
        }
    }, "Aliflix TV discovery responder").apply {
        isDaemon = true
        start()
    }

    override fun close() {
        runCatching { socket.close() }
        thread.interrupt()
    }
}

object TvDiscoveryClient {
    fun discover(
        timeoutMs: Int = 1_200,
        port: Int = TV_DISCOVERY_PORT,
        targets: List<InetAddress>? = null,
    ): List<TvDiscoveredDevice> {
        val probe = TV_DISCOVERY_PROBE.toByteArray(Charsets.US_ASCII)
        val destinations = targets ?: broadcastTargets()
        val found = LinkedHashMap<String, TvDiscoveredDevice>()
        DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 250
            destinations.forEach { target ->
                runCatching { socket.send(DatagramPacket(probe, probe.size, target, port)) }
            }
            val deadline = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
            val buffer = ByteArray(2048)
            var secondBurstSent = false
            while (System.nanoTime() < deadline) {
                val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                if (remainingMs <= 0) break
                if (!secondBurstSent && remainingMs < timeoutMs / 2) {
                    secondBurstSent = true
                    destinations.forEach { target ->
                        runCatching { socket.send(DatagramPacket(probe, probe.size, target, port)) }
                    }
                }
                socket.soTimeout = remainingMs.coerceIn(50, 250)
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    val device = runCatching { TvDiscoveredDevice.parse(JSONObject(text)) }.getOrNull() ?: continue
                    found[device.fingerprint] = device
                } catch (_: SocketTimeoutException) {
                    // Continue until the sweep deadline expires.
                } catch (_: Exception) {
                    // Ignore malformed LAN replies.
                }
            }
        }
        return found.values.toList()
    }

    private fun broadcastTargets(): List<InetAddress> {
        val list = LinkedHashSet<InetAddress>()
        runCatching { list.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.interfaceAddresses) {
                    val broadcast = addr.broadcast
                    if (broadcast is Inet4Address) list.add(broadcast)
                }
            }
        }
        return list.toList()
    }
}
