package com.example.ui

import android.app.Application
import android.os.SystemClock
import android.view.SurfaceView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.player.PlayerTelemetry
import com.example.player.StreamResolver
import com.example.player.StreamSource
import com.example.player.StreamType
import com.example.player.VeloPlayerEngine
import com.example.player.deriveStreamLabel
import com.example.player.detectStreamType
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

data class WatchUiState(
    val urlInput: String = "",
    val channelFilter: String = "",
    val channels: List<StreamSource> = emptyList(),
    val activeChannelIndex: Int = -1,
    val isResolving: Boolean = false,
    val resolveError: String? = null,
    val showHud: Boolean = false,
    val isFullscreen: Boolean = false,
    val telemetry: PlayerTelemetry = PlayerTelemetry(),
)

class WatchViewModel(application: Application) : AndroidViewModel(application) {
    private val resolver = StreamResolver()
    private val engine = VeloPlayerEngine(application)

    private val _uiState = MutableStateFlow(WatchUiState())
    val uiState: StateFlow<WatchUiState> = _uiState.asStateFlow()

    private var playJob: Job? = null

    init {
        viewModelScope.launch {
            engine.telemetry.collect { metrics ->
                _uiState.update { it.copy(telemetry = metrics) }
            }
        }
        viewModelScope.launch {
            while (isActive) {
                if (_uiState.value.activeChannelIndex >= 0) {
                    engine.refreshLiveTelemetry()
                }
                delay(350L)
            }
        }
    }

    fun onUrlChanged(newUrl: String) {
        _uiState.update { it.copy(urlInput = newUrl, resolveError = null) }
    }

    fun onChannelFilterChanged(query: String) {
        _uiState.update { it.copy(channelFilter = query) }
    }

    fun clearUrl() {
        _uiState.update { it.copy(urlInput = "", resolveError = null) }
    }

    fun addAndPlayUrl() {
        val raw = _uiState.value.urlInput.trim()
        if (raw.isBlank()) {
            _uiState.update { it.copy(resolveError = "Paste a YouTube, .m3u, .m3u8, .mpd, or video URL.") }
            return
        }

        val detectedType = detectStreamType(raw)
        if (detectedType == StreamType.PLAYLIST) {
            loadPlaylist(raw)
            return
        }

        val existingIndex = _uiState.value.channels.indexOfFirst { it.url == raw }
        if (existingIndex >= 0) {
            _uiState.update { it.copy(urlInput = "", resolveError = null) }
            playChannel(existingIndex)
            return
        }

        val source = StreamSource(
            id = UUID.randomUUID().toString(),
            title = deriveStreamLabel(raw),
            url = raw,
            type = detectedType,
        )
        val newIndex = _uiState.value.channels.size
        _uiState.update {
            it.copy(
                urlInput = "",
                channels = it.channels + source,
                resolveError = null,
            )
        }
        playChannel(newIndex)
    }

    private fun loadPlaylist(url: String) {
        playJob?.cancel()
        _uiState.update {
            it.copy(
                urlInput = "",
                isResolving = true,
                resolveError = null,
            )
        }
        playJob = viewModelScope.launch {
            val result = resolver.fetchPlaylist(url)
            result.fold(
                onSuccess = { parsedChannels ->
                    _uiState.update {
                        it.copy(
                            channels = parsedChannels,
                            channelFilter = "",
                            activeChannelIndex = -1,
                            isResolving = false,
                            resolveError = null,
                        )
                    }
                    if (parsedChannels.isNotEmpty()) {
                        playChannel(0)
                    }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            isResolving = false,
                            resolveError = error.message?.take(160) ?: "Could not load M3U playlist",
                        )
                    }
                },
            )
        }
    }

    fun playChannel(index: Int) {
        val channels = _uiState.value.channels
        if (index !in channels.indices) return
        val source = channels[index]
        val startClockMs = SystemClock.elapsedRealtime()

        playJob?.cancel()
        _uiState.update {
            it.copy(
                activeChannelIndex = index,
                isResolving = true,
                resolveError = null,
            )
        }

        playJob = viewModelScope.launch {
            val result = resolver.resolve(source)
            result.fold(
                onSuccess = { resolved ->
                    _uiState.update { state ->
                        val updatedChannels = state.channels.toMutableList()
                        if (index in updatedChannels.indices) {
                            updatedChannels[index] = resolved.source
                        }
                        state.copy(
                            channels = updatedChannels,
                            isResolving = false,
                            resolveError = null,
                        )
                    }
                    engine.play(resolved, startClockMs)
                    prewarmAdjacent(index)
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            isResolving = false,
                            resolveError = error.message?.take(160) ?: "Could not resolve stream URL",
                        )
                    }
                },
            )
        }
    }

    fun nextChannel() {
        val size = _uiState.value.channels.size
        if (size <= 1) return
        playChannel((_uiState.value.activeChannelIndex + 1).mod(size))
    }

    fun prevChannel() {
        val size = _uiState.value.channels.size
        if (size <= 1) return
        playChannel((_uiState.value.activeChannelIndex - 1).mod(size))
    }

    fun removeChannel(id: String) {
        val state = _uiState.value
        val idx = state.channels.indexOfFirst { it.id == id }
        if (idx < 0) return
        val updated = state.channels.filterNot { it.id == id }
        val nextActive = when {
            updated.isEmpty() -> -1
            idx == state.activeChannelIndex -> 0
            idx < state.activeChannelIndex -> state.activeChannelIndex - 1
            else -> state.activeChannelIndex
        }
        _uiState.update { it.copy(channels = updated, activeChannelIndex = nextActive) }
        when {
            updated.isEmpty() -> {
                playJob?.cancel()
                engine.stop()
            }
            idx == state.activeChannelIndex -> playChannel(nextActive)
        }
    }

    fun clearQueue() {
        playJob?.cancel()
        engine.stop()
        _uiState.update { it.copy(channels = emptyList(), activeChannelIndex = -1, channelFilter = "") }
    }

    fun togglePlayPause() = engine.togglePlayPause()

    fun seekTo(seconds: Double) = engine.seekTo(seconds)

    fun seekRelative(deltaSeconds: Double) = engine.seekRelative(deltaSeconds)

    fun setSpeed(rate: Double) = engine.setSpeed(rate)

    fun toggleMute() = engine.toggleMute()

    fun cycleAspectMode() = engine.cycleAspectMode()

    fun toggleHud() {
        _uiState.update { it.copy(showHud = !it.showHud) }
    }

    fun setFullscreen(enabled: Boolean) {
        _uiState.update { it.copy(isFullscreen = enabled) }
    }

    fun toggleFullscreen() {
        _uiState.update { it.copy(isFullscreen = !it.isFullscreen) }
    }

    fun attachSurfaceView(surfaceView: SurfaceView) = engine.attachSurfaceView(surfaceView)

    fun detachSurfaceView(surfaceView: SurfaceView) = engine.detachSurfaceView(surfaceView)

    private fun prewarmAdjacent(currentIndex: Int) {
        val channels = _uiState.value.channels
        if (channels.size <= 1) return
        val nextIndex = (currentIndex + 1).mod(channels.size)
        val candidate = channels[nextIndex]
        if (candidate.type == StreamType.YOUTUBE && resolver.getCached(candidate.url) == null) {
            viewModelScope.launch {
                runCatching { resolver.resolve(candidate) }
            }
        }
    }

    override fun onCleared() {
        engine.release()
        super.onCleared()
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as Application
                WatchViewModel(app)
            }
        }
    }
}
