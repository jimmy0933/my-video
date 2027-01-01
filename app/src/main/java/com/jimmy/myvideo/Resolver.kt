package com.jimmy.myvideo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.abs
import kotlin.math.max

/** One quality the user can pick. */
data class StreamChoice(
    val title: String,
    val label: String,
    val kind: String,
    val url: String,
    val audioUrl: String = "",
    val videoTrack: String = "",
    val audioTrack: String = "",
    val extension: String = "mp4",
    val height: Int = 0,
    val sizeBytes: Long = 0L,
    val sizeEstimated: Boolean = false,
    val seconds: Double = 0.0,
    val referer: String = "",
    val origin: String = "",
    val userAgent: String = "",
    /** This is (as far as can be told) the video that was playing. */
    val playing: Boolean = false,
    /** Named by a master playlist, with everything that says about it (separate sound, quality). */
    val listed: Boolean = false
) {
    val detail: String get() = listOfNotNull(
        kind.uppercase().takeIf { it != "FILE" && it != "YT" } ?: extension.uppercase(),
        seconds.takeIf { it > 0 }?.let(Sizes::time),
        (if (sizeEstimated && sizeBytes > 0) "約 " else "") + Sizes.label(sizeBytes),
        BrowserAddress.host(url)
    ).joinToString(" · ")
}

data class DetectRequest(
    val title: String,
    val pageUrl: String,
    val sources: List<MediaSource>,
    /** Address the playing element itself uses, when it is a plain file. */
    val playingUrl: String = "",
    val playingSeconds: Double = 0.0,
    /** Page inside the embedded player, if the video is in one. */
    val frameUrl: String = "",
    /** The player has already been started to get these sources. */
    val started: Boolean = false
)

object Resolver {
    data class Result(val choices: List<StreamChoice>, val failures: List<String>)

    private const val MIN_VIDEO_BYTES = 16L * 1024L

    /** Same video? Players and playlists round differently, so allow a small difference. */
    fun sameLength(a: Double, b: Double): Boolean =
        a > 0 && b > 0 && abs(a - b) <= max(2.0, max(a, b) * 0.01)

    /** Files that come in many numbered pieces from one folder are fragments, not videos. */
    fun withoutFragments(sources: List<MediaSource>, playingUrl: String): List<MediaSource> {
        fun folder(url: String) = url.substringBefore('?').substringBeforeLast('/')
        val crowded = sources.filter { it.kind == MediaUrl.FILE }.groupBy { folder(it.url) }
            .filterValues { it.size > 6 }.keys
        val streams = sources.any { it.kind != MediaUrl.FILE }
        return sources.filter {
            it.kind != MediaUrl.FILE || it.url == playingUrl || !streams || folder(it.url) !in crowded
        }
    }

    suspend fun resolve(request: DetectRequest): Result = withContext(Dispatchers.IO) {
        val sources = withoutFragments(request.sources.distinctBy { it.url }, request.playingUrl)
            .sortedWith(compareByDescending<MediaSource> { it.url == request.playingUrl }
                .thenByDescending { it.kind != MediaUrl.FILE }.thenByDescending { it.seenAt })
            .take(20)
        val gate = Semaphore(5)
        val failures = java.util.Collections.synchronizedList(mutableListOf<String>())
        // Playlists named inside a master playlist are the same video, not extra ones.
        val children = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val found = coroutineScope {
            sources.map { source ->
                async {
                    gate.withPermit {
                        try {
                            inspect(source, request.title, children)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            AppLog.log("偵測", source.kind + " " + source.url +
                                " 失敗：" + e.message)
                            failures += BrowserAddress.host(source.url) + "：" + (e.message ?: "無法讀取")
                            emptyList()
                        }
                    }
                }
            }.awaitAll().flatten()
        }.filterNot { it.url in children && it.kind == MediaUrl.HLS && !it.listed }
            .distinctBy { it.url.substringBefore('#') + "|" + it.videoTrack }
        Result(rank(found, request), failures.distinct())
    }

    fun rank(found: List<StreamChoice>, request: DetectRequest): List<StreamChoice> {
        fun exact(it: StreamChoice) = request.playingUrl.isNotBlank() && it.url == request.playingUrl
        val known = found.firstOrNull(::exact)
        val marked = found.map {
            // The element's own address is certain; the same length only suggests another quality.
            it.copy(playing = exact(it) || (sameLength(it.seconds, request.playingSeconds) &&
                (known == null || BrowserAddress.host(it.url) == BrowserAddress.host(known.url))))
        }
        // Only one thing on the page: no need to tell videos apart.
        val single = marked.map { it.seconds to BrowserAddress.host(it.url) }.distinct().size == 1
        return marked.map { if (single) it.copy(playing = true) else it }.sortedWith(
            compareByDescending<StreamChoice> { exact(it) }.thenByDescending { it.playing }
                .thenByDescending { it.height }.thenByDescending { it.sizeBytes }
        )
    }

