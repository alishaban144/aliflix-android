package com.aliflix.tv.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.widget.ImageView
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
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
 * Netflix-modern minimal TV pairing screen.
 * Preserves exact accessibility/View hooks for TvHandoffTest:
 * - ImageView contentDescription = "Aliflix TV pairing QR code" (native-resolution ALIFLIX2: bitmap)
 * - PIN View contentDescription = "Pairing code <6digits>"
 * Zero descriptive prose paragraphs.
 */
@Composable
fun TvPairingScreen(
    qrPayload: String,
    pin: String,
    statusLabel: String?,
    onBrowseGuest: (() -> Unit)? = null,
) {
    val qrBitmap = remember(qrPayload) { renderQrBitmap(qrPayload, 520) }
    val glow = rememberInfiniteTransition(label = "pair-glow")
    val pulse by glow.animateFloat(
        initialValue = 0.20f,
        targetValue = 0.36f,
        animationSpec = infiniteRepeatable(tween(2400, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "pair-alpha",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TvPalette.Background),
    ) {
        // Subtle ambient obsidian-violet radial wash.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(TvPalette.AccentPrimary.copy(alpha = pulse), TvPalette.Background),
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
                        modifier = Modifier.size(38.dp),
                    )
                    Text(
                        text = "ALIFLIX TV",
                        color = TvPalette.ContentPrimary,
                        fontSize = 30.sp,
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
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                // PIN digit tiles with exact Android View contentDescription for TvHandoffTest.
                AndroidView(
                    factory = { ctx ->
                        android.widget.TextView(ctx).apply {
                            textSize = 42f
                            setTextColor(Color.WHITE)
                            letterSpacing = 0.28f
                            typeface = android.graphics.Typeface.MONOSPACE
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                            isFocusable = false
                        }
                    },
                    update = { tv ->
                        val spaced = if (pin.length == 6) "${pin.take(3)} ${pin.drop(3)}" else pin
                        tv.text = spaced
                        tv.contentDescription = "Pairing code $pin"
                    },
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(TvPalette.SurfaceElevated.copy(alpha = 0.92f))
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
                if (onBrowseGuest != null) {
                    Spacer(Modifier.height(8.dp))
                    TvPillButton(label = "Continue", onClick = onBrowseGuest)
                }
            }

            // Native-resolution QR card with crisp quiet zone.
            Box(
                modifier = Modifier
                    .size(340.dp)
                    .graphicsLayer { shadowElevation = 24f; shape = RoundedCornerShape(28.dp); clip = true }
                    .background(androidx.compose.ui.graphics.Color.White, RoundedCornerShape(28.dp))
                    .padding(18.dp),
                contentAlignment = Alignment.Center,
            ) {
                AndroidView(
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
