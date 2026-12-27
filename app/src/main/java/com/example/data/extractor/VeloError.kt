package com.example.data.extractor

import java.util.Locale

sealed class VeloError(val userMessage: String, val allowBrowserScan: Boolean) {
    data object DrmUnsupported : VeloError("Protected content. Velo can't download DRM streams.", false)
    data object LoginRequired : VeloError("This post is private or needs sign-in.", false)
    data object BotCheck : VeloError("The site is blocking automated access. Try again later.", true)
    data object LoginOrRateLimited :
        VeloError("This post is private or the site is limiting access. Try again later.", true)
    data object RateLimited : VeloError("Rate limit reached. Try again later.", false)
    data object LiveStream : VeloError("Live streams can't be saved. Try the Watch tab.", false)
    data object GeoBlocked : VeloError("Not available in your region.", false)
    data object Unavailable : VeloError("This media was removed or does not exist.", false)
    data object NetworkOffline : VeloError("Could not reach the site. Check your connection.", true)
    data object NoMediaFound : VeloError("No downloadable media found for this link.", true)
    data class Other(val detail: String) :
        VeloError(detail.ifBlank { "No downloadable media found." }, true)

    companion object {
        private fun re(p: String) = Regex(p)
        private val RULES: List<Pair<Regex, VeloError>> by lazy {
            listOf(
                re("""\bdrm\b|widevine|playready|fairplay|sample-aes""") to DrmUnsupported,
                re("""rate-limit reached or login required""") to LoginOrRateLimited,
                re("""not a bot|captcha|cloudflare""") to BotCheck,
                re("""private (video|post|account)|is private|members[- ]only|join this channel|login required|sign in|log in|registered users""") to LoginRequired,
                re("""\b429\b|rate.?limit|too many requests""") to RateLimited,
                re("""live (stream|event)|premieres in""") to LiveStream,
                re("""not (made this video )?available in your (country|location)|geo.?restrict""") to GeoBlocked,
                re("""\[generic\].*404|unsupported url|no video formats|unable to extract|403""") to NoMediaFound,
                re("""\b404\b|video unavailable|has been removed""") to Unavailable,
                re("""resolve|no address associated|unknown host|errno 7|transporterror|timed out|connection""") to NetworkOffline,
            )
        }

        fun from(raw: String?): VeloError {
            val m = raw.orEmpty().lowercase(Locale.US)
            return RULES.firstOrNull { it.first.containsMatchIn(m) }?.second ?: Other(raw.orEmpty())
        }
    }
}
