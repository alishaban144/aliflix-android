package com.aliflix.app.tv

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

internal const val TV_COMPANION_MANIFEST_URL =
    "https://github.com/alishaban144/aliflix-android/releases/latest/download/update-tv.json"

internal data class TvCompanionInfo(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val minimumSdk: Int,
) {
    companion object {
        private const val MAX_APK_BYTES = 250L * 1024 * 1024
        private val APK_PATH_REGEX =
            Regex("/alishaban144/aliflix-android/releases/download/v[0-9]+\\.[0-9]+\\.[0-9]+/aliflix-tv\\.apk")
        private val HEX_64 = Regex("[a-f0-9]{64}")
        private val VERSION_REGEX = Regex("[0-9]+\\.[0-9]+\\.[0-9]+")

        fun parse(json: String): TvCompanionInfo {
            val value = JSONObject(json)
            val url = value.getString("apkUrl")
            val uri = URI(url)
            require(
                uri.scheme == "https" &&
                    uri.host == "github.com" &&
                    uri.userInfo == null &&
                    uri.port == -1 &&
                    uri.query == null &&
                    uri.fragment == null &&
                    APK_PATH_REGEX.matches(uri.path),
            ) { "Invalid TV APK URL" }
            val hash = value.getString("sha256").lowercase()
            require(HEX_64.matches(hash)) { "Invalid TV APK hash" }
            val code = value.getLong("versionCode")
            val version = value.getString("versionName")
            val bytes = value.getLong("sizeBytes")
            val sdk = value.getInt("minimumSdk")
            require(code > 0 && VERSION_REGEX.matches(version) && bytes in 1..MAX_APK_BYTES && sdk >= 29) {
                "Invalid TV manifest"
            }
            return TvCompanionInfo(code, version, url, hash, bytes, sdk)
        }
    }
}

internal object TvCompanionInstaller {
    private const val SHARED_DIR = "shared"
    private const val MAX_MANIFEST_BYTES = 64 * 1024

    suspend fun fetchLatestManifest(): TvCompanionInfo = withContext(Dispatchers.IO) {
        val conn = (URL(TV_COMPANION_MANIFEST_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
        }
        try {
            check(conn.responseCode in 200..299) { "Manifest HTTP ${conn.responseCode}" }
            val body = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    require(out.size() + n <= MAX_MANIFEST_BYTES)
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
            TvCompanionInfo.parse(body)
        } finally {
            conn.disconnect()
        }
    }

    suspend fun downloadAndVerify(
        context: Context,
        info: TvCompanionInfo,
        onProgress: (Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, SHARED_DIR).apply { mkdirs() }
        val safeVersion = info.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(dir, "aliflix-tv-$safeVersion.apk")

        if (target.isFile && target.length() == info.sizeBytes && verifySha256(target, info.sha256)) {
            onProgress(100)
            return@withContext target
        }

        // Clean stale cached TV APKs
        dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("aliflix-tv-") && it.name.endsWith(".apk") && it != target }
            ?.forEach { runCatching { it.delete() } }

        val temp = File(dir, "${target.name}.part")
        try {
            val conn = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 20_000
                instanceFollowRedirects = true
            }
            try {
                check(conn.responseCode in 200..299) { "APK HTTP ${conn.responseCode}" }
                val total = info.sizeBytes
                var read = 0L
                var lastPct = -1
                conn.inputStream.buffered(64 * 1024).use { input ->
                    temp.outputStream().buffered(64 * 1024).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            read += n
                            check(read <= total) { "APK size mismatch" }
                            output.write(buf, 0, n)
                            val pct = ((read * 100L) / total).toInt().coerceIn(0, 99)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
                check(read == total) { "Incomplete download" }
            } finally {
                conn.disconnect()
            }
            check(verifySha256(temp, info.sha256)) { "Checksum mismatch" }
            if (target.exists()) target.delete()
            check(temp.renameTo(target)) { "Save failed" }
            onProgress(100)
            target
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    internal fun verifySha256(file: File, expectedHex: String): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        return actual.equals(expectedHex, ignoreCase = true)
    }

    fun localWifiIpv4(): String? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { iface ->
                iface.inetAddresses.toList()
                    .filterIsInstance<java.net.Inet4Address>()
                    .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
                    .map { iface.name.lowercase() to it.hostAddress.orEmpty() }
            }
            .sortedBy { (name, _) ->
                when {
                    name.startsWith("wlan") || name.startsWith("wifi") -> 0
                    name.startsWith("eth") || name.startsWith("ap") -> 1
                    else -> 2
                }
            }
            .firstOrNull()
            ?.second
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()
}
