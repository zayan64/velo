package com.example.data.extractor

import android.content.Intent
import java.util.Locale

/**
 * Pre-routes non-HTTP schemes and identifies special protocols, pointer files,
 * and manifest types that should bypass direct HTTP probing.
 */
object LinkRouter {
    private val POINTER_EXTS = setOf("m3u", "pls", "asx", "wpl")
    private val YTDLP_ONLY_MANIFEST_EXTS = setOf("ism", "isml", "f4m")
    private val HTTP_URL_REGEX = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

    /**
     * Converts `ipfs://` and `intent:` URIs to standard `http`/`https` URLs when possible.
     * Returns `null` if an `intent:` URI has no safe `http`/`https` fallback URL.
     */
    fun route(raw: String): String? {
        val s = raw.trim()
        val lower = s.lowercase(Locale.US)
        return when {
            lower.startsWith("ipfs://") -> {
                val remainder = s.substring(7).trimStart('/')
                val cidPath = if (remainder.startsWith("ipfs/", ignoreCase = true)) {
                    remainder.substring(5)
                } else {
                    remainder
                }
                if (cidPath.isBlank()) null else "https://ipfs.io/ipfs/$cidPath"
            }

            lower.startsWith("intent:") -> runCatching {
                val fallback = Intent.parseUri(s, Intent.URI_INTENT_SCHEME)
                    .getStringExtra("browser_fallback_url")
                    ?.trim()
                if (fallback != null && (fallback.startsWith("http://", true) || fallback.startsWith("https://", true))) {
                    fallback
                } else {
                    null
                }
            }.getOrNull()

            else -> s
        }
    }

    fun isDataUri(s: String): Boolean = s.trim().startsWith("data:", ignoreCase = true)
    fun isContentUri(s: String): Boolean = s.trim().startsWith("content://", ignoreCase = true)
    fun isFileUri(s: String): Boolean = s.trim().startsWith("file://", ignoreCase = true)
    fun isFtpUrl(s: String): Boolean {
        val t = s.trim().lowercase(Locale.US)
        return t.startsWith("ftp://") || t.startsWith("ftps://")
    }
    fun isSftpUrl(s: String): Boolean = s.trim().startsWith("sftp://", ignoreCase = true)
    fun isRtmpUrl(s: String): Boolean {
        val t = s.trim().lowercase(Locale.US)
        return t.startsWith("rtmp://") || t.startsWith("rtmps://")
    }
    fun isMagnetOrTorrent(s: String): Boolean {
        val t = s.trim().lowercase(Locale.US)
        val path = t.substringBefore('?').substringBefore('#')
        return t.startsWith("magnet:") || path.endsWith(".torrent")
    }
    fun isUdpOrRtpUrl(s: String): Boolean {
        val t = s.trim().lowercase(Locale.US)
        return t.startsWith("udp://") || t.startsWith("rtp://")
    }

    fun isSpecialScheme(s: String): Boolean =
        isDataUri(s) || isContentUri(s) || isFileUri(s) || isFtpUrl(s) ||
            isSftpUrl(s) || isRtmpUrl(s) || isMagnetOrTorrent(s) || isUdpOrRtpUrl(s)

    fun looksLikePointerFile(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        if (path.endsWith(".m3u8")) return false
        val ext = path.substringAfterLast('.', "")
        return ext in POINTER_EXTS
    }

    fun looksLikeYtDlpOnlyManifest(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        val ext = path.substringAfterLast('.', "")
        return ext in YTDLP_ONLY_MANIFEST_EXTS
    }

    /**
     * Extracts the first `http://` or `https://` media URL from a `.m3u`, `.pls`, `.asx`, or `.wpl` pointer file.
     */
    fun extractFirstPointerUrl(content: String): String? {
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val candidate = if (line.contains("=") && line.substringBefore("=").trim().lowercase(Locale.US).startsWith("file")) {
                line.substringAfter("=").trim()
            } else {
                line
            }
            val match = HTTP_URL_REGEX.find(candidate)?.value
            if (match != null) {
                return match.trimEnd('"', '\'', '>', ';', ',')
            }
        }
        return null
    }
}
