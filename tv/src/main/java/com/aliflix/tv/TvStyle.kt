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
import android.widget.TextView

internal object TvStyle {
    val background = Color.rgb(7, 8, 12)
    val panel = Color.rgb(19, 18, 30)
    val pinSurface = Color.rgb(24, 22, 38)
    val primary = Color.rgb(247, 245, 255)
    val secondary = Color.rgb(173, 171, 189)
    val purple = Color.rgb(190, 180, 255)
    val qrBackground = Color.rgb(198, 204, 214)
    val qrForeground = Color.rgb(10, 11, 16)

    fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density).toInt()

    fun text(context: Context, value: String, size: Float, bold: Boolean = false, color: Int = primary) =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    fun surface(context: Context, fill: Int = panel, border: Int = Color.rgb(46, 43, 62), radius: Int = 20) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(context, radius).toFloat()
            setStroke(dp(context, 1), border)
        }

    fun button(context: Context, title: String, action: () -> Unit) = Button(context).apply {
        text = title
        isAllCaps = false
        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        minHeight = dp(context, 50)
        minimumWidth = dp(context, 116)
        setPadding(dp(context, 24), dp(context, 10), dp(context, 24), dp(context, 10))
        // Strip Material default tint/foreground/elevation so TV focus never blooms solid white.
        backgroundTintList = null
        foreground = null
        stateListAnimator = null
        elevation = 0f
        setTextColor(
            ColorStateList(
                arrayOf(
                    intArrayOf(-android.R.attr.state_enabled),
                    intArrayOf(android.R.attr.state_focused),
                    intArrayOf(),
                ),
                intArrayOf(
                    Color.rgb(122, 120, 140),
                    Color.WHITE,
                    Color.rgb(232, 230, 244),
                ),
            ),
        )
        background = StateListDrawable().apply {
            addState(
                intArrayOf(-android.R.attr.state_enabled),
                surface(context, Color.rgb(22, 21, 32), Color.rgb(44, 42, 56), 13),
            )
            addState(
                intArrayOf(android.R.attr.state_focused),
                GradientDrawable().apply {
                    setColor(Color.rgb(74, 56, 148))
                    cornerRadius = dp(context, 13).toFloat()
                    setStroke(dp(context, 2), Color.rgb(206, 194, 255))
                },
            )
            addState(
                intArrayOf(),
                surface(context, Color.rgb(30, 28, 44), Color.rgb(72, 68, 102), 13),
            )
        }
        isFocusable = true
        id = View.generateViewId()
        setOnClickListener { action() }
    }
}
