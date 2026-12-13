package com.example.worker

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LiveDownloadProgress(
    val workId: String = "",
    val progress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedText: String = "",
    val etaSeconds: Long = -1L,
    val stage: String = "Downloading"
)

object DownloadProgressBus {
    private val _state = MutableStateFlow<LiveDownloadProgress?>(null)
    val state: StateFlow<LiveDownloadProgress?> = _state.asStateFlow()

    fun update(progress: LiveDownloadProgress) {
        _state.value = progress
    }

    fun clear() {
        _state.value = null
    }
}
