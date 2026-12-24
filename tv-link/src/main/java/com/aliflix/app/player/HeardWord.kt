package com.aliflix.app.player

data class HeardWord(
    val text: String,
    val start: Double,
    val end: Double,
    val endReliable: Boolean = true,
    val playedThrough: Double = end,
    val measuredEnd: Boolean = false,
    val startReliable: Boolean = true,
)

data class PlayedDialoguePcm(val start: Double, val frames: List<ShortArray>)

/** Optional logger hook so pure-Kotlin sync code runs cleanly in JVM tests, mobile, and TV. */
var audioSyncLogger: (String) -> Unit = {}
