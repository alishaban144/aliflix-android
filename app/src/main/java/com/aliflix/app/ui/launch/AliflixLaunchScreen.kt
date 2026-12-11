package com.aliflix.app.ui.launch

import android.animation.ValueAnimator
import android.graphics.Bitmap
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.aliflix.app.ui.common.AliflixLogoGeometry
import com.aliflix.app.ui.common.rememberMobileAnimationClock
import com.aliflix.app.ui.common.rememberMobileMotionEnabled
import com.aliflix.app.ui.common.rememberMobileResumed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private val launchLayerEase = CubicBezierEasing(.22f, .61f, .36f, 1f)
private val launchCameraEase = CubicBezierEasing(.33f, 0f, .2f, 1f)
private val launchHeroScaleEase = CubicBezierEasing(.16f, 1f, .3f, 1f)
private val launchRotatorWords = listOf("MOVIES", "SERIES", "STORIES")

internal const val LAUNCH_TITLE_START_SECONDS = 0f
internal const val LAUNCH_TITLE_REVEAL_SECONDS = 1.05f
internal const val LAUNCH_ROTATOR_START_SECONDS = LAUNCH_TITLE_START_SECONDS
internal const val LAUNCH_ROTATOR_REVEAL_SECONDS = 0.32f
internal const val LAUNCH_WORD_SEQUENCE_START_SECONDS = LAUNCH_TITLE_START_SECONDS
internal const val LAUNCH_WORD_SLOT_SECONDS = 0.80f
internal const val LAUNCH_WORD_COUNT = 3
internal const val LAUNCH_FINAL_WORD_SLOT_SECONDS = 0.78f
internal const val LAUNCH_BRAND_REVEAL_SECONDS = 1.4f
internal const val LAUNCH_WORD_FADE_SECONDS = 0.1f
internal const val LAUNCH_SEQUENCE_SECONDS = LAUNCH_WORD_SEQUENCE_START_SECONDS +
    LAUNCH_WORD_SLOT_SECONDS * (LAUNCH_WORD_COUNT - 1) + LAUNCH_FINAL_WORD_SLOT_SECONDS
internal const val LAUNCH_STAGE_SETTLED_SECONDS = 1.705f
internal const val LAUNCH_HOME_PREPARE_SECONDS = 0f
internal const val LAUNCH_NETWORK_LIMIT_SECONDS = LAUNCH_SEQUENCE_SECONDS
internal const val LAUNCH_REDUCED_NETWORK_LIMIT_SECONDS = 0.3f

internal fun launchBrandProgress(seconds: Float, reducedMotion: Boolean): Float =
    if (reducedMotion) 1f else launchLayerEase.transform((seconds / LAUNCH_BRAND_REVEAL_SECONDS).coerceIn(0f, 1f))

internal fun isLaunchContentPreparationReady(seconds: Float, reducedMotion: Boolean): Boolean =
    reducedMotion || seconds >= LAUNCH_HOME_PREPARE_SECONDS
internal const val LAUNCH_REDUCED_MOTION_MIN_SECONDS = 0.15f
internal const val LAUNCH_EXIT_DURATION_SECONDS = 0.30f
internal const val LAUNCH_LOGO_MOTION_RATE = 1.15f
internal const val ALIFLIX_WORDMARK = "ALIFLIX"
internal val ALIFLIX_WORDMARK_HEIGHT_SCALES = listOf(1.055f, 1.035f, 1.017f, 1f, 1.017f, 1.035f, 1.055f)

internal fun isLaunchSequenceComplete(
    elapsedSeconds: Float,
    isReducedMotion: Boolean,
): Boolean = elapsedSeconds >= if (isReducedMotion) {
    LAUNCH_REDUCED_MOTION_MIN_SECONDS
} else {
    LAUNCH_SEQUENCE_SECONDS
}

/** Cached Home is already usable while its background refresh is still running. */
internal fun isLaunchHomeReady(loading: Boolean, hasContent: Boolean, hasError: Boolean): Boolean =
    hasContent || (!loading && hasError)

internal fun isLaunchExitReady(
    isHomeReady: Boolean,
    elapsedSeconds: Float,
    isReducedMotion: Boolean,
): Boolean = isLaunchSequenceComplete(elapsedSeconds, isReducedMotion) &&
    (isHomeReady || elapsedSeconds >= if (isReducedMotion) LAUNCH_REDUCED_NETWORK_LIMIT_SECONDS else LAUNCH_NETWORK_LIMIT_SECONDS)

