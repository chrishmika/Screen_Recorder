package com.swiftrec.recorder.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class CaptureStatus {
    IDLE,
    RECORDING,
    PAUSED
}

data class RecorderUiState(
    val status: CaptureStatus = CaptureStatus.IDLE,
    val elapsedMs: Long = 0L,
    val lastError: String? = null
)

object RecorderState {
    private val _state = MutableStateFlow(RecorderUiState())
    val state: StateFlow<RecorderUiState> = _state.asStateFlow()

    val isActive: Boolean
        get() = _state.value.status != CaptureStatus.IDLE

    val isPaused: Boolean
        get() = _state.value.status == CaptureStatus.PAUSED

    fun update(status: CaptureStatus, elapsedMs: Long = _state.value.elapsedMs, error: String? = null) {
        _state.value = RecorderUiState(status = status, elapsedMs = elapsedMs, lastError = error)
    }
}
