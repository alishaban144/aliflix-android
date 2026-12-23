package com.aliflix.tv

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import android.view.animation.PathInterpolator
import kotlin.math.min

/** The phone's poster reveal, camera pullback, wordmark and three-word sequence.
 * The artwork is rasterized once at a small size. Every frame uses only simple canvas transforms.
 */
internal class TvLaunchView(context: Context, private val done: () -> Unit) : View(context) {
    private val background = Color.rgb(7, 8, 12)
    private val white = Color.rgb(247, 245, 255)
    private val muted = Color.rgb(167, 171, 186)
    private val artwork = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888).apply {
        val logo = requireNotNull(context.getDrawable(R.drawable.aliflix_logo))
        logo.setBounds(0, 0, width, height)
        logo.draw(Canvas(this))
        prepareToDraw()
    }
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val words = arrayOf("MOVIES", "SERIES", "STORIES")
    private val rect = RectF()
    private val ease = PathInterpolator(.16f, 1f, .3f, 1f)
    private val cameraEase = PathInterpolator(.33f, 0f, .2f, 1f)
    private val layerEase = PathInterpolator(.22f, .61f, .36f, 1f)
    private val reduced = context.getSystemService(ActivityManager::class.java).let { manager ->
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        manager.isLowRamDevice || memory.totalMem < 1_250_000_000L || !ValueAnimator.areAnimatorsEnabled()
    }
    private var start = 0L
    private var finished = false
    private var lastFrame = 0L

    private fun progress(seconds: Float, begin: Float, duration: Float) = ((seconds - begin) / duration).coerceIn(0f, 1f)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = SystemClock.uptimeMillis()
        if (start == 0L) start = now
        // If a device cannot keep up, settle immediately instead of running a visibly choppy intro.
        if (lastFrame != 0L && now - lastFrame > 100 && now - start > 100 && !reduced) {
            start = now - 2_380
        }
        lastFrame = now
        val elapsed = (now - start) / 1000f
        val seconds = if (reduced) 2.38f else elapsed.coerceAtMost(2.38f)
        canvas.drawColor(background)
        val unit = min(width * .29f, height * .44f)
        val centerX = width * .5f
        val centerY = height * .40f
        val scale = 1f + 2.306f * (1f - ease.getInterpolation(progress(seconds, 0f, 1.6f)))
        val camera = 1.14f - .14f * cameraEase.getInterpolation(progress(seconds, 0f, 1.6f))
        canvas.save()
        canvas.scale(camera, camera, centerX, height * .5f)
        val logoSize = unit * scale
        rect.set(centerX - logoSize / 2, centerY - logoSize / 2, centerX + logoSize / 2, centerY + logoSize / 2)
        val reveal = progress(seconds, .2f, 1.05f)
        canvas.save()
        canvas.clipRect(rect.left, rect.top, rect.right, rect.top + rect.height() * layerEase.getInterpolation(reveal))
        imagePaint.alpha = (255 * progress(seconds, 0f, .32f)).toInt()
        canvas.drawBitmap(artwork, null, rect, imagePaint)
        canvas.restore()
        textPaint.color = white
        textPaint.alpha = (255 * layerEase.getInterpolation(progress(seconds, 0f, 1.05f))).toInt()
        textPaint.textSize = unit * .24f
        canvas.drawText("ALIFLIX", centerX, height * .69f, textPaint)
        val index = (seconds / .8f).toInt().coerceIn(0, words.lastIndex)
        val slotTime = seconds - index * .8f
        textPaint.color = muted
        textPaint.alpha = (255 * progress(slotTime, 0f, .10f)).toInt()
        textPaint.textSize = unit * .057f
        canvas.drawText(words[index], centerX, height * .76f + 7f * (1f - textPaint.alpha / 255f), textPaint)
        canvas.restore()
        if (elapsed < if (reduced) .15f else 2.38f) postInvalidateOnAnimation()
        else if (!finished) {
            finished = true
            // No expensive initialization competes with the launch frames.
            post(done)
        }
    }
}
