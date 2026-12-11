package com.aliflix.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Size
import coil.transform.Transformation
import com.aliflix.app.ui.theme.AliflixBackgroundBase
import kotlin.math.roundToInt

/**
 * The slice of the backdrop plane that the poster occupies, measured from the top of that plane.
 *
 * @param top where the band starts.
 * @param bottom the hero's lower edge, where the artwork must already be fully transparent.
 */
internal data class PosterBand(val top: Dp, val bottom: Dp) {
    val height: Dp get() = bottom - top
}

/**
 * Resolves where the poster sits inside a plane [planeHeight] tall.
 *
 * Both edges are clamped to the plane so a caller passing a hero measured inside an inset, or a
 * hero taller than the plane, still yields a band that is inside the plane and never inverted.
 * This keeps the artwork framed by the hero instead of cropping it to the entire screen.
 */
internal fun posterBand(planeHeight: Dp, posterTopInset: Dp, posterHeight: Dp): PosterBand {
    if (planeHeight <= 0.dp || planeHeight == Dp.Infinity) return PosterBand(0.dp, 0.dp)
    val top = posterTopInset.coerceIn(0.dp, planeHeight)
    val bottom = (top + posterHeight).coerceIn(top, planeHeight)
    return PosterBand(top = top, bottom = bottom)
}

/**
 * A stationary backdrop for a screen whose artwork must not move: it fills the plane it is given,
 * which is a sibling of the scrolling content rather than part of it. The sharp artwork fades into
 * the ambient plane BEFORE its lower edge, like a CSS alpha mask. A gradient starting below the
 * image cannot hide the discontinuity between two different crops. The status-bar inset contributes
 * to the frame height; artwork extends behind the status bar so it has no exposed top edge either.
 * No scroll offsets or gesture modifiers move this plane.
 *
 * Home and the movie/series details hero use [CinematicPosterPlane] instead, so their poster can
 * scroll away with the hero; this remains for a plane that has to stay put under scrolling content.
 */
@Composable
internal fun CinematicBackdrop(
    artwork: String?,
    modifier: Modifier = Modifier,
    posterTopInset: Dp = 0.dp,
    posterHeight: Dp = 0.dp,
) {
    Box(modifier.clipToBounds().background(AliflixBackgroundBase)) {
        if (artwork.isNullOrBlank()) return@Box
        BoxWithConstraints(Modifier.matchParentSize()) {
            CinematicPlane(artwork, posterBand(maxHeight, posterTopInset, posterHeight))
        }
    }
}

/**
 * The same three layers as [CinematicBackdrop], but sized by the caller's box instead of a
 * stationary full-screen plane, so a screen can host the artwork inside its scrolling content.
 *
 * Home draws this in the hero item rather than behind the list. The poster then occupies the hero
 * alone and travels with it, so scrolling down moves the artwork off the top and leaves the plain
 * Aliflix background underneath, instead of a second, unmoving copy of the same picture sitting
 * behind the rails. Nothing is drawn past the hero because the plane is bounded and clipped to it.
 *
 * @param planeAlpha crossfades two heroes while the pager is between pages; below 1 it is layered.
 */
@Composable
internal fun CinematicPosterPlane(
    artwork: String?,
    modifier: Modifier = Modifier,
    planeAlpha: Float = 1f,
) {
    Box(
        modifier
            .clipToBounds()
            .then(
                if (planeAlpha < 1f) Modifier.graphicsLayer { alpha = planeAlpha } else Modifier,
            ),
    ) {
        if (artwork.isNullOrBlank()) return@Box
        // Fill the bounded hero host directly without an extra BoxWithConstraints subcomposition.
        CinematicFullPlane(artwork)
    }
}

