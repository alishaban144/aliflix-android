package com.aliflix.app.talk

// 22 seconds of speech plus 800 ms of pre-roll, at 16 kHz PCM16.
internal const val TALK_ACTIVITY_BYTES = 23 * 32_000

internal class TalkOpeningSpeech {
    private val pending = ArrayDeque<Pair<TalkInputTurnGate.Decision, Long>>()
    private var bytes = 0
    private var overflow = false

    fun offer(decision: TalkInputTurnGate.Decision, generation: Long) {
        if (overflow || pending.isEmpty() && !decision.start) return
        bytes += decision.frames.sumOf { it.size }
        if (bytes > TALK_ACTIVITY_BYTES || pending.size >= 720) {
            clear()
            overflow = true
            return
        }
        pending.addLast(decision to generation)
    }

    fun drain(): List<Pair<TalkInputTurnGate.Decision, Long>> = pending.toList().also { clear() }

    fun clear() {
        pending.clear()
        bytes = 0
        overflow = false
    }
}
