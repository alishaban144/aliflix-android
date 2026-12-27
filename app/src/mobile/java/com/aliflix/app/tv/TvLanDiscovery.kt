package com.aliflix.app.tv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.aliflix.tvlink.TV_NSD_SERVICE_TYPE
import com.aliflix.tvlink.TvDiscoveryClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

internal enum class LanTvKind {
    ALIFLIX_INSTALLED,
    ADB_READY,
    ANDROID_TV,
}

internal data class LanTvTarget(
    val id: String,
    val name: String,
    val address: String,
    val adbPort: Int? = null,
    val aliflixPort: Int? = null,
    val aliflixFingerprint: String = "",
    val kind: LanTvKind = LanTvKind.ANDROID_TV,
)

/**
 * Discovers TVs on the local Wi-Fi network even before Aliflix TV is installed:
 * - _aliflixtv._tcp. + UDP broadcast (Aliflix TV already installed)
 * - _adb-tls-connect._tcp. (Android 11+ TV Wireless Debugging)
 * - _androidtvremote2._tcp. & _googlecast._tcp. (Android TV / Google TV devices)
 * Also probes TCP 5555 in parallel on discovered Android TV hosts for ready ADB-over-LAN.
 */
internal object TvLanDiscovery {
    private val SERVICE_TYPES = listOf(
        TV_NSD_SERVICE_TYPE,
        "_adb-tls-connect._tcp.",
        "_androidtvremote2._tcp.",
        "_googlecast._tcp.",
    )

    suspend fun scan(context: Context, durationMs: Long = 2_400L): List<LanTvTarget> = coroutineScope {
        val nsd = runCatching { context.getSystemService(NsdManager::class.java) }.getOrNull()
        val found = LinkedHashMap<String, LanTvTarget>()
        val lock = Any()

        fun upsert(target: LanTvTarget) {
            synchronized(lock) {
                val prev = found[target.address]
                if (prev == null) {
                    found[target.address] = target
                } else {
                    val betterKind = when {
                        prev.kind == LanTvKind.ALIFLIX_INSTALLED || target.kind == LanTvKind.ALIFLIX_INSTALLED ->
                            LanTvKind.ALIFLIX_INSTALLED
                        prev.kind == LanTvKind.ADB_READY || target.kind == LanTvKind.ADB_READY ->
                            LanTvKind.ADB_READY
                        else -> LanTvKind.ANDROID_TV
                    }
                    found[target.address] = prev.copy(
                        name = if (prev.name.isBlank() || prev.name == prev.address) target.name else prev.name,
                        adbPort = target.adbPort ?: prev.adbPort,
                        aliflixPort = target.aliflixPort ?: prev.aliflixPort,
                        aliflixFingerprint = target.aliflixFingerprint.ifBlank { prev.aliflixFingerprint },
                        kind = betterKind,
                    )
                }
            }
        }

        val listeners = ArrayList<NsdManager.DiscoveryListener>()
        for (type in SERVICE_TYPES) {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) = Unit
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit
                override fun onServiceLost(service: NsdServiceInfo) = Unit
                override fun onServiceFound(service: NsdServiceInfo) {
                    runCatching {
                        nsd?.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                val host = resolved.host?.hostAddress?.takeIf { !it.contains(':') } ?: return
                                val friendlyName = resolved.attributes["fn"]?.toString(Charsets.UTF_8)
                                    ?: resolved.attributes["name"]?.toString(Charsets.UTF_8)
                                    ?: resolved.serviceName.replace(Regex("\\s*\\([0-9]+\\)$"), "").trim()
                                when (type) {
                                    TV_NSD_SERVICE_TYPE -> upsert(
                                        LanTvTarget(
                                            id = "aliflix:$host",
                                            name = friendlyName.ifBlank { "Aliflix TV" },
                                            address = host,
                                            aliflixPort = resolved.port,
                                            aliflixFingerprint = resolved.attributes["fp"]?.toString(Charsets.UTF_8).orEmpty(),
                                            kind = LanTvKind.ALIFLIX_INSTALLED,
                                        ),
                                    )
                                    "_adb-tls-connect._tcp." -> upsert(
                                        LanTvTarget(
                                            id = "adb:$host",
                                            name = friendlyName.ifBlank { "Android TV" },
                                            address = host,
                                            adbPort = resolved.port,
                                            kind = LanTvKind.ADB_READY,
                                        ),
                                    )
                                    else -> upsert(
                                        LanTvTarget(
                                            id = "tv:$host",
                                            name = friendlyName.ifBlank { "Android TV" },
                                            address = host,
                                            kind = LanTvKind.ANDROID_TV,
                                        ),
                                    )
                                }
                            }
                        })
                    }
                }
            }
            listeners.add(listener)
            runCatching { nsd?.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
        }

        val udpJob = async(Dispatchers.IO) {
            runCatching { TvDiscoveryClient.discover(timeoutMs = durationMs.toInt().coerceAtMost(1_800)) }
                .getOrDefault(emptyList())
                .forEach { d ->
                    upsert(
                        LanTvTarget(
                            id = "aliflix:${d.address}",
                            name = d.name,
                            address = d.address,
                            aliflixPort = d.port,
                            aliflixFingerprint = d.fingerprint,
                            kind = LanTvKind.ALIFLIX_INSTALLED,
                        ),
                    )
                }
        }

        delay(durationMs)
        udpJob.await()
        listeners.forEach { runCatching { nsd?.stopServiceDiscovery(it) } }

        // Probe TCP 5555 on discovered non-Aliflix TVs so ready ADB-over-LAN targets show 1-tap Install!
        val snapshot = synchronized(lock) { found.values.toList() }
        val probed = snapshot.map { target ->
            async(Dispatchers.IO) {
                if (target.kind == LanTvKind.ALIFLIX_INSTALLED || target.adbPort != null) {
                    target
                } else if (isTcpOpen(target.address, 5555, timeoutMs = 450)) {
                    target.copy(adbPort = 5555, kind = LanTvKind.ADB_READY)
                } else {
                    target
                }
            }
        }.awaitAll()

        probed.sortedWith(
            compareBy<LanTvTarget> {
                when (it.kind) {
                    LanTvKind.ADB_READY -> 0
                    LanTvKind.ALIFLIX_INSTALLED -> 1
                    LanTvKind.ANDROID_TV -> 2
                }
            }.thenBy { it.name.lowercase() },
        )
    }

    fun isTcpOpen(host: String, port: Int, timeoutMs: Int = 450): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            true
        }
    }.getOrDefault(false)
}
