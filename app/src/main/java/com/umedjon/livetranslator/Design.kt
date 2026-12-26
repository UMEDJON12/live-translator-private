package com.umedjon.livetranslator

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.Button

val Context.darkMode get() = when (value("theme")) {
    "light" -> false
    "dark" -> true
    else -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
}

class Palette(dark: Boolean) {
    private val night = dark
    private fun tone(day: String, dusk: String) = Color.parseColor(if (night) dusk else day)
    val canvas = tone("#F2F6F6","#0D1519")
    val card = tone("#FFFFFF","#172328")
    val ink = tone("#122F36","#F2F8F9")
    val muted = tone("#496168","#B3C7CC")
    val accent = tone("#00675E","#82DECC")
    val onAccent = tone("#FFFFFF","#083731")
    val tint = tone("#E0F4EF","#223D3D")
    val edge = tone("#D4E1E2","#33474B")
    val danger = tone("#A12737","#FFB4B7")
    val hero = intArrayOf(tone("#0A4947","#183E40"),tone("#12313D","#15292F"))
    val mint = Color.parseColor("#ACF2DD")
    val deep = Color.parseColor("#073930")
}

fun Context.surface(color: Int, radius: Int, edge: Int? = null) = GradientDrawable().apply {
    cornerRadius = dp(radius).toFloat()
    setColor(color)
    if (edge != null) setStroke(dp(1),edge)
}

fun Button.skin(fg: Int, bg: Int, centered: Boolean = false, radius: Int = 14) {
    isAllCaps = false
    minHeight = context.dp(52)
    minimumHeight = context.dp(52)
    minWidth = context.dp(48)
    textSize = 16f
    typeface = Typeface.create("sans-serif-medium",Typeface.NORMAL)
    letterSpacing = 0f
    gravity = Gravity.CENTER_VERTICAL or if (centered) Gravity.CENTER_HORIZONTAL else Gravity.START
    setPadding(context.dp(14),context.dp(12),context.dp(14),context.dp(12))
    setTextColor(fg)
    stateListAnimator = null
    backgroundTintList = null
    background = RippleDrawable(ColorStateList.valueOf((fg and 0xffffff) or 0x23000000),
        context.surface(bg,radius),context.surface(Color.WHITE,radius))
}

fun Button.symbol(id: Int, color: Int, end: Boolean = false) {
    val icon = context.getDrawable(id)!!.mutate().apply { setTint(color) }
    compoundDrawablePadding = context.dp(12)
    setCompoundDrawablesRelativeWithIntrinsicBounds(if (end) null else icon,null,if (end) icon else null,null)
}

fun State.indicator(): Int = Color.parseColor(when (this) {
    State.STOPPED -> "#C0D5D8"
    State.LIVE -> "#7FE5B7"
    State.WAITING, State.CONNECTING -> "#97D7FF"
    State.PAUSED, State.RETRY, State.QUOTA -> "#FFD28B"
    else -> "#FFB3BB"
})
