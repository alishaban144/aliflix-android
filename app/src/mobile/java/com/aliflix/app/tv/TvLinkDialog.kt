@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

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
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.app.ui.common.AliflixCorners
import com.aliflix.app.ui.common.AliflixSurface
import com.aliflix.app.ui.common.AliflixSurfaceDefaults
import com.aliflix.app.ui.common.AliflixSurfaceLevel
import com.aliflix.app.ui.theme.*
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

private suspend fun pingLinkedTv(endpoint: TvEndpoint): TvEndpoint? = withContext(Dispatchers.IO) {
    val direct = runCatching {
        TvClient.exchange(endpoint, tvCommand("ping", endpoint.secret)).optString("state") == "linked"
    }.getOrDefault(false)
    if (direct) return@withContext endpoint
    val found = runCatching {
        TvDiscoveryClient.discover(timeoutMs = 900).firstOrNull { it.fingerprint == endpoint.fingerprint }
    }.getOrNull() ?: return@withContext null
    val moved = endpoint.copy(address = found.address, port = found.port)
    val ok = runCatching {
        TvClient.exchange(moved, tvCommand("ping", moved.secret)).optString("state") == "linked"
    }.getOrDefault(false)
    if (ok) moved else null
}

private suspend fun sendPlayback(
    endpoint: TvEndpoint,
    payload: TvPlayback,
    onStage: (String) -> Unit,
) = withContext(Dispatchers.IO) {
    val id = tvSecret()
    var target = endpoint
    fun exchange(command: String) = TvClient.exchange(target, tvCommand(command, target.secret).put("id", id)).optString("state")
    var startRequested = false
    try {
        withTimeout(48_000) {
            val prepare = tvCommand("prepare", endpoint.secret).put("id", id).put("playback", payload.json())
            var state = try {
                TvClient.exchange(target, prepare)
            } catch (error: java.io.IOException) {
                val found = TvDiscoveryClient.discover(timeoutMs = 1_200)
                    .firstOrNull { it.fingerprint == endpoint.fingerprint } ?: throw error
                target = endpoint.copy(address = found.address, port = found.port)
                TvClient.exchange(target, prepare)
            }.optString("state")
            var pollMs = 200L
            var pollFailures = 0
            while (state == "preparing") {
                delay(pollMs)
                pollMs = (pollMs + 100L).coerceAtMost(500L)
                state = try {
                    val reply = exchange("status")
                    pollFailures = 0
                    reply
                } catch (error: java.io.IOException) {
                    pollFailures++
                    if (pollFailures > 2) throw error
                    val found = TvDiscoveryClient.discover(timeoutMs = 900)
                        .firstOrNull { it.fingerprint == endpoint.fingerprint }
                    if (found != null) {
                        target = endpoint.copy(address = found.address, port = found.port)
                    }
                    delay(300L)
                    "preparing"
                }
            }
            when (state) {
                "unlinked" -> error("TV unlinked")
                "error" -> error("Stream failed")
                "ready" -> Unit
                else -> error("TV unavailable")
            }
            withContext(Dispatchers.Main) { onStage("Starting…") }
            startRequested = true
            val result = try { exchange("start") } catch (_: java.io.IOException) {
                val status = exchange("status")
                if (status == "ready") exchange("start") else status
            }
            check(result == "playing") { "Playback unconfirmed" }
        }
    } finally {
        if (!startRequested) runCatching { exchange("cancel") }
    }
    TvPlaybackConnection(target, id, payload.tvMediaKey())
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
    val haptic = LocalHapticFeedback.current
    val store = remember(context) { TvLinkStore(context) }
    var linked by remember { mutableStateOf(store.load()) }
    var linkedOnline by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var switching by remember { mutableStateOf(false) }
    var installSheetVisible by remember { mutableStateOf(false) }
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

    if (installSheetVisible) {
        TvCompanionInstallSheet(
            onDismiss = { installSheetVisible = false; discoveryTick++ },
            onLinkExistingTv = { installSheetVisible = false; discoveryTick++ },
        )
        return
    }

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

    // Live online check + DHCP IP self-heal for linked TV
    LaunchedEffect(linked, switching, permissionGranted) {
        val current = linked
        if (current == null || switching || !permissionGranted) {
            linkedOnline = null
            return@LaunchedEffect
        }
        linkedOnline = null
        val alive = pingLinkedTv(current)
        if (alive != null) {
            if (alive != current) {
                withContext(Dispatchers.IO) { store.save(alive) }
                linked = alive
            }
            linkedOnline = true
        } else {
            linkedOnline = false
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
                val connection = sendPlayback(endpoint, payload) { stage -> status = stage }
                withContext(Dispatchers.IO) {
                    runCatching {
                        if (connection.endpoint != endpoint && store.load() == endpoint) store.save(connection.endpoint)
                        store.saveSession(connection)
                    }
                }
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                latestStarted()
                TvBackgroundSync.get(context).triggerNow(force = true)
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
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        linked = paired
        linkedOnline = true
        switching = false
        selectedDevice = null
        pinInput = ""
        busy = false
        status = "Linked"
        if (playing) transfer(paired) else TvBackgroundSync.get(context).triggerNow(force = true)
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

    DisposableEffect(showLinking, permissionGranted, discoveryTick) {
        if (!showLinking) return@DisposableEffect onDispose {}
        if (!permissionGranted) {
            permission.launch(LOCAL_NETWORK)
            return@DisposableEffect onDispose {}
        }
        val nsd = runCatching { context.getSystemService(NsdManager::class.java) }.getOrNull()
        val seen = LinkedHashMap<String, TvDiscoveredDevice>()
        val castNamesByIp = HashMap<String, String>()
        fun applyBestName(device: TvDiscoveredDevice): TvDiscoveredDevice {
            val castName = castNamesByIp[device.address]
            return if (castName != null && (device.name.isBlank() || device.name == "Android TV")) {
                device.copy(name = castName.take(64))
            } else device
        }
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
                                applyBestName(TvDiscoveredDevice(name, host, resolved.port, fp, pairing))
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
        val castListener = object : NsdManager.DiscoveryListener {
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
                            val host = resolved.host?.hostAddress ?: return
                            val fn = resolved.attributes["fn"]?.toString(Charsets.UTF_8)?.trim()
                                ?.takeIf { it.isNotEmpty() } ?: return
                            scope.launch(Dispatchers.Main) {
                                castNamesByIp[host] = fn
                                var changed = false
                                seen.entries.toList().forEach { (k, d) ->
                                    if (d.address == host && (d.name.isBlank() || d.name == "Android TV")) {
                                        seen[k] = d.copy(name = fn.take(64))
                                        changed = true
                                    }
                                }
                                if (changed) discovered = seen.values.toList()
                            }
                        }
                    })
                }
            }
        }
        runCatching { nsd?.discoverServices(TV_NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, nsdListener) }
        runCatching { nsd?.discoverServices("_googlecast._tcp.", NsdManager.PROTOCOL_DNS_SD, castListener) }
        val job = scope.launch {
            searching = true
            try {
                val udpDevices = withContext(Dispatchers.IO) {
                    runCatching { TvDiscoveryClient.discover(timeoutMs = 1_400) }.getOrDefault(emptyList())
                }
                udpDevices.forEach { d ->
                    val prev = seen[d.fingerprint]
                    val merged = if (prev != null && prev.name.isNotBlank() && prev.name != "Android TV" && d.name == "Android TV") {
                        d.copy(name = prev.name)
                    } else applyBestName(d)
                    seen[merged.fingerprint] = merged
                }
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
            runCatching { nsd?.stopServiceDiscovery(castListener) }
        }
    }

    LaunchedEffect(selectedDevice) {
        if (selectedDevice != null) {
            delay(80)
            runCatching { pinFocus.requestFocus() }
        }
    }

    val pulse = rememberInfiniteTransition(label = "tv-radar")
    val radarScale by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 1.45f,
        animationSpec = infiniteRepeatable(tween(1_100), RepeatMode.Restart),
        label = "radar-scale",
    )
    val radarAlpha by pulse.animateFloat(
        initialValue = 0.35f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(1_100), RepeatMode.Restart),
        label = "radar-alpha",
    )

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        modifier = Modifier.testTag("tv-link-sheet"),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetMaxWidth = 560.dp,
        containerColor = AliflixSurfaceDefaults.color(AliflixSurfaceLevel.Elevated, alpha = 1f),
        contentColor = AliflixContentPrimary,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { BottomSheetDefaults.DragHandle(color = Color.White.copy(alpha = .20f)) },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Header row
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    if (searching || busy) {
                        Box(
                            Modifier
                                .size(36.dp)
                                .scale(radarScale)
                                .clip(CircleShape)
                                .background(AliflixAccentSecondary.copy(alpha = radarAlpha)),
                        )
                    }
                    Box(
                        Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(AliflixAccentPrimary.copy(alpha = 0.22f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (playing) Icons.Rounded.Cast else Icons.Rounded.Tv,
                            null,
                            tint = AliflixAccentSecondary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Text(
                    if (playing && !switching) "Play on TV" else "Link TV",
                    Modifier.weight(1f),
                    color = AliflixContentPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (showLinking && !busy) {
                    IconButton(onClick = { status = null; discoveryTick++ }, modifier = Modifier.size(38.dp)) {
                        Icon(Icons.Rounded.Refresh, "Refresh", tint = AliflixAccentSecondary)
                    }
                }
            }

            // Live transfer / busy status bar
            if (busy || (showLinking && searching && discovered.isEmpty())) {
                Surface(shape = AliflixCorners.Card, color = Color.White.copy(alpha = 0.055f)) {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = AliflixAccentSecondary)
                            Text(status ?: "Searching…", color = AliflixContentSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        }
                        if (busy) {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(3.dp),
                                color = AliflixAccentSecondary,
                                trackColor = Color.Transparent,
                            )
                        }
                    }
                }
            } else if (status != null) {
                Text(
                    status!!,
                    color = AliflixAccentSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            if (!showLinking && linked != null) {
                val ep = linked!!
                Surface(shape = AliflixCorners.Panel, color = Color.White.copy(alpha = 0.055f)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box(
                                Modifier.size(44.dp).clip(CircleShape).background(
                                    when (linkedOnline) {
                                        true -> AliflixSuccess.copy(alpha = 0.16f)
                                        false -> AliflixError.copy(alpha = 0.14f)
                                        null -> AliflixAccentPrimary.copy(alpha = 0.18f)
                                    },
                                ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    Icons.Rounded.Tv,
                                    null,
                                    tint = when (linkedOnline) {
                                        true -> AliflixSuccess
                                        false -> AliflixError
                                        null -> AliflixAccentSecondary
                                    },
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    "Linked · ${ep.address}",
                                    color = AliflixContentPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Box(
                                        Modifier.size(7.dp).clip(CircleShape).background(
                                            when (linkedOnline) {
                                                true -> AliflixSuccess
                                                false -> AliflixError
                                                null -> AliflixContentTertiary
                                            },
                                        ),
                                    )
                                    Text(
                                        when (linkedOnline) {
                                            true -> "Online"
                                            false -> "Offline"
                                            null -> "Checking…"
                                        },
                                        color = AliflixContentSecondary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }

                        if (!busy) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (playing) {
                                    Button(
                                        onClick = { runWithNetwork { linked?.let(::transfer) } },
                                        shape = AliflixCorners.Card,
                                        colors = ButtonDefaults.buttonColors(containerColor = AliflixAccentPrimary),
                                        modifier = Modifier.weight(1f).height(48.dp),
                                    ) {
                                        Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Play", fontWeight = FontWeight.Bold)
                                    }
                                } else {
                                    Button(
                                        onClick = onDismiss,
                                        shape = AliflixCorners.Card,
                                        colors = ButtonDefaults.buttonColors(containerColor = AliflixAccentPrimary),
                                        modifier = Modifier.weight(1f).height(48.dp),
                                    ) {
                                        Text("Done", fontWeight = FontWeight.Bold)
                                    }
                                }
                                FilledTonalButton(
                                    onClick = { switching = true; status = null; discoveryTick++ },
                                    shape = AliflixCorners.Card,
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = Color.White.copy(alpha = 0.08f),
                                        contentColor = AliflixContentPrimary,
                                    ),
                                    modifier = Modifier.height(48.dp),
                                ) {
                                    Text("Switch TV", fontWeight = FontWeight.SemiBold)
                                }
                            }
                            if (!playing) {
                                TextButton(
                                    onClick = {
                                        val endpoint = linked
                                        store.clear(); linked = null; status = null; discovered = emptyList(); selectedDevice = null
                                        if (endpoint != null) scope.launch(Dispatchers.IO) {
                                            runCatching { TvClient.exchange(endpoint, tvCommand("unlink", endpoint.secret)) }
                                        }
                                    },
                                    modifier = Modifier.align(Alignment.End),
                                ) {
                                    Text("Unlink", color = AliflixError)
                                }
                            }
                        }
                    }
                }
            } else if (showLinking && !busy) {
                if (discovered.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        discovered.forEach { device ->
                            val isSelected = selectedDevice?.fingerprint == device.fingerprint
                            Surface(
                                color = if (isSelected) AliflixAccentPrimary.copy(alpha = 0.20f) else Color.White.copy(alpha = 0.055f),
                                shape = AliflixCorners.Card,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(AliflixCorners.Card)
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        selectedDevice = device
                                        pinInput = ""
                                        status = null
                                    },
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        Modifier.size(38.dp).clip(CircleShape).background(
                                            if (isSelected) AliflixAccentPrimary.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.07f),
                                        ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            Icons.Rounded.Tv,
                                            null,
                                            tint = if (isSelected) AliflixAccentSecondary else AliflixContentSecondary,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            device.name,
                                            color = AliflixContentPrimary,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(device.address, color = AliflixContentSecondary, fontSize = 12.sp)
                                    }
                                    if (isSelected) {
                                        Icon(Icons.Rounded.CheckCircle, null, tint = AliflixAccentSecondary, modifier = Modifier.size(20.dp))
                                    }
                                }
                            }
                        }
                    }
                } else if (!searching && status == null) {
                    Surface(shape = AliflixCorners.Card, color = Color.White.copy(alpha = 0.055f)) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(Icons.Rounded.TvOff, null, tint = AliflixContentTertiary)
                            Text("No TV found", color = AliflixContentSecondary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            TextButton(onClick = { status = null; discoveryTick++ }) { Text("Retry", color = AliflixAccentSecondary) }
                        }
                    }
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
                    if (pinInput.length == 6) {
                        Button(
                            onClick = { submitPin(target, pinInput) },
                            shape = AliflixCorners.Card,
                            colors = ButtonDefaults.buttonColors(containerColor = AliflixAccentPrimary),
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                        ) {
                            Text("Pair", fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(
                        onClick = {
                            runWithNetwork {
                                scanner.launch(Intent(context, TvQrScannerActivity::class.java))
                            }
                        },
                        shape = AliflixCorners.Card,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color.White.copy(alpha = 0.08f),
                            contentColor = AliflixContentPrimary,
                        ),
                        modifier = Modifier.weight(1f).height(48.dp),
                    ) {
                        Icon(Icons.Rounded.QrCodeScanner, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Scan QR", fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.height(48.dp),
                    ) {
                        Text("Cancel", color = AliflixContentSecondary)
                    }
                }
            }

            // Always accessible: Install TV companion right from Play on TV / Link TV
            Surface(
                onClick = { installSheetVisible = true },
                shape = AliflixCorners.Card,
                color = Color.White.copy(alpha = 0.055f),
                modifier = Modifier.fillMaxWidth().testTag("tv-link-install-companion"),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.DownloadForOffline, null, tint = AliflixAccentSecondary, modifier = Modifier.size(22.dp))
                    Text(
                        "Install TV companion",
                        color = AliflixContentPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(Icons.Rounded.ChevronRight, null, tint = AliflixContentTertiary, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}
