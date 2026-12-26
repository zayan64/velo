package com.example.data.extractor

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

data class HeadlessSniffResult(
    val title: String,
    val mediaUrls: List<String>,
    val referer: String,
    val cookie: String,
)

object HeadlessWebSniffer {
    private val SNIFF_EXTS = setOf(
        "m3u8", "mp4", "webm", "mkv", "mov", "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav",
        "pdf", "zip", "rar", "7z", "apk", "epub",
    )

    private const val JS_AUTO_SCAN = """
    (function() {
      try {
        var title = document.title || '';
        if (title) window.VeloAuto.onTitle(title);

        var videos = document.querySelectorAll('video');
        for (var v = 0; v < videos.length; v++) {
          var vid = videos[v];
          var src = vid.currentSrc || vid.src || vid.getAttribute('src') || '';
          if (src && src.indexOf('http') === 0) {
            window.VeloAuto.onMediaFound(src);
          }
          try {
            vid.muted = true;
            var p = vid.play();
            if (p && p.catch) p.catch(function(){});
          } catch (e) {}
        }

        var sources = document.querySelectorAll('source, audio');
        for (var i = 0; i < sources.length; i++) {
          var el = sources[i];
          var s = el.currentSrc || el.src || el.getAttribute('src') || '';
          if (s && s.indexOf('http') === 0) {
            window.VeloAuto.onMediaFound(s);
          }
        }

        var playBtns = document.querySelectorAll('button[aria-label*="Play" i], .EmbedSidecarVideoPlayButton, [role="button"][aria-label*="Play" i]');
        for (var b = 0; b < playBtns.length; b++) {
          try { playBtns[b].click(); } catch (e) {}
        }

        var scripts = document.querySelectorAll('script');
        for (var j = 0; j < scripts.length; j++) {
          var txt = scripts[j].textContent || '';
          if (txt.indexOf('video_url') >= 0) {
            var m = txt.match(/"video_url"\s*:\s*"([^"]+)"/);
            if (m && m[1]) {
              var clean = m[1].replace(/\\\//g, '/').replace(/\\u0026/g, '&');
              if (clean.indexOf('http') === 0) {
                window.VeloAuto.onMediaFound(clean);
              }
            }
          }
        }
      } catch (e) {}
    })();
    """

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    suspend fun sniff(
        appContext: Context,
        rawUrl: String,
        timeoutMs: Long = 10_000L,
    ): HeadlessSniffResult? = withContext(Dispatchers.Main) {
        val targetUrl = WebMediaExtractor.instagramEmbedUrlOrNull(rawUrl) ?: rawUrl.trim()
        if (!targetUrl.startsWith("http://", ignoreCase = true) &&
            !targetUrl.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext null
        }

        suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            val found = linkedSetOf<String>()
            @Volatile var pageTitle = ""
            var finished = false
            var settleScheduled = false
            var webView: WebView? = null

            val scanRunnable = object : Runnable {
                override fun run() {
                    if (finished) return
                    runCatching { webView?.evaluateJavascript(JS_AUTO_SCAN, null) }
                    handler.postDelayed(this, 1_200L)
                }
            }

            fun finish() {
                if (finished) return
                finished = true
                handler.removeCallbacksAndMessages(null)
                val cookie = found.firstOrNull()?.let { firstUrl ->
                    runCatching { CookieManager.getInstance().getCookie(firstUrl).orEmpty() }.getOrDefault("")
                }.orEmpty()
                runCatching {
                    webView?.stopLoading()
                    webView?.removeJavascriptInterface("VeloAuto")
                    webView?.destroy()
                }
                webView = null

                if (cont.isActive) {
                    if (found.isEmpty()) {
                        cont.resume(null)
                    } else {
                        val sorted = found.sortedBy { u ->
                            when {
                                u.contains(".m3u8", true) -> 0
                                u.contains(".mp4", true) -> 1
                                u.contains(".m4a", true) || u.contains(".mp3", true) -> 2
                                else -> 3
                            }
                        }
                        cont.resume(
                            HeadlessSniffResult(
                                title = pageTitle.trim(),
                                mediaUrls = sorted,
                                referer = targetUrl,
                                cookie = cookie,
                            ),
                        )
                    }
                }
            }

            fun recordUrl(url: String) {
                if (finished) return
                if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
                handler.post {
                    if (finished) return@post
                    if (found.add(url) && !settleScheduled) {
                        settleScheduled = true
                        // Wait briefly after the first match to collect any higher-res / .m3u8 siblings
                        handler.postDelayed({ finish() }, 1_800L)
                    }
                }
            }

            cont.invokeOnCancellation {
                handler.post { finish() }
            }

            try {
                val wv = WebView(appContext).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.userAgentString = WebMediaExtractor.DESKTOP_USER_AGENT
                    settings.blockNetworkImage = true
                    CookieManager.getInstance().setAcceptCookie(true)
                    addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun onMediaFound(url: String) {
                                recordUrl(url)
                            }

                            @JavascriptInterface
                            fun onTitle(t: String) {
                                if (t.isNotBlank()) {
                                    handler.post {
                                        if (!finished && pageTitle.isBlank()) {
                                            pageTitle = t
                                        }
                                    }
                                }
                            }
                        },
                        "VeloAuto",
                    )
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val reqUrl = request?.url?.toString().orEmpty()
                            return !reqUrl.startsWith("http://", true) && !reqUrl.startsWith("https://", true)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            runCatching { view?.evaluateJavascript(JS_AUTO_SCAN, null) }
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val reqUrl = request?.url?.toString().orEmpty()
                            if (looksLikeMediaUrl(reqUrl)) {
                                recordUrl(reqUrl)
                            }
                            return super.shouldInterceptRequest(view, request)
                        }
                    }
                }
                webView = wv
                wv.loadUrl(targetUrl)
                handler.postDelayed(scanRunnable, 1_000L)
                handler.postDelayed({ finish() }, timeoutMs)
            } catch (_: Exception) {
                finish()
            }
        }
    }

    private fun looksLikeMediaUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        if (!lower.startsWith("http")) return false
        if (lower.contains("bytestart=") || lower.contains("byteend=")) return false
        val ext = lower.substringBefore('?').substringBefore('#').substringAfterLast('.', "")
        if (ext in SNIFF_EXTS) return true
        return lower.contains("mime_type=video") ||
            lower.contains("mime=video") ||
            lower.contains("video_mp4") ||
            lower.contains("mime_type=audio") ||
            lower.contains("mime=audio")
    }
}
