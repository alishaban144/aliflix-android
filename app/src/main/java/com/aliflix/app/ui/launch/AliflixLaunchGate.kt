package com.aliflix.app.ui.launch

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Coordinates non-essential background/store/sync initialization around cold app launch
 * so the startup animation renders at full frame rate even on older hardware. */
internal object AliflixLaunchGate {
    private enum class LaunchState {
        IDLE,
        ARMED,
        LAUNCHING,
        COMPLETE,
    }

    private val state = MutableStateFlow(LaunchState.IDLE)

    fun armColdLaunch() {
        state.compareAndSet(LaunchState.IDLE, LaunchState.ARMED)
    }

    fun beginLaunch() {
        state.value = LaunchState.LAUNCHING
    }

    fun markComplete() {
        state.value = LaunchState.COMPLETE
    }

    internal fun resetIdleForTest() {
        state.value = LaunchState.IDLE
    }

    fun isLaunching(): Boolean =
        state.value == LaunchState.ARMED || state.value == LaunchState.LAUNCHING

    suspend fun awaitLaunchComplete(
        timeoutMs: Long = 3_500L,
        armTimeoutMs: Long = 600L,
    ) {
        if (state.value == LaunchState.ARMED) {
            withTimeoutOrNull(armTimeoutMs) {
                state.first { it != LaunchState.ARMED }
            }
            if (state.compareAndSet(LaunchState.ARMED, LaunchState.COMPLETE)) {
                return
            }
        }
        if (state.value != LaunchState.LAUNCHING) return
        withTimeoutOrNull(timeoutMs) {
            state.first { it == LaunchState.COMPLETE || it == LaunchState.IDLE }
        }
        // Always release on timeout so background work can never stay permanently blocked.
        state.compareAndSet(LaunchState.LAUNCHING, LaunchState.COMPLETE)
    }
}