internal fun calculateLaunchExitProgress(
    elapsedSeconds: Float,
    exitStartSeconds: Float,
): Float = if (exitStartSeconds >= 0f) {
    ((elapsedSeconds - exitStartSeconds) / LAUNCH_EXIT_DURATION_SECONDS).coerceIn(0f, 1f)
} else {
    0f
}

object AliflixLaunchTheme {
    val Background = Color(0xFF07080C)
    val BaseFill = Color(0xFF0B0911)
    val WhiteTitle = Color(0xFFF7F5FF)
    val SubtitleMuted = Color(0xFFA7ABBA)

    // Linear heat gradient stops from reference HTML (#aliHeatV2)
    val HeatGradientColors = listOf(
        0.00f to Color(0xFF120D1A),
        0.16f to Color(0xFF251D45),
        0.40f to Color(0xFF6E59D9),
        0.63f to Color(0xFFC5B9FF),
        0.79f to Color(0xFFF7F5FF),
        1.00f to Color(0xFF6E59D9),
    )

    // Radial pulse gradient stops from reference HTML (#aliCoreV2)
    val CorePulseColors = listOf(
        0.00f to Color(0xFFFFFFFF),
        0.17f to Color(0xFFF7F5FF).copy(alpha = 0.96f),
        0.42f to Color(0xFFC5B9FF).copy(alpha = 0.84f),
        0.72f to Color(0xFF6E59D9).copy(alpha = 0.44f),
        1.00f to Color(0xFF6E59D9).copy(alpha = 0.00f),
    )
}

private fun easeOutCubic(x: Float): Float {
    val clamped = x.coerceIn(0f, 1f)
    return 1f - (1f - clamped).pow(3)
}

private fun easeInOut(x: Float): Float {
    val clamped = x.coerceIn(0f, 1f)
    return if (clamped < 0.5f) {
        2f * clamped * clamped
    } else {
        1f - (-2f * clamped + 2f).pow(2) / 2f
    }
}

/**
 * Renders the exact Aliflix Heatmap launch screen and controls the
 * launch -> real Home transition layer.
 */
