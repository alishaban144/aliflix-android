package com.aliflix.tv

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.Executors

internal const val TV_UPDATE_URL = "https://github.com/alishaban144/aliflix-android/releases/latest/download/update-tv.json"
private const val MAX_APK_BYTES = 250L * 1024 * 1024
private const val MAX_MANIFEST_BYTES = 64 * 1024

internal data class TvUpdate(
    val code: Long, val version: String, val url: String, val sha256: String, val bytes: Long, val minimumSdk: Int,
) {
    companion object {
        fun parse(json: String): TvUpdate {
            val value = JSONObject(json)
            val url = value.getString("apkUrl")
            val uri = URI(url)
            require(uri.scheme == "https" && uri.host == "github.com" && uri.userInfo == null &&
                uri.port == -1 && uri.query == null && uri.fragment == null &&
                Regex("/alishaban144/aliflix-android/releases/download/v[0-9]+\\.[0-9]+\\.[0-9]+/aliflix-tv\\.apk").matches(uri.path))
            val hash = value.getString("sha256").lowercase()
            require(hash.matches(Regex("[a-f0-9]{64}")))
            val code = value.getLong("versionCode")
            val version = value.getString("versionName")
            val bytes = value.getLong("sizeBytes")
            val sdk = value.getInt("minimumSdk")
            require(code > 0 && version.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+")) &&
                bytes in 1..MAX_APK_BYTES && sdk >= 29)
            return TvUpdate(code, version, url, hash, bytes, sdk)
        }
    }
}

internal data class TvUpdateUi(val action: String = "Check for updates", val detail: String = "", val busy: Boolean = false)

