package com.aliflix.app.tv

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.AtomicFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.aliflix.tvlink.*
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

internal class TvLinkStore(context: Context) {
    private val file = AtomicFile(context.noBackupFilesDir.resolve("linked-tv"))
    private val sessionFile = AtomicFile(context.noBackupFilesDir.resolve("linked-tv-session"))
    fun load(): TvEndpoint? = runCatching { TvEndpoint.parse(file.readFully().toString(Charsets.UTF_8)) }.getOrNull()
    fun save(endpoint: TvEndpoint) {
        val output = file.startWrite()
        try {
            output.write(endpoint.encode().toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }
    fun activeSession(): TvPlaybackConnection? = runCatching {
        TvPlaybackConnection.parse(org.json.JSONObject(sessionFile.readFully().toString(Charsets.UTF_8)))
            .takeIf { it.endpoint == load() }
    }.getOrNull()
    fun saveSession(connection: TvPlaybackConnection) {
        val output = sessionFile.startWrite()
        try {
            output.write(connection.json().toString().toByteArray(Charsets.UTF_8))
            sessionFile.finishWrite(output)
        } catch (error: Exception) {
            sessionFile.failWrite(output)
            throw error
        }
    }
    fun clear() { file.delete(); sessionFile.delete() }
}

private suspend fun pair(endpoint: TvEndpoint): TvEndpoint = withContext(Dispatchers.IO) {
    val reply = TvClient.exchange(endpoint, tvCommand("pair", endpoint.secret))
    check(reply.optString("state") == "paired") { "This QR code has expired. Refresh the code on the TV and scan again." }
    endpoint.copy(secret = reply.getString("secret"))
}

private suspend fun sendPlayback(endpoint: TvEndpoint, payload: TvPlayback) = withContext(Dispatchers.IO) {
    val id = tvSecret()
    fun exchange(command: String) = TvClient.exchange(endpoint, tvCommand(command, endpoint.secret).put("id", id)).optString("state")
    var startRequested = false
    try {
        withTimeout(48_000) {
            var state = TvClient.exchange(endpoint, tvCommand("prepare", endpoint.secret)
                .put("id", id).put("playback", payload.json())).optString("state")
            while (state == "preparing") {
                delay(500)
                state = exchange("status")
            }
            when (state) {
                "unlinked" -> error("The TV was unlinked. Scan its QR code again.")
                "error" -> error("The TV could not open this stream. Try another streaming source.")
                "ready" -> Unit
                else -> error("The TV is unavailable. Open Aliflix Companion and try again.")
            }
            startRequested = true
            val result = try { exchange("start") } catch (_: java.io.IOException) { exchange("status") }
            check(result == "playing") { "The TV did not confirm playback. Try again." }
        }
    } finally {
        if (!startRequested) runCatching { exchange("cancel") }
    }
    TvPlaybackConnection(endpoint, id, payload.tvMediaKey())
}

@Composable
internal fun TvLinkDialog(
    onDismiss: () -> Unit,
    playback: (() -> TvPlayback?)? = null,
    onStarted: () -> Unit = {},
    onPreparing: () -> Unit = {},
    onTransferFailed: () -> Unit = {},
) {
    val context = LocalContext.current
    val store = remember(context) { TvLinkStore(context) }
    var linked by remember { mutableStateOf(store.load()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val playing = playback != null
    val latestPlayback by rememberUpdatedState(playback)
    val latestStarted by rememberUpdatedState(onStarted)
    val latestPreparing by rememberUpdatedState(onPreparing)
    val latestFailed by rememberUpdatedState(onTransferFailed)

    fun transfer(endpoint: TvEndpoint) {
        val payload = runCatching { latestPlayback?.invoke() }.getOrNull()
        if (payload == null) {
            message = "Start a streaming movie or episode first. Try a different source if this one cannot play on TV."
            return
        }
        busy = true
        message = "Preparing playback on TV…"
        latestPreparing()
        scope.launch {
            try {
                val connection = sendPlayback(endpoint, payload)
                withContext(Dispatchers.IO) { runCatching { store.saveSession(connection) } }
                latestStarted()
                busy = false
                onDismiss()
            } catch (_: TimeoutCancellationException) {
                latestFailed()
                busy = false
                message = "TV playback timed out. Try another streaming source or reconnect the TV."
            } catch (error: CancellationException) {
                latestFailed()
                busy = false
                throw error
            } catch (error: Exception) {
                latestFailed()
                busy = false
                message = if (error is IllegalStateException) error.message else
                    "Couldn't reach the TV. Keep Aliflix Companion open and connect both devices to the same network."
            }
        }
    }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@rememberLauncherForActivityResult
        val endpoint = runCatching { TvEndpoint.parse(raw) }.getOrNull()
        if (endpoint == null) {
            message = "Scan the QR code displayed by Aliflix Companion."
            return@rememberLauncherForActivityResult
        }
        busy = true
        message = "Linking TV…"
        scope.launch {
            try {
                val paired = pair(endpoint)
                withContext(Dispatchers.IO) { store.save(paired) }
                linked = paired
                busy = false
                message = "TV linked"
                if (playing) transfer(paired)
            } catch (_: TimeoutCancellationException) {
                busy = false
                message = "TV playback timed out. Try another streaming source or reconnect the TV."
            } catch (error: CancellationException) {
                busy = false
                throw error
            } catch (error: Exception) {
                busy = false
                message = if (error is IllegalStateException) error.message else
                    "Couldn't link the TV. Keep both devices on the same network and try again."
            }
        }
    }

    fun scan() {
        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("Scan the Aliflix Companion QR code").setBeepEnabled(false).setOrientationLocked(false))
    }

    var pendingScan by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            if (pendingScan) scan() else linked?.let(::transfer)
        } else message = "Allow nearby device access to link and play on your TV."
    }

    fun withNetworkAccess(scanCode: Boolean) {
        pendingScan = scanCode
        if (Build.VERSION.SDK_INT >= 37 && context.checkSelfPermission(LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(LOCAL_NETWORK)
        } else if (scanCode) scan() else linked?.let(::transfer)
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (playing) "Play on TV" else "Link TV") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (busy) CircularProgressIndicator(Modifier.size(24.dp))
                Text(message ?: if (linked != null) "Aliflix Companion is linked." else
                    "Open Aliflix Companion on the same Wi-Fi or home network, then scan its QR code.")
                if (!busy && linked != null) {
                    TextButton(onClick = { withNetworkAccess(true) }) { Text("Scan another TV") }
                    if (!playing) TextButton(onClick = {
                        val endpoint = linked
                        store.clear(); linked = null; message = null
                        if (endpoint != null) scope.launch(Dispatchers.IO) {
                            runCatching { TvClient.exchange(endpoint, tvCommand("unlink", endpoint.secret)) }
                        }
                    }) { Text("Forget TV") }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                if (linked == null) withNetworkAccess(true)
                else if (playing) withNetworkAccess(false)
                else onDismiss()
            }) { Text(if (linked == null) "Scan QR code" else if (playing) "Play" else "Done") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}
