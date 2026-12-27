@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.aliflix.app.tv

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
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
import com.aliflix.app.update.ApkShareHelper
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun TvCompanionInstallSheet(
    onDismiss: () -> Unit,
    onLinkExistingTv: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var manifest by remember { mutableStateOf<TvCompanionInfo?>(null) }
    var apkFile by remember { mutableStateOf<File?>(null) }
    var downloadProgress by remember { mutableIntStateOf(0) }
    var downloadError by remember { mutableStateOf<String?>(null) }
    var fetchTick by remember { mutableIntStateOf(0) }

    var lanTvs by remember { mutableStateOf<List<LanTvTarget>>(emptyList()) }
    var scanning by remember { mutableStateOf(true) }
    var scanTick by remember { mutableIntStateOf(0) }

    var pushStatuses by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var pushBusyId by remember { mutableStateOf<String?>(null) }
    var pushProgress by remember { mutableIntStateOf(0) }

    var manualOpen by remember { mutableStateOf(false) }
    var manualHost by remember { mutableStateOf("") }
    var manualPort by remember { mutableStateOf("5555") }

    var httpProgress by remember { mutableIntStateOf(0) }
    var httpSent by remember { mutableStateOf(false) }
    var lanUrl by remember { mutableStateOf<String?>(null) }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }

    // Fetch & verify latest aliflix-tv.apk from GitHub Releases
    LaunchedEffect(fetchTick) {
        downloadError = null
        downloadProgress = 0
        runCatching {
            val info = TvCompanionInstaller.fetchLatestManifest()
            manifest = info
            val file = TvCompanionInstaller.downloadAndVerify(context, info) { pct ->
                downloadProgress = pct
            }
            apkFile = file
        }.onFailure { err ->
            downloadError = err.message?.take(32) ?: "Unavailable"
        }
    }

    // Scan LAN for all TVs (Aliflix installed, ADB wireless debug, Android TV / Cast)
    LaunchedEffect(scanTick) {
        scanning = true
        lanTvs = runCatching { TvLanDiscovery.scan(context, durationMs = 2_400L) }.getOrDefault(emptyList())
        scanning = false
    }

    // Spin up lightweight phone-hosted LAN HTTP server + QR as soon as verified APK is ready
    DisposableEffect(apkFile) {
        val file = apkFile ?: return@DisposableEffect onDispose {}
        val ip = TvCompanionInstaller.localWifiIpv4() ?: return@DisposableEffect onDispose {}
        val server = runCatching {
            TvApkLanServer(
                apkFile = file,
                bindIp = ip,
                onTransferProgress = { pct ->
                    scope.launch(Dispatchers.Main) { httpProgress = pct }
                },
                onTransferComplete = {
                    scope.launch(Dispatchers.Main) { httpSent = true; httpProgress = 100 }
                },
            )
        }.getOrNull() ?: return@DisposableEffect onDispose {}
        lanUrl = server.landingUrl
        scope.launch(Dispatchers.Default) {
            val bmp = runCatching { encodeQr(server.landingUrl, 420) }.getOrNull()
            withContext(Dispatchers.Main) { qrBitmap = bmp }
        }
        onDispose {
            server.close()
            lanUrl = null
            qrBitmap = null
        }
    }

    fun pushToHost(id: String, host: String, port: Int) {
        val file = apkFile ?: return
        if (pushBusyId != null) return
        pushBusyId = id
        pushProgress = 0
        pushStatuses = pushStatuses + (id to "Connecting…")
        scope.launch {
            val result = AdbLanInstaller.installApk(
                context = context,
                host = host,
                port = port,
                apkFile = file,
                onStatus = { status ->
                    scope.launch(Dispatchers.Main) { pushStatuses = pushStatuses + (id to status) }
                },
                onProgress = { pct ->
                    scope.launch(Dispatchers.Main) { pushProgress = pct }
                },
            )
            pushBusyId = null
            if (result.isFailure) {
                val msg = result.exceptionOrNull()?.message?.take(18)?.ifBlank { "Debug off" } ?: "Debug off"
                pushStatuses = pushStatuses + (id to msg)
            } else {
                pushStatuses = pushStatuses + (id to "Installed")
                scanTick++
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("install-tv-companion-sheet"),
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
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Rounded.Tv, null, tint = AliflixAccentSecondary, modifier = Modifier.size(24.dp))
                Text(
                    "Install TV companion",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = AliflixContentPrimary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                manifest?.let { info ->
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(AliflixAccentPrimary.copy(alpha = 0.20f))
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    ) {
                        Text(
                            "v${info.versionName}",
                            color = AliflixAccentSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                IconButton(onClick = { scanTick++; if (apkFile == null) fetchTick++ }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.Refresh, "Refresh", tint = AliflixAccentSecondary, modifier = Modifier.size(20.dp))
                }
            }

            // Verified APK download status
            if (downloadError != null) Surface(
                shape = AliflixCorners.Card,
                color = AliflixError.copy(alpha = 0.14f),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.Rounded.ErrorOutline, null, tint = AliflixError, modifier = Modifier.size(20.dp))
                    Text(downloadError!!, color = AliflixContentPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { fetchTick++ }) { Text("Retry", color = AliflixAccentSecondary) }
                }
            } else if (apkFile == null) Surface(
                shape = AliflixCorners.Card,
                color = Color.White.copy(alpha = 0.055f),
            ) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = AliflixAccentSecondary)
                        Text(
                            if (downloadProgress > 0) "Preparing… $downloadProgress%" else "Fetching…",
                            color = AliflixContentSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { (downloadProgress.coerceIn(0, 100) / 100f) },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(999.dp)),
                        color = AliflixAccentSecondary,
                        trackColor = Color.White.copy(alpha = 0.08f),
                    )
                }
            }

            // Section 1: Discovered TVs on local network
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "ON THIS NETWORK",
                    color = AliflixContentTertiary,
                    fontSize = 10.sp,
                    letterSpacing = 1.2.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (scanning) {
                    CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 1.8.dp, color = AliflixAccentSecondary)
                }
            }

            if (lanTvs.isEmpty() && !scanning) {
                Surface(shape = AliflixCorners.Card, color = Color.White.copy(alpha = 0.055f)) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(Icons.Rounded.WifiFind, null, tint = AliflixContentTertiary, modifier = Modifier.size(20.dp))
                        Text("No TV detected", color = AliflixContentSecondary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { scanTick++ }) { Text("Scan", color = AliflixAccentSecondary) }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    lanTvs.forEach { target ->
                        val status = pushStatuses[target.id]
                        val isBusy = pushBusyId == target.id
                        Surface(shape = AliflixCorners.Card, color = Color.White.copy(alpha = 0.055f)) {
                            Column(Modifier.fillMaxWidth()) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        Modifier.size(38.dp).clip(CircleShape).background(
                                            when (target.kind) {
                                                LanTvKind.ALIFLIX_INSTALLED -> AliflixSuccess.copy(alpha = 0.16f)
                                                LanTvKind.ADB_READY -> AliflixAccentPrimary.copy(alpha = 0.22f)
                                                LanTvKind.ANDROID_TV -> Color.White.copy(alpha = 0.08f)
                                            },
                                        ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            Icons.Rounded.Tv,
                                            null,
                                            tint = when (target.kind) {
                                                LanTvKind.ALIFLIX_INSTALLED -> AliflixSuccess
                                                LanTvKind.ADB_READY -> AliflixAccentSecondary
                                                LanTvKind.ANDROID_TV -> AliflixContentSecondary
                                            },
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            target.name,
                                            color = AliflixContentPrimary,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(target.address, color = AliflixContentSecondary, fontSize = 12.sp)
                                            if (status != null) {
                                                Text("· $status", color = if (status == "Installed") AliflixSuccess else AliflixAccentSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                            } else if (target.kind == LanTvKind.ALIFLIX_INSTALLED) {
                                                Text("· Installed", color = AliflixSuccess, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                            }
                                        }
                                    }
                                    when {
                                        isBusy -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = AliflixAccentSecondary)
                                        target.kind == LanTvKind.ALIFLIX_INSTALLED && onLinkExistingTv != null -> {
                                            FilledTonalButton(
                                                onClick = { onDismiss(); onLinkExistingTv() },
                                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                                modifier = Modifier.height(36.dp),
                                            ) { Text("Link", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                        }
                                        target.adbPort != null && apkFile != null -> {
                                            Button(
                                                onClick = { pushToHost(target.id, target.address, target.adbPort) },
                                                colors = ButtonDefaults.buttonColors(containerColor = AliflixAccentPrimary),
                                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                                modifier = Modifier.height(36.dp),
                                            ) { Text("Install", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                        }
                                        apkFile != null -> {
                                            TextButton(
                                                onClick = { pushToHost(target.id, target.address, 5555) },
                                                contentPadding = PaddingValues(horizontal = 10.dp),
                                            ) { Text("Push", color = AliflixAccentSecondary, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                                        }
                                    }
                                }
                                if (isBusy && pushProgress > 0) {
                                    LinearProgressIndicator(
                                        progress = { pushProgress.coerceIn(0, 100) / 100f },
                                        modifier = Modifier.fillMaxWidth().height(3.dp),
                                        color = AliflixAccentSecondary,
                                        trackColor = Color.Transparent,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Expandable Direct IP Push
            Surface(shape = AliflixCorners.Card, color = Color.White.copy(alpha = 0.055f)) {
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { manualOpen = !manualOpen }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(Icons.Rounded.Terminal, null, tint = AliflixContentSecondary, modifier = Modifier.size(20.dp))
                        Text("IP push", color = AliflixContentPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        pushStatuses["manual"]?.let {
                            Text(it, color = if (it == "Installed") AliflixSuccess else AliflixAccentSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        }
                        Icon(if (manualOpen) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = AliflixContentTertiary)
                    }
                    AnimatedVisibility(manualOpen) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = manualHost,
                                onValueChange = { manualHost = it.trim() },
                                label = { Text("IP") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                colors = AliflixSurfaceDefaults.textFieldColors(),
                                modifier = Modifier.weight(1.5f),
                            )
                            OutlinedTextField(
                                value = manualPort,
                                onValueChange = { manualPort = it.filter(Char::isDigit).take(5) },
                                label = { Text("Port") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                colors = AliflixSurfaceDefaults.textFieldColors(),
                                modifier = Modifier.weight(0.7f),
                            )
                            Button(
                                enabled = apkFile != null && manualHost.isNotBlank() && pushBusyId == null,
                                onClick = {
                                    val port = manualPort.toIntOrNull()?.takeIf { it in 1..65535 } ?: 5555
                                    pushToHost("manual", manualHost, port)
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = AliflixAccentPrimary),
                                modifier = Modifier.height(50.dp),
                            ) { Text("Push", fontWeight = FontWeight.Bold) }
                        }
                    }
                }
            }

            // Section 2: Direct Wi-Fi LAN Link + QR (works on every Android TV with zero Developer Mode)
            val currentUrl = lanUrl
            if (currentUrl != null) {
                Text(
                    "WIFI DOWNLOAD",
                    color = AliflixContentTertiary,
                    fontSize = 10.sp,
                    letterSpacing = 1.2.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Surface(shape = AliflixCorners.Panel, color = Color.White.copy(alpha = 0.055f)) {
                    Column(
                        Modifier.fillMaxWidth().padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        qrBitmap?.let { bmp ->
                            Box(
                                Modifier
                                    .size(176.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Color.White)
                                    .padding(10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "Aliflix TV download QR",
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.Black.copy(alpha = 0.28f))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                currentUrl,
                                color = AliflixAccentSecondary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = {
                                    context.getSystemService(ClipboardManager::class.java)
                                        ?.setPrimaryClip(ClipData.newPlainText("Aliflix TV URL", currentUrl))
                                    Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(Icons.Rounded.ContentCopy, "Copy", tint = AliflixContentPrimary, modifier = Modifier.size(18.dp))
                            }
                        }
                        val transferLabel = when {
                            httpSent -> "Sent"
                            httpProgress in 1..99 -> "Sending… $httpProgress%"
                            else -> "Ready"
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(
                                Modifier.size(7.dp).clip(CircleShape)
                                    .background(if (httpSent || httpProgress > 0) AliflixSuccess else AliflixAccentSecondary),
                            )
                            Text(transferLabel, color = AliflixContentSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // Share APK action button
            val stagedApk = apkFile
            if (stagedApk != null) {
                FilledTonalButton(
                    onClick = {
                        runCatching {
                            context.startActivity(ApkShareHelper.buildShareChooserIntent(context, stagedApk))
                        }.onFailure {
                            Toast.makeText(context, "Unavailable", Toast.LENGTH_SHORT).show()
                        }
                    },
                    shape = AliflixCorners.Card,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = Color.White.copy(alpha = 0.08f),
                        contentColor = AliflixContentPrimary,
                    ),
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                ) {
                    Icon(Icons.Rounded.Share, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Share TV APK", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

private fun encodeQr(payload: String, sizePx: Int): Bitmap {
    val hints = mapOf(
        EncodeHintType.MARGIN to 1,
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
    )
    val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 0, 0, hints)
    val w = matrix.width
    val h = matrix.height
    val scale = (sizePx / maxOf(w, h)).coerceAtLeast(1)
    val outW = w * scale
    val outH = h * scale
    val pixels = IntArray(outW * outH)
    for (y in 0 until h) {
        for (x in 0 until w) {
            val color = if (matrix.get(x, y)) AndroidColor.BLACK else AndroidColor.WHITE
            for (dy in 0 until scale) {
                val rowOff = (y * scale + dy) * outW + x * scale
                for (dx in 0 until scale) pixels[rowOff + dx] = color
            }
        }
    }
    return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
}
