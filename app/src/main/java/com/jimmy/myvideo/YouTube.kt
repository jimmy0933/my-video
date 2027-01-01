package com.jimmy.myvideo

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Built-in YouTube extraction and track download via yt-dlp (youtubedl-android).
 * Uses only MP4/M4A formats so Android's [Remuxer] can merge video + audio without bundling FFmpeg.
 */
object YouTube {
    @Volatile private var initialized = false
    @Volatile private var updateTried = false
    private val initLock = Any()

    fun isUrl(url: String): Boolean = isYouTube(url)

    fun targetUrl(request: DetectRequest): String =
        if (isYouTube(request.frameUrl)) request.frameUrl else request.pageUrl

    private fun ensureInit(context: Context) {
        val app = context.applicationContext
        if (!initialized) {
            synchronized(initLock) {
                if (!initialized) {
                    YoutubeDL.getInstance().init(app)
                    initialized = true
                }
            }
        }
        // The bundled yt-dlp in youtubedl-android 0.18.1 is from Nov 2025; YouTube returns 403 until updated.
        if (version(app) == null && !updateTried) {
            synchronized(initLock) {
                if (version(app) == null && !updateTried) {
                    updateTried = true
                    runCatching {
                        val status = YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE)
                        AppLog.log("YouTube", "自動更新 yt-dlp：$status 版本=" + (version(app) ?: "未知"))
                    }.onFailure { AppLog.error("YouTube", "自動更新 yt-dlp 失敗", it) }
                }
            }
        }
    }

    /** Current updated yt-dlp version, or null if still on the bundled version. */
    fun version(context: Context): String? = runCatching {
        YoutubeDL.getInstance().version(context.applicationContext)
    }.getOrNull()

    /** Updates the bundled yt-dlp binary in place using the official stable channel. */
    suspend fun update(context: Context): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!initialized) {
            synchronized(initLock) {
                if (!initialized) {
                    YoutubeDL.getInstance().init(app)
                    initialized = true
                }
            }
        }
        updateTried = true
        val status = YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE)
        val ver = version(app)
        AppLog.log("YouTube", "手動更新 yt-dlp：$status 版本=" + (ver ?: "未知"))
        when (status) {
            YoutubeDL.UpdateStatus.DONE -> "yt-dlp 已更新" + (ver?.let { "（$it）" } ?: "")
            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp 已經是最新版" + (ver?.let { "（$it）" } ?: "")
            else -> "yt-dlp 更新失敗，請稍後再試"
        }
    }

    private fun applyCommonOptions(context: Context, request: YoutubeDLRequest) {
        val cache = File(context.applicationContext.cacheDir, "ytdlp-cache").apply { mkdirs() }
        request.addOption("--cache-dir", cache.absolutePath)
        if (version(context) != null) {
            request.addOption("--remote-components", "ejs:github")
        }
    }

    /** Runs yt-dlp with cancellation wired to destroyProcessById so pause/cancel stops immediately. */
    private suspend fun execute(
        request: YoutubeDLRequest,
        onProgress: (Float, Long, String) -> Unit = { _, _, _ -> }
    ): String {
        val processId = "myvideo-" + UUID.randomUUID()
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                cancelled.set(true)
                runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
            }
            val worker = Thread({
                if (cancelled.get()) return@Thread
                try {
                    val response = YoutubeDL.getInstance().execute(request, processId, false) { progress, eta, line ->
                        if (cont.isActive) onProgress(progress, eta, line)
                    }
                    if (cancelled.get()) {
                        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
                        return@Thread
                    }
                    if (cont.isActive) cont.resume(response.out)
                } catch (e: Throwable) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }, "ytdlp-$processId")
            worker.isDaemon = true
            worker.start()
        }
    }

    suspend fun resolve(context: Context, request: DetectRequest): Resolver.Result = withContext(Dispatchers.IO) {
        val url = targetUrl(request)
        try {
            ensureInit(context)
            AppLog.log("YouTube", "解析 yt-dlp=" + (version(context) ?: "內建舊版"))
            val cmd = YoutubeDLRequest(url).apply {
                applyCommonOptions(context, this)
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--skip-download")
            }
            val output = execute(cmd)
            val json = JSONObject(output.trim())
            parse(json, json.optString("webpage_url").ifBlank { url }, request.title)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.error("YouTube", "解析失敗 $url", e)
            Resolver.Result(emptyList(), listOf(friendlyError(e)))
        }
    }

    /** Downloads the chosen video track (and optional audio track) into [dir] for merging or saving. */
    suspend fun download(
        context: Context,
        item: DownloadRecord,
        dir: File,
        onProgress: (Double, Long) -> Unit
    ): Fetched = withContext(Dispatchers.IO) {
        dir.mkdirs()
        ensureInit(context)
        AppLog.log("YouTube", "下載 yt-dlp=" + (version(context) ?: "內建舊版"))
        val hasSeparateAudio = item.audioTrack.isNotBlank()
        val videoFile = File(dir, item.id.toString() + ".v0")
        val audioFile = if (hasSeparateAudio) File(dir, item.id.toString() + ".a0") else null
        val height = Regex("^(\\d+)P").find(item.label)?.groupValues?.get(1)?.toIntOrNull()

        suspend fun fetchTrack(
            formatId: String,
            fallbackSelector: String,
            target: File,
            startFraction: Double,
            span: Double,
            previousBytes: Long
        ) {
            currentCoroutineContext().ensureActive()
            val part = File(target.path + ".part")
            if (target.isFile && target.length() > 1024L && !part.isFile) {
                onProgress(startFraction + span, previousBytes + target.length())
                return
            }

            suspend fun attempt(formatSpec: String, extractorArgs: String?) {
                val cmd = YoutubeDLRequest(item.url).apply {
                    applyCommonOptions(context, this)
                    addOption("-f", formatSpec)
                    if (extractorArgs != null) addOption("--extractor-args", extractorArgs)
                    addOption("--no-playlist")
                    addOption("--continue")
                    addOption("--newline")
                    addOption("--no-warnings")
                    addOption("--retries", 5)
                    addOption("--fragment-retries", 5)
                    addOption("-o", target.absolutePath)
                }
                execute(cmd) { percent, _, _ ->
                    val fraction = if (percent in 0f..100f) percent / 100.0 else 0.0
                    val bytes = previousBytes + (if (target.isFile) target.length() else part.length())
                    onProgress(startFraction + fraction * span, bytes)
                }
            }

            val strategies = listOf(
                formatId to null,
                "$formatId/$fallbackSelector" to "youtube:player_client=android_vr",
                "$formatId/$fallbackSelector" to "youtube:player_client=web_safari,mweb"
            )
            var lastError: Exception? = null
            for ((index, pair) in strategies.withIndex()) {
                currentCoroutineContext().ensureActive()
                val (spec, args) = pair
                if (index > 0) {
                    target.delete()
                    part.delete()
                    AppLog.log("YouTube", "改用備用模式重試($index)：$args")
                }
                try {
                    attempt(spec, args)
                    lastError = null
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    val msg = e.message.orEmpty()
                    val retryable = msg.contains("403", true) ||
                        msg.contains("Forbidden", true) ||
                        msg.contains("Requested format is not available", true)
                    if (!retryable) break
                }
            }
            if (lastError != null) throw IOException(friendlyError(lastError), lastError)
            if (!target.isFile || target.length() == 0L) throw IOException("yt-dlp 沒有產生檔案，請稍後再試或更新 yt-dlp")
        }

        val videoFallback = when {
            item.extension == "m4a" -> "bestaudio[ext=m4a]/bestaudio[acodec^=mp4a]"
            hasSeparateAudio && height != null -> "bestvideo[height<=$height][ext=mp4]/bestvideo[ext=mp4]"
            hasSeparateAudio -> "bestvideo[ext=mp4]"
            else -> "best[ext=mp4]"
        }
        val audioFallback = "bestaudio[ext=m4a]/bestaudio[acodec^=mp4a]"

        if (audioFile != null) {
            fetchTrack(item.videoTrack, videoFallback, videoFile, 0.0, 0.80, 0L)
            fetchTrack(item.audioTrack, audioFallback, audioFile, 0.80, 0.20, videoFile.length())
            Fetched(listOf(videoFile), listOf(audioFile), fragmented = true)
        } else {
            fetchTrack(item.videoTrack, videoFallback, videoFile, 0.0, 1.0, 0L)
            Fetched(listOf(videoFile), emptyList(), fragmented = true)
        }
    }

    private fun friendlyError(e: Throwable): String {
        val raw = e.message.orEmpty()
        return when {
            raw.contains("Sign in to confirm", true) || raw.contains("bot", true) ->
                "YouTube 要求驗證（非機器人檢查），目前無法下載這部影片"
            raw.contains("403", true) || raw.contains("Forbidden", true) ->
                "YouTube 拒絕下載（HTTP 403），請到設定頁更新 yt-dlp 後再試"
            raw.contains("Private video", true) -> "這是私人影片，無法下載"
            raw.contains("Video unavailable", true) -> "這部影片無法取得"
            raw.contains("age", true) && raw.contains("confirm", true) -> "這部影片有年齡限制，無法下載"
            raw.contains("live", true) && raw.contains("event", true) -> "這是直播或尚未開播，無法下載"
            raw.contains("DRM", true) -> "這部影片有 DRM 保護，無法下載"
            raw.isBlank() -> "YouTube 解析或下載失敗，可到設定更新 yt-dlp 後再試"
            else -> raw.lineSequence().lastOrNull { it.isNotBlank() }?.take(200) ?: raw.take(200)
        }
    }

    private data class FormatEntry(
        val id: String,
        val ext: String,
        val vcodec: String,
        val acodec: String,
        val height: Int,
        val fps: Int,
        val abr: Double,
        val tbr: Double,
        val sizeBytes: Long,
        val sizeEstimated: Boolean,
        val hasVideo: Boolean,
        val hasAudio: Boolean
    ) {
        val codecRank: Int get() = when {
            vcodec.startsWith("avc1") || vcodec.startsWith("h264") -> 0
            vcodec.startsWith("hev1") || vcodec.startsWith("hvc1") -> 1
            vcodec.startsWith("av01") -> 2
            else -> 3
        }
        val codecSuffix: String get() = when {
            vcodec.startsWith("hev1") || vcodec.startsWith("hvc1") -> "（H.265）"
            vcodec.startsWith("av01") -> "（AV1）"
            else -> ""
        }
    }

    /** Pure JSON parser for `yt-dlp --dump-single-json` output; keeps only MP4 video + M4A audio formats. */
    internal fun parse(json: JSONObject, pageUrl: String, fallbackTitle: String): Resolver.Result {
        val liveStatus = json.optString("live_status")
        if (json.optBoolean("is_live") || liveStatus in setOf("is_live", "is_upcoming")) {
            return Resolver.Result(emptyList(), listOf("這是直播或尚未開播，無法下載"))
        }
        val title = VideoTitle.choose(listOf(json.optString("title"), fallbackTitle), pageUrl)
        val duration = json.optDouble("duration", 0.0).takeIf { it.isFinite() && it > 0 } ?: 0.0
        val array = json.optJSONArray("formats") ?: return Resolver.Result(emptyList(), listOf("找不到可下載的格式"))

        val skipProtocols = setOf("m3u8", "m3u8_native", "http_dash_segments", "mhtml", "rtmp", "rtmps")
        val entries = (0 until array.length()).mapNotNull { i ->
            val f = array.optJSONObject(i) ?: return@mapNotNull null
            if (f.optBoolean("has_drm")) return@mapNotNull null
            val id = f.optString("format_id").trim().ifBlank { return@mapNotNull null }
            val ext = f.optString("ext").lowercase()
            if (ext == "mhtml") return@mapNotNull null
            val protocol = f.optString("protocol").lowercase()
            if (protocol in skipProtocols) return@mapNotNull null
            val vcodec = f.optString("vcodec").lowercase()
            val acodec = f.optString("acodec").lowercase()
            val hasVideo = vcodec.isNotBlank() && vcodec != "none"
            val hasAudio = acodec.isNotBlank() && acodec != "none"
            if (!hasVideo && !hasAudio) return@mapNotNull null
            val exact = f.optLong("filesize", 0L).takeIf { it > 0 }
            val approx = f.optLong("filesize_approx", 0L).takeIf { it > 0 }
            val tbr = f.optDouble("tbr", 0.0).takeIf { it.isFinite() && it > 0 } ?: 0.0
            val abr = f.optDouble("abr", 0.0).takeIf { it.isFinite() && it > 0 } ?: 0.0
            val estimatedFromRate = if (tbr > 0 && duration > 0) (tbr * 1000.0 / 8.0 * duration).toLong() else 0L
            val size = exact ?: approx ?: estimatedFromRate
            FormatEntry(
                id = id,
                ext = ext,
                vcodec = vcodec,
                acodec = acodec,
                height = f.optInt("height", 0).coerceAtLeast(0),
                fps = f.optDouble("fps", 0.0).takeIf { it.isFinite() }?.toInt()?.coerceAtLeast(0) ?: 0,
                abr = abr,
                tbr = tbr,
                sizeBytes = size,
                sizeEstimated = exact == null && size > 0,
                hasVideo = hasVideo,
                hasAudio = hasAudio
            )
        }

        val bestAudio = entries
            .filter { it.hasAudio && !it.hasVideo && (it.ext == "m4a" || it.acodec.startsWith("mp4a")) }
            .sortedWith(compareByDescending<FormatEntry> { it.acodec.startsWith("mp4a") }
                .thenByDescending { it.abr }
                .thenByDescending { it.tbr })
            .firstOrNull()

        val videoCandidates = entries.filter { entry ->
            entry.hasVideo && entry.ext == "mp4" && entry.height > 0 && (entry.hasAudio || bestAudio != null)
        }

        // One best candidate per height: prefer H.264 (avc1) for widest compatibility, then higher bitrate.
        val pickedVideos = videoCandidates
            .groupBy { it.height }
            .values
            .map { group ->
                group.sortedWith(
                    compareBy<FormatEntry> { it.codecRank }
                        .thenByDescending { it.fps > 30 }
                        .thenByDescending { it.tbr }
                        .thenByDescending { it.hasAudio }
                ).first()
            }
            .sortedByDescending { it.height }

        val choices = pickedVideos.map { v ->
            val separateAudio = if (v.hasAudio) null else bestAudio
            val totalSize = v.sizeBytes + (separateAudio?.sizeBytes ?: 0L)
            val estimated = (v.sizeEstimated || separateAudio?.sizeEstimated == true) ||
                (v.sizeBytes == 0L || (separateAudio != null && separateAudio.sizeBytes == 0L))
            val fpsLabel = if (v.fps >= 48) "${v.fps}" else ""
            StreamChoice(
                title = title,
                label = "${v.height}P$fpsLabel${v.codecSuffix}",
                kind = MediaUrl.YT,
                url = pageUrl,
                videoTrack = v.id,
                audioTrack = separateAudio?.id.orEmpty(),
                extension = "mp4",
                height = v.height,
                sizeBytes = totalSize,
                sizeEstimated = estimated && totalSize > 0,
                seconds = duration,
                playing = true,
                listed = true
            )
        }.toMutableList()

        if (bestAudio != null) {
            val rate = bestAudio.abr.toInt().takeIf { it > 0 } ?: bestAudio.tbr.toInt().takeIf { it > 0 }
            choices += StreamChoice(
                title = title,
                label = if (rate != null) "純音訊 ${rate}k" else "純音訊",
                kind = MediaUrl.YT,
                url = pageUrl,
                videoTrack = bestAudio.id,
                audioTrack = "",
                extension = "m4a",
                height = 0,
                sizeBytes = bestAudio.sizeBytes,
                sizeEstimated = bestAudio.sizeEstimated,
                seconds = duration,
                playing = true,
                listed = true
            )
        }

        return if (choices.isNotEmpty()) Resolver.Result(choices, emptyList())
        else Resolver.Result(emptyList(), listOf("找不到支援的 MP4 或 M4A 格式"))
    }
}
