package com.aliflix.tv

import android.content.Context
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
    val primary = Color.rgb(247, 245, 255)
    val secondary = Color.rgb(173, 171, 189)
    val purple = Color.rgb(190, 180, 255)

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
        setTextColor(primary)
        gravity = Gravity.CENTER
        minHeight = dp(context, 50)
        minimumWidth = dp(context, 112)
        setPadding(dp(context, 22), dp(context, 8), dp(context, 22), dp(context, 8))
        background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), surface(context, Color.rgb(28, 27, 38), Color.DKGRAY, 13))
            addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
                setColor(Color.rgb(99, 76, 182))
                cornerRadius = dp(context, 13).toFloat()
                setStroke(dp(context, 2), Color.WHITE)
            })
            addState(intArrayOf(), surface(context, Color.rgb(37, 34, 52), Color.rgb(78, 70, 105), 13))
        }
        isFocusable = true
        id = View.generateViewId()
        setOnClickListener { action() }
    }
}
