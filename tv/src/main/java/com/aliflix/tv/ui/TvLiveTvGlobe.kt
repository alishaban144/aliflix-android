package com.aliflix.tv.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.tvlink.livetv.GlobeAtlas
import com.aliflix.tvlink.livetv.GlobeMath
import com.aliflix.tvlink.livetv.LiveTvCountry
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/**
 * 10-foot Android TV interactive 3D orthographic globe.
 * - Full D-pad spatial navigation (Left/Right/Up/Down snap to nearest geographic country neighbor)
 * - DPAD_CENTER opens the focused country's live channels
 * - Zero shadowElevation & GC-free per-frame path reuse for smooth rendering on low-RAM TV GPUs
 * - Respects rememberReducedTvMotion()
 */
@Composable
internal fun TvLiveTvGlobe(
    atlas: GlobeAtlas,
    countries: List<LiveTvCountry>,
    focusedCountry: LiveTvCountry?,
    targetLat: Double,
    targetLon: Double,
    focusVersion: Int,
    onStepCountry: (LiveTvCountry) -> Unit,
    onOpenCountry: (LiveTvCountry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduced = rememberReducedTvMotion()
    val interaction = remember { MutableInteractionSource() }
    val globeFocused by interaction.collectIsFocusedAsState()

    val yawAnim = remember { Animatable(targetLon.toFloat()) }
    val pitchAnim = remember { Animatable(GlobeMath.clampPitch(targetLat.toFloat())) }

    val countryPoints = remember(countries) {
        FloatArray(countries.size * 3).also { arr ->
            val tmp = FloatArray(3)
            countries.forEachIndexed { idx, c ->
                GlobeMath.latLonToUnit(c.lat, c.lon, tmp)
                arr[idx * 3] = tmp[0]
                arr[idx * 3 + 1] = tmp[1]
                arr[idx * 3 + 2] = tmp[2]
            }
        }
    }

    val reusablePath = remember { Path() }
    val sphereClipPath = remember { Path() }
    val reusablePt = remember { FloatArray(3) }
    val reusablePrev = remember { FloatArray(3) }
    val graticuleRings = remember { buildTvGraticuleRings() }

    LaunchedEffect(focusVersion) {
        if (focusVersion == 0) return@LaunchedEffect
        val deltaYaw = GlobeMath.shortestYawDelta(yawAnim.value, targetLon.toFloat())
        val destYaw = yawAnim.value + deltaYaw
        val destPitch = GlobeMath.clampPitch(targetLat.toFloat())
        val spec = if (reduced) tween<Float>(180) else spring<Float>(dampingRatio = 0.85f, stiffness = 140f)
        launch {
            yawAnim.animateTo(destYaw, spec)
            yawAnim.snapTo(GlobeMath.normalizeLon(yawAnim.value))
        }
        launch {
            pitchAnim.animateTo(destPitch, spec)
        }
    }

    // Gentle idle spin on non-constrained TVs when no country is locked and globe isn't focused
    LaunchedEffect(reduced, globeFocused, focusedCountry?.code) {
        if (reduced || globeFocused || focusedCountry != null) return@LaunchedEffect
        delay(3_500L)
        while (true) {
            withFrameNanos { }
            yawAnim.snapTo(GlobeMath.normalizeLon(yawAnim.value + 0.12f))
            delay(20L)
        }
    }

    val beaconPhase = if (reduced) {
        0.35f
    } else {
        val inf = rememberInfiniteTransition(label = "tv-globe-beacon")
        val p by inf.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1_500, easing = LinearOutSlowInEasing), RepeatMode.Restart),
            label = "tv-beacon-phase",
        )
        p
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(24.dp))
            .border(
                width = if (globeFocused) 2.5.dp else 0.dp,
                color = if (globeFocused) TvPalette.AccentFocus else Color.Transparent,
                shape = RoundedCornerShape(24.dp),
            )
            .background(
                Brush.radialGradient(
                    listOf(TvPalette.AccentPrimary.copy(alpha = if (globeFocused) 0.14f else 0.06f), Color.Transparent),
                ),
            )
            .semantics { contentDescription = focusedCountry?.let { "Globe ${it.name}" } ?: "Globe" }
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown || countries.isEmpty()) return@onPreviewKeyEvent false
                val anchor = focusedCountry ?: countries.first()
                when (ev.key) {
                    Key.DirectionLeft -> {
                        val next = GlobeMath.findCardinalNeighbor(anchor, countries, -1f, 0f) ?: return@onPreviewKeyEvent false
                        onStepCountry(next)
                        true
                    }
                    Key.DirectionRight -> {
                        val next = GlobeMath.findCardinalNeighbor(anchor, countries, 1f, 0f) ?: return@onPreviewKeyEvent false
                        onStepCountry(next)
                        true
                    }
                    Key.DirectionUp -> {
                        val next = GlobeMath.findCardinalNeighbor(anchor, countries, 0f, -1f)
                        if (next != null && next.lat > anchor.lat + 2.0) {
                            onStepCountry(next)
                            true
                        } else {
                            false // Escape upward cleanly to top controls / nav bar!
                        }
                    }
                    Key.DirectionDown -> {
                        val next = GlobeMath.findCardinalNeighbor(anchor, countries, 0f, 1f)
                        if (next != null && next.lat < anchor.lat - 2.0) {
                            onStepCountry(next)
                            true
                        } else {
                            false // Escape downward cleanly to Region strip!
                        }
                    }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        focusedCountry?.let(onOpenCountry)
                        true
                    }
                    else -> false
                }
            }
            .focusable(interactionSource = interaction),
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(12.dp)) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val radius = minOf(size.width, size.height) * 0.45f
            val rot = GlobeMath.rotation(yawAnim.value, pitchAnim.value)
            val selCode = focusedCountry?.normalizedCode

            // 1. Atmosphere bloom
            drawCircle(
                brush = Brush.radialGradient(
                    0.56f to TvPalette.AccentPrimary.copy(alpha = 0.22f),
                    0.84f to TvPalette.AccentFocus.copy(alpha = 0.11f),
                    1.0f to Color.Transparent,
                    center = Offset(cx, cy),
                    radius = radius * 1.24f,
                ),
                radius = radius * 1.24f,
                center = Offset(cx, cy),
            )

            // 2. Deep ocean sphere
            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to Color(0xFF222A4C),
                    0.50f to Color(0xFF10162A),
                    0.86f to Color(0xFF090C18),
                    1.0f to Color(0xFF070810),
                    center = Offset(cx - radius * 0.28f, cy - radius * 0.30f),
                    radius = radius * 1.25f,
                ),
                radius = radius,
                center = Offset(cx, cy),
            )

            // 3-5. Clip all interior vectors cleanly to the sphere disc
            sphereClipPath.reset()
            sphereClipPath.addOval(Rect(cx - radius, cy - radius, cx + radius, cy + radius))
            val activeCodes = HashSet<String>(countries.size * 2)
            for (c in countries) {
                activeCodes.add(c.normalizedCode)
                if (c.normalizedCode == "UK") activeCodes.add("GB")
            }
            val selRingCode = if (selCode == "UK") "GB" else selCode

            clipPath(sphereClipPath) {
                drawTvGraticule(graticuleRings, rot, cx, cy, radius, reusablePath, reusablePt, reusablePrev)

                for (ring in atlas.rings) {
                    val isSel = selRingCode != null && (ring.countryCode == selRingCode || ring.countryCode == selCode)
                    val hasCh = ring.countryCode in activeCodes
                    buildTvClippedPath(ring.unitCoords, rot, cx, cy, radius, reusablePath, reusablePt, reusablePrev, closeFill = true)
                    if (!reusablePath.isEmpty) {
                        drawPath(
                            reusablePath,
                            color = when {
                                isSel -> TvPalette.AccentPrimary.copy(alpha = 0.80f)
                                hasCh -> Color(0xFF252F50)
                                else -> Color(0xFF171C30)
                            },
                        )
                        drawPath(
                            reusablePath,
                            color = when {
                                isSel -> TvPalette.AccentFocus
                                hasCh -> Color(0xFF6272A4).copy(alpha = 0.60f)
                                else -> Color(0xFF333D5E).copy(alpha = 0.36f)
                            },
                            style = Stroke(width = if (isSel) 2.2.dp.toPx() else 0.75.dp.toPx()),
                        )
                    }
                }

                for (i in countries.indices) {
                    val c = countries[i]
                    GlobeMath.rotateUnit(
                        countryPoints[i * 3],
                        countryPoints[i * 3 + 1],
                        countryPoints[i * 3 + 2],
                        rot,
                        reusablePt,
                    )
                    val z = reusablePt[2]
                    if (z <= 0.05f) continue
                    val sx = cx + reusablePt[0] * radius
                    val sy = cy - reusablePt[1] * radius
                    val isSel = selCode != null && c.normalizedCode == selCode
                    val dotR = when {
                        isSel -> 5.5.dp.toPx()
                        c.channelCount >= 120 -> 3.4.dp.toPx()
                        c.channelCount >= 30 -> 2.6.dp.toPx()
                        else -> 2.0.dp.toPx()
                    }
                    if (isSel) {
                        drawCircle(
                            color = TvPalette.AccentFocus.copy(alpha = (1f - beaconPhase) * 0.80f),
                            radius = dotR + beaconPhase * 22.dp.toPx(),
                            center = Offset(sx, sy),
                            style = Stroke(width = 2.dp.toPx()),
                        )
                        drawCircle(color = Color.White, radius = dotR, center = Offset(sx, sy))
                    } else {
                        val alpha = (0.38f + z * 0.62f).coerceIn(0.32f, 0.96f)
                        drawCircle(
                            color = TvPalette.AccentFocus.copy(alpha = alpha * 0.18f),
                            radius = dotR * 1.50f,
                            center = Offset(sx, sy),
                        )
                        drawCircle(
                            color = Color(0xFFC2EBFF).copy(alpha = alpha),
                            radius = dotR * 0.85f,
                            center = Offset(sx, sy),
                        )
                    }
                }
            }

            // 6. Fresnel rim highlight
            drawCircle(
                brush = Brush.radialGradient(
                    0.82f to Color.Transparent,
                    0.95f to TvPalette.AccentFocus.copy(alpha = 0.22f),
                    1.0f to TvPalette.AccentFocus.copy(alpha = if (globeFocused) 0.62f else 0.42f),
                    center = Offset(cx, cy),
                    radius = radius,
                ),
                radius = radius,
                center = Offset(cx, cy),
            )
        }

        // Focused country badge at bottom of globe
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 14.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(TvPalette.SurfaceElevated.copy(alpha = 0.92f))
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (focusedCountry != null) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(TvPalette.Success))
                Text(focusedCountry.flagEmoji, fontSize = 18.sp)
                Text(
                    focusedCountry.name,
                    color = TvPalette.ContentPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${focusedCountry.channelCount}",
                    color = TvPalette.AccentFocus,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Black,
                )
            } else {
                Icon(Icons.Rounded.Public, null, tint = TvPalette.AccentFocus, modifier = Modifier.size(18.dp))
                Text("${countries.size}", color = TvPalette.ContentPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

private fun DrawScope.drawTvGraticule(
    rings: List<FloatArray>,
    rot: GlobeMath.RotationMatrix,
    cx: Float,
    cy: Float,
    radius: Float,
    path: Path,
    pt: FloatArray,
    prev: FloatArray,
) {
    val stroke = Stroke(width = 0.65.dp.toPx())
    val color = Color.White.copy(alpha = 0.06f)
    for (ring in rings) {
        buildTvClippedPath(ring, rot, cx, cy, radius, path, pt, prev, closeFill = false)
        if (!path.isEmpty) drawPath(path, color = color, style = stroke)
    }
}

private fun buildTvClippedPath(
    unitCoords: FloatArray,
    rot: GlobeMath.RotationMatrix,
    cx: Float,
    cy: Float,
    radius: Float,
    path: Path,
    pt: FloatArray,
    prev: FloatArray,
    closeFill: Boolean,
) {
    path.reset()
    val count = unitCoords.size / 3
    if (count < 2) return
    var penDown = false
    var prevValid = false
    var exitedHorizon = false
    for (i in 0 until count) {
        GlobeMath.rotateUnit(unitCoords[i * 3], unitCoords[i * 3 + 1], unitCoords[i * 3 + 2], rot, pt)
        if (pt[2] >= 0f) {
            val sx = cx + pt[0] * radius
            val sy = cy - pt[1] * radius
            if (!penDown) {
                if (prevValid) {
                    val t = prev[2] / (prev[2] - pt[2])
                    val lx = prev[0] + (pt[0] - prev[0]) * t
                    val ly = prev[1] + (pt[1] - prev[1]) * t
                    val len = sqrt(lx * lx + ly * ly).coerceAtLeast(1e-5f)
                    val hx = cx + (lx / len) * radius
                    val hy = cy - (ly / len) * radius
                    if (closeFill && exitedHorizon) path.lineTo(hx, hy) else path.moveTo(hx, hy)
                    path.lineTo(sx, sy)
                } else {
                    path.moveTo(sx, sy)
                }
                penDown = true
            } else {
                path.lineTo(sx, sy)
            }
        } else if (penDown && prevValid) {
            val t = prev[2] / (prev[2] - pt[2])
            val lx = prev[0] + (pt[0] - prev[0]) * t
            val ly = prev[1] + (pt[1] - prev[1]) * t
            val len = sqrt(lx * lx + ly * ly).coerceAtLeast(1e-5f)
            path.lineTo(cx + (lx / len) * radius, cy - (ly / len) * radius)
            penDown = false
            exitedHorizon = true
        }
        prev[0] = pt[0]
        prev[1] = pt[1]
        prev[2] = pt[2]
        prevValid = true
    }
    if (closeFill && !exitedHorizon && !path.isEmpty) path.close()
}

private fun buildTvGraticuleRings(): List<FloatArray> {
    val rings = ArrayList<FloatArray>()
    val tmp = FloatArray(3)
    for (lat in listOf(-60, -30, 0, 30, 60)) {
        val steps = 64
        val arr = FloatArray((steps + 1) * 3)
        for (i in 0..steps) {
            val lon = -180.0 + (360.0 * i / steps)
            GlobeMath.latLonToUnit(lat.toDouble(), lon, tmp)
            arr[i * 3] = tmp[0]; arr[i * 3 + 1] = tmp[1]; arr[i * 3 + 2] = tmp[2]
        }
        rings.add(arr)
    }
    for (lon in -150..180 step 30) {
        val steps = 40
        val arr = FloatArray((steps + 1) * 3)
        for (i in 0..steps) {
            val lat = -85.0 + (170.0 * i / steps)
            GlobeMath.latLonToUnit(lat, lon.toDouble(), tmp)
            arr[i * 3] = tmp[0]; arr[i * 3 + 1] = tmp[1]; arr[i * 3 + 2] = tmp[2]
        }
        rings.add(arr)
    }
    return rings
}
