package com.example.ui.components

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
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
import androidx.compose.runtime.LaunchedEffect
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
import kotlinx.coroutines.delay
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

private const val JS_DOM_SCANNER = """
(function() {
  try {
    var nodes = document.querySelectorAll('video, source, audio');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      var src = el.currentSrc || el.src || el.getAttribute('src') || '';
      if (src && src.indexOf('http') === 0) {
        var kind = (el.tagName && el.tagName.toLowerCase() === 'audio') ? 'AUDIO' : 'VIDEO';
        window.VeloSniffer.onMediaFound(src, kind);
      }
    }
    var scripts = document.querySelectorAll('script');
    for (var j = 0; j < scripts.length; j++) {
      var txt = scripts[j].textContent || '';
      if (txt.indexOf('video_url') >= 0) {
        var m = txt.match(/"video_url"\s*:\s*"([^"]+)"/);
        if (m && m[1]) {
          var clean = m[1].replace(/\\\//g, '/').replace(/\\u0026/g, '&');
          if (clean.indexOf('http') === 0) {
            window.VeloSniffer.onMediaFound(clean, 'VIDEO');
          }
        }
      }
    }
  } catch (e) {}
})();
"""

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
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

    // Prefer Instagram's clean /embed/captioned/ page which avoids login walls & intent:// redirects
    val targetUrl = remember(pageUrl) {
        WebMediaExtractor.instagramEmbedUrlOrNull(pageUrl) ?: pageUrl
    }

    fun reportMedia(rawUrl: String, kind: String, referer: String) {
        if (!rawUrl.startsWith("http://", ignoreCase = true) && !rawUrl.startsWith("https://", ignoreCase = true)) {
            return
        }
        val cookie = runCatching {
            CookieManager.getInstance().getCookie(rawUrl).orEmpty()
        }.getOrDefault("")
        mainHandler.post {
            if (seenUrls.add(rawUrl)) {
                detected.add(
                    0,
                    SniffedMediaItem(
                        url = rawUrl,
                        label = buildSniffedLabel(rawUrl),
                        kind = kind,
                        referer = referer,
                        cookie = cookie,
                    ),
                )
            }
        }
    }

    val webView = remember(targetUrl) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.userAgentString = WebMediaExtractor.DESKTOP_USER_AGENT
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            CookieManager.getInstance().setAcceptCookie(true)
            addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun onMediaFound(url: String, kind: String) {
                        reportMedia(url, kind, targetUrl)
                    }
                },
                "VeloSniffer",
            )
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    loadProgress = newProgress
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val reqUrl = request?.url?.toString().orEmpty()
                    // Block intent://, instagram://, tiktok://, etc. so WebView never shows ERR_UNKNOWN_URL_SCHEME
                    return !reqUrl.startsWith("http://", ignoreCase = true) &&
                        !reqUrl.startsWith("https://", ignoreCase = true)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    view?.evaluateJavascript(JS_DOM_SCANNER, null)
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val reqUrl = request?.url?.toString().orEmpty()
                    if (reqUrl.startsWith("http")) {
                        val kind = classifySniffedUrl(reqUrl)
                        if (kind != null) {
                            val referer = request?.requestHeaders?.get("Referer") ?: targetUrl
                            reportMedia(reqUrl, kind, referer)
                        }
                    }
                    return super.shouldInterceptRequest(view, request)
                }
            }
            loadUrl(targetUrl)
        }
    }

    // Re-scan DOM periodically while sheet is open so lazily-loaded <video> tags appear automatically
    LaunchedEffect(webView) {
        while (true) {
            delay(1500L)
            runCatching { webView.evaluateJavascript(JS_DOM_SCANNER, null) }
        }
    }

    DisposableEffect(webView) {
        onDispose {
            runCatching {
                webView.stopLoading()
                webView.removeJavascriptInterface("VeloSniffer")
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
                            "Scanning page… press play if video doesn't appear"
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
    val lower = url.lowercase(Locale.US)
    val clean = lower.substringBefore('?').substringBefore('#')
    val ext = clean.substringAfterLast('.', "")
    if (ext in SNIFF_EXTS) {
        return when (ext) {
            "m3u8" -> "HLS"
            "mp4", "webm", "mkv", "mov" -> "VIDEO"
            "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav" -> "AUDIO"
            else -> "FILE"
        }
    }
    // Catch CDN video streams without clean file extensions (skip obvious byte-range DASH fragments)
    if (lower.contains("bytestart=") || lower.contains("byteend=")) return null
    if (lower.contains("mime_type=video") || lower.contains("mime=video") || lower.contains("video_mp4")) {
        return "VIDEO"
    }
    if (lower.contains("mime_type=audio") || lower.contains("mime=audio")) {
        return "AUDIO"
    }
    return null
}

private fun buildSniffedLabel(url: String): String {
    val name = runCatching { URI(url).path.substringAfterLast('/') }.getOrDefault("")
    return if (name.isNotBlank()) name else url.takeLast(40)
}
