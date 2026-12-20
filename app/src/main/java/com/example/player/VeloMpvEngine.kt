package com.example.player

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.lang.ref.WeakReference

data class PlayerTelemetry(
    val sourceTitle: String = "",
    val sourceType: String = "",
    val isLive: Boolean = false,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isMuted: Boolean = false,
    val zapMs: Long = 0L,
    val bufferedSeconds: Float = 0f,
    val droppedFrames: Long = 0L,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val frameRate: Float = 0f,
    val hwdec: String = "—",
    val errorMessage: String? = null,
)

class VeloMpvEngine(context: Context) : MPVLib.EventObserver {
    private val appContext = context.applicationContext
    private var surfaceRef: WeakReference<Surface>? = null
    private var pendingStream: ResolvedStream? = null
    private var pendingStartClockMs: Long = 0L
    private var switchStartedElapsedMs: Long = 0L
    private var awaitingFirstFrame: Boolean = false
    private var surfaceAttached: Boolean = false
    private var released: Boolean = false

    private val _telemetry = MutableStateFlow(PlayerTelemetry())
    val telemetry: StateFlow<PlayerTelemetry> = _telemetry.asStateFlow()

    init {
        ensureMpvInitialized(appContext)
        MPVLib.addObserver(this)
    }

    fun onSurfaceCreated(surface: Surface) {
        surfaceRef = WeakReference(surface)
        if (!released && surface.isValid) {
            runCatching {
                MPVLib.attachSurface(surface)
                MPVLib.setPropertyString("vo", "gpu")
                MPVLib.setPropertyString("force-window", "yes")
            }
            surfaceAttached = true
            pendingStream?.let { stream ->
                val startClock = if (pendingStartClockMs > 0L) pendingStartClockMs else SystemClock.elapsedRealtime()
                pendingStream = null
                pendingStartClockMs = 0L
                loadNow(stream, startClock)
            }
        }
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        if (!released && width > 0 && height > 0) {
            runCatching {
                MPVLib.setPropertyString("android-surface-size", "${width}x${height}")
            }
        }
    }

    fun onSurfaceDestroyed() {
        surfaceAttached = false
        surfaceRef = null
        if (!released) {
            runCatching {
                MPVLib.setPropertyString("vo", "null")
                MPVLib.setPropertyString("force-window", "no")
                MPVLib.detachSurface()
            }
        }
    }

    fun play(resolved: ResolvedStream, startClockMs: Long = SystemClock.elapsedRealtime()) {
        if (released) return
        _telemetry.update {
            it.copy(
                sourceTitle = resolved.resolvedTitle,
                sourceType = resolved.mediaType.name,
                isLive = resolved.isLive,
                isBuffering = true,
                droppedFrames = 0L,
                errorMessage = null,
            )
        }
        if (!surfaceAttached) {
            pendingStream = resolved
            pendingStartClockMs = startClockMs
            return
        }
        loadNow(resolved, startClockMs)
    }

    private fun loadNow(resolved: ResolvedStream, startClockMs: Long) {
        switchStartedElapsedMs = startClockMs
        awaitingFirstFrame = true

        runCatching {
            // Reset any previous external audio track
            MPVLib.setPropertyString("audio-files", "")

            // Apply custom HTTP headers if provided by IPTV source
            if (resolved.source.headers.isNotEmpty()) {
                val headerFields = resolved.source.headers.entries.joinToString(",") { "${it.key}: ${it.value}" }
                MPVLib.setPropertyString("http-header-fields", headerFields)
            } else {
                MPVLib.setPropertyString("http-header-fields", "")
            }

            // Load main video/stream URL immediately (replaces current stream on hot decoder)
            MPVLib.command(arrayOf("loadfile", resolved.videoUrl, "replace"))

            // Attach separate YouTube original M4A audio track if present
            val audioUrl = resolved.audioUrl
            if (!audioUrl.isNullOrBlank()) {
                MPVLib.command(arrayOf("audio-add", audioUrl, "select"))
            }

            MPVLib.setPropertyBoolean("pause", false)
        }.onFailure { err ->
            awaitingFirstFrame = false
            _telemetry.update {
                it.copy(
                    isBuffering = false,
                    isPlaying = false,
                    errorMessage = err.message ?: "mpv failed to load stream",
                )
            }
        }
    }

    fun togglePlayPause() {
        if (released) return
        runCatching {
            val paused = MPVLib.getPropertyBoolean("pause") ?: false
            MPVLib.setPropertyBoolean("pause", !paused)
            _telemetry.update { it.copy(isPlaying = paused) }
        }
    }

    fun toggleMute() {
        if (released) return
        runCatching {
            val muted = MPVLib.getPropertyBoolean("mute") ?: false
            MPVLib.setPropertyBoolean("mute", !muted)
            _telemetry.update { it.copy(isMuted = !muted) }
        }
    }

