package com.example.ui.screens

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.player.AspectMode
import com.example.player.PlayerTelemetry
import com.example.player.StreamSource
import com.example.ui.WatchUiState
import kotlinx.coroutines.delay
import java.util.Locale

private val SPEED_OPTIONS = listOf(0.25, 0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0)

@Composable
fun WatchScreen(
    uiState: WatchUiState,
    onUrlChanged: (String) -> Unit,
    onChannelFilterChanged: (String) -> Unit,
    onClearUrl: () -> Unit,
    onAddAndPlay: () -> Unit,
    onSelectChannel: (Int) -> Unit,
    onPrevChannel: () -> Unit,
    onNextChannel: () -> Unit,
    onRemoveChannel: (String) -> Unit,
    onClearQueue: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Double) -> Unit,
    onSeekRelative: (Double) -> Unit,
    onSetSpeed: (Double) -> Unit,
    onToggleMute: () -> Unit,
    onCycleAspectMode: () -> Unit,
    onToggleHud: () -> Unit,
    onSetFullscreen: (Boolean) -> Unit,
    onToggleFullscreen: () -> Unit,
    onAttachSurfaceView: (SurfaceView) -> Unit,
    onDetachSurfaceView: (SurfaceView) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    val clipboard = LocalClipboardManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    var controlsVisible by remember { mutableStateOf(true) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var speedMenuOpen by remember { mutableStateOf(false) }
    var seekFeedback by remember { mutableStateOf<String?>(null) }
    var dragOverlayLabel by remember { mutableStateOf<String?>(null) }
    var isDraggingBrightness by remember { mutableStateOf(false) }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubPositionSec by remember { mutableFloatStateOf(0f) }
    var showUrlInput by remember { mutableStateOf(uiState.channels.isEmpty()) }

    val originalBrightness = remember(activity) {
        activity?.window?.attributes?.screenBrightness ?: -1f
    }
    DisposableEffect(activity) {
        onDispose {
            activity?.window?.let { win ->
                val lp = win.attributes
                lp.screenBrightness = originalBrightness
                win.attributes = lp
            }
        }
    }

    val t = uiState.telemetry
    val hasActiveChannel = uiState.activeChannelIndex >= 0

    // Collapse URL box automatically once channels are loaded (can re-open anytime via link button)
    LaunchedEffect(uiState.channels.size) {
        if (uiState.channels.isNotEmpty() && uiState.urlInput.isBlank()) {
            showUrlInput = false
        } else if (uiState.channels.isEmpty()) {
            showUrlInput = true
        }
    }

    BackHandler(enabled = uiState.isFullscreen) {
        onSetFullscreen(false)
    }

    LaunchedEffect(controlsVisible, interactionTick, t.isPlaying, isScrubbing, speedMenuOpen) {
        if (controlsVisible && t.isPlaying && !isScrubbing && !speedMenuOpen) {
            delay(3500L)
            controlsVisible = false
        }
    }

    LaunchedEffect(seekFeedback) {
        if (seekFeedback != null) {
            delay(750L)
            seekFeedback = null
        }
    }

    val filteredChannels = remember(uiState.channels, uiState.channelFilter) {
        val q = uiState.channelFilter.trim().lowercase(Locale.US)
        if (q.isEmpty()) {
            uiState.channels.mapIndexed { idx, src -> idx to src }
        } else {
            uiState.channels.mapIndexedNotNull { idx, src ->
                if (src.title.lowercase(Locale.US).contains(q) ||
                    src.group.lowercase(Locale.US).contains(q)
                ) {
                    idx to src
                } else {
                    null
                }
            }
        }
    }

    val surfaceModifier = when (t.aspectMode) {
        AspectMode.FIT -> Modifier.fillMaxSize()
        AspectMode.FILL -> Modifier.fillMaxSize().graphicsLayer(scaleX = 1.25f, scaleY = 1.25f)
        AspectMode.RATIO_16_9 -> Modifier.fillMaxWidth().aspectRatio(16f / 9f)
        AspectMode.RATIO_4_3 -> Modifier.fillMaxWidth().aspectRatio(4f / 3f)
        AspectMode.STRETCH -> Modifier.fillMaxSize().graphicsLayer(scaleX = 1.15f, scaleY = 1.0f)
    }

    val playerViewport: @Composable (Modifier) -> Unit = { boxMod ->
        Box(
            modifier = boxMod
                .background(Color.Black)
                .pointerInput(t.isLive, t.durationSec) {
                    detectTapGestures(
                        onTap = {
                            controlsVisible = !controlsVisible
                            interactionTick++
                        },
                        onDoubleTap = { offset ->
                            if (!t.isLive && t.durationSec > 0.0) {
                                val delta = if (offset.x < size.width / 2f) -10.0 else 10.0
                                onSeekRelative(delta)
                                seekFeedback = if (delta < 0) "−10s" else "+10s"
                                interactionTick++
                            }
                        },
                    )
                }
                .pointerInput(Unit) {
                    var currentVolRatio = 0.5f
                    var currentBright = activity?.window?.attributes?.screenBrightness?.takeIf { it > 0f } ?: 0.5f
                    detectVerticalDragGestures(
                        onDragStart = { startOffset ->
                            isDraggingBrightness = startOffset.x < size.width / 2f
                            currentBright = activity?.window?.attributes?.screenBrightness?.takeIf { it > 0f } ?: 0.5f
                            if (audioManager != null) {
                                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                currentVolRatio = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVol
                            }
                        },
                        onDragEnd = { dragOverlayLabel = null },
                        onDragCancel = { dragOverlayLabel = null },
                        onVerticalDrag = { _, dragAmount ->
                            val delta = -dragAmount / size.height.coerceAtLeast(1)
                            if (isDraggingBrightness && activity != null) {
                                currentBright = (currentBright + delta * 1.4f).coerceIn(0.05f, 1.0f)
                                val attrs = activity.window.attributes
                                attrs.screenBrightness = currentBright
                                activity.window.attributes = attrs
                                dragOverlayLabel = "Brightness ${(currentBright * 100).toInt()}%"
                            } else if (audioManager != null) {
                                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                                currentVolRatio = (currentVolRatio + delta * 1.4f).coerceIn(0f, 1f)
                                val targetVol = (currentVolRatio * maxVol).toInt()
                                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                                dragOverlayLabel = "Volume ${(currentVolRatio * 100).toInt()}%"
                            }
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        onAttachSurfaceView(this)
                    }
                },
                onRelease = { view ->
                    onDetachSurfaceView(view)
                },
                modifier = surfaceModifier,
            )

            // Loading / Buffering spinner
            if (uiState.isResolving || (t.isBuffering && hasActiveChannel)) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .size(40.dp)
                        .align(Alignment.Center),
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 3.dp,
                )
            }

            // Double-tap seek pill
            AnimatedVisibility(
                visible = seekFeedback != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.Center),
            ) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = Color.Black.copy(alpha = 0.72f),
                ) {
                    Text(
                        text = seekFeedback.orEmpty(),
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                    )
                }
            }

            // Vertical swipe brightness / volume pill
            AnimatedVisibility(
                visible = dragOverlayLabel != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 18.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = Color.Black.copy(alpha = 0.78f),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = if (isDraggingBrightness) Icons.Rounded.Brightness6 else Icons.Rounded.VolumeUp,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = dragOverlayLabel.orEmpty(),
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }

            // Optional telemetry HUD
            if (uiState.showHud && hasActiveChannel) {
                TelemetryHudPill(
                    telemetry = t,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 10.dp, top = if (controlsVisible) 44.dp else 10.dp),
                )
            }

            // Auto-hiding overlay controls
            AnimatedVisibility(
                visible = controlsVisible || !t.isPlaying,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Black.copy(alpha = 0.65f),
                                0.3f to Color.Black.copy(alpha = 0.15f),
                                0.7f to Color.Black.copy(alpha = 0.15f),
                                1.0f to Color.Black.copy(alpha = 0.78f),
                            ),
                        ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = t.sourceTitle.ifBlank { "Paste a link below to play" },
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        OverlayChip(
                            label = t.aspectMode.label,
                            onClick = {
                                onCycleAspectMode()
                                interactionTick++
                            },
                        )
                    }

                    if (hasActiveChannel) {
                        Row(
                            modifier = Modifier.align(Alignment.Center),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(18.dp),
                        ) {
                            if (!t.isLive) {
                                IconButton(
                                    onClick = {
                                        onSeekRelative(-10.0)
                                        seekFeedback = "−10s"
                                        interactionTick++
                                    },
                                    modifier = Modifier
                                        .size(44.dp)
                                        .background(Color.Black.copy(alpha = 0.45f), CircleShape),
                                ) {
                                    Icon(Icons.Rounded.Replay10, contentDescription = "Back 10s", tint = Color.White)
                                }
                            }

                            IconButton(
                                onClick = {
                                    onTogglePlayPause()
                                    interactionTick++
                                },
                                modifier = Modifier
                                    .size(56.dp)
                                    .background(Color.Black.copy(alpha = 0.55f), CircleShape),
                            ) {
                                Icon(
                                    imageVector = if (t.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = if (t.isPlaying) "Pause" else "Play",
                                    tint = Color.White,
                                    modifier = Modifier.size(34.dp),
                                )
                            }

                            if (!t.isLive) {
                                IconButton(
                                    onClick = {
                                        onSeekRelative(10.0)
                                        seekFeedback = "+10s"
                                        interactionTick++
                                    },
                                    modifier = Modifier
                                        .size(44.dp)
                                        .background(Color.Black.copy(alpha = 0.45f), CircleShape),
                                ) {
                                    Icon(Icons.Rounded.Forward10, contentDescription = "Forward 10s", tint = Color.White)
                                }
                            }
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        if (hasActiveChannel && !t.isLive && t.durationSec > 0.0) {
                            val displayPos = if (isScrubbing) scrubPositionSec else t.positionSec.toFloat()
                            val maxDur = t.durationSec.toFloat().coerceAtLeast(1f)
                            Slider(
                                value = displayPos.coerceIn(0f, maxDur),
                                onValueChange = {
                                    isScrubbing = true
                                    scrubPositionSec = it
                                    interactionTick++
                                },
                                onValueChangeFinished = {
                                    onSeekTo(scrubPositionSec.toDouble())
                                    isScrubbing = false
                                    interactionTick++
                                },
                                valueRange = 0f..maxDur,
                                colors = SliderDefaults.colors(
                                    thumbColor = MaterialTheme.colorScheme.primary,
                                    activeTrackColor = MaterialTheme.colorScheme.primary,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.35f),
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(26.dp),
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (t.isLive && hasActiveChannel) {
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = Color(0xFFD32F2F),
                                ) {
                                    Text(
                                        text = "LIVE",
                                        color = Color.White,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            } else {
                                val shownPos = if (isScrubbing) scrubPositionSec.toDouble() else t.positionSec
                                Text(
                                    text = "${formatTime(shownPos)} / ${formatTime(t.durationSec)}",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }

                            Spacer(modifier = Modifier.weight(1f))

                            Box {
                                OverlayChip(
                                    label = formatSpeed(t.speed),
                                    onClick = {
                                        speedMenuOpen = true
                                        interactionTick++
                                    },
                                )
                                DropdownMenu(
                                    expanded = speedMenuOpen,
                                    onDismissRequest = { speedMenuOpen = false },
                                ) {
                                    SPEED_OPTIONS.forEach { rate ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = formatSpeed(rate),
                                                    fontWeight = if (kotlin.math.abs(t.speed - rate) < 0.01) {
                                                        FontWeight.Bold
                                                    } else {
                                                        FontWeight.Normal
                                                    },
                                                )
                                            },
                                            onClick = {
                                                onSetSpeed(rate)
                                                speedMenuOpen = false
                                            },
                                        )
                                    }
                                }
                            }

                            IconButton(
                                onClick = {
                                    onToggleMute()
                                    interactionTick++
                                },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = if (t.isMuted) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp,
                                    contentDescription = "Mute",
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp),
                                )
                            }

                            IconButton(
                                onClick = {
                                    onToggleFullscreen()
                                    interactionTick++
                                },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = if (uiState.isFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                                    contentDescription = if (uiState.isFullscreen) "Exit Fullscreen" else "Fullscreen",
                                    tint = Color.White,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (uiState.isFullscreen) {
        playerViewport(modifier.fillMaxSize())
        return
    }

    // Pinned top player + pinned search bar + independently scrolling channel list!
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 1. Pinned video player — NEVER scrolls off-screen
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(MaterialTheme.shapes.large),
                color = Color.Black,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                playerViewport(Modifier.fillMaxSize())
            }

            // 2. Pinned compact controls row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = onPrevChannel, enabled = uiState.channels.size > 1) {
                    Icon(Icons.Rounded.SkipPrevious, contentDescription = "Previous")
                }
                FilledTonalButton(onClick = onTogglePlayPause, enabled = hasActiveChannel) {
                    Icon(
                        imageVector = if (t.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (t.isPlaying) "Pause" else "Play")
                }
                IconButton(onClick = onNextChannel, enabled = uiState.channels.size > 1) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = "Next")
                }
                IconButton(onClick = { controlsVisible = true; interactionTick++; speedMenuOpen = true }) {
                    Icon(Icons.Rounded.Speed, contentDescription = "Speed")
                }
                IconButton(onClick = onCycleAspectMode) {
                    Icon(Icons.Rounded.AspectRatio, contentDescription = "Aspect Ratio")
                }
                IconButton(onClick = { showUrlInput = !showUrlInput }) {
                    Icon(
                        Icons.Rounded.AddLink,
                        contentDescription = "Add URL",
                        tint = if (showUrlInput) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onToggleHud) {
                    Text(
                        text = "HUD",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = if (uiState.showHud) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onToggleFullscreen) {
                    Icon(Icons.Rounded.Fullscreen, contentDescription = "Fullscreen")
                }
            }

            // 3. Collapsible URL input bar (saves huge space when browsing IPTV!)
            AnimatedVisibility(visible = showUrlInput) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = uiState.urlInput,
                            onValueChange = onUrlChanged,
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("YouTube, .m3u, .m3u8, .mpd, or MP4 URL...") },
                            singleLine = true,
                            trailingIcon = {
                                if (uiState.urlInput.isNotEmpty()) {
                                    IconButton(onClick = onClearUrl) {
                                        Icon(Icons.Rounded.Close, contentDescription = "Clear")
                                    }
                                }
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Go,
                            ),
                            keyboardActions = KeyboardActions(
                                onGo = {
                                    keyboard?.hide()
                                    onAddAndPlay()
                                },
                            ),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = MaterialTheme.colorScheme.primary,
                                unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                            ),
                            shape = RoundedCornerShape(12.dp),
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    val pasted = clipboard.getText()?.text?.trim().orEmpty()
                                    if (pasted.isNotEmpty()) onUrlChanged(pasted)
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Paste")
                            }
                            Button(
                                onClick = {
                                    keyboard?.hide()
                                    onAddAndPlay()
                                },
                                modifier = Modifier.weight(1.3f),
                            ) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Stream")
                            }
                        }
                    }
                }
            }

            // Error banner (always visible if error occurs)
            val err = uiState.resolveError ?: t.errorMessage
            if (!err.isNullOrBlank()) {
                Text(
                    text = err,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // 4. Pinned Queue header + pinned Search bar
            if (uiState.channels.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val countText = if (uiState.channelFilter.isBlank()) {
                        "Queue (${uiState.channels.size})"
                    } else {
                        "Showing ${filteredChannels.size} of ${uiState.channels.size}"
                    }
                    Text(
                        text = countText,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    )
                    if (uiState.channels.size > 1) {
                        TextButton(
                            onClick = onClearQueue,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("Clear")
                        }
                    }
                }

                if (uiState.channels.size > 3) {
                    OutlinedTextField(
                        value = uiState.channelFilter,
                        onValueChange = onChannelFilterChanged,
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("Search channels or category...") },
                        singleLine = true,
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                        trailingIcon = {
                            if (uiState.channelFilter.isNotEmpty()) {
                                IconButton(onClick = { onChannelFilterChanged("") }) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Clear search")
                                }
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                        shape = RoundedCornerShape(12.dp),
                    )
                }

                // 5. Independently scrolling channel list — video stays pinned above!
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 12.dp),
                ) {
                    if (filteredChannels.isEmpty()) {
                        item(key = "empty_search") {
                            Text(
                                text = "No channels match \"${uiState.channelFilter}\"",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 20.dp),
                            )
                        }
                    } else {
                        itemsIndexed(
                            items = filteredChannels,
                            key = { _, pair -> pair.second.id },
                        ) { _, (originalIndex, channel) ->
                            ChannelRowCard(
                                channel = channel,
                                isActive = originalIndex == uiState.activeChannelIndex,
                                onSelect = {
                                    keyboard?.hide()
                                    onSelectChannel(originalIndex)
                                },
                                onRemove = { onRemoveChannel(channel.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlayChip(label: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Color.Black.copy(alpha = 0.55f),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = Color.White,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun TelemetryHudPill(telemetry: PlayerTelemetry, modifier: Modifier = Modifier) {
    val res = if (telemetry.videoWidth > 0 && telemetry.videoHeight > 0) {
        "${telemetry.videoWidth}x${telemetry.videoHeight}"
    } else {
        "—"
    }
    val fpsText = if (telemetry.frameRate > 0f) String.format(Locale.US, "%.0ffps", telemetry.frameRate) else ""
    val mbps = String.format(Locale.US, "%.1f Mbps", telemetry.bitrateKbps / 1000f)
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        color = Color.Black.copy(alpha = 0.65f),
    ) {
        Text(
            text = "ZAP ${telemetry.zapMs}ms • BUF ${String.format(Locale.US, "%.1fs", telemetry.bufferedSeconds)} • $res $fpsText • $mbps • DROP ${telemetry.droppedFrames}",
            color = Color.White,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun ChannelRowCard(
    channel: StreamSource,
    isActive: Boolean,
    onSelect: () -> Unit,
    onRemove: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isActive) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            },
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    text = channel.type.name,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = channel.title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = channel.group.ifBlank { channel.url },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "Remove",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun formatTime(seconds: Double): String {
    val total = seconds.toLong().coerceAtLeast(0L)
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%d:%02d", m, s)
    }
}

private fun formatSpeed(rate: Double): String {
    return if (rate % 1.0 == 0.0) {
        String.format(Locale.US, "%.0f×", rate)
    } else {
        String.format(Locale.US, "%.2f×", rate).trimEnd('0').trimEnd('.')
            .let { if (it.endsWith("×")) it else "${it}×" }
    }
}