    private suspend fun inspect(
        source: MediaSource, title: String, children: MutableSet<String>
    ): List<StreamChoice> {
        val request = Http.request(source.url, source.referer, source.origin, source.userAgent)
        if (source.kind == MediaUrl.FILE) request.header("Range", "bytes=0-1023")
        Http.probeClient.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            val mime = response.header("Content-Type").orEmpty()
            val kind = MediaUrl.kindOfMime(mime) ?: source.kind
            val finalUrl = response.request.url.toString()
            val template = StreamChoice(
                title = title, label = "", kind = kind, url = source.url,
                referer = source.referer, origin = source.origin, userAgent = source.userAgent
            )
            return when (kind) {
                MediaUrl.HLS -> hls(Http.readText(response), finalUrl, template, children)
                MediaUrl.DASH -> dash(Http.readText(response), finalUrl, template)
                else -> {
                    if (mime.contains("text/html", true) || mime.contains("json", true))
                        throw IOException("回傳的是網頁，不是影片")
                    val size = if (response.code == 206)
                        Http.contentRange(response.header("Content-Range"))?.second ?: -1L
                    else response.body?.contentLength() ?: -1L
                    if (size in 0 until MIN_VIDEO_BYTES) throw IOException("只是影片片段，不是完整影片")
                    val height = heightIn(source.url)
                    listOf(template.copy(
                        label = if (height > 0) height.toString() + "P" else "原始檔案",
                        extension = MediaUrl.extension(finalUrl, mime),
                        height = height, sizeBytes = size.coerceAtLeast(0L)
                    ))
                }
            }
        }
    }

    /** Quality written in the address: ".../1280x720/..." or "movie_720p.mp4". */
    fun heightIn(url: String): Int {
        val path = url.substringBefore('?')
        Regex("(?<!\\d)(\\d{3,4})x(\\d{3,4})(?!\\d)").find(path)?.let { return it.groupValues[2].toInt() }
        return Regex("(?i)(?<![a-z0-9])(144|240|360|480|540|576|720|1080|1440|2160)p?(?![a-z0-9])")
            .findAll(path.substringAfterLast('/')).lastOrNull()?.groupValues?.get(1)?.toInt() ?: 0
    }

    private fun estimate(seconds: Double, bitsPerSecond: Long) =
        if (seconds > 0 && bitsPerSecond > 0) (seconds * bitsPerSecond / 8).toLong() else 0L

    private suspend fun hls(
        text: String, url: String, template: StreamChoice, children: MutableSet<String>
    ): List<StreamChoice> {
        if (!Hls.isPlaylist(text)) throw IOException("播放清單格式錯誤")
        fun check(playlist: String) {
            if (Hls.isEncrypted(playlist)) throw IOException("這個影片使用加密串流，無法下載")
            if (Hls.isLive(playlist)) throw IOException("這是直播，無法下載")
        }
        if (!Hls.isMaster(text)) {
            check(text)
            val height = heightIn(url)
            return listOf(template.copy(
                label = if (height > 0) height.toString() + "P" else "原始畫質",
                url = url, seconds = Hls.duration(text)
            ))
        }
        if (Hls.isEncrypted(text)) throw IOException("這個影片使用加密串流，無法下載")
        val variants = Hls.variants(text, url)
        if (variants.isEmpty()) throw IOException("播放清單沒有影片")
        variants.forEach {
            children += it.url
            if (it.audioUrl.isNotBlank()) children += it.audioUrl
        }
        // Every quality has the same length and protection: reading one is enough.
        var first = ""
        var problem: Exception? = null
        for (variant in variants.take(3)) {
            try {
                val page = Http.text(variant.url, template.referer, template.origin, template.userAgent, Http.probeClient)
                first = page.text
                children += page.url
                break
            } catch (e: IOException) {
                problem = e
                // This server does not answer; the other qualities are there too.
                if (e is java.io.InterruptedIOException) break
            }
        }
        if (first.isEmpty()) throw problem ?: IOException("播放清單無法讀取")
        check(first)
        val seconds = Hls.duration(first)
        return variants.map {
            template.copy(
                label = when {
                    it.height > 0 -> it.height.toString() + "P"
                    it.bandwidth > 0 -> (it.bandwidth / 1000).toString() + " kbps"
                    else -> "自動畫質"
                },
                url = it.url, audioUrl = it.audioUrl, height = it.height, seconds = seconds,
                sizeBytes = estimate(seconds, it.bandwidth), sizeEstimated = true, listed = true
            )
        }
    }

    private fun dash(text: String, url: String, template: StreamChoice): List<StreamChoice> {
        val info = Dash.parse(text, url)
        val audio = info.bestAudio
        return info.videos.map {
            template.copy(
                label = if (it.height > 0) it.height.toString() + "P" else "自動畫質",
                url = url, videoTrack = it.id, audioTrack = audio?.id.orEmpty(),
                height = it.height, seconds = info.seconds,
                sizeBytes = estimate(info.seconds, it.bandwidth + (audio?.bandwidth ?: 0L)), sizeEstimated = true
            )
        }
    }
}