    fun refreshLiveTelemetry() {
        if (released) return
        runCatching {
            val paused = MPVLib.getPropertyBoolean("pause") ?: true
            val coreIdle = MPVLib.getPropertyBoolean("core-idle") ?: false
            val cachePaused = MPVLib.getPropertyBoolean("paused-for-cache") ?: false
            val cacheSec = (MPVLib.getPropertyDouble("demuxer-cache-duration") ?: 0.0).toFloat()
            val drops = (MPVLib.getPropertyInt("frame-drop-count") ?: 0).toLong()
            val w = MPVLib.getPropertyInt("video-params/w") ?: 0
            val h = MPVLib.getPropertyInt("video-params/h") ?: 0
            val fps = (MPVLib.getPropertyDouble("container-fps") ?: 0.0).toFloat()
            val hw = MPVLib.getPropertyString("hwdec-current").orEmpty().ifBlank { "sw" }

            if (fps > 0f) applySurfaceFrameRate(fps)

            _telemetry.update {
                it.copy(
                    isPlaying = !paused && !coreIdle,
                    isBuffering = cachePaused,
                    bufferedSeconds = cacheSec.coerceAtLeast(0f),
                    droppedFrames = drops.coerceAtLeast(0L),
                    videoWidth = w,
                    videoHeight = h,
                    frameRate = fps,
                    hwdec = hw,
                )
            }
        }
    }

    fun release() {
        released = true
        MPVLib.removeObserver(this)
        runCatching {
            MPVLib.command(arrayOf("stop"))
        }
        onSurfaceDestroyed()
    }

    override fun eventProperty(property: String) = Unit

    override fun eventProperty(property: String, value: Long) {
        if (property == "frame-drop-count") {
            _telemetry.update { it.copy(droppedFrames = value.coerceAtLeast(0L)) }
        }
    }

    override fun eventProperty(property: String, value: Boolean) {
        when (property) {
            "paused-for-cache" -> _telemetry.update { it.copy(isBuffering = value) }
            "pause" -> _telemetry.update { it.copy(isPlaying = !value) }
            "mute" -> _telemetry.update { it.copy(isMuted = value) }
        }
    }

    override fun eventProperty(property: String, value: String) {
        if (property == "hwdec-current") {
            _telemetry.update { it.copy(hwdec = value.ifBlank { "sw" }) }
        }
    }

    override fun eventProperty(property: String, value: Double) {
        if (property == "demuxer-cache-duration") {
            _telemetry.update { it.copy(bufferedSeconds = value.toFloat().coerceAtLeast(0f)) }
        }
    }

    override fun event(eventId: Int) {
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED,
            MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG,
            -> {
                if (awaitingFirstFrame && switchStartedElapsedMs > 0L) {
                    val elapsed = (SystemClock.elapsedRealtime() - switchStartedElapsedMs).coerceAtLeast(0L)
                    awaitingFirstFrame = false
                    _telemetry.update {
                        it.copy(
                            zapMs = elapsed,
                            isBuffering = false,
                            isPlaying = true,
                            errorMessage = null,
                        )
                    }
                }
            }

            MPVLib.MpvEvent.MPV_EVENT_END_FILE -> {
                if (awaitingFirstFrame) {
                    awaitingFirstFrame = false
                    _telemetry.update {
                        it.copy(
                            isBuffering = false,
                            isPlaying = false,
                        )
                    }
                }
            }
        }
    }

    private fun applySurfaceFrameRate(fps: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val surface = surfaceRef?.get() ?: return
            if (surface.isValid) {
                runCatching {
                    surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                }
            }
        }
    }

    companion object {
        @Volatile
        private var initialized = false

        @Synchronized
        private fun ensureMpvInitialized(context: Context) {
            if (initialized) return
            MPVLib.create(context.applicationContext)

            // Video output & hardware decode with seamless software fallback
            MPVLib.setOptionString("vo", "null")
            MPVLib.setOptionString("gpu-context", "android")
            MPVLib.setOptionString("hwdec", "auto-safe")
            MPVLib.setOptionString("hwdec-codecs", "h264,hevc,vp8,vp9,av1,mpeg2video,mpeg4")
            MPVLib.setOptionString("ao", "opensles")
            MPVLib.setOptionString("profile", "fast")
            MPVLib.setOptionString("keep-open", "yes")
            MPVLib.setOptionString("idle", "yes")

            // Network resilience & aggressive cache for smooth IPTV/YouTube streaming
            MPVLib.setOptionString("cache", "yes")
            MPVLib.setOptionString("demuxer-max-bytes", "64MiB")
            MPVLib.setOptionString("demuxer-max-back-bytes", "32MiB")
            MPVLib.setOptionString("demuxer-readahead-secs", "20")
            MPVLib.setOptionString("network-timeout", "10")
            MPVLib.setOptionString("hls-bitrate", "max")
            MPVLib.setOptionString(
                "stream-lavf-o",
                "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5",
            )
            MPVLib.setOptionString("tls-verify", "no")

            MPVLib.init()

            // Observe key properties for real-time HUD telemetry
            MPVLib.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            MPVLib.observeProperty("mute", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            MPVLib.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            MPVLib.observeProperty("frame-drop-count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
            MPVLib.observeProperty("demuxer-cache-duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            MPVLib.observeProperty("hwdec-current", MPVLib.MpvFormat.MPV_FORMAT_STRING)

            initialized = true
        }
    }
}
