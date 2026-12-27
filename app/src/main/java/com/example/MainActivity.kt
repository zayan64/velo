package com.example

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ui.MainViewModel
import com.example.ui.WatchViewModel
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.MainScreen
import com.example.ui.screens.WatchScreen
import com.example.ui.theme.VeloTheme
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels { MainViewModel.Factory }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingShareIntent(intent)

        setContent {
            VeloTheme {
                VeloRoot(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!sharedText.isNullOrBlank()) {
                viewModel.handleSharedUrl(sharedText)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VeloRoot(viewModel: MainViewModel) {
    val context = LocalContext.current
    val activity = context as? Activity
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: ROUTE_HOME

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val historyItems by viewModel.historyItems.collectAsStateWithLifecycle()
    var watchFullscreen by remember { mutableStateOf(false) }

    val isFullscreenWatch = currentRoute == ROUTE_WATCH && watchFullscreen

    LaunchedEffect(isFullscreenWatch) {
        val act = activity ?: return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(act.window, act.window.decorView)
        if (isFullscreenWatch) {
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activity?.let { act ->
                act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                WindowCompat.getInsetsController(act.window, act.window.decorView)
                    .show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        viewModel.startDownload()
    }

    val legacyStoragePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            viewModel.startDownload()
        } else {
            scope.launch {
                snackbarHostState.showSnackbar("Storage permission is required to save to Downloads on Android 9 and below.")
            }
        }
    }

    fun startDownloadWithPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val hasNotif = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (hasNotif) {
                viewModel.startDownload()
            } else {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val hasStorage = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            if (hasStorage) {
                viewModel.startDownload()
            } else {
                legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        } else {
            viewModel.startDownload()
        }
    }

    fun openVideo(filePath: String?, contentUri: String?) {
        val uri: Uri? = when {
            !contentUri.isNullOrBlank() -> Uri.parse(contentUri)
            !filePath.isNullOrBlank() -> {
                val file = File(filePath)
                if (file.exists()) {
                    FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        file,
                    )
                } else {
                    null
                }
            }

            else -> null
        }

        if (uri == null) {
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.error_file_missing))
            }
            return
        }

        val resolverMime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        val ext = filePath?.substringAfterLast('.', "")?.lowercase().orEmpty()
        val mappedMime = if (ext.isNotBlank()) android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) else null
        val mimeType = when {
            !resolverMime.isNullOrBlank() && resolverMime != "application/octet-stream" -> resolverMime
            !mappedMime.isNullOrBlank() -> mappedMime
            ext in setOf("mp4", "mkv", "webm", "ts", "mov") -> "video/*"
            ext in setOf("m4a", "mp3", "aac", "opus", "ogg", "flac", "wav") -> "audio/*"
            else -> "*/*"
        }

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(viewIntent)
        } catch (_: ActivityNotFoundException) {
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.error_no_player))
            }
        } catch (_: SecurityException) {
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.error_file_missing))
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = if (isFullscreenWatch) WindowInsets(0) else WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            if (!isFullscreenWatch) {
                TopAppBar(
                    title = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.app_name),
                                style = MaterialTheme.typography.headlineSmall.copy(
                                    fontWeight = FontWeight.Bold,
                                ),
                            )
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Text(
                                    text = "v${BuildConfig.VERSION_NAME}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                    ),
                )
            }
        },
        bottomBar = {
            if (!isFullscreenWatch) {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    windowInsets = WindowInsets.navigationBars,
                ) {
                    val isHome = currentRoute == ROUTE_HOME
                    NavigationBarItem(
                        selected = isHome,
                        onClick = {
                            navController.navigate(ROUTE_HOME) {
                                popUpTo(navController.graph.findStartDestination().id) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        modifier = Modifier.testTag("nav_tab_home"),
                        icon = {
                            Icon(
                                imageVector = if (isHome) Icons.Rounded.Download else Icons.Outlined.Download,
                                contentDescription = stringResource(R.string.cd_downloader_tab),
                            )
                        },
                        label = { Text(stringResource(R.string.nav_downloader)) },
                    )

                    val isWatch = currentRoute == ROUTE_WATCH
                    NavigationBarItem(
                        selected = isWatch,
                        onClick = {
                            navController.navigate(ROUTE_WATCH) {
                                popUpTo(navController.graph.findStartDestination().id) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        modifier = Modifier.testTag("nav_tab_watch"),
                        icon = {
                            Icon(
                                imageVector = if (isWatch) Icons.Rounded.PlayCircle else Icons.Outlined.PlayCircle,
                                contentDescription = stringResource(R.string.cd_watch_tab),
                            )
                        },
                        label = { Text(stringResource(R.string.nav_watch)) },
                    )

                    val isHistory = currentRoute == ROUTE_HISTORY
                    NavigationBarItem(
                        selected = isHistory,
                        onClick = {
                            navController.navigate(ROUTE_HISTORY) {
                                popUpTo(navController.graph.findStartDestination().id) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        modifier = Modifier.testTag("nav_tab_history"),
                        icon = {
                            BadgedBox(
                                badge = {
                                    if (historyItems.isNotEmpty()) {
                                        Badge {
                                            Text(
                                                text = if (historyItems.size > 99) "99+" else historyItems.size.toString(),
                                            )
                                        }
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = if (isHistory) Icons.Rounded.History else Icons.Outlined.History,
                                    contentDescription = stringResource(R.string.cd_history_tab),
                                )
                            }
                        },
                        label = { Text(stringResource(R.string.nav_history)) },
                    )
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = ROUTE_HOME,
            modifier = Modifier
                .fillMaxSize()
                .then(if (isFullscreenWatch) Modifier else Modifier.padding(innerPadding)),
        ) {
            composable(ROUTE_HOME) {
                MainScreen(
                    uiState = uiState,
                    onUrlChanged = viewModel::onUrlChanged,
                    onClearUrl = viewModel::clearUrl,
                    onFetchClick = { viewModel.fetchVideo() },
                    onSelectQuality = viewModel::selectQuality,
                    onDownloadClick = ::startDownloadWithPermissions,
                    onCancelDownload = viewModel::cancelDownload,
                    onOpenSavedVideo = ::openVideo,
                    onDismissBanner = viewModel::dismissDownloadBanner,
                    onOpenScanner = viewModel::openBrowserScanner,
                    onDismissScanner = viewModel::closeBrowserScanner,
                    onSniffedMediaSelected = viewModel::onSniffedMediaSelected,
                )
            }

            composable(ROUTE_WATCH) {
                val componentActivity = activity as ComponentActivity
                val watchViewModel: WatchViewModel = viewModel(
                    viewModelStoreOwner = componentActivity,
                    factory = WatchViewModel.Factory,
                )
                val watchUiState by watchViewModel.uiState.collectAsStateWithLifecycle()
                LaunchedEffect(watchUiState.isFullscreen) {
                    watchFullscreen = watchUiState.isFullscreen
                }
                DisposableEffect(Unit) {
                    onDispose { watchFullscreen = false }
                }
                WatchScreen(
                    uiState = watchUiState,
                    onUrlChanged = watchViewModel::onUrlChanged,
                    onChannelFilterChanged = watchViewModel::onChannelFilterChanged,
                    onClearUrl = watchViewModel::clearUrl,
                    onAddAndPlay = watchViewModel::addAndPlayUrl,
                    onSelectChannel = watchViewModel::playChannel,
                    onPrevChannel = watchViewModel::prevChannel,
                    onNextChannel = watchViewModel::nextChannel,
                    onRemoveChannel = watchViewModel::removeChannel,
                    onClearQueue = watchViewModel::clearQueue,
                    onTogglePlayPause = watchViewModel::togglePlayPause,
                    onSeekTo = watchViewModel::seekTo,
                    onSeekRelative = watchViewModel::seekRelative,
                    onSetSpeed = watchViewModel::setSpeed,
                    onToggleMute = watchViewModel::toggleMute,
                    onCycleAspectMode = watchViewModel::cycleAspectMode,
                    onToggleHud = watchViewModel::toggleHud,
                    onSetFullscreen = watchViewModel::setFullscreen,
                    onToggleFullscreen = watchViewModel::toggleFullscreen,
                    onAttachSurfaceView = watchViewModel::attachSurfaceView,
                    onDetachSurfaceView = watchViewModel::detachSurfaceView,
                )
            }

            composable(ROUTE_HISTORY) {
                HistoryScreen(
                    items = historyItems,
                    onItemClick = { item -> openVideo(item.filePath, item.contentUri) },
                    onDeleteItem = viewModel::deleteHistoryEntry,
                )
            }
        }
    }
}

private const val ROUTE_HOME = "home"
private const val ROUTE_WATCH = "watch"
private const val ROUTE_HISTORY = "history"
