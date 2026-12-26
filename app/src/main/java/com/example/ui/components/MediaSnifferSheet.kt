package com.example.ui.components

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.data.extractor.WebMediaExtractor
import java.net.URI
import java.util.Locale

data class SniffedMediaItem(
    val url: String,
    val label: String,
    val kind: String,
    val referer: String,
    val cookie: String,
)

private val SNIFF_EXTS = setOf(
    "m3u8", "mp4", "webm", "mkv", "mov", "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav",
    "pdf", "zip", "rar", "7z", "apk", "epub",
)

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MediaSnifferSheet(
    pageUrl: String,
    onMediaSelected: (SniffedMediaItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val detected = remember { mutableStateListOf<SniffedMediaItem>() }
    val seenUrls = remember { mutableSetOf<String>() }
    var loadProgress by remember { mutableIntStateOf(0) }
    val context = LocalContext.current

    val webView = remember(pageUrl) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.userAgentString = WebMediaExtractor.MOBILE_USER_AGENT
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            CookieManager.getInstance().setAcceptCookie(true)
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    loadProgress = newProgress
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val reqUrl = request?.url?.toString().orEmpty()
                    if (reqUrl.startsWith("http")) {
                        val kind = classifySniffedUrl(reqUrl)
                        if (kind != null) {
                            val cookie = runCatching {
                                CookieManager.getInstance().getCookie(reqUrl).orEmpty()
                            }.getOrDefault("")
                            val referer = request?.requestHeaders?.get("Referer") ?: pageUrl
                            mainHandler.post {
                                if (seenUrls.add(reqUrl)) {
                                    detected.add(
                                        0,
                                        SniffedMediaItem(
                                            url = reqUrl,
                                            label = buildSniffedLabel(reqUrl),
                                            kind = kind,
                                            referer = referer,
                                            cookie = cookie,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    return super.shouldInterceptRequest(view, request)
                }
            }
            loadUrl(pageUrl)
        }
    }

    DisposableEffect(webView) {
        onDispose {
            runCatching {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Page Media Scanner",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    )
                    Text(
                        text = if (detected.isEmpty()) {
                            "Press play on the video to detect streams"
                        } else {
                            "${detected.size} media link(s) detected — tap one to fetch"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close scanner")
                }
            }

            if (loadProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { loadProgress / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (detected.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(minOf(detected.size * 64, 192).dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(detected, key = { it.url }) { item ->
                        Surface(
                            onClick = { onMediaSelected(item) },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = when (item.kind) {
                                        "AUDIO" -> Icons.Rounded.AudioFile
                                        "FILE" -> Icons.Rounded.InsertDriveFile
                                        else -> Icons.Rounded.VideoFile
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.label,
                                        style = MaterialTheme.typography.labelLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = item.kind,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Icon(
                                    imageVector = Icons.Rounded.Download,
                                    contentDescription = "Select media",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                AndroidView(factory = { webView })
            }
            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}

private fun classifySniffedUrl(url: String): String? {
    val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
    val ext = clean.substringAfterLast('.', "")
    if (ext !in SNIFF_EXTS) return null
    return when (ext) {
        "m3u8" -> "HLS"
        "mp4", "webm", "mkv", "mov" -> "VIDEO"
        "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav" -> "AUDIO"
        else -> "FILE"
    }
}

private fun buildSniffedLabel(url: String): String {
    val name = runCatching { URI(url).path.substringAfterLast('/') }.getOrDefault("")
    return if (name.isNotBlank()) name else url.takeLast(40)
}
