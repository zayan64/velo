package com.example.data.network

import com.example.data.extractor.LinkRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.util.concurrent.TimeUnit

object UrlNormalizer {
    private val NON_WEB = Regex("""(?i)\b(intent|magnet|data|blob|file|content|javascript|market):\S*""")
    private val WEB = Regex("""(?i)https?://[^\s<>"，。！？、）】」]+""")
    private const val TRAILING = ".,!?:;)]}\"'"
    private val SHORTENERS = setOf(
        "t.co", "bit.ly", "tinyurl.com", "vm.tiktok.com", "vt.tiktok.com", "redd.it",
        "pin.it", "fb.watch", "is.gd", "buff.ly", "ow.ly", "on.soundcloud.com", "lnkd.in",
    )
    private val client = VeloHttpClient.base.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    fun extract(text: String): HttpUrl? {
        val routed = LinkRouter.route(text) ?: return null
        var u = WEB.find(NON_WEB.replace(routed, " "))?.value ?: return null
        while (u.isNotEmpty() && u.last() in TRAILING) {
            if (u.last() == ')' && u.count { it == '(' } >= u.count { it == ')' }) break
            u = u.dropLast(1)
        }
        return u.toHttpUrlOrNull()
    }

    suspend fun resolve(url: HttpUrl): HttpUrl = withContext(Dispatchers.IO) {
        if (url.host == "youtu.be" && url.pathSegments.isNotEmpty()) {
            val id = url.pathSegments.first()
            if (id.isNotBlank()) {
                return@withContext "https://www.youtube.com/watch".toHttpUrl().newBuilder()
                    .addQueryParameter("v", id)
                    .build()
            }
        }
        if (url.host !in SHORTENERS) return@withContext url
        val bag = CallBag()
        cancelling(bag::cancelAll) {
            var current = url
            repeat(8) {
                val next = runCatching {
                    bag.track(client.newCall(Request.Builder().url(current).build())).execute().use { r ->
                        if (r.isRedirect) r.header("Location")?.let(current::resolve) else null
                    }
                }.getOrNull() ?: return@cancelling current
                current = next
            }
            current
        }
    }
}