@Composable
private fun BoxScope.CinematicFullPlane(artwork: String) {
    AmbientArtworkLayer(artwork, Modifier.matchParentSize())
    Box(
        Modifier.matchParentSize().background(
            Brush.verticalGradient(
                0f to AliflixBackgroundBase.copy(alpha = 0.32f),
                0.60f to AliflixBackgroundBase.copy(alpha = 0.64f),
                1f to AliflixBackgroundBase,
            ),
        ),
    )
    AsyncImage(
        model = artwork,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .matchParentSize()
            .cinematicArtworkFade(),
    )
}

/**
 * The layers of one plane, drawn into the receiving [Box]: the defocused copy, the fixed tint and
 * the sharp crop. [band] locates the sharp crop, which is anchored to the box's top edge and runs
 * down to [PosterBand.bottom], so a status bar inset moves only where the artwork ends.
 */
@Composable
private fun BoxScope.CinematicPlane(artwork: String, band: PosterBand) {
    AmbientArtworkLayer(artwork, Modifier.matchParentSize())
    // One continuous, fixed tint keeps the ambient plane readable behind the whole page.
    Box(
        Modifier.matchParentSize().background(
            Brush.verticalGradient(
                0f to AliflixBackgroundBase.copy(alpha = 0.32f),
                0.60f to AliflixBackgroundBase.copy(alpha = 0.64f),
                1f to AliflixBackgroundBase,
            ),
        ),
    )

    if (band.height <= 0.dp) return
    AsyncImage(
        model = artwork,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .height(band.bottom)
            .cinematicArtworkFade(),
    )
}

/** Isolate DstIn so the mask removes only the artwork, never the ambient layer or page content. */
internal fun Modifier.cinematicArtworkFade(): Modifier = graphicsLayer {
    compositingStrategy = CompositingStrategy.Offscreen
}.drawWithCache {
    val mask = Brush.verticalGradient(
        0f to Color.White,
        0.40f to Color.White,
        0.60f to Color.White.copy(alpha = 0.74f),
        0.78f to Color.White.copy(alpha = 0.32f),
        0.92f to Color.White.copy(alpha = 0.06f),
        0.98f to Color.Transparent,
        1f to Color.Transparent,
    )
    // The palette scrim is strongest beneath the title, while the upper artwork stays clear.
    val readability = Brush.horizontalGradient(
        0f to AliflixBackgroundBase.copy(alpha = 0.16f),
        0.60f to Color.Transparent,
        1f to Color.Transparent,
    )
    onDrawWithContent {
        drawContent()
        drawRect(readability)
        drawRect(mask, blendMode = BlendMode.DstIn)
    }
}

/**
 * Builds the pre-blurred, tiny [ImageRequest] shared between cold-start prewarm and
 * [AmbientArtworkLayer] so no live GPU blur passes run per frame during exit or scroll.
 */
internal fun ambientArtworkImageRequest(context: Context, artwork: String): ImageRequest =
    ImageRequest.Builder(context)
        .data(artwork)
        .size(96, 96)
        .transformations(AmbientBlurTransformation)
        .crossfade(false)
        .build()

private object AmbientBlurTransformation : Transformation {
    override val cacheKey: String = "aliflix:ambient_blur_v1"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        var tempCopy: Bitmap? = null
        val src = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && input.config == Bitmap.Config.HARDWARE) {
            input.copy(Bitmap.Config.ARGB_8888, false)?.also { tempCopy = it } ?: return input
        } else {
            input
        }
        return try {
            val maxDim = maxOf(src.width, src.height).coerceAtLeast(1)
            val scale = minOf(1f, 96f / maxDim)
            val w = (src.width * scale).roundToInt().coerceAtLeast(1)
            val h = (src.height * scale).roundToInt().coerceAtLeast(1)
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(out).drawBitmap(
                src,
                null,
                android.graphics.Rect(0, 0, w, h),
                android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG),
            )
            val pixels = IntArray(w * h)
            out.getPixels(pixels, 0, w, 0, 0, w, h)
            val radius = (minOf(w, h) * 0.08f).roundToInt().coerceIn(3, 6)
            blurArgbPixels(pixels, w, h, radius, passes = 3)
            out.setPixels(pixels, 0, w, 0, 0, w, h)
            out
        } finally {
            tempCopy?.recycle()
        }
    }
}

