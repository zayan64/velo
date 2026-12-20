package com.example.player

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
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
    val positionSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val speed: Double = 1.0,
    val volume: Int = 100,
    val aspectMode: AspectMode = AspectMode.FIT,
    val hwDecodeEnabled: Boolean = true,
    val zapMs: Long = 0L,
    val bufferedSeconds: Float = 0f,
    val droppedFrames: Long = 0L,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val frameRate: Float = 0f,
    val hwdec: String = "—",
    val errorMessage: String? = null,
)

class VeloMpvEngine(context: Context) : MPV.EventObserver {
    private val appContext = context.applicationContext
    private val mpv: MPV = ensureMpvInitialized(appContext)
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
        mpv.addObserver(this)
    }

    fun onSurfaceCreated(surface: Surface) {
        surfaceRef = WeakReference(surface)
        if (!released && surface.isValid) {
            runCatching {
                mpv.attachSurface(surface)
                mpv.setPropertyString("vo", "gpu")
                mpv.setPropertyString("force-window", "yes")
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
                mpv.setPropertyString("android-surface-size", "${width}x${height}")
            }
        }
    }

    fun onSurfaceDestroyed() {
        surfaceAttached = false
        surfaceRef = null
        if (!released) {
            runCatching {
                mpv.setPropertyString("vo", "null")
                mpv.setPropertyString("force-window", "no")
                mpv.detachSurface()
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
                positionSec = 0.0,
                durationSec = 0.0,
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
            mpv.setPropertyString("audio-files", "")

            if (resolved.source.headers.isNotEmpty()) {
                val headerFields = resolved.source.headers.entries.joinToString(",") { "${it.key}: ${it.value}" }
                mpv.setPropertyString("http-header-fields", headerFields)
            } else {
                mpv.setPropertyString("http-header-fields", "")
            }

            mpv.command("loadfile", resolved.videoUrl, "replace")

            val audioUrl = resolved.audioUrl
            if (!audioUrl.isNullOrBlank()) {
                mpv.command("audio-add", audioUrl, "select")
            }

            mpv.setPropertyDouble("speed", _telemetry.value.speed)
            mpv.setPropertyInt("volume", _telemetry.value.volume)
            mpv.setPropertyBoolean("pause", false)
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
            val paused = mpv.getPropertyBoolean("pause") ?: false
            mpv.setPropertyBoolean("pause", !paused)
            _telemetry.update { it.copy(isPlaying = paused) }
        }
    }

    fun seekTo(seconds: Double) {
        if (released) return
        val clamped = seconds.coerceAtLeast(0.0)
        runCatching {
            mpv.command("seek", clamped.toString(), "absolute")
            _telemetry.update { it.copy(positionSec = clamped) }
        }
    }

    fun seekRelative(deltaSeconds: Double) {
        if (released) return
        val duration = _telemetry.value.durationSec
        val target = (_telemetry.value.positionSec + deltaSeconds).let { pos ->
            if (duration > 0.0) pos.coerceIn(0.0, duration) else pos.coerceAtLeast(0.0)
        }
        runCatching {
            mpv.command("seek", deltaSeconds.toString(), "relative")
            _telemetry.update { it.copy(positionSec = target) }
        }
    }

    fun setSpeed(rate: Double) {
        if (released) return
        val clamped = rate.coerceIn(0.25, 4.0)
        runCatching {
            mpv.setPropertyDouble("speed", clamped)
            _telemetry.update { it.copy(speed = clamped) }
        }
    }

    fun setVolume(percent: Int) {
        if (released) return
        val clamped = percent.coerceIn(0, 200)
        runCatching {
            mpv.setPropertyInt("volume", clamped)
            if (clamped > 0 && _telemetry.value.isMuted) {
                mpv.setPropertyBoolean("mute", false)
            }
            _telemetry.update {
                it.copy(
                    volume = clamped,
                    isMuted = if (clamped == 0) true else if (it.isMuted) false else it.isMuted,
                )
            }
        }
    }

    fun toggleMute() {
        if (released) return
        runCatching {
            val muted = mpv.getPropertyBoolean("mute") ?: false
            mpv.setPropertyBoolean("mute", !muted)
            _telemetry.update { it.copy(isMuted = !muted) }
        }
    }

    fun cycleAspectMode(): AspectMode {
        val modes = AspectMode.entries
        val next = modes[(_telemetry.value.aspectMode.ordinal + 1).mod(modes.size)]
        setAspectMode(next)
        return next
    }

    fun setAspectMode(mode: AspectMode) {
        if (released) return
        runCatching {
            when (mode) {
                AspectMode.FIT -> {
                    mpv.setPropertyString("video-aspect-override", "-1")
                    mpv.setPropertyString("keepaspect", "yes")
                    mpv.setPropertyDouble("panscan", 0.0)
                }
                AspectMode.FILL -> {
                    mpv.setPropertyString("video-aspect-override", "-1")
                    mpv.setPropertyString("keepaspect", "yes")
                    mpv.setPropertyDouble("panscan", 1.0)
                }
                AspectMode.RATIO_16_9 -> {
                    mpv.setPropertyString("video-aspect-override", "16:9")
                    mpv.setPropertyString("keepaspect", "yes")
                    mpv.setPropertyDouble("panscan", 0.0)
                }
                AspectMode.RATIO_4_3 -> {
                    mpv.setPropertyString("video-aspect-override", "4:3")
                    mpv.setPropertyString("keepaspect", "yes")
                    mpv.setPropertyDouble("panscan", 0.0)
                }
                AspectMode.STRETCH -> {
                    mpv.setPropertyString("video-aspect-override", "-1")
                    mpv.setPropertyString("keepaspect", "no")
                    mpv.setPropertyDouble("panscan", 0.0)
                }
            }
            _telemetry.update { it.copy(aspectMode = mode) }
        }
    }

    fun toggleHwDecode() {
        if (released) return
        val nextEnabled = !_telemetry.value.hwDecodeEnabled
        runCatching {
            mpv.setPropertyString("hwdec", if (nextEnabled) "auto-safe" else "no")
            _telemetry.update { it.copy(hwDecodeEnabled = nextEnabled) }
        }
    }

    fun refreshLiveTelemetry() {
        if (released) return
        runCatching {
            val paused = mpv.getPropertyBoolean("pause") ?: true
            val coreIdle = mpv.getPropertyBoolean("core-idle") ?: false
            val cachePaused = mpv.getPropertyBoolean("paused-for-cache") ?: false
            val pos = mpv.getPropertyDouble("time-pos") ?: _telemetry.value.positionSec
            val dur = mpv.getPropertyDouble("duration") ?: _telemetry.value.durationSec
            val cacheSec = (mpv.getPropertyDouble("demuxer-cache-duration") ?: 0.0).toFloat()
            val drops = (mpv.getPropertyInt("frame-drop-count") ?: 0).toLong()
            val w = mpv.getPropertyInt("video-params/w") ?: 0
            val h = mpv.getPropertyInt("video-params/h") ?: 0
            val fps = (mpv.getPropertyDouble("container-fps") ?: 0.0).toFloat()
            val hw = mpv.getPropertyString("hwdec-current").orEmpty().ifBlank { "sw" }

            if (fps > 0f) applySurfaceFrameRate(fps)

            _telemetry.update {
                it.copy(
                    isPlaying = !paused && !coreIdle,
                    isBuffering = cachePaused,
                    positionSec = pos.coerceAtLeast(0.0),
                    durationSec = dur.coerceAtLeast(0.0),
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
        mpv.removeObserver(this)
        runCatching {
            mpv.command("stop")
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
        when (property) {
            "demuxer-cache-duration" -> _telemetry.update { it.copy(bufferedSeconds = value.toFloat().coerceAtLeast(0f)) }
            "time-pos" -> _telemetry.update { it.copy(positionSec = value.coerceAtLeast(0.0)) }
            "duration" -> _telemetry.update { it.copy(durationSec = value.coerceAtLeast(0.0)) }
        }
    }

    override fun eventProperty(property: String, value: MPVNode) = Unit

    override fun event(eventId: Int, data: MPVNode) {
        when (eventId) {
            MPV.mpvEvent.MPV_EVENT_FILE_LOADED,
            MPV.mpvEvent.MPV_EVENT_VIDEO_RECONFIG,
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

            MPV.mpvEvent.MPV_EVENT_END_FILE -> {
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
        private val mpvInstance = MPV()

        @Volatile
        private var initialized = false

        @Synchronized
        private fun ensureMpvInitialized(context: Context): MPV {
            if (initialized && mpvInstance.isInitialized()) return mpvInstance
            mpvInstance.create(context.applicationContext)

            // Video output & hardware decode with seamless software fallback
            mpvInstance.setOptionString("vo", "null")
            mpvInstance.setOptionString("gpu-context", "android")
            mpvInstance.setOptionString("hwdec", "auto-safe")
            mpvInstance.setOptionString("hwdec-codecs", "h264,hevc,vp8,vp9,av1,mpeg2video,mpeg4")
            mpvInstance.setOptionString("ao", "opensles")
            mpvInstance.setOptionString("profile", "fast")
            mpvInstance.setOptionString("keep-open", "yes")
            mpvInstance.setOptionString("idle", "yes")
            mpvInstance.setOptionString("volume-max", "200")

            // Network resilience & aggressive cache for smooth IPTV/YouTube streaming
            mpvInstance.setOptionString("cache", "yes")
            mpvInstance.setOptionString("demuxer-max-bytes", "64MiB")
            mpvInstance.setOptionString("demuxer-max-back-bytes", "32MiB")
            mpvInstance.setOptionString("demuxer-readahead-secs", "20")
            mpvInstance.setOptionString("network-timeout", "10")
            mpvInstance.setOptionString("hls-bitrate", "max")
            mpvInstance.setOptionString(
                "stream-lavf-o",
                "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5",
            )
            mpvInstance.setOptionString("tls-verify", "no")

            mpvInstance.init()

            // Observe key properties for real-time HUD telemetry & scrubber
            mpvInstance.observeProperty("pause", MPV.mpvFormat.MPV_FORMAT_FLAG)
            mpvInstance.observeProperty("mute", MPV.mpvFormat.MPV_FORMAT_FLAG)
            mpvInstance.observeProperty("paused-for-cache", MPV.mpvFormat.MPV_FORMAT_FLAG)
            mpvInstance.observeProperty("frame-drop-count", MPV.mpvFormat.MPV_FORMAT_INT64)
            mpvInstance.observeProperty("demuxer-cache-duration", MPV.mpvFormat.MPV_FORMAT_DOUBLE)
            mpvInstance.observeProperty("time-pos", MPV.mpvFormat.MPV_FORMAT_DOUBLE)
            mpvInstance.observeProperty("duration", MPV.mpvFormat.MPV_FORMAT_DOUBLE)
            mpvInstance.observeProperty("hwdec-current", MPV.mpvFormat.MPV_FORMAT_STRING)

            initialized = true
            return mpvInstance
        }
    }
}
