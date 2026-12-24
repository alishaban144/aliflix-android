package com.aliflix.app.tv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.AtomicFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import com.aliflix.app.ui.common.AliflixSurfaceDefaults
import com.aliflix.app.ui.common.AliflixSurfaceLevel
import com.aliflix.app.ui.theme.AliflixAccentSecondary
import com.aliflix.app.ui.theme.AliflixContentPrimary
import com.aliflix.app.ui.theme.AliflixContentSecondary
import com.aliflix.tvlink.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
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
    check(reply.optString("state") == "paired") { "Code expired" }
    endpoint.copy(secret = reply.getString("secret"))
}

private suspend fun pairWithPin(device: TvDiscoveredDevice, pin: String): TvEndpoint = withContext(Dispatchers.IO) {
    val target = device.pinEndpoint(pin)
    val reply = TvClient.exchange(target, tvCommand("pair", target.secret).put("pin", pin))
    check(reply.optString("state") == "paired") { "Wrong code" }
    target.copy(secret = reply.getString("secret"))
}

private suspend fun syncStateToTv(context: Context, endpoint: TvEndpoint) = withContext(Dispatchers.IO) {
    runCatching {
        val app = context.applicationContext as? com.aliflix.app.AliflixApplication ?: return@runCatching
        val lib = app.libraryStore.snapshot()
        val settings = app.playerSettingsStore.settings.value
        val subtitlePrefs = context.getSharedPreferences("native-subtitle-choice", Context.MODE_PRIVATE)
        val preferredLang = subtitlePrefs.getString("language", "en")?.ifBlank { "en" } ?: "en"
        val autoSub = subtitlePrefs.getBoolean("enabled", true)
        fun com.aliflix.app.model.Media.toTvEntry() = TvLibraryEntry(
            id = id,
            type = type.routeName,
            title = title,
            posterPath = posterPath.orEmpty(),
            backdropPath = backdropPath.orEmpty(),
            year = year,
            rating = imdbRating ?: rating,
        )
        val payload = TvSyncPayload(
            myList = lib.myList.map { it.toTvEntry() },
            favorites = lib.favorites.map { it.toTvEntry() },
            recent = lib.recent.map { it.media.toTvEntry() },
            progress = app.playbackProgressStore.snapshot().map { p ->
                TvProgressEntry(
                    key = p.key,
                    positionMs = (p.positionSeconds * 1000.0).toLong().coerceAtLeast(0L),
                    durationMs = (p.durationSeconds * 1000.0).toLong().coerceAtLeast(0L),
                    updatedAt = p.updatedAtMillis,
                    season = p.seasonNumber ?: 0,
                    episode = p.episodeNumber ?: 0,
                    episodeTitle = p.episodeTitle.orEmpty(),
                )
            },
            preferences = TvSyncedPreferences(
                subtitleLanguage = preferredLang,
                subtitleSize = settings.subtitleFontSizeSp,
                subtitleOpacity = settings.subtitleBackgroundOpacity,
                lowQuality = settings.preferredVideoQuality == com.aliflix.app.player.PreferredVideoQuality.LOW,
                playNextEpisode = settings.playNextEpisode,
                autoSubtitles = autoSub,
            ),
        )
        TvClient.exchange(endpoint, tvCommand("sync-state", endpoint.secret).put("state", payload.json()))
    }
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
                "unlinked" -> error("TV unlinked")
                "error" -> error("Stream failed")
                "ready" -> Unit
                else -> error("TV unavailable")
            }
            startRequested = true
            val result = try { exchange("start") } catch (_: java.io.IOException) { exchange("status") }
            check(result == "playing") { "Playback unconfirmed" }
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
    var status by remember { mutableStateOf<String?>(null) }
    var switching by remember { mutableStateOf(false) }
    var discovered by remember { mutableStateOf<List<TvDiscoveredDevice>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var selectedDevice by remember { mutableStateOf<TvDiscoveredDevice?>(null) }
    var pinInput by remember { mutableStateOf("") }
    var discoveryTick by remember { mutableIntStateOf(0) }
    val pinFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val playing = playback != null
    val latestPlayback by rememberUpdatedState(playback)
    val latestStarted by rememberUpdatedState(onStarted)
    val latestPreparing by rememberUpdatedState(onPreparing)
    val latestFailed by rememberUpdatedState(onTransferFailed)

    fun hasNetworkAccess() =
        Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    var permissionGranted by remember { mutableStateOf(hasNetworkAccess()) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionGranted = granted
        val action = pendingAction
        pendingAction = null
        if (granted) action?.invoke() else status = "Network denied"
    }

    fun runWithNetwork(action: () -> Unit) {
        if (hasNetworkAccess()) action()
        else {
            pendingAction = action
            permission.launch(LOCAL_NETWORK)
        }
    }

    fun transfer(endpoint: TvEndpoint) {
        val payload = runCatching { latestPlayback?.invoke() }.getOrNull()
        if (payload == null) {
            status = "Unavailable"
            return
        }
        busy = true
        status = "Preparing…"
        latestPreparing()
        scope.launch {
            try {
                syncStateToTv(context, endpoint)
                val connection = sendPlayback(endpoint, payload)
                withContext(Dispatchers.IO) { runCatching { store.saveSession(connection) } }
                latestStarted()
                busy = false
                onDismiss()
            } catch (_: TimeoutCancellationException) {
                latestFailed()
                busy = false
                status = "Timed out"
            } catch (error: CancellationException) {
                latestFailed()
                busy = false
                throw error
            } catch (error: Exception) {
                latestFailed()
                busy = false
                status = if (error is IllegalStateException) error.message else "TV unreachable"
            }
        }
    }

    fun finishPaired(paired: TvEndpoint) {
        linked = paired
        switching = false
        selectedDevice = null
        pinInput = ""
        busy = false
        status = "Linked"
        scope.launch { syncStateToTv(context, paired) }
        if (playing) transfer(paired)
    }

    fun submitPin(device: TvDiscoveredDevice, pin: String) {
        if (busy || pin.length != 6) return
        busy = true
        status = "Linking…"
        scope.launch {
            try {
                val paired = pairWithPin(device, pin)
                withContext(Dispatchers.IO) { store.save(paired) }
                finishPaired(paired)
            } catch (_: TimeoutCancellationException) {
                busy = false
                pinInput = ""
                status = "Timed out"
            } catch (error: CancellationException) {
                busy = false
                throw error
            } catch (error: Exception) {
                busy = false
                pinInput = ""
                status = if (error is IllegalStateException) error.message else "TV unreachable"
            }
        }
    }

    val scanner = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val raw = result.data?.getStringExtra(TvQrScannerActivity.EXTRA_QR_RESULT) ?: return@rememberLauncherForActivityResult
        val endpoint = runCatching { TvEndpoint.parse(raw) }.getOrNull()
        if (endpoint == null) {
            status = "Invalid QR"
            return@rememberLauncherForActivityResult
        }
        busy = true
        status = "Linking…"
        scope.launch {
            try {
                val paired = pair(endpoint)
                withContext(Dispatchers.IO) { store.save(paired) }
                finishPaired(paired)
            } catch (_: TimeoutCancellationException) {
                busy = false
                status = "Timed out"
            } catch (error: CancellationException) {
                busy = false
                throw error
            } catch (error: Exception) {
                busy = false
                status = if (error is IllegalStateException) error.message else "TV unreachable"
            }
        }
    }

    val showLinking = linked == null || switching

    // Auto-discover TVs on LAN via UDP + NSD whenever linking UI is open.
    DisposableEffect(showLinking, permissionGranted, discoveryTick) {
        if (!showLinking) return@DisposableEffect onDispose {}
        if (!permissionGranted) {
            permission.launch(LOCAL_NETWORK)
            return@DisposableEffect onDispose {}
        }
        val nsd = runCatching { context.getSystemService(NsdManager::class.java) }.getOrNull()
        val seen = LinkedHashMap<String, TvDiscoveredDevice>()
        val nsdListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType != TV_NSD_SERVICE_TYPE) return
                runCatching {
                    nsd?.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            val host = resolved.host?.hostAddress ?: return
                            val fp = resolved.attributes["fp"]?.toString(Charsets.UTF_8).orEmpty()
                            val name = resolved.attributes["name"]?.toString(Charsets.UTF_8).orEmpty()
                                .ifBlank { resolved.serviceName }
                            val pairing = resolved.attributes["pairing"]?.toString(Charsets.UTF_8) != "0"
                            val device = runCatching {
                                TvDiscoveredDevice(name, host, resolved.port, fp, pairing)
                            }.getOrNull() ?: return
                            scope.launch(Dispatchers.Main) {
                                seen[device.fingerprint] = device
                                discovered = seen.values.toList()
                            }
                        }
                    })
                }
            }
        }
        runCatching { nsd?.discoverServices(TV_NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, nsdListener) }
        val job = scope.launch {
            searching = true
            try {
                val udpDevices = withContext(Dispatchers.IO) {
                    runCatching { TvDiscoveryClient.discover(timeoutMs = 1_400) }.getOrDefault(emptyList())
                }
                udpDevices.forEach { seen[it.fingerprint] = it }
                discovered = seen.values.toList()
                if (selectedDevice == null) {
                    val onlyPairing = discovered.singleOrNull { it.pairing }
                    if (onlyPairing != null) selectedDevice = onlyPairing
                }
            } finally {
                searching = false
            }
        }
        onDispose {
            job.cancel()
            runCatching { nsd?.stopServiceDiscovery(nsdListener) }
        }
    }

    LaunchedEffect(selectedDevice) {
        if (selectedDevice != null) {
            delay(80)
            runCatching { pinFocus.requestFocus() }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = AliflixSurfaceDefaults.color(AliflixSurfaceLevel.Elevated),
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (playing && !switching) "Play on TV" else "Link TV",
                    Modifier.weight(1f),
                    color = AliflixContentPrimary,
                    fontWeight = FontWeight.SemiBold,
                )
                if (showLinking && !busy) {
                    IconButton(onClick = { status = null; discoveryTick++ }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Rounded.Refresh, "Refresh", tint = AliflixAccentSecondary)
                    }
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (busy || (showLinking && searching && discovered.isEmpty())) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = AliflixAccentSecondary)
                        Text(status ?: "Searching…", color = AliflixContentSecondary, fontSize = 14.sp)
                    }
                } else if (status != null) {
                    Text(status!!, color = AliflixAccentSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }

                if (!showLinking && linked != null) {
                    Text("Linked · ${linked!!.address}", color = AliflixContentSecondary, fontSize = 14.sp)
                    if (!busy) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { switching = true; status = null; discoveryTick++ }) { Text("Switch TV") }
                            if (!playing) TextButton(onClick = {
                                val endpoint = linked
                                store.clear(); linked = null; status = null; discovered = emptyList(); selectedDevice = null
                                if (endpoint != null) scope.launch(Dispatchers.IO) {
                                    runCatching { TvClient.exchange(endpoint, tvCommand("unlink", endpoint.secret)) }
                                }
                            }) { Text("Unlink") }
                        }
                    }
                } else if (showLinking && !busy) {
                    if (discovered.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            discovered.forEach { device ->
                                val isSelected = selectedDevice?.fingerprint == device.fingerprint
                                Surface(
                                    color = AliflixSurfaceDefaults.color(
                                        if (isSelected) AliflixSurfaceLevel.Selected else AliflixSurfaceLevel.Content,
                                    ),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable {
                                            selectedDevice = device
                                            pinInput = ""
                                            status = null
                                        },
                                ) {
                                    Row(
                                        Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        Icon(Icons.Rounded.Tv, null, tint = if (isSelected) AliflixAccentSecondary else AliflixContentSecondary)
                                        Column(Modifier.weight(1f)) {
                                            Text(device.name, color = AliflixContentPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(device.address, color = AliflixContentSecondary, fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                    } else if (!searching && status == null) {
                        Text("No TV found", color = AliflixContentSecondary, fontSize = 14.sp)
                    }

                    val target = selectedDevice
                    if (target != null) {
                        OutlinedTextField(
                            value = pinInput,
                            onValueChange = { raw ->
                                val digits = raw.filter(Char::isDigit).take(6)
                                pinInput = digits
                                if (digits.length == 6) submitPin(target, digits)
                            },
                            label = { Text("6-digit code") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            colors = AliflixSurfaceDefaults.textFieldColors(),
                            modifier = Modifier.fillMaxWidth().focusRequester(pinFocus),
                        )
                    }

                    TextButton(
                        onClick = {
                            runWithNetwork {
                                scanner.launch(Intent(context, TvQrScannerActivity::class.java))
                            }
                        },
                        modifier = Modifier.padding(top = 2.dp),
                    ) {
                        Icon(Icons.Rounded.QrCodeScanner, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Scan QR")
                    }
                }
            }
        },
        confirmButton = {
            when {
                showLinking && selectedDevice != null && pinInput.length == 6 -> {
                    TextButton(enabled = !busy, onClick = { submitPin(selectedDevice!!, pinInput) }) { Text("Pair") }
                }
                !showLinking && linked != null && playing -> {
                    TextButton(enabled = !busy, onClick = { runWithNetwork { linked?.let(::transfer) } }) { Text("Play") }
                }
                !showLinking && linked != null -> {
                    TextButton(enabled = !busy, onClick = onDismiss) { Text("Done") }
                }
                else -> {}
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}
