package com.jimmy.myvideo

import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** [wait]: seconds the server asks to be left alone; 0 = it did not say. */
class HttpStatusException(val code: Int, val wait: Long = 0L) : IOException(
    when (code) {
        401, 403, 410 -> "HTTP $code，連結已過期或網站不允許下載；請回到網頁重新播放再試"
        404 -> "HTTP 404，影片已不存在或連結已過期"
        else -> "伺服器回應 HTTP $code"
    }
) {
    constructor(response: Response) : this(response.code, Http.waitSeconds(response.header("Retry-After")))

    val permanent get() = code in setOf(401, 403, 404, 410, 451)
    /** Too much to do right now; the same request may well work a little later. */
    val busy get() = code in setOf(408, 429, 502, 503, 504)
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
            return cookies(raw, url.host)
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {}
    }

    /** Cookies OkHttp cannot send (Chinese text, for example) are left out: one would stop the whole request. */
    fun cookies(raw: String, host: String): List<Cookie> = raw.split(';').mapNotNull { pair ->
        val name = pair.substringBefore('=').trim()
        if (name.isEmpty() || !pair.contains('=') || pair.trim().any { it !in ' '..'~' }) return@mapNotNull null
        runCatching {
            Cookie.Builder().name(name).value(pair.substringAfter('=').trim()).hostOnlyDomain(host).build()
        }.getOrNull()
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .cookieJar(browserCookies)
        .build()

    /** Opens a fresh HTTP/1.1 TCP connection per request so retries can escape a bad edge node. */
    val freshClient: OkHttpClient = client.newBuilder()
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        // Not the same server of the site every time: one may have what another lacks.
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = okhttp3.Dns.SYSTEM.lookup(hostname).shuffled()
        })
        .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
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

    /** Like execute().use, but a cancelled coroutine ends the request at once instead of at its timeout. */
    suspend fun <T> load(client: OkHttpClient, request: Request, use: suspend (Response) -> T): T = coroutineScope {
        val call = client.newCall(request)
        val finished = AtomicBoolean()
        val watch = launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { if (!finished.get()) call.cancel() }
        }
        try {
            call.execute().use { use(it) }
        } catch (e: IOException) {
            // Ended by the cancellation above: that is no connection problem.
            ensureActive()
            throw e
        } finally {
            finished.set(true)
            watch.cancel()
        }
    }

    suspend fun text(url: String, referer: String, origin: String, userAgent: String, client: OkHttpClient = this.client): Page =
        load(client, request(url, referer, origin, userAgent).build()) {
            if (!it.isSuccessful) throw HttpStatusException(it)
            Page(it.request.url.toString(), readText(it))
        }

    /** "Retry-After" is a number of seconds or a date. Never longer than a minute: asking again does no harm. */
    fun waitSeconds(value: String?, now: Long = System.currentTimeMillis()): Long {
        val text = value?.trim().orEmpty()
        val seconds = text.toLongOrNull() ?: runCatching {
            (java.time.ZonedDateTime.parse(text, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now) / 1000
        }.getOrDefault(0L)
        return seconds.coerceIn(0L, 60L)
    }

    /** (start, total) of "bytes 0-99/1234"; total is -1 when unknown. */
    fun contentRange(value: String?): Pair<Long, Long>? {
        val m = Regex("(?i)bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)").matchEntire(value?.trim().orEmpty()) ?: return null
        return m.groupValues[1].toLong() to (m.groupValues[3].toLongOrNull() ?: -1L)
    }
}
