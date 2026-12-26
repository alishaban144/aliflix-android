package com.aliflix.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.app.PendingIntent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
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

internal data class TvUpdateUi(val action: String = "Check updates", val detail: String = "", val busy: Boolean = false) {
    val hasAvailableUpdate: Boolean
        get() = action.startsWith("Update") || action.startsWith("Install") || action.startsWith("Retry")
}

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
    private var activeSessionId = -1
    private var installReceiver: BroadcastReceiver? = null
    private val installAction = "${context.packageName}.TV_UPDATE_INSTALL_RESULT"
    var state = TvUpdateUi(detail = installed.versionName.orEmpty())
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
                    if (update != null) "Retry download" else "Check updates",
                    if (update != null) "Failed" else "Unavailable")) }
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
        perform("Checking…", "") {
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
                info.code <= installed.longVersionCode -> finish(TvUpdateUi(detail = "Up to date · ${installed.versionName}")) {
                    update = null; ready = null
                }
                info.minimumSdk > Build.VERSION.SDK_INT -> finish(TvUpdateUi(detail = "Incompatible")) {
                    update = null; ready = null
                }
                else -> {
                    val cached = destination(info)
                    val valid = cached.isFile && runCatching { verify(cached, info); true }.getOrDefault(false)
                    finish(TvUpdateUi(if (valid) "Install update" else "Update · ${info.version}",
                        if (valid) "Ready" else info.version)) {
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
            info != null -> download(info, autoInstallLaunch = launch)
            else -> check()
        }
    }

    private fun destination(info: TvUpdate) = File(folder, "companion-${info.code}.apk")

    private fun download(info: TvUpdate, autoInstallLaunch: ((Intent) -> Unit)? = null) {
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
                finish(TvUpdateUi("Install update", "Ready")) {
                    ready = target
                    if (autoInstallLaunch != null) install(target, autoInstallLaunch)
                }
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
        if (!file.isFile) { ready = null; show(TvUpdateUi("Retry download", "Missing")); return }
        if (!manager.canRequestPackageInstalls()) {
            permissionPending = true
            val candidates = listOf(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
                Intent(Settings.ACTION_SECURITY_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
            )
            val opened = candidates.any { intent ->
                runCatching { launch(intent) }.isSuccess
            }
            if (!opened) {
                permissionPending = false
                show(TvUpdateUi("Install update", "Permission needed"))
            }
            return
        }
        installViaPackageInstaller(file, launch)
    }

    private fun installViaPackageInstaller(file: File, launch: (Intent) -> Unit) {
        if (closed || running) return
        running = true
        show(TvUpdateUi("Installing…", "Preparing", true))
        unregisterInstallReceiver()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent == null || closed) return
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    val confirmIntent = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                    if (confirmIntent != null) {
                        confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        val launched = runCatching { launch(confirmIntent) }.isSuccess
                        if (launched) {
                            running = false
                            show(TvUpdateUi("Install update", "Confirm"))
                            return
                        }
                    }
                    unregisterInstallReceiver()
                    abandonActiveSession()
                    running = false
                    installViaFileProvider(file, launch)
                    return
                }
                unregisterInstallReceiver()
                activeSessionId = -1
                running = false
                when (status) {
                    PackageInstaller.STATUS_SUCCESS -> show(TvUpdateUi(detail = "Installed"))
                    PackageInstaller.STATUS_FAILURE_ABORTED -> show(TvUpdateUi("Install update", "Ready"))
                    else -> installViaFileProvider(file, launch)
                }
            }
        }
        installReceiver = receiver
        runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(installAction),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure {
            installReceiver = null
            running = false
            installViaFileProvider(file, launch)
            return
        }
        executor.execute {
            val installer = manager.packageInstaller
            var session: PackageInstaller.Session? = null
            var sessionId = -1
            try {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(context.packageName)
                    setSize(file.length())
                }
                sessionId = installer.createSession(params)
                activeSessionId = sessionId
                session = installer.openSession(sessionId)
                session.openWrite("base.apk", 0, file.length()).use { out ->
                    file.inputStream().buffered().use { input ->
                        input.copyTo(out, 64 * 1024)
                    }
                    session.fsync(out)
                }
                val callbackIntent = Intent(installAction).setPackage(context.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val sender = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags).intentSender
                session.commit(sender)
                session.close()
                session = null
            } catch (_: Exception) {
                runCatching { session?.abandon() }
                runCatching { session?.close() }
                if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
                activeSessionId = -1
                main.post {
                    unregisterInstallReceiver()
                    running = false
                    if (!closed) installViaFileProvider(file, launch)
                }
            }
        }
    }

    private fun installViaFileProvider(file: File, launch: (Intent) -> Unit) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.update-files", file)
        runCatching {
            launch(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onSuccess {
            show(TvUpdateUi("Install update", "Confirm"))
        }.onFailure {
            show(TvUpdateUi("Install update", "Failed"))
        }
    }

    private fun unregisterInstallReceiver() {
        val existing = installReceiver ?: return
        installReceiver = null
        runCatching { context.unregisterReceiver(existing) }
    }

    private fun abandonActiveSession() {
        val id = activeSessionId
        activeSessionId = -1
        if (id >= 0) runCatching { manager.packageInstaller.abandonSession(id) }
    }

    fun onResume(launch: (Intent) -> Unit) {
        if (permissionPending) {
            permissionPending = false
            if (manager.canRequestPackageInstalls()) ready?.let { install(it, launch) }
            else show(TvUpdateUi("Install update", "Permission needed"))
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
        unregisterInstallReceiver()
        abandonActiveSession()
        executor.shutdownNow()
    }
}
