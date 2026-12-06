package com.aliflix.app.talk

/** Holds reply messages for one microphone turn until Gemini supplies its input transcript. */
internal class TalkUnconfirmedSpeech<T> {
    private val frames = mutableListOf<T>()
    private var size = 0
    private var overflow = false
    var waiting = false
        private set
    var abandoned = false
        private set
    val blocksOutput get() = waiting || abandoned

    fun begin() {
        reset()
        waiting = true
    }

    fun hold(frame: T, weight: Int) {
        if (!waiting || overflow) return
        if (frames.size >= 160 || size + weight > 960_000) {
            discardFrames()
            overflow = true
            return
        }
        frames.add(frame)
        size += weight
    }

    fun confirm(): List<T> {
        val ready = frames.toList()
        reset()
        return ready
    }

    fun discardFrames() {
        frames.clear()
        size = 0
        overflow = false
    }

    fun abandon() {
        reset()
        abandoned = true
    }

    fun reset() {
        waiting = false
        abandoned = false
        discardFrames()
    }
}
