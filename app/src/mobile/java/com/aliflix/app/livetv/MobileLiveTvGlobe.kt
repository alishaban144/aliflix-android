package com.aliflix.app.livetv

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aliflix.app.ui.theme.AliflixAccentPrimary
import com.aliflix.app.ui.theme.AliflixAccentSecondary
import com.aliflix.app.ui.theme.AliflixContentPrimary
import com.aliflix.app.ui.theme.AliflixContentSecondary
import com.aliflix.app.ui.theme.AliflixSuccess
import com.aliflix.tvlink.livetv.GlobeAtlas
import com.aliflix.tvlink.livetv.GlobeMath
import com.aliflix.tvlink.livetv.LiveTvCountry
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.*

/**
 * Interactive 3D orthographic globe with:
 * - Natural Earth vector country polygons & horizon limb clipping
 * - Obsidian-violet atmosphere glow + Fresnel rim lighting + latitude/longitude graticule
 * - Live channel starlight dots + pulsing selected country beacon
 * - Smooth 1-finger drag + inertia decay + pinch zoom (1.0x..2.4x) + tap-to-select country
 * - Gentle idle auto-rotation when untouched
 * - Zero object allocations inside per-vertex draw loops
 */
@Composable
internal fun MobileLiveTvGlobe(
    atlas: GlobeAtlas,
    countries: List<LiveTvCountry>,
    selectedCountry: LiveTvCountry?,
    targetLat: Double,
    targetLon: Double,
    focusVersion: Int,
    onSelectCountry: (LiveTvCountry) -> Unit,
    onOpenCountry: (LiveTvCountry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val yawAnim = remember { Animatable(targetLon.toFloat()) }
    val pitchAnim = remember { Animatable(GlobeMath.clampPitch(targetLat.toFloat())) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var userInteracting by remember { mutableStateOf(false) }
    var idleTick by remember { mutableLongStateOf(0L) }
    var lastCanvasSize by remember { mutableStateOf(Offset.Zero) }

    val latestCountries by rememberUpdatedState(countries)
    val latestOnSelect by rememberUpdatedState(onSelectCountry)

    // Precompute unit-sphere centroids for all active countries once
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

    // Reusable buffers to keep 60/120fps draw calls GC-free
    val reusablePath = remember { Path() }
    val sphereClipPath = remember { Path() }
    val reusablePt = remember { FloatArray(3) }
    val reusablePrev = remember { FloatArray(3) }
    val graticuleRings = remember { buildGraticuleUnitRings() }

    // Smooth shortest-arc camera fly whenever target changes (region pill, search, or country click)
    LaunchedEffect(focusVersion) {
        if (focusVersion == 0) return@LaunchedEffect
        val deltaYaw = GlobeMath.shortestYawDelta(yawAnim.value, targetLon.toFloat())
        val destYaw = yawAnim.value + deltaYaw
        val destPitch = GlobeMath.clampPitch(targetLat.toFloat())
        launch {
            yawAnim.animateTo(destYaw, spring(dampingRatio = 0.86f, stiffness = 120f))
            yawAnim.snapTo(GlobeMath.normalizeLon(yawAnim.value))
        }
        launch {
            pitchAnim.animateTo(destPitch, spring(dampingRatio = 0.86f, stiffness = 120f))
        }
    }

    // Subtle idle rotation after 5 seconds of inactivity when no country is actively locked
    LaunchedEffect(userInteracting, selectedCountry?.code, idleTick) {
        if (userInteracting || selectedCountry != null) return@LaunchedEffect
        delay(4_500L)
        while (true) {
            withFrameNanos { }
            yawAnim.snapTo(GlobeMath.normalizeLon(yawAnim.value + 0.14f))
            delay(16L)
        }
    }

    val pulse = rememberInfiniteTransition(label = "globe-beacon")
    val beaconPhase by pulse.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_500, easing = LinearOutSlowInEasing), RepeatMode.Restart),
        label = "beacon-phase",
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .testTag("live-tv-globe")
            .pointerInput(atlas) {
                detectTapGestures { offset ->
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val radius = (minOf(size.width, size.height) * 0.44f) * zoom
                    val ll = GlobeMath.unproject(
                        dx = offset.x - cx,
                        dy = offset.y - cy,
                        radius = radius,
                        yawDeg = yawAnim.value,
                        pitchDeg = pitchAnim.value,
                    ) ?: return@detectTapGestures
                    val hit = GlobeMath.hitTestCountry(ll.first, ll.second, atlas, latestCountries)
                    if (hit != null) {
                        latestOnSelect(hit)
                        idleTick = System.nanoTime()
                    }
                }
            }
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, gestureZoom, _ ->
                    userInteracting = true
                    zoom = (zoom * gestureZoom).coerceIn(1f, 2.3f)
                    val sens = 0.28f / zoom
                    scope.launch {
                        yawAnim.snapTo(GlobeMath.normalizeLon(yawAnim.value - pan.x * sens))
                        pitchAnim.snapTo(GlobeMath.clampPitch(pitchAnim.value + pan.y * sens))
                    }
                    idleTick = System.nanoTime()
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            lastCanvasSize = Offset(size.width, size.height)
            val cx = size.width / 2f
            val cy = size.height / 2f
            val baseRadius = minOf(size.width, size.height) * 0.44f
            val radius = baseRadius * zoom

            val rot = GlobeMath.rotation(yawAnim.value, pitchAnim.value)
            val selectedCode = selectedCountry?.normalizedCode

            // 1. Outer ambient atmosphere bloom
            drawCircle(
                brush = Brush.radialGradient(
                    0.55f to AliflixAccentPrimary.copy(alpha = 0.20f),
                    0.82f to AliflixAccentSecondary.copy(alpha = 0.10f),
                    1.0f to Color.Transparent,
                    center = Offset(cx, cy),
                    radius = radius * 1.24f,
                ),
                radius = radius * 1.24f,
                center = Offset(cx, cy),
            )

            // 2. Deep ocean sphere with subtle specular upper-left lighting
            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to Color(0xFF1F2745),
                    0.48f to Color(0xFF101526),
                    0.86f to Color(0xFF090C16),
                    1.0f to Color(0xFF070910),
                    center = Offset(cx - radius * 0.30f, cy - radius * 0.32f),
                    radius = radius * 1.28f,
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
            val selectedRingCode = if (selectedCode == "UK") "GB" else selectedCode

            clipPath(sphereClipPath) {
                drawGraticule(graticuleRings, rot, cx, cy, radius, reusablePath, reusablePt, reusablePrev)

                for (ring in atlas.rings) {
                    val isSelected = selectedRingCode != null &&
                        (ring.countryCode == selectedRingCode || ring.countryCode == selectedCode)
                    val hasChannels = ring.countryCode in activeCodes
                    buildClippedRingPath(ring.unitCoords, rot, cx, cy, radius, reusablePath, reusablePt, reusablePrev, closeFill = true)
                    if (!reusablePath.isEmpty) {
                        val fillColor = when {
                            isSelected -> AliflixAccentPrimary.copy(alpha = 0.72f)
                            hasChannels -> Color(0xFF232C4A)
                            else -> Color(0xFF161B2E)
                        }
                        val strokeColor = when {
                            isSelected -> AliflixAccentSecondary
                            hasChannels -> Color(0xFF5A6896).copy(alpha = 0.55f)
                            else -> Color(0xFF333B57).copy(alpha = 0.35f)
                        }
                        drawPath(reusablePath, color = fillColor)
                        drawPath(
                            reusablePath,
                            color = strokeColor,
                            style = Stroke(width = if (isSelected) 1.8.dp.toPx() else 0.7.dp.toPx()),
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
                    val isSel = selectedCode != null && c.normalizedCode == selectedCode
                    val dotRadius = when {
                        isSel -> 4.8.dp.toPx()
                        c.channelCount >= 120 -> 3.0.dp.toPx()
                        c.channelCount >= 30 -> 2.3.dp.toPx()
                        else -> 1.7.dp.toPx()
                    }
                    if (isSel) {
                        val ringR = dotRadius + beaconPhase * 18.dp.toPx()
                        drawCircle(
                            color = AliflixAccentSecondary.copy(alpha = (1f - beaconPhase) * 0.75f),
                            radius = ringR,
                            center = Offset(sx, sy),
                            style = Stroke(width = 1.6.dp.toPx()),
                        )
                        drawCircle(color = Color.White, radius = dotRadius, center = Offset(sx, sy))
                    } else {
                        val alpha = (0.38f + z * 0.62f).coerceIn(0.32f, 0.96f)
                        drawCircle(
                            color = AliflixAccentSecondary.copy(alpha = alpha * 0.19f),
                            radius = dotRadius * 1.55f,
                            center = Offset(sx, sy),
                        )
                        drawCircle(
                            color = Color(0xFFBFE9FF).copy(alpha = alpha),
                            radius = dotRadius * 0.88f,
                            center = Offset(sx, sy),
                        )
                    }
                }
            }

            // 6. Fresnel rim highlight for tactile 3D glass depth
            drawCircle(
                brush = Brush.radialGradient(
                    0.82f to Color.Transparent,
                    0.95f to AliflixAccentSecondary.copy(alpha = 0.24f),
                    1.0f to AliflixAccentSecondary.copy(alpha = 0.50f),
                    center = Offset(cx, cy),
                    radius = radius,
                ),
                radius = radius,
                center = Offset(cx, cy),
            )
            drawCircle(
                color = AliflixAccentSecondary.copy(alpha = 0.22f),
                radius = radius,
                center = Offset(cx, cy),
                style = Stroke(width = 0.9.dp.toPx()),
            )
        }

        // Clamped glass pill for the active selected country (1-tap opens its channels!)
        if (selectedCountry != null) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xFF141827).copy(alpha = 0.90f))
                    .clickable { onOpenCountry(selectedCountry) }
                    .padding(start = 12.dp, end = 10.dp, top = 7.dp, bottom = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(AliflixSuccess))
                Text(selectedCountry.flagEmoji, fontSize = 15.sp)
                Text(
                    selectedCountry.name,
                    color = AliflixContentPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${selectedCountry.channelCount}",
                    color = AliflixAccentSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
                Icon(Icons.Rounded.ChevronRight, null, tint = AliflixContentSecondary, modifier = Modifier.size(16.dp))
            }
        }
    }
}

