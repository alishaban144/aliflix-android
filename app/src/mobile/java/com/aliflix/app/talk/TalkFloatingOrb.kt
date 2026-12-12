package com.aliflix.app.talk

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.aliflix.app.ui.discover.DiscoverTouchTracker
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One retained face, irrespective of voice/chat, keyboard and result layouts.
 * A fixed drawing surface keeps shaders and face geometry warm during flight. */
@Composable
internal fun TalkFloatingOrb(
    target: TalkOrbPose,
    roam: Float,
    phase: String,
    level: () -> Float,
    motion: Boolean,
    tracker: DiscoverTouchTracker,
    tag: String,
    attention: Offset? = null,
    activity: TalkOrbActivity? = null,
    initialPose: TalkOrbPose? = null,
    haloReady: Boolean = false,
    eyesClosed: Boolean = false,
    blinkOnConnect: Boolean = false,
    motionBounds: Rect? = null,
    emotionState: OrbEmotionState = OrbEmotionState(),
    userSpeaking: Boolean = false,
    prosody: () -> TalkVoiceProsody = { TalkVoiceProsody.SILENT },
    externalBeat: TalkOrbBeat = TalkOrbBeat.NONE,
    externalBeatSeq: Int = 0,
    enableTactile: Boolean = true,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val haptic = LocalHapticFeedback.current
        val drawingSize = minOf(320.dp, maxWidth)
        val base = with(density) { drawingSize.toPx() }
        val maxPullPx = with(density) { 22.dp.toPx() }
        val tapSlopPx = with(density) { 10.dp.toPx() }

        val engine = remember { TalkOrbFlight(initialPose) }
        val goal by rememberUpdatedState(target)
        val travel by rememberUpdatedState(roam)
        val response by rememberUpdatedState(phase)
        val signal by rememberUpdatedState(level)
        val pose = remember { mutableStateOf(initialPose ?: target) }

        val elasticPull = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
        var isPetted by remember { mutableStateOf(false) }
        var localBeat by remember { mutableStateOf(TalkOrbBeat.NONE) }
        var localBeatSeq by remember { mutableIntStateOf(0) }
        val recentTapTimes = remember { ArrayDeque<Long>() }

        val activeBeat = if (localBeatSeq > 0 && localBeat != TalkOrbBeat.NONE) localBeat else externalBeat
        val activeBeatSeq = localBeatSeq * 10007 + externalBeatSeq
        LaunchedEffect(externalBeatSeq) {
            if (externalBeatSeq > 0) {
                localBeat = externalBeat
            }
        }

        LaunchedEffect(motion) {
            if (!motion) {
                pose.value = engine.step(goal, 0f, 0f, false)
                elasticPull.snapTo(Offset.Zero)
                isPetted = false
                return@LaunchedEffect
            }
            var previous = 0L
            while (true) withInfiniteAnimationFrameNanos { now ->
                val dt = if (previous == 0L) 0f else (now - previous) / 1_000_000_000f
                previous = now
                val point = tracker.point?.takeIf { SystemClock.uptimeMillis() - tracker.lastTouchMillis < 1800 }
                val px = point?.let { (it.x - goal.x) / base } ?: 0f
                val py = point?.let { (it.y - goal.y) / base } ?: 0f
                pose.value = engine.step(goal, dt, travel, true, response, signal(), px, py)
            }
        }
        LaunchedEffect(target, motion) {
            if (!motion) pose.value = engine.step(target, 0f, 0f, false)
        }

        val tactileScope = rememberCoroutineScope()
        val tactileModifier = if (enableTactile && motion) {
            Modifier.pointerInput(enableTactile, motion, maxPullPx) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val boxCenter = Offset(size.width / 2f, size.height / 2f)
                        val orbFaceRadius = minOf(size.width, size.height) * 0.38f
                        if ((down.position - boxCenter).getDistance() > orbFaceRadius) return@awaitEachGesture
                        val downAt = SystemClock.uptimeMillis()
                        var totalPull = Offset.Zero
                        var maxDist = 0f
                        var petJob = launch {
                            delay(240L)
                            if (maxDist < tapSlopPx * 2f) {
                                isPetted = true
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            val delta = change.position - change.previousPosition
                            totalPull += delta
                            maxDist = maxOf(maxDist, totalPull.getDistance())
                            val damped = Offset(
                                (totalPull.x * 0.42f).coerceIn(-maxPullPx, maxPullPx),
                                (totalPull.y * 0.42f).coerceIn(-maxPullPx, maxPullPx),
                            )
                            launch { elasticPull.snapTo(damped) }
                            if (maxDist >= tapSlopPx * 1.4f && isPetted) {
                                // Rubbing smoothly stays cozy without losing petted state.
                            } else if (maxDist >= tapSlopPx * 2.5f) {
                                petJob.cancel()
                            }
                        }
                        petJob.cancel()
                        val elapsed = SystemClock.uptimeMillis() - downAt
                        val wasPetted = isPetted
                        isPetted = false
                        launch {
                            elasticPull.animateTo(
                                Offset.Zero,
                                spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                            )
                        }
                        if (!wasPetted && elapsed < 260L && maxDist < tapSlopPx) {
                            val now = SystemClock.uptimeMillis()
                            recentTapTimes.addLast(now)
                            while (recentTapTimes.isNotEmpty() && now - recentTapTimes.first() > 900L) {
                                recentTapTimes.removeFirst()
                            }
                            localBeat = if (recentTapTimes.size >= 3) {
                                recentTapTimes.clear()
                                TalkOrbBeat.POKED
                            } else {
                                TalkOrbBeat.PLAYFUL_WINK
                            }
                            localBeatSeq++
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                    }
                }
            }
        } else Modifier

        TalkLiveOrb(
            phase = phase,
            level = level,
            motion = motion,
            modifier = Modifier
                .wrapContentSize(Alignment.TopStart, unbounded = true)
                .size(drawingSize)
                .graphicsLayer {
                    val p = pose.value
                    val diameter = motionBounds?.let { minOf(p.diameter, it.width, it.height) } ?: p.diameter
                    val radius = diameter / 2f
                    val rawX = p.x + if (motion) elasticPull.value.x else 0f
                    val rawY = p.y + if (motion) elasticPull.value.y else 0f
                    val x = motionBounds?.let { rawX.coerceIn(it.left + radius, it.right - radius) } ?: rawX
                    val y = motionBounds?.let { rawY.coerceIn(it.top + radius, it.bottom - radius) } ?: rawY
                    translationX = x - base / 2f
                    translationY = y - base / 2f
                    scaleX = diameter / base
                    scaleY = scaleX
                    rotationZ = if (motionBounds == null) p.bank else 0f
                }
                .then(tactileModifier)
                .testTag(tag),
            tracker = tracker,
            attention = attention,
            activity = activity,
            haloReady = haloReady,
            eyesClosed = eyesClosed,
            blinkOnConnect = blinkOnConnect,
            emotionState = emotionState,
            userSpeaking = userSpeaking,
            prosody = prosody,
            activeBeat = activeBeat,
            beatSeq = activeBeatSeq,
            isPetted = isPetted,
        )
    }
}