@Composable
fun AliflixLaunchOverlay(
    isHomeReady: Boolean,
    onLaunchComplete: () -> Unit,
    modifier: Modifier = Modifier,
    skip: Boolean = false,
    onStageSettled: () -> Unit = {},
    onExitStarted: () -> Unit = {},
    homeMountSettled: Boolean = true,
    content: @Composable () -> Unit,
) {
    if (skip) {
        LaunchedEffect(Unit) {
            onStageSettled()
            onLaunchComplete()
        }
        content()
        return
    }
    val context = LocalContext.current
    val lowRam = remember(context) {
        context.getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice == true
    }
    val isReducedMotion = lowRam || !rememberMobileMotionEnabled()
    val resumed = rememberMobileResumed()
    var clockFinished by remember { mutableStateOf(false) }
    var homeFrameReady by remember { mutableStateOf(false) }
    val clock = rememberMobileAnimationClock(resumed && homeFrameReady && !clockFinished, infinite = false)
    var exitStartSeconds by remember { mutableFloatStateOf(-1f) }
    var isDismissed by remember { mutableStateOf(false) }
    val latestComplete by androidx.compose.runtime.rememberUpdatedState(onLaunchComplete)
    val latestStageSettled by androidx.compose.runtime.rememberUpdatedState(onStageSettled)
    val latestExitStarted by androidx.compose.runtime.rememberUpdatedState(onExitStarted)
    LaunchedEffect(Unit) {
        // First composition/layout happens behind the opaque launch layer before
        // its clock starts. Wait out slow cold-start frame deltas on device so
        // the launch clock starts cleanly at 0.000s without skipping early frames.
        val f1 = withFrameNanos { it }
        val f2 = withFrameNanos { it }
        var prev = f2
        var deltaMs = (f2 - f1) / 1_000_000L
        var extra = 0
        while (deltaMs > 32L && extra < 3) {
            val next = withFrameNanos { it }
            deltaMs = (next - prev) / 1_000_000L
            prev = next
            extra++
        }
        homeFrameReady = true
    }

    // Observe milestones, not every frame. Home composes independently during the quiet hold.
    LaunchedEffect(isReducedMotion, homeFrameReady) {
        if (homeFrameReady && !isDismissed) {
            if (!isReducedMotion) {
                snapshotFlow { clock.value >= LAUNCH_STAGE_SETTLED_SECONDS }.first { it }
            }
            latestStageSettled()
        }
    }
    LaunchedEffect(isHomeReady, isReducedMotion, homeFrameReady) {
        if (homeFrameReady && !isDismissed) {
            snapshotFlow { isLaunchExitReady(isHomeReady, clock.value, isReducedMotion) }.first { it }
            if (exitStartSeconds < 0f) {
                exitStartSeconds = clock.value
                latestExitStarted()
            }
        }
    }
    LaunchedEffect(exitStartSeconds) {
        if (exitStartSeconds >= 0f) {
            snapshotFlow { calculateLaunchExitProgress(clock.value, exitStartSeconds) >= 1f }.first { it }
            isDismissed = true
            clockFinished = true
            latestComplete()
        }
    }

    Box(modifier = modifier.fillMaxSize().background(AliflixLaunchTheme.Background)) {
        // Real Home screen rendered underneath
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    if (isDismissed) {
                        compositingStrategy = CompositingStrategy.Auto
                        alpha = 1f
                        scaleX = 1f
                        scaleY = 1f
                    } else if (exitStartSeconds >= 0f) {
                        compositingStrategy = CompositingStrategy.Offscreen
                        val exit = easeInOut(calculateLaunchExitProgress(clock.value, exitStartSeconds))
                        alpha = sqrt(exit)
                        val scale = if (isReducedMotion) 1f else 1.018f - .018f * exit
                        scaleX = scale
                        scaleY = scale
                    } else {
                        // 0.004f (~1/255) is the smallest non-zero 8-bit alpha so HWUI allocates and
                        // flushes Home's offscreen layer + glyph atlas during the motionless hold (>= 2.15s)
                        // instead of stalling the first frame of the exit fade.
                        val warmExit = !isReducedMotion && homeMountSettled && clock.value >= 2.15f
                        compositingStrategy = if (warmExit) CompositingStrategy.Offscreen else CompositingStrategy.Auto
                        alpha = if (warmExit) 0.004f else 0f
                        val scale = if (warmExit) 1.018f else 1f
                        scaleX = scale
                        scaleY = scale
                    }
                },
        ) {
            content()
        }

        // Branded Launch Overlay
        if (!isDismissed) {
            val stageClock = remember(clock, isReducedMotion) {
                derivedStateOf {
                    if (isReducedMotion) 0f else clock.value.coerceAtMost(LAUNCH_STAGE_SETTLED_SECONDS)
                }
            }
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .wrapContentSize()
                        .graphicsLayer {
                            val warmExit = !isReducedMotion && homeMountSettled && clock.value >= 2.15f
                            compositingStrategy = if (warmExit || exitStartSeconds >= 0f) {
                                CompositingStrategy.Offscreen
                            } else {
                                CompositingStrategy.Auto
                            }
                            if (exitStartSeconds >= 0f) {
                                val exit = easeInOut(calculateLaunchExitProgress(clock.value, exitStartSeconds))
                                alpha = (1f - exit).pow(2)
                                val scale = if (isReducedMotion) 1f else 1f + .025f * exit
                                scaleX = scale
                                scaleY = scale
                            } else {
                                alpha = 1f
                                scaleX = 1f
                                scaleY = 1f
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    AliflixLaunchStage(
                        clock = stageClock,
                        isReducedMotion = isReducedMotion,
                    )
                }
            }
        }
    }
}

