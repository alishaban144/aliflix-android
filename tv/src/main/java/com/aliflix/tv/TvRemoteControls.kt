@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.Player
import java.util.Locale

/** Remote-focusable controls. All playback commands operate on the TV player. */
internal class TvRemoteControls(
    context: Context,
    title: String,
    private val player: Player,
    private val onSync: () -> Unit,
    private val onInteraction: () -> Unit,
) : LinearLayout(context) {
    private val titleView = text(title, 23f, true)
    private val time = text("", 15f)
    private val status = text("", 15f)
    private val seek = SeekBar(context)
    private val controls = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val playButton: Button
    private val syncButton: Button

    init {
        orientation = VERTICAL
        setPadding(dp(42), dp(24), dp(42), dp(30))
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, Color.argb(235, 12, 12, 19), Color.rgb(12, 12, 19)))
        addView(titleView, LayoutParams(-1, -2))
        seek.max = 1000
        seek.keyProgressIncrement = 10
        seek.isFocusable = true
        seek.contentDescription = "Playback position"
        seek.progressTintList = ColorStateList.valueOf(Color.rgb(188, 165, 255))
        seek.thumbTintList = seek.progressTintList
        seek.setOnKeyListener { _, _, _ -> onInteraction(); false }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && player.duration > 0) {
                    player.seekTo(player.duration * progress / seek.max)
                    onInteraction()
                }
            }
            override fun onStartTrackingTouch(view: SeekBar) = Unit
            override fun onStopTrackingTouch(view: SeekBar) = Unit
        })
        addView(seek, LayoutParams(-1, dp(36)))
        addView(time, LayoutParams(-1, -2))
        val rewind = button("−15s") { seekBy(-15_000) }
        playButton = button("Pause") { if (player.playWhenReady) player.pause() else player.play() }
        val forward = button("+15s") { seekBy(15_000) }
        syncButton = button("Sync subtitles", onSync)
        listOf(rewind, playButton, forward, syncButton).forEach {
            controls.addView(it, LayoutParams(-2, dp(48)).apply { marginEnd = dp(12) })
        }
        addView(controls, LayoutParams(-1, -2).apply { topMargin = dp(14) })
        addView(status, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        status.visibility = View.GONE
        visibility = View.GONE
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun text(value: String, size: Float, bold: Boolean = false) = TextView(context).apply {
        text = value; textSize = size; setTextColor(Color.WHITE)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private fun button(label: String, action: () -> Unit) = Button(context).apply {
        text = label; isAllCaps = false; textSize = 16f; setTextColor(Color.WHITE)
        setPadding(dp(18), 0, dp(18), 0)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(Color.rgb(104, 76, 195), Color.WHITE))
            addState(intArrayOf(), shape(Color.rgb(47, 42, 64), Color.rgb(88, 81, 113)))
        }
        setOnKeyListener { _, _, _ -> onInteraction(); false }
        setOnClickListener { onInteraction(); action() }
    }
    private fun shape(fill: Int, border: Int) = GradientDrawable().apply {
        setColor(fill); setStroke(dp(2), border); cornerRadius = dp(12).toFloat()
    }
    private fun format(ms: Long): String {
        val seconds = ms.coerceAtLeast(0) / 1000
        return if (seconds >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
    }

    fun seekBy(delta: Long) {
        val limit = player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        player.seekTo((player.currentPosition + delta).coerceIn(0, limit))
    }

    fun update(hasCaptions: Boolean, syncStatus: String, syncing: Boolean) {
        val duration = player.duration
        seek.isEnabled = duration > 0
        seek.progress = if (duration > 0) (player.currentPosition * 1000 / duration).toInt().coerceIn(0, 1000) else 0
        time.text = if (duration > 0) "${format(player.currentPosition)}  /  ${format(duration)}" else format(player.currentPosition)
        playButton.text = if (player.playWhenReady) "Pause" else "Play"
        playButton.contentDescription = playButton.text
        syncButton.visibility = if (hasCaptions) View.VISIBLE else View.GONE
        syncButton.isEnabled = !syncing
        status.text = syncStatus
        status.visibility = if (syncStatus.isBlank()) View.GONE else View.VISIBLE
    }

    fun focusPlaybackButton() = playButton.requestFocus()
}
