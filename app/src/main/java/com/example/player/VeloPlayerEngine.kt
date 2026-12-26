package com.example.player

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import com.example.data.extractor.NewPipeDownloader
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
    val aspectMode: AspectMode = AspectMode.FIT,
    val zapMs: Long = 0L,
    val bufferedSeconds: Float = 0f,
    val droppedFrames: Long = 0L,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val frameRate: Float = 0f,
    val bitrateKbps: Long = 0L,
    val errorMessage: String? = null,
)

@OptIn(UnstableApi::class)
class VeloPlayerEngine(context: Context) {
    private val appContext = context.applicationContext
    private val bandwidthMeter = DefaultBandwidthMeter.getSingletonInstance(appContext)
    private val trackSelector = DefaultTrackSelector(appContext)
    private val httpClient = NewPipeDownloader.instance.client

    private var surfaceViewRef: WeakReference<SurfaceView>? = null
    private var switchStartedElapsedMs: Long = 0L
    private var awaitingFirstFrame: Boolean = false
    private var totalDroppedFrames: Long = 0L

    private val _telemetry = MutableStateFlow(PlayerTelemetry())
    val telemetry: StateFlow<PlayerTelemetry> = _telemetry.asStateFlow()

    val player: ExoPlayer = ExoPlayer.Builder(appContext)
        .setRenderersFactory(
            DefaultRenderersFactory(appContext).setEnableDecoderFallback(true),
        )
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            /* handleAudioFocus = */ true,
        )
        .setTrackSelector(trackSelector)
        .setBandwidthMeter(bandwidthMeter)
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    /* minBufferMs = */ 15_000,
                    /* maxBufferMs = */ 45_000,
                    /* bufferForPlaybackMs = */ 1_200,
                    /* bufferForPlaybackAfterRebufferMs = */ 2_500,
                )
                .setPrioritizeTimeOverSizeThresholds(true)
                .build(),
        )
        .build()
        .apply {
            playWhenReady = true
            addListener(
                object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        val buffering = playbackState == Player.STATE_BUFFERING
                        val playing = isPlaying
                        _telemetry.update {
                            it.copy(
                                isBuffering = buffering,
                                isPlaying = playing,
                                positionSec = computePositionSeconds(),
                                durationSec = computeDurationSeconds(),
                                bufferedSeconds = computeBufferedSeconds(),
                                bitrateKbps = bandwidthMeter.bitrateEstimate / 1000L,
                            )
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        _telemetry.update {
                            it.copy(
                                isPlaying = isPlaying,
                                positionSec = computePositionSeconds(),
                                durationSec = computeDurationSeconds(),
                                bufferedSeconds = computeBufferedSeconds(),
                                bitrateKbps = bandwidthMeter.bitrateEstimate / 1000L,
                            )
                        }
                    }

                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        val fps = videoFormat?.frameRate?.takeIf { it > 0f } ?: 0f
                        if (fps > 0f) {
                            applySurfaceFrameRate(fps)
                        }
                        _telemetry.update {
                            it.copy(
                                videoWidth = videoSize.width,
                                videoHeight = videoSize.height,
                                frameRate = fps,
                            )
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        awaitingFirstFrame = false
                        _telemetry.update {
                            it.copy(
                                isBuffering = false,
                                isPlaying = false,
                                errorMessage = error.errorCodeName + (error.cause?.message?.let { m -> ": $m" } ?: ""),
                            )
                        }
                    }
                },
            )
            addAnalyticsListener(
                object : AnalyticsListener {
                    override fun onRenderedFirstFrame(
                        eventTime: AnalyticsListener.EventTime,
                        output: Any,
                        renderTimeMs: Long,
                    ) {
                        if (awaitingFirstFrame && switchStartedElapsedMs > 0L) {
                            val elapsed = (SystemClock.elapsedRealtime() - switchStartedElapsedMs).coerceAtLeast(0L)
                            awaitingFirstFrame = false
                            _telemetry.update {
                                it.copy(
                                    zapMs = elapsed,
                                    bufferedSeconds = computeBufferedSeconds(),
                                    bitrateKbps = bandwidthMeter.bitrateEstimate / 1000L,
                                    errorMessage = null,
                                )
                            }
                        }
                    }

                    override fun onDroppedVideoFrames(
                        eventTime: AnalyticsListener.EventTime,
                        droppedFrames: Int,
                        elapsedMs: Long,
                    ) {
                        totalDroppedFrames += droppedFrames.coerceAtLeast(0)
                        _telemetry.update { it.copy(droppedFrames = totalDroppedFrames) }
                    }
                },
            )
        }

    fun attachSurfaceView(surfaceView: SurfaceView) {
        surfaceViewRef = WeakReference(surfaceView)
        player.setVideoSurfaceView(surfaceView)
    }

    fun detachSurfaceView(surfaceView: SurfaceView) {
        if (surfaceViewRef?.get() === surfaceView) {
            player.clearVideoSurfaceView(surfaceView)
            surfaceViewRef = null
        }
    }

    fun play(resolved: ResolvedStream, startClockMs: Long = SystemClock.elapsedRealtime()) {
        switchStartedElapsedMs = startClockMs
        awaitingFirstFrame = true
        totalDroppedFrames = 0L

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

        val dataSourceFactory = OkHttpDataSource.Factory(httpClient).apply {
            if (resolved.source.headers.isNotEmpty()) {
                setDefaultRequestProperties(resolved.source.headers)
            }
        }

        val mediaSource = buildMediaSource(resolved, dataSourceFactory)
        player.setMediaSource(mediaSource, /* resetPosition = */ true)
        player.setPlaybackSpeed(_telemetry.value.speed.toFloat())
        player.prepare()
        player.playWhenReady = true
    }

    fun stop() {
        player.stop()
        player.clearMediaItems()
        _telemetry.update {
            it.copy(
                sourceTitle = "",
                isBuffering = false,
                positionSec = 0.0,
                durationSec = 0.0,
                errorMessage = null,
            )
        }
    }

    fun togglePlayPause() {
        if (player.isPlaying) {
            player.pause()
        } else {
            player.play()
        }
    }

    fun seekTo(seconds: Double) {
        val targetMs = (seconds.coerceAtLeast(0.0) * 1000.0).toLong()
        player.seekTo(targetMs)
        _telemetry.update { it.copy(positionSec = seconds.coerceAtLeast(0.0)) }
    }

    fun seekRelative(deltaSeconds: Double) {
        val durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: Long.MAX_VALUE
        val targetMs = (player.currentPosition + (deltaSeconds * 1000.0).toLong()).coerceIn(0L, durationMs)
        player.seekTo(targetMs)
        _telemetry.update { it.copy(positionSec = targetMs / 1000.0) }
    }

    fun setSpeed(rate: Double) {
        val clamped = rate.coerceIn(0.25, 3.0)
        player.setPlaybackSpeed(clamped.toFloat())
        _telemetry.update { it.copy(speed = clamped) }
    }

    fun toggleMute() {
        val nextMuted = player.volume > 0f
        player.volume = if (nextMuted) 0f else 1f
        _telemetry.update { it.copy(isMuted = nextMuted) }
    }

    fun cycleAspectMode(): AspectMode {
        val modes = AspectMode.entries
        val next = modes[(_telemetry.value.aspectMode.ordinal + 1).mod(modes.size)]
        _telemetry.update { it.copy(aspectMode = next) }
        return next
    }

    fun refreshLiveTelemetry() {
        val fps = player.videoFormat?.frameRate?.takeIf { it > 0f } ?: _telemetry.value.frameRate
        val dur = computeDurationSeconds()
        val liveNow = if (dur > 0.0 && !player.isCurrentMediaItemLive) false else _telemetry.value.isLive
        _telemetry.update {
            it.copy(
                isLive = liveNow,
                positionSec = computePositionSeconds(),
                durationSec = dur,
                bufferedSeconds = computeBufferedSeconds(),
                bitrateKbps = bandwidthMeter.bitrateEstimate / 1000L,
                frameRate = fps,
                isPlaying = player.isPlaying,
                isBuffering = player.playbackState == Player.STATE_BUFFERING,
            )
        }
    }

    fun release() {
        player.release()
    }

    private fun buildMediaSource(
        resolved: ResolvedStream,
        dataSourceFactory: OkHttpDataSource.Factory,
    ): MediaSource {
        val videoUri = Uri.parse(resolved.videoUrl)
        val videoItem = MediaItem.Builder()
            .setUri(videoUri)
            .apply {
                if (resolved.isLive) {
                    setLiveConfiguration(
                        MediaItem.LiveConfiguration.Builder()
                            .setTargetOffsetMs(4_000L)
                            .setMinOffsetMs(2_000L)
                            .setMaxOffsetMs(12_000L)
                            .build(),
                    )
                }
            }
            .build()

        val videoSource: MediaSource = when (resolved.mediaType) {
            StreamType.HLS -> HlsMediaSource.Factory(dataSourceFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(videoItem)

            StreamType.DASH -> DashMediaSource.Factory(dataSourceFactory)
                .createMediaSource(videoItem)

            else -> ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(videoItem)
        }

        val audioUrl = resolved.audioUrl
        return if (!audioUrl.isNullOrBlank()) {
            val audioSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(Uri.parse(audioUrl)))
            MergingMediaSource(videoSource, audioSource)
        } else {
            videoSource
        }
    }

    private fun computePositionSeconds(): Double {
        val posMs = player.currentPosition
        if (posMs == C.TIME_UNSET || posMs < 0L) return 0.0
        return posMs / 1000.0
    }

    private fun computeDurationSeconds(): Double {
        val durMs = player.duration
        if (durMs == C.TIME_UNSET || durMs <= 0L) return 0.0
        return durMs / 1000.0
    }

    private fun computeBufferedSeconds(): Float {
        val bufferedMs = player.bufferedPosition
        val currentMs = player.currentPosition
        if (bufferedMs == C.TIME_UNSET || currentMs == C.TIME_UNSET) return 0f
        return ((bufferedMs - currentMs).coerceAtLeast(0L) / 1000f)
    }

    private fun applySurfaceFrameRate(fps: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val surface = surfaceViewRef?.get()?.holder?.surface ?: return
            if (surface.isValid) {
                runCatching {
                    surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                }
            }
        }
    }
}
