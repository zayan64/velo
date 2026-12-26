package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.extractor.VideoMetadata
import com.example.data.extractor.VideoQualityOption
import com.example.ui.ActiveDownloadState
import com.example.ui.DownloaderUiState
import com.example.ui.FetchState
import com.example.ui.components.MediaSnifferSheet
import com.example.ui.components.SniffedMediaItem
import com.example.worker.DownloadWorker
import java.util.Locale

@Composable
fun MainScreen(
    uiState: DownloaderUiState,
    onUrlChanged: (String) -> Unit,
    onClearUrl: () -> Unit,
    onFetchClick: () -> Unit,
    onSelectQuality: (String) -> Unit,
    onDownloadClick: () -> Unit,
    onCancelDownload: () -> Unit,
    onOpenSavedVideo: (filePath: String?, contentUri: String?) -> Unit,
    onDismissBanner: () -> Unit,
    onOpenScanner: () -> Unit = {},
    onDismissScanner: () -> Unit = {},
    onSniffedMediaSelected: (SniffedMediaItem) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboardManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val scrollState = rememberScrollState()
    val primaryGlow = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)

    Box(
        modifier = modifier
            .fillMaxSize()
            .drawBehind {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(primaryGlow, Color.Transparent),
                        center = Offset(size.width * 0.85f, size.height * 0.08f),
                        radius = size.width * 0.75f,
                    ),
                )
            },
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 640.dp)
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            UrlInputSection(
                url = uiState.urlInput,
                isFetching = uiState.fetchState is FetchState.Loading,
                onUrlChanged = onUrlChanged,
                onClearUrl = onClearUrl,
                onPasteClick = {
                    val clip = clipboard.getText()?.text?.trim().orEmpty()
                    if (clip.isNotEmpty()) {
                        onUrlChanged(clip)
                    }
                },
                onFetchClick = {
                    keyboardController?.hide()
                    onFetchClick()
                },
            )

            AnimatedVisibility(
                visible = uiState.activeDownload != null,
                enter = fadeIn(spring()) + expandVertically(spring()),
                exit = fadeOut() + shrinkVertically(),
            ) {
                uiState.activeDownload?.let { active ->
                    DownloadProgressCard(
                        state = active,
                        onCancel = onCancelDownload,
                        onOpen = { onOpenSavedVideo(active.savedFilePath, active.savedContentUri) },
                        onDismiss = onDismissBanner,
                    )
                }
            }

            when (val fetch = uiState.fetchState) {
                is FetchState.Idle -> {
                    EmptyDownloaderPrompt()
                }

                is FetchState.Loading -> {
                    FetchingCard(isUpdatingExtractor = fetch.isUpdatingExtractor)
                }

                is FetchState.Error -> {
                    FetchErrorCard(
                        message = fetch.message,
                        showScanButton = fetch.needsBrowserScan || uiState.urlInput.trim().startsWith("http", ignoreCase = true),
                        onRetry = onFetchClick,
                        onScanPage = onOpenScanner,
                    )
                }

                is FetchState.Success -> {
                    VideoDetailsAndQualitySection(
                        metadata = fetch.metadata,
                        selectedOption = uiState.selectedOption,
                        isDownloadRunning = uiState.activeDownload?.isRunning == true,
                        onSelectQuality = onSelectQuality,
                        onDownloadClick = onDownloadClick,
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }

    uiState.scannerUrl?.let { scanUrl ->
        MediaSnifferSheet(
            pageUrl = scanUrl,
            onMediaSelected = onSniffedMediaSelected,
            onDismiss = onDismissScanner,
        )
    }
}

@Composable
private fun UrlInputSection(
    url: String,
    isFetching: Boolean,
    onUrlChanged: (String) -> Unit,
    onClearUrl: () -> Unit,
    onPasteClick: () -> Unit,
    onFetchClick: () -> Unit,
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = url,
                onValueChange = onUrlChanged,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("url_input"),
                placeholder = {
                    Text(
                        text = stringResource(R.string.url_hint),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                trailingIcon = {
                    if (url.isNotEmpty()) {
                        IconButton(
                            onClick = onClearUrl,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("clear_url_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.cd_clear_url),
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Search,
                ),
                keyboardActions = KeyboardActions(onSearch = { onFetchClick() }),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FilledTonalButton(
                    onClick = onPasteClick,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("paste_button"),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentPaste,
                        contentDescription = stringResource(R.string.cd_paste_url),
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.action_paste),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }

                Button(
                    onClick = onFetchClick,
                    enabled = !isFetching,
                    modifier = Modifier
                        .weight(1.35f)
                        .height(48.dp)
                        .testTag("fetch_button"),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    if (isFetching) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.action_fetch),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

@Composable
private fun VideoDetailsAndQualitySection(
    metadata: VideoMetadata,
    selectedOption: VideoQualityOption?,
    isDownloadRunning: Boolean,
    onSelectQuality: (String) -> Unit,
    onDownloadClick: () -> Unit,
) {
    val standardOptions = metadata.options.filter {
        it.formatSelector.startsWith("h264_") ||
            it.formatSelector.startsWith("ytdlp_v:") ||
            it.formatSelector.startsWith("hls_") ||
            it.formatSelector.startsWith("web_video_")
    }.sortedByDescending { it.height }
    val compactOptions = metadata.options.filter {
        it.formatSelector.startsWith("av1_") || it.formatSelector.startsWith("ytdlp_c:")
    }.sortedByDescending { it.height }
    val audioOptions = metadata.options.filter {
        it.formatSelector.startsWith("audio_") ||
            it.formatSelector.startsWith("ytdlp_audio:") ||
            it.formatSelector.startsWith("web_audio_")
    }
    val fileOptions = metadata.options.filter { it.formatSelector == "direct_file" }
    val isDirectFile = fileOptions.isNotEmpty()
    val isHls = metadata.options.any { it.formatSelector.startsWith("hls_") }
    val isYtDlp = metadata.options.any { it.formatSelector.startsWith("ytdlp_") }
    val isWeb = metadata.options.any { it.formatSelector.startsWith("web_") }

    val sourceBadge = when {
        isDirectFile -> if (metadata.uploader.contains("Parallel", ignoreCase = true)) "DIRECT • 6×" else "DIRECT FILE"
        isHls -> "HLS • 6×"
        isYtDlp -> "YT-DLP"
        isWeb -> "WEB"
        else -> "FAST"
    }
    val badgeColor = when {
        isDirectFile -> MaterialTheme.colorScheme.secondary
        isHls -> MaterialTheme.colorScheme.primary
        isYtDlp -> MaterialTheme.colorScheme.primary
        isWeb -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.secondary
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
            Column {
                if (metadata.thumbnailUrl.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                    ) {
                        AsyncImage(
                            model = metadata.thumbnailUrl,
                            contentDescription = stringResource(R.string.cd_thumbnail),
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )

                        Surface(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(10.dp),
                            shape = RoundedCornerShape(8.dp),
                            color = Color.Black.copy(alpha = 0.72f),
                            border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.65f)),
                        ) {
                            Text(
                                text = sourceBadge,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = badgeColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }

                        if (metadata.durationSeconds > 0L) {
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(10.dp),
                                shape = RoundedCornerShape(8.dp),
                                color = Color.Black.copy(alpha = 0.78f),
                            ) {
                                Text(
                                    text = formatDuration(metadata.durationSeconds),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Color.White,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                } else {
                    val firstOpt = metadata.options.firstOrNull()
                    val isAudioHeader = audioOptions.size == metadata.options.size
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f))
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = badgeColor.copy(alpha = 0.16f),
                            modifier = Modifier.size(44.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = when {
                                        isAudioHeader -> Icons.Rounded.AudioFile
                                        isDirectFile -> Icons.Rounded.InsertDriveFile
                                        else -> Icons.Rounded.VideoFile
                                    },
                                    contentDescription = null,
                                    tint = badgeColor,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = sourceBadge,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = badgeColor,
                            )
                            Text(
                                text = firstOpt?.codecSummary?.ifBlank { firstOpt.label } ?: "Media",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (firstOpt != null && firstOpt.estimatedSizeBytes > 0L) {
                            Text(
                                text = firstOpt.formattedSize,
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = metadata.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (metadata.uploader.isNotBlank()) {
                        Text(
                            text = metadata.uploader,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (isDirectFile) Icons.Rounded.InsertDriveFile else Icons.Rounded.HighQuality,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = if (isDirectFile) "File Ready" else stringResource(R.string.select_quality),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }

            if (standardOptions.isNotEmpty()) {
                if (compactOptions.isNotEmpty() || audioOptions.isNotEmpty()) {
                    Text(
                        text = if (isHls) "Video Resolutions (HLS)" else if (isWeb) "Detected Videos" else "Standard (H.264)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                QualityOptionsGrid(
                    options = standardOptions,
                    selectedOption = selectedOption,
                    onSelectQuality = onSelectQuality,
                )
            }

            if (compactOptions.isNotEmpty()) {
                Text(
                    text = "Compact (AV1 • Smaller size)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                QualityOptionsGrid(
                    options = compactOptions,
                    selectedOption = selectedOption,
                    onSelectQuality = onSelectQuality,
                )
            }

            if (audioOptions.isNotEmpty()) {
                Text(
                    text = "Audio Only",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                QualityOptionsGrid(
                    options = audioOptions,
                    selectedOption = selectedOption,
                    onSelectQuality = onSelectQuality,
                )
            }

            if (fileOptions.isNotEmpty()) {
                fileOptions.forEach { option ->
                    val isSelected = selectedOption?.formatSelector == option.formatSelector
                    DirectFileOptionCard(
                        option = option,
                        selected = isSelected,
                        onClick = { onSelectQuality(option.formatSelector) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("quality_chip_${option.formatSelector}"),
                    )
                }
            }
        }

        Button(
            onClick = onDownloadClick,
            enabled = selectedOption != null && !isDownloadRunning,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .testTag("download_button"),
            shape = MaterialTheme.shapes.medium,
            contentPadding = PaddingValues(horizontal = 20.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Download,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = if (selectedOption != null) {
                    val sizePart = if (selectedOption.estimatedSizeBytes > 0L) " (${selectedOption.formattedSize})" else ""
                    val tag = when {
                        selectedOption.formatSelector == "direct_file" -> selectedOption.label
                        selectedOption.formatSelector.startsWith("audio_") -> "${selectedOption.label} M4A"
                        selectedOption.formatSelector.startsWith("web_audio_") -> "${selectedOption.label} ${selectedOption.codecSummary}"
                        selectedOption.formatSelector.startsWith("ytdlp_audio:") -> "${selectedOption.label} ${selectedOption.codecSummary.substringBefore(" •")}"
                        selectedOption.formatSelector.startsWith("hls_") -> "${selectedOption.label} HLS"
                        selectedOption.formatSelector.startsWith("av1_") -> "${selectedOption.label} AV1"
                        selectedOption.formatSelector.startsWith("h264_") -> "${selectedOption.label} H.264"
                        else -> {
                            val codecShort = selectedOption.codecSummary.substringBefore(" ").trim()
                            if (codecShort.isNotBlank()) "${selectedOption.label} $codecShort" else selectedOption.label
                        }
                    }
                    "${stringResource(R.string.action_download)} • $tag$sizePart"
                } else {
                    stringResource(R.string.action_download)
                },
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun QualityOptionsGrid(
    options: List<VideoQualityOption>,
    selectedOption: VideoQualityOption?,
    onSelectQuality: (String) -> Unit,
) {
    val rows = options.chunked(3)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowItems.forEach { option ->
                    val isSelected = selectedOption?.formatSelector == option.formatSelector
                    QualityOptionCard(
                        option = option,
                        selected = isSelected,
                        onClick = { onSelectQuality(option.formatSelector) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("quality_chip_${option.formatSelector}"),
                    )
                }
                val emptySlots = 3 - rowItems.size
                repeat(emptySlots) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun DirectFileOptionCard(
    option: VideoQualityOption,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surface
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.secondary
    } else {
        MaterialTheme.colorScheme.outline
    }

    Surface(
        onClick = onClick,
        modifier = modifier.minimumInteractiveComponentSize(),
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f),
                ) {
                    Text(
                        text = option.label,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
                Text(
                    text = option.codecSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = if (option.estimatedSizeBytes > 0L) option.formattedSize else "Unknown size",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun QualityOptionCard(
    option: VideoQualityOption,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surface
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outline
    }

    Surface(
        onClick = onClick,
        modifier = modifier.minimumInteractiveComponentSize(),
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = option.label,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
            )
            Text(
                text = if (option.estimatedSizeBytes > 0L) option.formattedSize else "Auto size",
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
            )
            Text(
                text = option.codecSummary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DownloadProgressCard(
    state: ActiveDownloadState,
    onCancel: () -> Unit,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    val animatedProgress by animateFloatAsState(
        targetValue = (state.progressPercent / 100f).coerceIn(0f, 1f),
        animationSpec = spring(),
        label = "downloadProgress",
    )

    val containerColor = when {
        state.isCompleted -> MaterialTheme.colorScheme.secondaryContainer
        state.isFailed -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.surface
    }
    val borderColor = when {
        state.isCompleted -> MaterialTheme.colorScheme.secondary
        state.isFailed -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
    }

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = when {
                            state.isCompleted -> Icons.Rounded.CheckCircle
                            state.isFailed || state.isCancelled -> Icons.Rounded.ErrorOutline
                            else -> Icons.Rounded.VideoFile
                        },
                        contentDescription = null,
                        tint = when {
                            state.isCompleted -> MaterialTheme.colorScheme.secondary
                            state.isFailed -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.primary
                        },
                    )
                    Text(
                        text = state.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        text = state.qualityLabel,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            if (state.isRunning) {
                val isIndeterminate = state.stage == DownloadWorker.STAGE_PREPARING ||
                    state.progressPercent <= 0f

                if (isIndeterminate) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val stageLabel = when (state.stage) {
                        DownloadWorker.STAGE_PREPARING -> stringResource(R.string.status_preparing)
                        DownloadWorker.STAGE_MERGING -> if (state.progressPercent > 0f) "${stringResource(R.string.status_merging)} ${state.progressPercent.toInt()}%" else stringResource(R.string.status_merging)
                        DownloadWorker.STAGE_SAVING -> if (state.progressPercent > 0f) "${stringResource(R.string.status_saving)} ${state.progressPercent.toInt()}%" else stringResource(R.string.status_saving)
                        else -> "${state.progressPercent.toInt()}%"
                    }
                    val sizePart = if (state.totalMb > 0f) {
                        String.format(Locale.US, "%.1f / %.1f MB", state.downloadedMb, state.totalMb)
                    } else {
                        ""
                    }
                    val metaLine = listOf(stageLabel, sizePart, state.speed)
                        .filter { it.isNotBlank() }
                        .joinToString(" • ")

                    Text(
                        text = metaLine,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )

                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("cancel_button"),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Text(
                            text = stringResource(R.string.action_cancel),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            } else if (state.isCompleted) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.status_completed),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        state.savedFilePath?.let { path ->
                            Text(
                                text = path,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalButton(
                            onClick = onOpen,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("open_downloaded_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = stringResource(R.string.cd_play_video),
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Play")
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.minimumInteractiveComponentSize(),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Dismiss",
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (state.isCancelled) {
                            stringResource(R.string.status_cancelled)
                        } else {
                            state.errorMessage ?: stringResource(R.string.status_failed)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.minimumInteractiveComponentSize(),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Dismiss",
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FetchingCard(isUpdatingExtractor: Boolean) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                strokeWidth = 3.dp,
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (isUpdatingExtractor) {
                        stringResource(R.string.status_updating_extractor)
                    } else {
                        stringResource(R.string.status_fetching)
                    },
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = "Checking video, audio & file formats…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FetchErrorCard(
    message: String,
    showScanButton: Boolean = false,
    onRetry: () -> Unit,
    onScanPage: () -> Unit = {},
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showScanButton) {
                    Button(
                        onClick = onScanPage,
                        modifier = Modifier.minimumInteractiveComponentSize(),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.TravelExplore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Scan Page")
                    }
                }
                OutlinedButton(
                    onClick = onRetry,
                    modifier = Modifier.minimumInteractiveComponentSize(),
                ) {
                    Text(text = stringResource(R.string.action_retry))
                }
            }
        }
    }
}

@Composable
private fun EmptyDownloaderPrompt() {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(56.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
            Text(
                text = stringResource(R.string.empty_home_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.empty_home_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatDuration(totalSeconds: Long): String {
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}
