package com.jimmy.myvideo

import android.webkit.CookieManager
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

class HttpStatusException(val code: Int) : IOException(
    when (code) {
        401, 403, 410 -> "HTTP $code，連結已過期或網站不允許下載；請回到網頁重新播放再試"
        404 -> "HTTP 404，影片已不存在或連結已過期"
        else -> "伺服器回應 HTTP $code"
    }
) {
    val permanent get() = code in setOf(401, 403, 404, 410, 451)
}

object Http {
    /** A text, and where it really came from: relative addresses in it start there, not at the address asked for. */
    data class Page(val url: String, val text: String)

    const val FALLBACK_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /**
     * The browser's own cookies, looked up per address. OkHttp asks again for every redirect,
     * so a cookie is only ever sent to the site it belongs to.
     */
    private val browserCookies = object : CookieJar {
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val raw = runCatching { CookieManager.getInstance().getCookie(url.toString()) }.getOrNull()
                ?: return emptyList()
            return raw.split(';').mapNotNull { pair ->
                val name = pair.substringBefore('=').trim()
                if (name.isEmpty() || !pair.contains('=')) return@mapNotNull null
                runCatching {
                    Cookie.Builder().name(name).value(pair.substringAfter('=').trim())
                        .hostOnlyDomain(url.host).build()
                }.getOrNull()
            }
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {}
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .cookieJar(browserCookies)
        .build()

    val probeClient: OkHttpClient = client.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()

    fun request(url: String, referer: String, origin: String, userAgent: String): Request.Builder {
        val builder = try {
            Request.Builder().url(url)
        } catch (e: IllegalArgumentException) {
            throw IOException("影片網址格式錯誤", e)
        }
        // Header values come from web pages: anything OkHttp refuses is simply left out.
        fun header(name: String, value: String) {
            if (value.isNotBlank()) runCatching { builder.header(name, value) }
        }
        header("User-Agent", userAgent.ifBlank { FALLBACK_AGENT })
        header("Accept", "*/*")
        header("Referer", referer)
        header("Origin", origin)
        return builder
    }

    fun readText(response: Response, limit: Int = 8_000_000): String {
        val input = response.body?.byteStream() ?: throw IOException("伺服器回傳空白內容")
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16384)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (output.size() + n > limit) throw IOException("播放清單過大")
            output.write(buffer, 0, n)
        }
        return output.toString("UTF-8")
    }

    fun text(url: String, referer: String, origin: String, userAgent: String): Page =
        client.newCall(request(url, referer, origin, userAgent).build()).execute().use {
            if (!it.isSuccessful) throw HttpStatusException(it.code)
            Page(it.request.url.toString(), readText(it))
        }

    /** (start, total) of "bytes 0-99/1234"; total is -1 when unknown. */
    fun contentRange(value: String?): Pair<Long, Long>? {
        val m = Regex("(?i)bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)").matchEntire(value?.trim().orEmpty()) ?: return null
        return m.groupValues[1].toLong() to (m.groupValues[3].toLongOrNull() ?: -1L)
    }
}