@Composable
private fun AliflixLaunchStage(
    clock: State<Float>,
    isReducedMotion: Boolean,
) {
    val configuration = LocalConfiguration.current
    val screenWidth = configuration.screenWidthDp.dp
    val stageWidth = minOf(screenWidth * 0.76f, 390.dp)
    val logoSize = minOf(screenWidth * 0.66f, 270.dp)
    val density = LocalDensity.current
    val rotatorHalfTrackPx = remember(density) { with(density) { (0.16f * 12f).dp.toPx() } }

    Column(
        modifier = Modifier
            .width(stageWidth)
            .graphicsLayer {
                val sec = clock.value
                val brand = launchBrandProgress(sec, isReducedMotion)
                translationY = (-10f + 8f * (1f - brand)).dp.toPx()
                val camera = if (isReducedMotion) 1f else 1.14f - .14f * launchCameraEase.transform((sec / 1.6f).coerceIn(0f, 1f))
                scaleX = camera
                scaleY = camera
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Three staggered poster panels assemble the canonical artwork on one shared clock.
        PosterRevealLogo(clock, isReducedMotion, Modifier.size(logoSize))

        Spacer(Modifier.height(0.dp))

        AliflixLaunchWordmark(
            clock = clock,
            reducedMotion = isReducedMotion,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(13.dp))

        // MOVIES / SERIES / STORIES rotator
        Box(
            modifier = Modifier
                .height(26.dp)
                .width(210.dp)
                .graphicsLayer {
                    alpha = if (isReducedMotion) 1f else
                        ((clock.value - LAUNCH_ROTATOR_START_SECONDS) / LAUNCH_ROTATOR_REVEAL_SECONDS).coerceIn(0f, 1f)
                },
            contentAlignment = Alignment.Center,
        ) {
            launchRotatorWords.forEachIndexed { index, word ->
                Text(
                    text = word,
                    color = AliflixLaunchTheme.SubtitleMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.32.em,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .graphicsLayer {
                            val sec = clock.value
                            val wordOpacity = calculateWordOpacity(sec, index, isReducedMotion)
                            alpha = wordOpacity
                            if (wordOpacity <= 0f) return@graphicsLayer
                            translationY = calculateWordOffsetY(sec, index, isReducedMotion).dp.toPx()
                            val p = if (isReducedMotion) 1f else launchLayerEase.transform(
                                ((sec - LAUNCH_WORD_SEQUENCE_START_SECONDS - index * LAUNCH_WORD_SLOT_SECONDS) / LAUNCH_WORD_FADE_SECONDS).coerceIn(0f, 1f),
                            )
                            val s = .94f + .06f * p
                            scaleX = s
                            scaleY = s
                            rotationX = if (isReducedMotion || p >= 1f) 0f else 12f * (1f - p)
                            cameraDistance = 16f * this.density
                            translationX = rotatorHalfTrackPx
                        },
                )
            }
        }
    }
}

/** Aceternity's top-down spring clip and 3.306x logo settle, on a short shared native clock. */
internal fun posterSpringReveal(progress: Float): Float {
    if (progress <= 0f) return 0f
    if (progress >= 1f) return 1f
    val t = progress * 1.4f
    return (1f - kotlin.math.exp(-6f * t) * (kotlin.math.cos(9f * t) + (6f / 9f) * kotlin.math.sin(9f * t))).coerceIn(0f, 1f)
}

@Composable
private fun PosterRevealLogo(clock: State<Float>, reducedMotion: Boolean, modifier: Modifier) {
    val resources = LocalContext.current.resources
    val geometry = remember(resources) { AliflixLogoGeometry.load(resources) }
    val layoutDirection = LocalLayoutDirection.current
    Box(
        modifier
            .graphicsLayer {
                val sec = clock.value
                val p = if (reducedMotion) 1f else launchHeroScaleEase.transform((sec / 1.6f).coerceIn(0f, 1f))
                val s = 1f + 2.306f * (1f - p)
                scaleX = s
                scaleY = s
                alpha = if (reducedMotion) 1f else (sec / .32f).coerceIn(0f, 1f)
            }
            .drawWithCache {
                val unit = minOf(size.width, size.height)
                val unitPx = unit.roundToInt().coerceAtLeast(1)
                val bmpPx = unitPx.coerceIn(256, 768)
                val leftPx = ((size.width - unit) / 2f).roundToInt()
                val topPx = ((size.height - unit) / 2f).roundToInt()
                val top = (size.height - unit) / 2f
                val cachedLogo = ImageBitmap(bmpPx, bmpPx)
                val drawScope = CanvasDrawScope()
                drawScope.draw(
                    this,
                    layoutDirection,
                    ComposeCanvas(cachedLogo),
                    Size(bmpPx.toFloat(), bmpPx.toFloat()),
                ) {
                    geometry.draw(this, bmpPx.toFloat(), 0f, 0f)
                }
                cachedLogo.prepareToDraw()
                val dstOffset = IntOffset(leftPx, topPx)
                val dstSize = IntSize(unitPx, unitPx)
                onDrawBehind {
                    val reveal = if (reducedMotion) 1f else posterSpringReveal(((clock.value - .20f) / 1.05f).coerceIn(0f, 1f))
                    if (reveal <= 0.001f) return@onDrawBehind
                    if (reveal >= 0.9999f) {
                        drawImage(
                            image = cachedLogo,
                            dstOffset = dstOffset,
                            dstSize = dstSize,
                            filterQuality = FilterQuality.Medium,
                        )
                    } else {
                        clipRect(bottom = top + unit * reveal) {
                            drawImage(
                                image = cachedLogo,
                                dstOffset = dstOffset,
                                dstSize = dstSize,
                                filterQuality = FilterQuality.Medium,
                            )
                        }
                    }
                }
            },
    )
}

@Composable
private fun AliflixLaunchWordmark(
    clock: State<Float>,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val pixelDensity = density.density
    val layoutDirection = LocalLayoutDirection.current
    val measurer = rememberTextMeasurer()
    val canBlur = !reducedMotion
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val desiredPx = remember(measurer, density) {
            ALIFLIX_WORDMARK.sumOf { letter ->
                measurer.measure(letter.toString(), TextStyle(fontSize = 32.sp, fontWeight = FontWeight.ExtraBold)).size.width
            }
        }
        val trackingPx = with(density) { (32.sp * .34f).toPx() }
        val maxWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val fit = (maxWidthPx / (desiredPx + trackingPx * 6f)).coerceAtMost(1f)
        val fontSize = 32.sp * fit
        val tracking = with(density) { (fontSize * .34f).toDp() }
        val spacingPx = with(density) { tracking.roundToPx().toFloat() }
        val letterLayouts: List<TextLayoutResult> = remember(measurer, fontSize) {
            ALIFLIX_WORDMARK.map { letter ->
                measurer.measure(letter.toString(), TextStyle(fontSize = fontSize, fontWeight = FontWeight.ExtraBold))
            }
        }
        val totalWidthPx = remember(letterLayouts, spacingPx) {
            letterLayouts.sumOf { it.size.width } + spacingPx * (letterLayouts.size - 1)
        }
        val baseHeightPx = remember(letterLayouts) { letterLayouts.maxOf { it.size.height }.coerceAtLeast(1) }
        val baseHeightDp = with(density) { baseHeightPx.toDp() }
        val widthInt = maxWidthPx.roundToInt().coerceAtLeast(1)
        val padPx = if (canBlur) ceil(12f * pixelDensity).toInt() else 0
        val bmpW = widthInt + padPx * 2
        val bmpH = (baseHeightPx * 1.06f).roundToInt() + padPx * 2
        val wordmarkFrames = remember(bmpW, bmpH, pixelDensity, totalWidthPx, spacingPx) {
            val sharpBitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            val sharp = sharpBitmap.asImageBitmap()
            val startX = (maxWidthPx - totalWidthPx) / 2f + padPx
            val drawScope = CanvasDrawScope()
            drawScope.draw(density, layoutDirection, ComposeCanvas(sharp), Size(bmpW.toFloat(), bmpH.toFloat())) {
                var x = startX
                letterLayouts.forEachIndexed { index, layout ->
                    withTransform({
                        scale(
                            scaleX = 1f,
                            scaleY = ALIFLIX_WORDMARK_HEIGHT_SCALES[index],
                            pivot = Offset(x + layout.size.width * 0.5f, padPx.toFloat()),
                        )
                    }) {
                        drawText(
                            textLayoutResult = layout,
                            color = AliflixLaunchTheme.WhiteTitle,
                            topLeft = Offset(x, padPx.toFloat()),
                        )
                    }
                    x += layout.size.width + spacingPx
                }
            }
            WordmarkBlurFrames(
                sharp = sharp,
                sharpBitmap = sharpBitmap,
                width = bmpW,
                height = bmpH,
                density = pixelDensity,
            )
        }
        if (canBlur) {
            LaunchedEffect(wordmarkFrames) {
                withContext(Dispatchers.Default) {
                    for (step in 8 downTo 1) {
                        wordmarkFrames.stepBitmap(step)
                    }
                }
            }
        }

        val shaderPaint = remember {
            android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG,
            )
        }
        Canvas(
            Modifier
                .width(maxWidth)
                .height(baseHeightDp)
                .graphicsLayer {
                    val sec = clock.value
                    val p = if (reducedMotion) 1f else launchHeroScaleEase.transform((sec / 1.6f).coerceIn(0f, 1f))
                    val s = 1f + 2.306f * (1f - p)
                    scaleX = s
                    scaleY = s
                    alpha = if (reducedMotion) 1f else (sec / .32f).coerceIn(0f, 1f)
                }
                .clearAndSetSemantics { contentDescription = ALIFLIX_WORDMARK },
        ) {
            val sec = clock.value
            val p = if (reducedMotion) 1f else launchHeroScaleEase.transform((sec / 1.6f).coerceIn(0f, 1f))
            val step = if (!canBlur) 0 else ((1f - p) * 8).toInt().coerceIn(0, 8)
            val titleProg = if (reducedMotion) 1f else ((sec - LAUNCH_TITLE_START_SECONDS) / LAUNCH_TITLE_REVEAL_SECONDS).coerceIn(0f, 1f)
            val reveal = if (reducedMotion) 1f else posterSpringReveal(titleProg)
            if (reveal <= 0.001f) return@Canvas
            val bitmap = wordmarkFrames.stepBitmap(step)
            if (reveal >= 0.999f) {
                drawImage(
                    image = bitmap,
                    dstOffset = IntOffset(-padPx, -padPx),
                    dstSize = IntSize(bmpW, bmpH),
                    filterQuality = FilterQuality.Medium,
                )
            } else if (step == 0) {
                clipRect(
                    left = -padPx.toFloat(),
                    top = -padPx.toFloat(),
                    right = size.width + padPx.toFloat(),
                    bottom = size.height * reveal,
                ) {
                    drawImage(
                        image = bitmap,
                        dstOffset = IntOffset(-padPx, -padPx),
                        dstSize = IntSize(bmpW, bmpH),
                        filterQuality = FilterQuality.Medium,
                    )
                }
            } else {
                val feather = step * 1.15f * pixelDensity
                val y0 = size.height * reveal
                val fadeTop = (y0 - feather).coerceAtLeast(-padPx.toFloat())
                val fadeBottom = (y0 + feather).coerceAtLeast(fadeTop + 1f)
                val bmpShader = wordmarkFrames.stepShader(
                    step = step,
                    left = -padPx.toFloat(),
                    top = -padPx.toFloat(),
                    dstW = bmpW.toFloat(),
                    dstH = bmpH.toFloat(),
                )
                val maskShader = android.graphics.LinearGradient(
                    0f,
                    fadeTop,
                    0f,
                    fadeBottom,
                    intArrayOf(0xFFFFFFFF.toInt(), 0x80FFFFFF.toInt(), 0x00FFFFFF),
                    floatArrayOf(0f, 0.5f, 1f),
                    android.graphics.Shader.TileMode.CLAMP,
                )
                shaderPaint.shader = android.graphics.ComposeShader(
                    bmpShader,
                    maskShader,
                    android.graphics.PorterDuff.Mode.DST_IN,
                )
                drawContext.canvas.nativeCanvas.drawRect(
                    -padPx.toFloat(),
                    -padPx.toFloat(),
                    size.width + padPx.toFloat(),
                    fadeBottom.coerceAtMost(size.height + padPx.toFloat()),
                    shaderPaint,
                )
            }
        }
    }
}

