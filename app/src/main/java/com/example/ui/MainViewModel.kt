package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.example.R
import com.example.VeloApp
import com.example.data.extractor.LinkRouter
import com.example.data.extractor.VideoMetadata
import com.example.data.extractor.VideoQualityOption
import com.example.data.local.DownloadHistoryEntity
import com.example.data.network.UrlNormalizer
import com.example.data.repository.HistoryRepository
import com.example.data.repository.NeedsBrowserScanException
import com.example.data.repository.YoutubeDlRepository
import com.example.ui.components.SniffedMediaItem
import com.example.worker.DownloadProgressBus
import com.example.worker.DownloadWorker
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

sealed interface FetchState {
    data object Idle : FetchState
    data class Loading(val isUpdatingExtractor: Boolean = false) : FetchState
    data class Success(val metadata: VideoMetadata) : FetchState
    data class Error(val message: String, val needsBrowserScan: Boolean = false) : FetchState
}

data class ActiveDownloadState(
    val workId: UUID,
    val title: String,
    val qualityLabel: String,
    val progressPercent: Float = 0f,
    val downloadedMb: Float = 0f,
    val totalMb: Float = 0f,
    val speed: String = "",
    val stage: String = DownloadWorker.STAGE_PREPARING,
    val isRunning: Boolean = true,
    val isCompleted: Boolean = false,
    val isFailed: Boolean = false,
    val isCancelled: Boolean = false,
    val errorMessage: String? = null,
    val savedFilePath: String? = null,
    val savedContentUri: String? = null,
)

data class DownloaderUiState(
    val urlInput: String = "",
    val fetchState: FetchState = FetchState.Idle,
    val selectedFormatSelector: String? = null,
    val activeDownload: ActiveDownloadState? = null,
    val scannerUrl: String? = null,
    val lastReferer: String? = null,
    val lastCookie: String? = null,
) {
    val selectedOption: VideoQualityOption?
        get() {
            val metadata = (fetchState as? FetchState.Success)?.metadata ?: return null
            return metadata.options.firstOrNull { it.formatSelector == selectedFormatSelector }
                ?: metadata.options.firstOrNull {
                    it.formatSelector.startsWith("h264_") ||
                        it.formatSelector.startsWith("av1_") ||
                        it.formatSelector.startsWith("ytdlp_v:") ||
                        it.formatSelector.startsWith("hls_") ||
                        it.formatSelector.startsWith("web_video_") ||
                        it.formatSelector.startsWith("proto_")
                }
                ?: metadata.options.firstOrNull()
        }
}

