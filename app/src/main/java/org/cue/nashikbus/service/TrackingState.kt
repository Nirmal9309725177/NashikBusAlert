package org.cue.nashikbus.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Process-wide state shown on the main screen. */
object TrackingState {
    private val runningFlow = MutableStateFlow(false)
    private val statusFlow = MutableStateFlow("")

    val running: StateFlow<Boolean> get() = runningFlow
    /** Last announcement spoken by the service (for sighted helpers; TalkBack users hear it by voice). */
    val lastAnnouncement: StateFlow<String> get() = statusFlow

    fun setRunning(value: Boolean) { runningFlow.value = value }
    fun setAnnouncement(text: String) { statusFlow.value = text }
}

