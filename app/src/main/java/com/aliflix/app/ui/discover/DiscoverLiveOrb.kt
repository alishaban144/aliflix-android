package com.aliflix.app.ui.discover

import android.os.SystemClock
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import com.aliflix.app.ui.common.*
import com.aliflix.app.ui.theme.AliflixAccentSecondary
import com.aliflix.app.ui.theme.AliflixContentInverse
import com.aliflix.app.ui.theme.AliflixContentPrimary
import kotlin.math.*

@Stable
internal class DiscoverTouchTracker {
    var point by mutableStateOf<Offset?>(null)
    var lastTouchMillis by mutableLongStateOf(0L)
    var coordinates: LayoutCoordinates? = null
}

/** Observes the initial pointer pass, including drags consumed by children; never consumes input. */
internal fun Modifier.observeDiscoverTouches(tracker: DiscoverTouchTracker): Modifier =
    onGloballyPositioned { tracker.coordinates = it }.pointerInput(tracker) {
        awaitPointerEventScope {
            var primary: PointerId? = null
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (primary == null) primary = event.changes.firstOrNull { it.pressed }?.id
                val change = event.changes.firstOrNull { it.id == primary }
                if (change != null) {
                    val coordinates = tracker.coordinates
                    if (coordinates?.isAttached == true) {
                        tracker.point = coordinates.localToRoot(change.position)
                        tracker.lastTouchMillis = SystemClock.uptimeMillis()
                    }
                    if (!change.pressed) primary = null
                }
            }
        }
    }

internal fun boundedOrbLook(point: Offset, center: Offset, radius: Float): Offset {
    if (radius <= 0f) return Offset.Zero
    val vector = Offset(
        ((point.x - center.x) / radius).coerceIn(-1f, 1f),
        ((center.y - point.y) / radius).coerceIn(-1f, 1f),
    )
    val length = vector.getDistance()
    return if (length > 1f) vector / length else vector
}

internal fun dampOrbLook(current: Offset, target: Offset, deltaSeconds: Float, recentering: Boolean): Offset {
    val rate = if (recentering) 3.5f else 10.46f // reference: 16% per frame at 60Hz.
    val p = 1f - exp(-rate * deltaSeconds.coerceIn(0f, .05f))
    return current + (target - current) * p
}

internal data class OrbExpression(
    val gaze: Offset,
    val openness: Float,
    val asymmetry: Float = 0f,
    val smileCurve: Float = 0f,
    val browSlant: Float = 0f,
    val upperLidDroop: Float = 0f,
    val eyeScale: Float = 1f,
    val eyeSquash: Float = 0f,
    val winkSide: Float = 0f,
    val warmth: Float = 0f,
    val sparkle: Float = 0.65f,
    val headNod: Float = 0f,
    val bodySquashX: Float = 1f,
    val bodySquashY: Float = 1f,
)

