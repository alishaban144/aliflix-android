package com.aliflix.tv.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.aliflix.tv.R
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Lightweight static-gradient TV pairing screen (zero infinite GPU animations, zero shadowElevation).
 * Preserves exact accessibility/View hooks for TvHandoffTest:
 * - ImageView contentDescription = "Aliflix TV pairing QR code"
 * - PIN View contentDescription = "Pairing code <6digits>"
 */
@Composable
fun TvPairingScreen(
    qrPayload: String?,
    pin: String,
    statusLabel: String?,
    onBrowseGuest: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
) {
    val qrBitmap by key(qrPayload) { produceState<Bitmap?>(null) {
        value = null
        if (qrPayload != null) value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            renderQrBitmap(qrPayload, 480)
        }
    } }
    val continueFocus = remember { FocusRequester() }

    LaunchedEffect(onBrowseGuest != null) {
        if (onBrowseGuest != null) {
            kotlinx.coroutines.delay(60)
            runCatching { continueFocus.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TvPalette.Background),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(TvPalette.AccentPrimary.copy(alpha = 0.24f), TvPalette.Background),
                        radius = 900f,
                    ),
                ),
        )
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 88.dp, vertical = 56.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f).padding(end = 56.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.aliflix_logo),
                        contentDescription = null,
                        tint = TvPalette.AccentFocus,
                        modifier = Modifier.size(36.dp),
                    )
                    Text(
                        text = "ALIFLIX TV",
                        color = TvPalette.ContentPrimary,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 2.5.sp,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.Rounded.Smartphone, null, tint = TvPalette.AccentFocus, modifier = Modifier.size(22.dp))
                    Text(
                        text = "Link TV",
                        color = TvPalette.ContentPrimary,
                        fontSize = 42.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                AndroidView(
                    factory = { ctx ->
                        android.widget.TextView(ctx).apply {
                            textSize = 42f
                            setTextColor(Color.WHITE)
                            letterSpacing = 0.28f
                            gravity = android.view.Gravity.CENTER
                            typeface = android.graphics.Typeface.MONOSPACE
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                            isFocusable = false
                        }
                    },
                    update = { tv ->
                        val spaced = if (qrBitmap == null) "··· ···" else if (pin.length == 6) "${pin.take(3)} ${pin.drop(3)}" else pin
                        tv.text = spaced
                        tv.contentDescription = if (qrBitmap != null) "Pairing code $pin" else null
                    },
                    modifier = Modifier
                        .widthIn(min = 270.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(TvPalette.SurfaceElevated)
                        .padding(horizontal = 28.dp, vertical = 18.dp)
                        .semantics { contentDescription = "Pairing code $pin" },
                )
                if (!statusLabel.isNullOrBlank()) {
                    Text(
                        text = statusLabel,
                        color = TvPalette.AccentFocus,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(top = 6.dp).focusGroup(),
                ) {
                    if (onBrowseGuest != null) {
                        TvActionButton(
                            label = "Continue",
                            primary = true,
                            onClick = onBrowseGuest,
                            modifier = Modifier.focusRequester(continueFocus),
                        )
                    }
                    if (onOpenSettings != null) {
                        TvActionButton(
                            label = "Settings",
                            icon = Icons.Rounded.Settings,
                            onClick = onOpenSettings,
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .size(336.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(androidx.compose.ui.graphics.Color.White)
                    .padding(18.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (qrBitmap == null) androidx.compose.material3.CircularProgressIndicator() else AndroidView(
                    factory = { ctx ->
                        ImageView(ctx).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            contentDescription = "Aliflix TV pairing QR code"
                            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
                        }
                    },
                    update = { image ->
                        image.setImageBitmap(qrBitmap)
                        image.contentDescription = "Aliflix TV pairing QR code"
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { contentDescription = "Aliflix TV pairing QR code" },
                )
            }
        }
    }
}

private fun renderQrBitmap(payload: String, sizePx: Int): Bitmap {
    val hints = mapOf(
        EncodeHintType.MARGIN to 2,
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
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
            val color = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            for (dy in 0 until scale) {
                val rowOff = (y * scale + dy) * outW + x * scale
                for (dx in 0 until scale) {
                    pixels[rowOff + dx] = color
                }
            }
        }
    }
    return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
}