private class WordmarkBlurFrames(
    sharp: ImageBitmap,
    private val sharpBitmap: Bitmap,
    width: Int,
    height: Int,
    private val density: Float,
) {
    private val cache = AtomicReferenceArray<ImageBitmap?>(9).apply { set(0, sharp) }
    private val bitmaps = AtomicReferenceArray<Bitmap?>(9).apply { set(0, sharpBitmap) }
    private val shaders = AtomicReferenceArray<android.graphics.BitmapShader?>(9)
    init {
        sharp.prepareToDraw()
    }
    private val halfW = max(1, width / 2)
    private val halfH = max(1, height / 2)
    private val halfAlpha: Bitmap by lazy {
        val fullAlpha = sharpBitmap.extractAlpha()
        val dst = Bitmap.createBitmap(halfW, halfH, Bitmap.Config.ALPHA_8)
        val canvas = android.graphics.Canvas(dst)
        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(fullAlpha, null, android.graphics.Rect(0, 0, halfW, halfH), paint)
        fullAlpha.recycle()
        dst
    }

    fun stepBitmap(step: Int): ImageBitmap {
        val clamped = step.coerceIn(0, 8)
        cache.get(clamped)?.let { return it }
        val halfSigma = clamped * 0.25f * density
        // Skia SkBlurMask::ConvertRadiusToSigma: sigma = radius * 0.57735f + 0.5f
        val blurRadius = ((halfSigma - 0.5f) / 0.57735f).coerceAtLeast(0.5f)
        val out = Bitmap.createBitmap(halfW, halfH, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        val blurPaint = android.graphics.Paint(
            android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG,
        ).apply {
            color = 0xFFF7F5FF.toInt()
            maskFilter = android.graphics.BlurMaskFilter(blurRadius, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
        canvas.drawBitmap(halfAlpha, 0f, 0f, blurPaint)
        val rendered = out.asImageBitmap().apply { prepareToDraw() }
        bitmaps.compareAndSet(clamped, null, out)
        cache.compareAndSet(clamped, null, rendered)
        return cache.get(clamped) ?: rendered
    }

    fun stepShader(
        step: Int,
        left: Float,
        top: Float,
        dstW: Float,
        dstH: Float,
    ): android.graphics.BitmapShader {
        val clamped = step.coerceIn(0, 8)
        shaders.get(clamped)?.let { return it }
        stepBitmap(clamped)
        val bmp = bitmaps.get(clamped) ?: sharpBitmap
        val matrix = android.graphics.Matrix().apply {
            setRectToRect(
                android.graphics.RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat()),
                android.graphics.RectF(left, top, left + dstW, top + dstH),
                android.graphics.Matrix.ScaleToFit.FILL,
            )
        }
        val shader = android.graphics.BitmapShader(
            bmp,
            android.graphics.Shader.TileMode.CLAMP,
            android.graphics.Shader.TileMode.CLAMP,
        ).apply { setLocalMatrix(matrix) }
        shaders.compareAndSet(clamped, null, shader)
        return shaders.get(clamped) ?: shader
    }
}

internal fun calculateWordOpacity(seq: Float, wordIndex: Int, isReducedMotion: Boolean): Float {
    if (isReducedMotion) return if (wordIndex == 0) 1f else 0f
    if (seq < LAUNCH_WORD_SEQUENCE_START_SECONDS) return 0f
    val wordTime = seq - LAUNCH_WORD_SEQUENCE_START_SECONDS
    val finalStart = LAUNCH_WORD_SLOT_SECONDS * (LAUNCH_WORD_COUNT - 1)
    val activeIndex = if (wordTime >= finalStart) LAUNCH_WORD_COUNT - 1 else floor(wordTime / LAUNCH_WORD_SLOT_SECONDS).toInt()
    if (wordIndex != activeIndex) return 0f
    val localSeconds = wordTime - LAUNCH_WORD_SLOT_SECONDS * activeIndex
    return when {
        localSeconds < LAUNCH_WORD_FADE_SECONDS -> (localSeconds / LAUNCH_WORD_FADE_SECONDS).coerceIn(0f, 1f)
        activeIndex == LAUNCH_WORD_COUNT - 1 || localSeconds <= LAUNCH_WORD_SLOT_SECONDS - LAUNCH_WORD_FADE_SECONDS -> 1f
        else -> 1f - ((localSeconds - LAUNCH_WORD_SLOT_SECONDS + LAUNCH_WORD_FADE_SECONDS) / LAUNCH_WORD_FADE_SECONDS).coerceIn(0f, 1f)
    }
}

internal fun calculateWordOffsetY(seq: Float, wordIndex: Int, isReducedMotion: Boolean): Float {
    if (isReducedMotion) return if (wordIndex == 0) 0f else 8f
    if (seq < LAUNCH_WORD_SEQUENCE_START_SECONDS) return 8f
    val wordTime = seq - LAUNCH_WORD_SEQUENCE_START_SECONDS
    val finalStart = LAUNCH_WORD_SLOT_SECONDS * (LAUNCH_WORD_COUNT - 1)
    val activeIndex = if (wordTime >= finalStart) LAUNCH_WORD_COUNT - 1 else floor(wordTime / LAUNCH_WORD_SLOT_SECONDS).toInt()
    if (wordIndex != activeIndex) return 8f
    val localSeconds = wordTime - LAUNCH_WORD_SLOT_SECONDS * activeIndex
    return when {
        localSeconds < LAUNCH_WORD_FADE_SECONDS -> 8f * (1f - easeOutCubic((localSeconds / LAUNCH_WORD_FADE_SECONDS).coerceIn(0f, 1f)))
        activeIndex == LAUNCH_WORD_COUNT - 1 || localSeconds <= LAUNCH_WORD_SLOT_SECONDS - LAUNCH_WORD_FADE_SECONDS -> 0f
        else -> -8f * easeInOut(((localSeconds - LAUNCH_WORD_SLOT_SECONDS + LAUNCH_WORD_FADE_SECONDS) / LAUNCH_WORD_FADE_SECONDS).coerceIn(0f, 1f))
    }
}

internal fun calculateWordState(
    seq: Float,
    wordIndex: Int,
    isReducedMotion: Boolean,
): Pair<Float, Float> = calculateWordOpacity(seq, wordIndex, isReducedMotion) to calculateWordOffsetY(seq, wordIndex, isReducedMotion)

@Composable
fun AnimatedAliflixHeatmapLogo(
    modifier: Modifier = Modifier,
) {
    val reducedMotion = remember { !ValueAnimator.areAnimatorsEnabled() }
    var startNanos by remember { mutableLongStateOf(0L) }
    var elapsedSeconds by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) return@LaunchedEffect
        while (isActive) {
            withFrameNanos { frameTimeNanos ->
                if (startNanos == 0L) {
                    startNanos = frameTimeNanos
                }
                elapsedSeconds = ((frameTimeNanos - startNanos) / 1_000_000_000.0).toFloat()
            }
        }
    }

    AliflixHeatmapLogo(
        timeSeconds = if (reducedMotion) 0f else elapsedSeconds,
        modifier = modifier,
    )
}

