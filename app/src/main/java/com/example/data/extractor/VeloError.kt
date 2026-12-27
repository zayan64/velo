package com.example.data.extractor

import java.util.Locale

sealed class VeloError(val userMessage: String, val allowBrowserScan: Boolean) {
    data object DrmUnsupported : VeloError(
        "Protected content. Velo can't download DRM-protected streams.",
        allowBrowserScan = false,
    )
    data object LoginRequired : VeloError(
        "This post requires sign-in or is private.",
        allowBrowserScan = false,
    )
    data object RateLimited : VeloError(
        "Rate-limit reached. Try again later.",
        allowBrowserScan = false,
    )
    data object NetworkOffline : VeloError(
        "Could not reach the site. Check your connection and try again.",
        allowBrowserScan = true,
    )
    data object NoMediaFound : VeloError(
        "No downloadable media found for this link.",
        allowBrowserScan = true,
    )
    data class Other(val detail: String) : VeloError(
        detail.ifBlank { "No downloadable media found for this link." },
        allowBrowserScan = true,
    )

    companion object {
        fun from(rawMessage: String?): VeloError {
            val raw = rawMessage?.trim().orEmpty()
            val lower = raw.lowercase(Locale.US)
            return when {
                lower.contains("drm") || lower.contains("protected") || lower.contains("widevine") || lower.contains("playready") -> DrmUnsupported
                lower.contains("private") || lower.contains("login") || lower.contains("members-only") -> LoginRequired
                lower.contains("rate-limit") || lower.contains("429") -> RateLimited
                lower.contains("unable to resolve") ||
                    lower.contains("failed to resolve") ||
                    lower.contains("no address associated") ||
                    lower.contains("timed out") -> NetworkOffline
                lower.contains("no video formats") || lower.contains("unsupported url") -> NoMediaFound
                else -> Other(raw)
            }
        }
    }
}