/** Live Orb's sculpted spherical eyes and dimensional shading in Aliflix's pearl/lavender palette. */
@Composable
internal fun DiscoverLiveOrb(
    tracker: DiscoverTouchTracker,
    modifier: Modifier = Modifier,
    conversing: Boolean = false,
    voiceCompanion: Boolean = false,
    voiceEnergy: () -> Float = { 0f },
    attention: Offset? = null,
    expression: OrbExpression? = null,
    motionEnabled: Boolean = true,
    eyesClosed: Boolean = false,
    blinkOnConnect: Boolean = false,
    expressionAtFrame: (() -> OrbExpression)? = null,
    phrasePauseAtFrame: (() -> Boolean)? = null,
    isThinking: Boolean = false,
    celebratePulse: Int = 0,
) {
    val motion = rememberMobileMotionEnabled() && motionEnabled
    val resumed = rememberMobileResumed()
    var bounds by remember { mutableStateOf(Rect.Zero) }
    var look by remember { mutableStateOf(Offset(0f, .08f)) }
    var blink by remember { mutableFloatStateOf(0f) }
    val seconds = rememberMobileAnimationClock(motion && resumed)
    var idleLook by remember { mutableStateOf(Offset(0f, .08f)) }
    val speaking by rememberUpdatedState(conversing)
    val speechEnergy by rememberUpdatedState(voiceEnergy)
    val contentAttention by rememberUpdatedState(attention)
    val expressionTarget by rememberUpdatedState(expression)
    val activeExpression by rememberUpdatedState(expressionAtFrame)
    val phrasePauseFn by rememberUpdatedState(phrasePauseAtFrame)
    val thinkingState by rememberUpdatedState(isThinking)

    var openness by remember { mutableFloatStateOf(expression?.openness ?: 1f) }
    var asymmetry by remember { mutableFloatStateOf(expression?.asymmetry ?: 0f) }
    var smileCurve by remember { mutableFloatStateOf(expression?.smileCurve ?: 0f) }
    var browSlant by remember { mutableFloatStateOf(expression?.browSlant ?: 0f) }
    var upperLidDroop by remember { mutableFloatStateOf(expression?.upperLidDroop ?: 0f) }
    var eyeScale by remember { mutableFloatStateOf(expression?.eyeScale ?: 1f) }
    var eyeSquash by remember { mutableFloatStateOf(expression?.eyeSquash ?: 0f) }
    var winkSide by remember { mutableFloatStateOf(expression?.winkSide ?: 0f) }
    var warmth by remember { mutableFloatStateOf(expression?.warmth ?: 0f) }
    var sparkle by remember { mutableFloatStateOf(expression?.sparkle ?: 0.65f) }
    var headNod by remember { mutableFloatStateOf(expression?.headNod ?: 0f) }
    var bodySquashX by remember { mutableFloatStateOf(expression?.bodySquashX ?: 1f) }
    var bodySquashY by remember { mutableFloatStateOf(expression?.bodySquashY ?: 1f) }

    var lastCelebrateAt by remember { mutableFloatStateOf(-10f) }
    LaunchedEffect(celebratePulse) {
        if (celebratePulse > 0 && motion) {
            lastCelebrateAt = seconds.value
        }
    }

    val paths = remember { arrayOf(Path(), Path()) }
    val lidArcPath = remember { Path() }
    val eyeCircle = remember {
        FloatArray(130).also { points ->
            for (index in 0..64) {
                val angle = index / 64f * 2f * PI
                points[index * 2] = cos(angle).toFloat()
                points[index * 2 + 1] = sin(angle).toFloat()
            }
        }
    }

    LaunchedEffect(voiceCompanion, motion, resumed) {
        idleLook = Offset(0f, if (voiceCompanion) .06f else .08f)
    }

    // Organic, asymmetric blinking: avoids robotic intervals, skips loud speech peaks,
    // inserts natural phrase-pause blinks and occasional double-blinks.
    var gazeBlinkLockout by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(voiceCompanion, motion, resumed, eyesClosed, blinkOnConnect) {
        blink = 0f
        if (eyesClosed) return@LaunchedEffect
        if (blinkOnConnect && motion && resumed) {
            kotlinx.coroutines.delay(175)
            repeat(2) {
                blink = 1f
                kotlinx.coroutines.delay(65)
                blink = 0f
                kotlinx.coroutines.delay(160)
            }
        }
        if (voiceCompanion && motion && resumed) {
            var prng = 0x5EED234L
            while (true) {
                prng = prng * 1664525L + 1013904223L
                val gap = 2500L + ((prng ushr 16) % 2700L)
                kotlinx.coroutines.delay(gap)
                var waited = 0
                while (speaking && speechEnergy() > .18f && phrasePauseFn?.invoke() != true && waited < 480) {
                    kotlinx.coroutines.delay(36)
                    waited += 36
                }
                blink = 1f
                kotlinx.coroutines.delay(60)
                blink = 0f
                if (((prng ushr 8) and 0xFF) < 34) {
                    kotlinx.coroutines.delay(150)
                    blink = 1f
                    kotlinx.coroutines.delay(55)
                    blink = 0f
                }
            }
        }
    }

    LaunchedEffect(motion, resumed, voiceCompanion, if (motion) null else expression) {
        if (!motion) {
            val face = expression
            look = face?.gaze ?: Offset(0f, .08f)
            blink = 0f
            openness = face?.openness ?: 1f
            asymmetry = face?.asymmetry ?: 0f
            smileCurve = face?.smileCurve ?: 0f
            browSlant = face?.browSlant ?: 0f
            upperLidDroop = face?.upperLidDroop ?: 0f
            eyeScale = face?.eyeScale ?: 1f
            eyeSquash = face?.eyeSquash ?: 0f
            winkSide = face?.winkSide ?: 0f
            warmth = face?.warmth ?: 0f
            sparkle = face?.sparkle ?: 0.65f
            headNod = face?.headNod ?: 0f
            bodySquashX = face?.bodySquashX ?: 1f
            bodySquashY = face?.bodySquashY ?: 1f
        } else if (resumed) {
            var previous = 0L
            var previousGazeTarget = Offset(0f, .08f)
            var discoverBlinkClock = 0f
            var discoverNextBlinkAt = 3.1f
            var lastPhraseBlink = false
            while (true) withInfiniteAnimationFrameNanos { now ->
                val idle = SystemClock.uptimeMillis() - tracker.lastTouchMillis > 1800L
                val point = contentAttention ?: if (!idle) tracker.point else null
                val rawFace = activeExpression?.invoke() ?: expressionTarget
                val tSec = seconds.value
                val askCelebrateAge = if (lastCelebrateAt >= 0f) (tSec - lastCelebrateAt).coerceAtLeast(0f) else 99f
                val askThinkingGaze = if (thinkingState && !voiceCompanion) {
                    Offset(-0.22f * sin(tSec * 1.4f), 0.18f + 0.08f * cos(tSec * 2.1f))
                } else null

                val organicSaccade = if (point == null && rawFace == null && askThinkingGaze == null) {
                    // Subtle golden-ratio micro-saccades so idle eyes stay quietly human.
                    val sx = 0.08f * sin(tSec * 0.62f) + 0.045f * sin(tSec * 1.618f)
                    val sy = 0.035f * cos(tSec * 0.47f)
                    Offset(sx, sy)
                } else Offset.Zero

                val target = if (point == null || bounds.width <= 0f) {
                    askThinkingGaze ?: (rawFace?.gaze ?: idleLook) + organicSaccade
                } else {
                    boundedOrbLook(point, bounds.center, bounds.width / 2f)
                }

                if (previous != 0L) {
                    val dt = ((now - previous) / 1_000_000_000f).coerceIn(0f, .05f)
                    val gazeJump = (target - previousGazeTarget).getDistance()
                    if (gazeJump > 0.42f && tSec > gazeBlinkLockout) {
                        gazeBlinkLockout = tSec + 0.9f
                        discoverNextBlinkAt = minOf(discoverNextBlinkAt, discoverBlinkClock + 0.04f)
                    }
                    previousGazeTarget = target

                    look = dampOrbLook(look, target, dt, idle && point == null && rawFace == null && !thinkingState)
                    val fastBlend = 1f - exp(-15f * dt)
                    val midBlend = 1f - exp(-10f * dt)

                    val askSmile = when {
                        askCelebrateAge < 1.2f -> 0.72f * exp(-askCelebrateAge * 2.5f)
                        thinkingState && !voiceCompanion -> 0.10f
                        !voiceCompanion -> 0.18f
                        else -> 0f
                    }
                    val askBrow = if (thinkingState && !voiceCompanion) 0.42f else 0f

                    val tOpen = rawFace?.openness ?: if (thinkingState && !voiceCompanion) 0.88f else 1f
                    val tAsym = rawFace?.asymmetry ?: if (thinkingState && !voiceCompanion) 0.04f else 0f
                    val tSmile = rawFace?.smileCurve ?: askSmile
                    val tBrow = rawFace?.browSlant ?: askBrow
                    val tDroop = rawFace?.upperLidDroop ?: 0f
                    val tEyeScale = rawFace?.eyeScale ?: 1f
                    val tEyeSquash = rawFace?.eyeSquash ?: 0f
                    val tWink = rawFace?.winkSide ?: 0f
                    val tWarmth = rawFace?.warmth ?: if (askCelebrateAge < 1.2f) 0.55f else 0f
                    val tSparkle = rawFace?.sparkle ?: 0.72f
                    val tNod = rawFace?.headNod ?: 0f
                    val tBx = rawFace?.bodySquashX ?: 1f
                    val tBy = rawFace?.bodySquashY ?: 1f

                    openness += (tOpen - openness) * fastBlend
                    asymmetry += (tAsym - asymmetry) * fastBlend
                    smileCurve += (tSmile - smileCurve) * fastBlend
                    browSlant += (tBrow - browSlant) * fastBlend
                    upperLidDroop += (tDroop - upperLidDroop) * midBlend
                    eyeScale += (tEyeScale - eyeScale) * fastBlend
                    eyeSquash += (tEyeSquash - eyeSquash) * fastBlend
                    winkSide += (tWink - winkSide) * fastBlend
                    warmth += (tWarmth - warmth) * midBlend
                    sparkle += (tSparkle - sparkle) * midBlend
                    headNod += (tNod - headNod) * fastBlend
                    bodySquashX += (tBx - bodySquashX) * fastBlend
                    bodySquashY += (tBy - bodySquashY) * fastBlend

                    val phraseNow = phrasePauseFn?.invoke() == true
                    if (voiceCompanion && phraseNow && !lastPhraseBlink && tSec > gazeBlinkLockout) {
                        blink = 1f
                        gazeBlinkLockout = tSec + 0.85f
                    }
                    lastPhraseBlink = phraseNow

                    if (!voiceCompanion) {
                        discoverBlinkClock += dt
                        val sinceTrigger = discoverBlinkClock - discoverNextBlinkAt
                        blink = when {
                            sinceTrigger < 0f -> 0f
                            sinceTrigger < 0.048f -> (sinceTrigger / 0.048f)
                            sinceTrigger < 0.088f -> 1f
                            sinceTrigger < 0.213f -> 1f - (sinceTrigger - 0.088f) / 0.125f
                            else -> {
                                val pseudo = abs(sin(tSec * 12.9898f) * 43758.5453f) % 1f
                                discoverNextBlinkAt = discoverBlinkClock + 2.4f + pseudo * 2.8f
                                0f
                            }
                        }.coerceIn(0f, 1f)
                    }
                }
                previous = now
            }
        }
    }

    val companionBlink by androidx.compose.animation.core.animateFloatAsState(
        if (eyesClosed) 1f else blink,
        androidx.compose.animation.core.tween(if (!motion) 0 else if (eyesClosed || blink > 0f) 48 else 125),
        label = "companion-blink",
    )

    val softWarmColor = Color(0xFFFFD8E8)
    val coolTwilightColor = Color(0xFFB3BAFF)

    Canvas(modifier.onGloballyPositioned { bounds = it.boundsInRoot() }) {
        val baseRadius = size.minDimension * .47f
        val lid = if (voiceCompanion) companionBlink else blink
        val radius = baseRadius
        val yaw = (look.x * .90f).coerceIn(-0.98f, 0.98f)
        val pitch = (-(look.y + headNod) * .78f).coerceIn(-0.92f, 0.92f)
        val cosYaw = cos(yaw); val sinYaw = sin(yaw)
        val cosPitch = cos(pitch); val sinPitch = sin(pitch)

        // Subtle emotional subsurface tinting within the existing pearl/lavender palette.
        val baseRim = lerp(AliflixContentPrimary, AliflixAccentSecondary, .34f)
        val tintedRim = when {
            warmth > 0.01f -> lerp(baseRim, softWarmColor, (warmth * .16f).coerceIn(0f, .16f))
            warmth < -0.01f -> lerp(baseRim, coolTwilightColor, (-warmth * .18f).coerceIn(0f, .18f))
            else -> baseRim
        }
        val highlightShift = Offset(
            radius * (.28f - look.x * .13f),
            radius * (.35f + (look.y + headNod) * .10f),
        )
        val bodyBrush = Brush.radialGradient(
            0f to lerp(AliflixContentPrimary, Color.White, .08f),
            0.62f to lerp(AliflixContentPrimary, tintedRim, .45f),
            1f to tintedRim,
            center = center - highlightShift,
            radius = (radius * 1.68f).coerceAtLeast(1f),
        )

        scale(scaleX = bodySquashX, scaleY = bodySquashY, pivot = center) {
            drawCircle(bodyBrush, radius)

            val rad = (.054f + (.062f - .054f) * lid) * eyeScale * (1f + eyeSquash * 0.25f)
            val norm = sqrt(.32f * .32f + .08f * .08f + 1f)
            for (eye in 0..1) {
                val side = if (eye == 0) -1f else 1f
                val sideWink = when {
                    winkSide < 0f && eye == 0 -> -winkSide
                    winkSide > 0f && eye == 1 -> winkSide
                    else -> 0f
                }.coerceIn(0f, 1f)
                val localLid = maxOf(lid, sideWink)

                val eyeX = side * .32f / norm
                val eyeY = .08f / norm

                // Happy curved closed crescent (^ ^) when laughing/petted/winking/blinking.
                val smilingClosed = smileCurve > 0.35f || sideWink > 0.85f
                if (localLid >= .86f && (eyesClosed || blinkOnConnect || smilingClosed || upperLidDroop > 0.35f)) {
                    val z = sqrt((1f - eyeX * eyeX - eyeY * eyeY).coerceAtLeast(0f))
                    val py = eyeY * cosPitch - z * sinPitch
                    val pz = eyeY * sinPitch + z * cosPitch
                    if (-eyeX * sinYaw + pz * cosYaw > 0f) {
                        val px = eyeX * cosYaw + pz * sinYaw
                        val middle = Offset(center.x + px * radius, center.y - py * radius)
                        val halfWidth = radius * .128f * eyeScale
                        val arch = if (smilingClosed) -radius * .078f * maxOf(smileCurve, sideWink) else radius * .028f
                        lidArcPath.reset()
                        lidArcPath.moveTo(middle.x - halfWidth, middle.y)
                        lidArcPath.quadraticTo(middle.x, middle.y + arch, middle.x + halfWidth, middle.y)
                        drawPath(
                            lidArcPath,
                            AliflixContentInverse,
                            style = Stroke(width = (radius * .066f).coerceAtLeast(1.2f), cap = StrokeCap.Round),
                        )
                    }
                    continue
                }

                val baseOpen = .128f * openness.coerceIn(.65f, 1.12f) *
                    (1f + side * asymmetry.coerceIn(-.1f, .1f)) *
                    eyeScale * (1f - upperLidDroop * .36f)
                val halfH = baseOpen + (.012f - baseOpen) * localLid
                val path = paths[eye].apply { reset() }
                var started = false
                var sumSx = 0f
                var sumSy = 0f
                var minSy = Float.MAX_VALUE
                var maxSy = -Float.MAX_VALUE
                var minSx = Float.MAX_VALUE
                var maxSx = -Float.MAX_VALUE
                var visCount = 0

                repeat(65) { index ->
                    val cosA = eyeCircle[index * 2]
                    val sinA = eyeCircle[index * 2 + 1]
                    var yOffset = sinA * rad + if (sinA >= 0) halfH else -halfH
                    // Upper-lid sculpting: browSlant lifts outer corner when curious/focused, drops when empathetic.
                    if (sinA > 0f && abs(browSlant) > 0.02f) {
                        val outerBias = cosA * side
                        yOffset += browSlant * (-0.018f * outerBias + 0.014f) * sinA
                    }
                    // Lower-lid Duchenne smile arch: gently lifts middle bottom edge upward.
                    if (sinA < 0f && smileCurve > 0.02f) {
                        val midWeight = (1f - cosA * cosA).coerceIn(0f, 1f)
                        yOffset += smileCurve * 0.044f * (-sinA) * midWeight
                    }

                    val x = eyeX + cosA * rad
                    val y = eyeY + yOffset
                    val z = sqrt((1f - x * x - y * y).coerceAtLeast(0f))
                    val py = y * cosPitch - z * sinPitch
                    val pz = y * sinPitch + z * cosPitch
                    val px = x * cosYaw + pz * sinYaw
                    val finalZ = -x * sinYaw + pz * cosYaw
                    if (finalZ >= 0f) {
                        val sx = center.x + px * radius
                        val sy = center.y - py * radius
                        if (!started) {
                            path.moveTo(sx, sy)
                            started = true
                        } else {
                            path.lineTo(sx, sy)
                        }
                        sumSx += sx; sumSy += sy
                        if (sx < minSx) minSx = sx; if (sx > maxSx) maxSx = sx
                        if (sy < minSy) minSy = sy; if (sy > maxSy) maxSy = sy
                        visCount++
                    }
                }
                if (started) {
                    path.close()
                    drawPath(path, AliflixContentInverse)
                    // Subtle living specular catchlight while preserving >94% dark eye pixels.
                    if (localLid < 0.55f && visCount > 12) {
                        val eyeW = (maxSx - minSx).coerceAtLeast(1f)
                        val eyeH = (maxSy - minSy).coerceAtLeast(1f)
                        val dotRadius = minOf(eyeW * 0.14f, eyeH * 0.12f, radius * 0.018f)
                        if (dotRadius >= 1.0f && sparkle > 0.08f) {
                            val catchPos = Offset(
                                (sumSx / visCount) - eyeW * 0.22f,
                                (sumSy / visCount) - eyeH * 0.24f,
                            )
                            drawCircle(
                                color = Color.White.copy(alpha = (0.58f * sparkle * (1f - localLid)).coerceIn(0f, 0.72f)),
                                radius = dotRadius,
                                center = catchPos,
                            )
                        }
                    }
                }
            }
        }
    }
}