@Composable
fun AliflixHeatmapLogo(
    timeSeconds: Float,
    modifier: Modifier = Modifier,
) {
    val resources = LocalContext.current.resources
    val geometry = remember(resources) { AliflixLogoGeometry.load(resources) }
    val corePulseStops = remember { AliflixLaunchTheme.CorePulseColors.toTypedArray() }
    val heatStops = remember { AliflixLaunchTheme.HeatGradientColors.toTypedArray() }

    Box(
        modifier = modifier.drawWithCache {
            val unit = minOf(size.width, size.height)
            val left = (size.width - unit) / 2f
            val top = (size.height - unit) / 2f
            val scaleFactor = unit / AliflixLogoGeometry.VIEWBOX_SIZE
            val center = Offset(left + 50f * scaleFactor, top + 50f * scaleFactor)
            val logoPath = geometry.createCombinedLogoPath(unit, left, top)
            val heatBrush = Brush.linearGradient(
                colorStops = heatStops,
                start = Offset(left, top + unit),
                end = Offset(left + unit, top),
            )
            onDrawBehind {
                // Show the canonical three-color vector at every animation frame, not only at t=0.
                // Moving light effects below are translucent overlays, not replacement fills.
                geometry.draw(this, unit, left, top)
                if (timeSeconds <= 0f) return@onDrawBehind

                // Mathematical motion values from reference HTML, offset to the original
                // artwork's illuminated lilac phase without replacing its geometry.
                val t = (timeSeconds + 4.4f) * LAUNCH_LOGO_MOTION_RATE
                val sweepX = -104f + ((t * 24f) % 194f)
                val pulseX = -14f + ((t * 31f) % 148f)
                val pulseY = 87f - sin(t * 1.55f) * 15f
                val bandX = -50f + ((t * 27f) % 190f)
                val breathe = 1f + sin(t * 2.1f) * 0.065f

                // --- LAYER 1: Subtle moving glow over the canonical three flat colors ---
                clipPath(logoPath) {
                    withTransform({
                        translate(left = (sweepX - 4f) * scaleFactor, top = 0f)
                        rotate(degrees = -6f, pivot = center)
                    }) {
                        drawRect(
                            brush = heatBrush,
                            topLeft = Offset(left - 130f * scaleFactor, top - 25f * scaleFactor),
                            size = Size(280f * scaleFactor, 160f * scaleFactor),
                            alpha = 0.12f,
                        )
                    }

                    val glowPulseCenter = Offset(
                        left + (pulseX - 2f) * scaleFactor,
                        top + (pulseY + 1.5f) * scaleFactor,
                    )
                    val glowPulseRadius = 40f * (breathe + 0.05f) * scaleFactor
                    drawCircle(
                        brush = Brush.radialGradient(
                            colorStops = corePulseStops,
                            center = glowPulseCenter,
                            radius = maxOf(1f, glowPulseRadius),
                        ),
                        radius = maxOf(1f, glowPulseRadius),
                        center = glowPulseCenter,
                        alpha = 0.12f,
                    )
                }

                // --- LAYER 2: Preserve the original rear/front/dot colors beneath moving light ---
                clipPath(logoPath) {
                    // Main diagonal heat sweep
                    withTransform({
                        translate(left = sweepX * scaleFactor, top = 0f)
                        rotate(degrees = -6f, pivot = center)
                    }) {
                        drawRect(
                            brush = heatBrush,
                            topLeft = Offset(left - 130f * scaleFactor, top - 25f * scaleFactor),
                            size = Size(280f * scaleFactor, 160f * scaleFactor),
                            alpha = 0.16f,
                        )
                    }

                    // Main bright radial pulse
                    val mainPulseCenter = Offset(
                        left + pulseX * scaleFactor,
                        top + pulseY * scaleFactor,
                    )
                    val mainPulseRadius = 35f * breathe * scaleFactor
                    drawCircle(
                        brush = Brush.radialGradient(
                            colorStops = corePulseStops,
                            center = mainPulseCenter,
                            radius = maxOf(1f, mainPulseRadius),
                        ),
                        radius = maxOf(1f, mainPulseRadius),
                        center = mainPulseCenter,
                        alpha = 0.18f,
                    )
                }

                // --- LAYER 3: Travelling White/Lilac Hot Band (opacity ~0.31) ---
                clipPath(logoPath) {
                    withTransform({
                        translate(left = bandX * scaleFactor, top = 0f)
                        rotate(degrees = -18f, pivot = center)
                    }) {
                        drawRoundRect(
                            color = Color.White.copy(alpha = 0.304f),
                            topLeft = Offset(left - 44f * scaleFactor, top - 12f * scaleFactor),
                            size = Size(30f * scaleFactor, 145f * scaleFactor),
                            cornerRadius = CornerRadius(11f * scaleFactor, 11f * scaleFactor),
                        )
                    }
                }
            }
        },
    )
}