/** Downloads only release assets; both the digest and Android signing identity must agree. */
internal class TvUpdater(
    private val context: Context,
    private val request: ((String) -> HttpURLConnection)? = null,
    private val changed: (TvUpdateUi) -> Unit,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val manager = context.packageManager
    private val installed = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    private val folder = File(context.cacheDir, "tv-updates")
    private var update: TvUpdate? = null
    private var ready: File? = null
    private var closed = false
    private var permissionPending = false
    private var running = false
    var state = TvUpdateUi(detail = "Version ${installed.versionName}")
        private set

    private fun show(value: TvUpdateUi) {
        if (closed) return
        state = value
        changed(value)
    }

    private fun perform(action: String, detail: String, work: () -> Unit) {
        if (closed || running) return
        running = true
        show(TvUpdateUi(action, detail, true))
        executor.execute {
            try { work() } catch (_: Exception) {
                main.post { running = false; show(TvUpdateUi(
                    if (update != null) "Retry download" else "Check for updates",
                    if (update != null) "Download failed. Try again." else "Update check unavailable. Try again.")) }
            }
        }
    }

    private fun finish(result: TvUpdateUi, apply: () -> Unit = {}) {
        main.post {
            if (!closed) {
                running = false
                apply()
                show(result)
            }
        }
    }

    fun check() {
        perform("Checking…", "Looking for the latest Companion release.") {
            val connection = open(TV_UPDATE_URL)
            val info = try {
                connection.inputStream.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(output.size() + count <= MAX_MANIFEST_BYTES)
                        output.write(buffer, 0, count)
                    }
                    TvUpdate.parse(output.toString("UTF-8"))
                }
            } finally { connection.disconnect() }
            when {
                info.code <= installed.longVersionCode -> finish(TvUpdateUi(detail = "You're up to date · ${installed.versionName}")) {
                    update = null; ready = null
                }
                info.minimumSdk > Build.VERSION.SDK_INT -> finish(TvUpdateUi(detail = "The latest version requires a newer Android TV.")) {
                    update = null; ready = null
                }
                else -> {
                    val cached = destination(info)
                    val valid = cached.isFile && runCatching { verify(cached, info); true }.getOrDefault(false)
                    finish(TvUpdateUi(if (valid) "Install update" else "Update · ${info.version}",
                        if (valid) "Verified and ready to install." else "Version ${info.version} is available.")) {
                        update = info
                        ready = cached.takeIf { valid }
                    }
                }
            }
        }
    }

    fun activate(launch: (Intent) -> Unit) {
        if (running) return
        val file = ready
        val info = update
        when {
            file != null && info != null -> install(file, launch)
            info != null -> download(info)
            else -> check()
        }
    }

    private fun destination(info: TvUpdate) = File(folder, "companion-${info.code}.apk")

    private fun download(info: TvUpdate) {
        perform("Downloading…", "0%") {
            check(folder.isDirectory || folder.mkdirs())
            val target = destination(info)
            val temporary = File(folder, "download.part.apk")
            try {
                val connection = open(info.url)
                try {
                    require(connection.contentLengthLong == -1L || connection.contentLengthLong == info.bytes)
                    connection.inputStream.buffered().use { input ->
                        temporary.outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var read = 0L
                            var last = -1
                            while (true) {
                                if (Thread.currentThread().isInterrupted) throw IOException("Update canceled")
                                val count = input.read(buffer)
                                if (count == -1) break
                                read += count
                                require(read <= info.bytes)
                                output.write(buffer, 0, count)
                                val progress = (read * 100 / info.bytes).toInt().coerceAtMost(99)
                                if (progress != last) {
                                    last = progress
                                    main.post { show(TvUpdateUi("Downloading…", "$progress%", true)) }
                                }
                            }
                            require(read == info.bytes)
                        }
                    }
                } finally { connection.disconnect() }
                verify(temporary, info)
                if (target.exists()) check(target.delete())
                check(temporary.renameTo(target))
                folder.listFiles()?.filter { it != target && it.name.endsWith(".apk") }?.forEach { it.delete() }
                finish(TvUpdateUi("Install update", "Verified and ready to install.")) { ready = target }
            } finally { temporary.delete() }
        }
    }

    private fun verify(file: File, info: TvUpdate) {
        require(file.length() == info.bytes)
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                digest.update(bytes, 0, count)
            }
        }
        require(digest.digest().joinToString("") { "%02x".format(it) } == info.sha256)
        val archive = manager.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: error("Invalid APK")
        require(archive.packageName == context.packageName && archive.longVersionCode == info.code &&
            archive.versionName == info.version && archive.longVersionCode > installed.longVersionCode)
        val expected = installed.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        val actual = archive.signingInfo?.apkContentsSigners?.toSet().orEmpty()
        require(expected.isNotEmpty() && expected == actual)
    }

    private fun install(file: File, launch: (Intent) -> Unit) {
        if (!file.isFile) { ready = null; show(TvUpdateUi("Retry download", "The download is missing.")); return }
        if (!manager.canRequestPackageInstalls()) {
            permissionPending = true
            runCatching {
                launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            }.onFailure {
                permissionPending = false
                show(TvUpdateUi("Install update", "Allow installs from Aliflix Companion in Android settings."))
            }
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.update-files", file)
        runCatching {
            launch(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { show(TvUpdateUi("Install update", "Android could not open the installer. Try again.")) }
    }

    fun onResume(launch: (Intent) -> Unit) {
        if (permissionPending) {
            permissionPending = false
            if (manager.canRequestPackageInstalls()) ready?.let { install(it, launch) }
            else show(TvUpdateUi("Install update", "Installation approval is required."))
        }
    }

    private fun open(url: String): HttpURLConnection {
        request?.let { return it(url) }
        var next = URI(url)
        repeat(6) {
            require(next.scheme == "https" && next.userInfo == null)
            val connection = next.toURL().openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 12_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", "Aliflix-Companion/${installed.versionName}")
            val status = connection.responseCode
            if (status in 200..299) return connection
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            require(status in 300..399 && !location.isNullOrBlank())
            next = next.resolve(location)
        }
        error("Too many redirects")
    }

    override fun close() {
        closed = true
        executor.shutdownNow()
    }
}
