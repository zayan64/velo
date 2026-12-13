package com.example.worker

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LiveDownloadProgress(
    val workId: String,
    val progressPercent: Float,
    val downloadedMb: Float,
    val totalMb: Float,
    val speed: String,
    val stage: String,
)

object DownloadProgressBus {
    private val _state = MutableStateFlow<LiveDownloadProgress?>(null)
    val state: StateFlow<LiveDownloadProgress?> = _state.asStateFlow()

    fun update(progress: LiveDownloadProgress) {
        _state.value = progress
    }

    fun clear(workId: String? = null) {
        if (workId == null || _state.value?.workId == workId) {
            _state.value = null
        }
    }
}