class MainViewModel(
    application: Application,
    private val youtubeDlRepository: YoutubeDlRepository,
    private val historyRepository: HistoryRepository,
) : AndroidViewModel(application) {

    private val workManager = WorkManager.getInstance(application)
    private val _uiState = MutableStateFlow(DownloaderUiState())
    val uiState: StateFlow<DownloaderUiState> = _uiState.asStateFlow()

    val historyItems: StateFlow<List<DownloadHistoryEntity>> = historyRepository.historyItems
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyList(),
        )

    private var fetchJob: Job? = null
    private var workObserveJob: Job? = null
    private var liveBusJob: Job? = null

    init {
        reconnectActiveWorkIfAny()
    }

    fun onUrlChanged(newUrl: String) {
        _uiState.update { state ->
            val changed = newUrl.trim() != state.urlInput.trim()
            state.copy(
                urlInput = newUrl,
                lastReferer = if (changed) null else state.lastReferer,
                lastCookie = if (changed) null else state.lastCookie,
            )
        }
    }

    fun clearUrl() {
        fetchJob?.cancel()
        _uiState.update {
            it.copy(
                urlInput = "",
                fetchState = FetchState.Idle,
                selectedFormatSelector = null,
                scannerUrl = null,
                lastReferer = null,
                lastCookie = null,
            )
        }
    }

    fun handleSharedUrl(sharedText: String) {
        val routed = LinkRouter.route(sharedText.trim()) ?: return
        val extracted = if (LinkRouter.isSpecialScheme(routed)) {
            routed
        } else {
            UrlNormalizer.extract(routed)?.toString() ?: extractUrlFromText(routed) ?: return
        }
        _uiState.update { it.copy(urlInput = extracted) }
        fetchVideo(extracted)
    }

    fun openBrowserScanner() {
        val url = _uiState.value.urlInput.trim()
        if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
            _uiState.update { it.copy(scannerUrl = url) }
        }
    }

    fun closeBrowserScanner() {
        _uiState.update { it.copy(scannerUrl = null) }
    }

    fun onSniffedMediaSelected(item: SniffedMediaItem) {
        _uiState.update {
            it.copy(
                scannerUrl = null,
                urlInput = item.url,
                lastReferer = item.referer.ifBlank { null },
                lastCookie = item.cookie.ifBlank { null },
            )
        }
        fetchVideo(overrideUrl = item.url, referer = item.referer, cookie = item.cookie)
    }

    fun fetchVideo(
        overrideUrl: String? = null,
        referer: String? = null,
        cookie: String? = null,
    ) {
        val targetUrl = (overrideUrl ?: _uiState.value.urlInput).trim()
        if (targetUrl.isBlank()) {
            _uiState.update {
                it.copy(
                    fetchState = FetchState.Error(
                        getApplication<Application>().getString(R.string.error_empty_url),
                    ),
                )
            }
            return
        }

        fetchJob?.cancel()
        fetchJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    urlInput = targetUrl,
                    fetchState = FetchState.Loading(isUpdatingExtractor = false),
                    selectedFormatSelector = null,
                )
            }

            val effectiveReferer = referer ?: _uiState.value.lastReferer
            val effectiveCookie = cookie ?: _uiState.value.lastCookie
            val result = youtubeDlRepository.fetchVideoMetadata(
                rawUrl = targetUrl,
                referer = effectiveReferer,
                cookie = effectiveCookie,
                onUpdatingExtractor = {
                    _uiState.update { state ->
                        if (state.fetchState is FetchState.Loading) {
                            state.copy(fetchState = FetchState.Loading(isUpdatingExtractor = true))
                        } else {
                            state
                        }
                    }
                },
            )

            result.fold(
                onSuccess = { metadata ->
                    if (metadata.options.isEmpty()) {
                        _uiState.update {
                            it.copy(
                                fetchState = FetchState.Error(
                                    getApplication<Application>().getString(R.string.error_no_formats),
                                ),
                            )
                        }
                    } else {
                        val standardOptions = metadata.options.filter {
                            it.formatSelector.startsWith("h264_") ||
                                it.formatSelector.startsWith("av1_") ||
                                it.formatSelector.startsWith("ytdlp_v:") ||
                                it.formatSelector.startsWith("hls_") ||
                                it.formatSelector.startsWith("web_video_")
                        }
                        val defaultSelector = (
                            standardOptions.firstOrNull { it.height == 1080 }
                                ?: standardOptions.maxByOrNull { it.height }
                                ?: metadata.options.maxByOrNull { it.height }
                                ?: metadata.options.firstOrNull()
                            )?.formatSelector
                        _uiState.update {
                            it.copy(
                                fetchState = FetchState.Success(metadata),
                                selectedFormatSelector = defaultSelector,
                            )
                        }
                    }
                },
                onFailure = { error ->
                    val msg = error.message?.takeIf { it.isNotBlank() }
                        ?: "Could not fetch media info from this link."
                    val needsScan = error is NeedsBrowserScanException
                    _uiState.update {
                        it.copy(fetchState = FetchState.Error(msg, needsBrowserScan = needsScan))
                    }
                },
            )
        }
    }

    fun selectQuality(formatSelector: String) {
        _uiState.update { it.copy(selectedFormatSelector = formatSelector) }
    }

    fun startDownload() {
        val state = _uiState.value
        val metadata = (state.fetchState as? FetchState.Success)?.metadata ?: return
        val option = state.selectedOption ?: return

        val inputData = workDataOf(
            DownloadWorker.KEY_VIDEO_URL to metadata.url,
            DownloadWorker.KEY_TITLE to metadata.title,
            DownloadWorker.KEY_THUMBNAIL_URL to metadata.thumbnailUrl,
            DownloadWorker.KEY_QUALITY_LABEL to option.label,
            DownloadWorker.KEY_STREAM_VIDEO_URL to option.videoUrl,
            DownloadWorker.KEY_STREAM_AUDIO_URL to option.audioUrl,
            DownloadWorker.KEY_VIDEO_BYTES to option.videoBytes,
            DownloadWorker.KEY_AUDIO_BYTES to option.audioBytes,
            DownloadWorker.KEY_ESTIMATED_SIZE_BYTES to option.estimatedSizeBytes,
            DownloadWorker.KEY_IS_AV1 to option.formatSelector.startsWith("av1_"),
            DownloadWorker.KEY_IS_AUDIO_ONLY to (
                option.formatSelector.startsWith("audio_") ||
                    option.formatSelector.startsWith("ytdlp_audio:") ||
                    option.formatSelector.startsWith("web_audio_")
                ),
            DownloadWorker.KEY_FORMAT_SELECTOR to option.formatSelector,
            DownloadWorker.KEY_REFERER to (option.headers["Referer"]?.takeIf { it.isNotBlank() } ?: state.lastReferer),
            DownloadWorker.KEY_COOKIE to (option.headers["Cookie"]?.takeIf { it.isNotBlank() } ?: state.lastCookie),
            META_TITLE to metadata.title,
            META_QUALITY to option.label,
        )

        val needsNetwork = option.formatSelector != "proto_data" && option.formatSelector != "proto_content"
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(inputData)
            .apply {
                if (needsNetwork) {
                    setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build(),
                    )
                }
            }
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(TAG_ACTIVE_DOWNLOAD)
            .build()

        _uiState.update {
            it.copy(
                activeDownload = ActiveDownloadState(
                    workId = request.id,
                    title = metadata.title,
                    qualityLabel = option.label,
                    totalMb = bytesToMb(option.estimatedSizeBytes),
                    stage = DownloadWorker.STAGE_PREPARING,
                    isRunning = true,
                ),
            )
        }

        workManager.enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
        observeWork(request.id, metadata.title, option.label)
    }

    fun cancelDownload() {
        val currentWorkId = _uiState.value.activeDownload?.workId ?: return
        workManager.cancelWorkById(currentWorkId)
    }

    fun dismissDownloadBanner() {
        val active = _uiState.value.activeDownload
        if (active != null && !active.isRunning) {
            _uiState.update { it.copy(activeDownload = null) }
        }
    }

    fun deleteHistoryEntry(id: Long) {
        viewModelScope.launch {
            historyRepository.deleteById(id)
        }
    }

    private fun reconnectActiveWorkIfAny() {
        viewModelScope.launch {
            workManager.getWorkInfosForUniqueWorkFlow(UNIQUE_WORK_NAME).collectLatest { infos ->
                val runningInfo = infos.firstOrNull {
                    it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
                }
                if (runningInfo != null && _uiState.value.activeDownload?.workId != runningInfo.id) {
                    val title = runningInfo.progress.getString(META_TITLE)
                        ?: getApplication<Application>().getString(R.string.app_name)
                    val quality = runningInfo.progress.getString(META_QUALITY) ?: "MP4"
                    observeWork(runningInfo.id, title, quality)
                }
            }
        }
    }

    private fun observeWork(workId: UUID, fallbackTitle: String, fallbackQuality: String) {
        liveBusJob?.cancel()
        liveBusJob = viewModelScope.launch {
            val targetId = workId.toString()
            DownloadProgressBus.state.collectLatest { live ->
                if (live == null || live.workId != targetId) return@collectLatest
                _uiState.update { state ->
                    val current = state.activeDownload ?: return@update state
                    if (!current.isRunning || current.workId != workId) return@update state
                    state.copy(
                        activeDownload = current.copy(
                            progressPercent = live.progressPercent,
                            downloadedMb = live.downloadedMb,
                            totalMb = if (live.totalMb > 0f) live.totalMb else current.totalMb,
                            speed = live.speed,
                            stage = live.stage,
                        ),
                    )
                }
            }
        }
        workObserveJob?.cancel()
        workObserveJob = viewModelScope.launch {
            workManager.getWorkInfoByIdFlow(workId).collectLatest { info ->
                if (info == null) return@collectLatest
                val existing = _uiState.value.activeDownload
                val title = existing?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle
                val quality = existing?.qualityLabel?.takeIf { it.isNotBlank() } ?: fallbackQuality

                val progress = info.progress
                val workPercent = progress.getFloat(DownloadWorker.KEY_PROGRESS_PERCENT, -1f)
                val percent = if (workPercent >= 0f) workPercent else (existing?.progressPercent ?: 0f)
                val workDownloadedMb = progress.getFloat(DownloadWorker.KEY_DOWNLOADED_MB, -1f)
                val downloadedMb = if (workDownloadedMb >= 0f) workDownloadedMb else (existing?.downloadedMb ?: 0f)
                val workTotalMb = progress.getFloat(DownloadWorker.KEY_TOTAL_MB, 0f)
                val totalMb = if (workTotalMb > 0f) workTotalMb else (existing?.totalMb ?: 0f)
                val workSpeed = progress.getString(DownloadWorker.KEY_SPEED).orEmpty()
                val speed = workSpeed.ifBlank { existing?.speed.orEmpty() }
                val workStage = progress.getString(DownloadWorker.KEY_STAGE)
                val stage = if (existing != null && existing.progressPercent > 0f && workStage == DownloadWorker.STAGE_PREPARING) {
                    existing.stage
                } else {
                    workStage ?: existing?.stage ?: DownloadWorker.STAGE_PREPARING
                }

                when (info.state) {
                    WorkInfo.State.ENQUEUED,
                    WorkInfo.State.RUNNING,
                    WorkInfo.State.BLOCKED -> {
                        _uiState.update {
                            it.copy(
                                activeDownload = ActiveDownloadState(
                                    workId = workId,
                                    title = title,
                                    qualityLabel = quality,
                                    progressPercent = percent,
                                    downloadedMb = downloadedMb,
                                    totalMb = totalMb,
                                    speed = speed,
                                    stage = stage,
                                    isRunning = true,
                                ),
                            )
                        }
                    }

                    WorkInfo.State.SUCCEEDED -> {
                        val savedPath = info.outputData.getString(DownloadWorker.KEY_RESULT_FILE_PATH)
                        val savedUri = info.outputData.getString(DownloadWorker.KEY_RESULT_CONTENT_URI)
                        val finalSizeBytes = info.outputData.getLong(DownloadWorker.KEY_RESULT_FILE_SIZE, 0L)
                        val finalTotalMb = if (finalSizeBytes > 0L) bytesToMb(finalSizeBytes) else totalMb
                        _uiState.update {
                            it.copy(
                                activeDownload = ActiveDownloadState(
                                    workId = workId,
                                    title = title,
                                    qualityLabel = quality,
                                    progressPercent = 100f,
                                    downloadedMb = finalTotalMb,
                                    totalMb = finalTotalMb,
                                    speed = "",
                                    stage = DownloadWorker.STAGE_SAVING,
                                    isRunning = false,
                                    isCompleted = true,
                                    savedFilePath = savedPath,
                                    savedContentUri = savedUri,
                                ),
                            )
                        }
                    }

                    WorkInfo.State.FAILED -> {
                        val errorMsg = info.outputData.getString(DownloadWorker.KEY_ERROR_MESSAGE)
                            ?: getApplication<Application>().getString(R.string.status_failed)
                        _uiState.update {
                            it.copy(
                                activeDownload = ActiveDownloadState(
                                    workId = workId,
                                    title = title,
                                    qualityLabel = quality,
                                    progressPercent = percent,
                                    downloadedMb = downloadedMb,
                                    totalMb = totalMb,
                                    isRunning = false,
                                    isFailed = true,
                                    errorMessage = errorMsg,
                                ),
                            )
                        }
                    }

                    WorkInfo.State.CANCELLED -> {
                        _uiState.update {
                            it.copy(
                                activeDownload = ActiveDownloadState(
                                    workId = workId,
                                    title = title,
                                    qualityLabel = quality,
                                    isRunning = false,
                                    isCancelled = true,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun extractUrlFromText(text: String): String? {
        val raw = URL_REGEX.find(text)?.value ?: text.trim().takeIf { it.startsWith("http", ignoreCase = true) } ?: return null
        return raw.trimEnd { it == '.' || it == ',' || it == ')' || it == ']' || it == '!' || it == '?' || it == ';' || it == ':' || it == '"' || it == '\'' }
    }

    private fun bytesToMb(bytes: Long): Float {
        if (bytes <= 0L) return 0f
        return (bytes / (1024.0 * 1024.0)).toFloat()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "velo_active_download"
        private const val TAG_ACTIVE_DOWNLOAD = "velo_download"
        private const val META_TITLE = "meta_title"
        private const val META_QUALITY = "meta_quality"
        private val URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as VeloApp
                MainViewModel(
                    application = app,
                    youtubeDlRepository = app.youtubeDlRepository,
                    historyRepository = app.historyRepository,
                )
            }
        }
    }
}