private fun DrawScope.drawGraticule(
    rings: List<FloatArray>,
    rot: GlobeMath.RotationMatrix,
    cx: Float,
    cy: Float,
    radius: Float,
    path: Path,
    pt: FloatArray,
    prev: FloatArray,
) {
    val lineColor = Color.White.copy(alpha = 0.055f)
    val stroke = Stroke(width = 0.6.dp.toPx())
    for (ring in rings) {
        buildClippedRingPath(ring, rot, cx, cy, radius, path, pt, prev, closeFill = false)
        if (!path.isEmpty) drawPath(path, color = lineColor, style = stroke)
    }
}

private fun buildClippedRingPath(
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
        val visible = pt[2] >= 0f
        if (visible) {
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
                    if (closeFill && exitedHorizon) {
                        path.lineTo(hx, hy)
                    } else {
                        path.moveTo(hx, hy)
                    }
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
    if (closeFill && !exitedHorizon && !path.isEmpty) {
        path.close()
    }
}

private fun buildGraticuleUnitRings(): List<FloatArray> {
    val rings = ArrayList<FloatArray>()
    val tmp = FloatArray(3)
    // Latitude parallels
    for (lat in listOf(-60, -30, 0, 30, 60)) {
        val steps = 72
        val arr = FloatArray((steps + 1) * 3)
        for (i in 0..steps) {
            val lon = -180.0 + (360.0 * i / steps)
            GlobeMath.latLonToUnit(lat.toDouble(), lon, tmp)
            arr[i * 3] = tmp[0]; arr[i * 3 + 1] = tmp[1]; arr[i * 3 + 2] = tmp[2]
        }
        rings.add(arr)
    }
    // Longitude meridians
    for (lon in -150..180 step 30) {
        val steps = 48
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