/**
 * Separable sliding-window box blur with clamp-to-edge sampling and unbiased channel rounding.
 */
internal fun blurArgbPixels(
    pixels: IntArray,
    width: Int,
    height: Int,
    radius: Int,
    passes: Int = 3,
) {
    if (width <= 0 || height <= 0 || pixels.size < width * height || radius <= 0 || passes <= 0) return
    if (width == 1 && height == 1) return
    val div = radius * 2 + 1
    val halfDiv = radius
    val tmp = IntArray(width * height)
    repeat(passes) {
        for (y in 0 until height) {
            val rowOffset = y * width
            var aSum = 0
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val c = pixels[rowOffset + i.coerceIn(0, width - 1)]
                aSum += (c ushr 24) and 0xFF
                rSum += (c ushr 16) and 0xFF
                gSum += (c ushr 8) and 0xFF
                bSum += c and 0xFF
            }
            for (x in 0 until width) {
                tmp[rowOffset + x] = (((aSum + halfDiv) / div) shl 24) or
                    (((rSum + halfDiv) / div) shl 16) or
                    (((gSum + halfDiv) / div) shl 8) or
                    ((bSum + halfDiv) / div)
                if (x + 1 < width) {
                    val add = pixels[rowOffset + (x + radius + 1).coerceIn(0, width - 1)]
                    val sub = pixels[rowOffset + (x - radius).coerceIn(0, width - 1)]
                    aSum += ((add ushr 24) and 0xFF) - ((sub ushr 24) and 0xFF)
                    rSum += ((add ushr 16) and 0xFF) - ((sub ushr 16) and 0xFF)
                    gSum += ((add ushr 8) and 0xFF) - ((sub ushr 8) and 0xFF)
                    bSum += (add and 0xFF) - (sub and 0xFF)
                }
            }
        }
        for (x in 0 until width) {
            var aSum = 0
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val c = tmp[i.coerceIn(0, height - 1) * width + x]
                aSum += (c ushr 24) and 0xFF
                rSum += (c ushr 16) and 0xFF
                gSum += (c ushr 8) and 0xFF
                bSum += c and 0xFF
            }
            for (y in 0 until height) {
                pixels[y * width + x] = (((aSum + halfDiv) / div) shl 24) or
                    (((rSum + halfDiv) / div) shl 16) or
                    (((gSum + halfDiv) / div) shl 8) or
                    ((bSum + halfDiv) / div)
                if (y + 1 < height) {
                    val add = tmp[(y + radius + 1).coerceIn(0, height - 1) * width + x]
                    val sub = tmp[(y - radius).coerceIn(0, height - 1) * width + x]
                    aSum += ((add ushr 24) and 0xFF) - ((sub ushr 24) and 0xFF)
                    rSum += ((add ushr 16) and 0xFF) - ((sub ushr 16) and 0xFF)
                    gSum += ((add ushr 8) and 0xFF) - ((sub ushr 8) and 0xFF)
                    bSum += (add and 0xFF) - (sub and 0xFF)
                }
            }
        }
    }
}

/**
 * The defocused copy behind the sharp crop, pre-blurred off the Main thread once and cached in
 * memory so hero rendering and launch exit avoid running a live GPU blur pass per frame.
 */
@Composable
private fun AmbientArtworkLayer(artwork: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val blurredModel = remember(artwork, context) {
        ambientArtworkImageRequest(context, artwork)
    }
    AsyncImage(
        blurredModel,
        null,
        contentScale = ContentScale.Crop,
        modifier = modifier.graphicsLayer {
            scaleX = 1.34f
            scaleY = 1.34f
            alpha = 0.32f
        },
    )
}
