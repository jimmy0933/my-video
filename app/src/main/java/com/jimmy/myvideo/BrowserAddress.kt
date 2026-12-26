package com.jimmy.myvideo

import java.net.URI
import java.net.URLEncoder

/** URL parsing shared by the browser UI and local unit tests. */
object BrowserAddress {
    const val HOME = "about:blank"

    fun isWebUrl(url: String): Boolean =
        Regex("(?i)^https?://[^/?#\\s@]+([/?#].*)?$").matches(url)

    fun googleSearch(text: String, videosOnly: Boolean = false): String =
        "https://www.google.com/search?q=" + URLEncoder.encode(text.trim(), "UTF-8") +
            if (videosOnly) "&tbm=vid" else ""

    /** What was typed in the address bar: an address is opened, anything else is Googled. */
    fun navigateInput(input: String): String? {
        val text = input.trim()
        if (text.isEmpty()) return null
        if (isWebUrl(text)) return text
        // Never treat file:, javascript:, intent:, content: or data: as an address.
        if (Regex("(?i)^(file|javascript|intent|content|data|about|blob):").containsMatchIn(text)) return null
        val looksLikeHost = Regex(
            "(?i)^([a-z0-9-]+\\.)+[a-z]{2,}(:\\d+)?([/?#]\\S*)?$|^\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?(/\\S*)?$"
        ).matches(text)
        return if (looksLikeHost) "https://$text" else googleSearch(text)
    }

    /** First link inside shared text ("Title https://..."), else null. Chinese punctuation ends it. */
    fun firstLink(text: String): String? =
        Regex("(?i)https?://[^\\s\"'<>\u3000，。！？；：、…（）「」『』【】《》〈〉“”‘’]+").find(text)?.value?.takeIf(::isWebUrl)

    fun host(url: String): String =
        runCatching { URI(url).host }.getOrNull()?.removePrefix("www.")
            ?: url.substringAfter("://").substringBefore('/').removePrefix("www.")

    fun displayName(url: String): String = if (url == HOME) "新分頁" else host(url)
}
