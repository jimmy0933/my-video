package com.jimmy.myvideo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/** Files on disk, in playing order. [audio] is empty when the sound is inside [video]. */
data class Fetched(
    val video: List<File>, val audio: List<File>, val fragmented: Boolean, val skipped: Int = 0,
    /** Those of [video] that hold pieces of another quality, in place of pieces the picked one lacks. */
    val patches: Set<File> = emptySet(), val patched: Int = 0
)

/**
 * Gets the media of one download into [dir]. Everything can be continued later: files by
 * HTTP Range, streams by the number of pieces already written.
 */
class Fetcher(
    private val dir: File,
    private val item: DownloadRecord,
    private val client: OkHttpClient,
    private val readText: suspend (String) -> Http.Page,
    /** 0..1 done, bytes so far. */
    private val onProgress: (Double, Long) -> Unit,
    /** Returns once the phone has a network; false = it had one all the time, so that was not the problem. */
    private val waitForNetwork: suspend () -> Boolean = { false },
    private val retryDelay: Long = 1500L,
    private val retryClient: OkHttpClient? = null,
    /** In front of the names of all files, so that two sources of one download never mix. */
    private val prefix: String = "",
    /** Leave out a few pieces the server does not have, instead of failing. */
    private val maySkip: Boolean = true,
    /** Other sources of the video: a piece that is missing here is taken from the first that has it. */
    private val others: List<DownloadRecord> = emptyList()
) {
    private fun file(suffix: String) = File(dir, item.id.toString() + "." + prefix + suffix)
    private val stateFile = file("state")
    private val flaky = java.util.concurrent.atomic.AtomicBoolean(false)
    private val loggedInitialDiag = java.util.concurrent.atomic.AtomicBoolean(false)
    private val loggedRetryDiag = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var playlistHasQuery = false

    private data class Job(
        val part: String,
        val segment: Segment,
        val single: Boolean,
        val required: Boolean = false,
        val splitOnSkip: Boolean = false
    )

    private data class PiecesResult(
        val video: List<File>, val audio: List<File>, val skipped: Int, val patches: Set<File>, val patched: Int)

    /** Every piece of another source, in the same order as here. */
    private class Spare(val item: DownloadRecord, val segments: List<Segment>)
    private var spares: Deferred<List<Spare>>? = null

    suspend fun fetch(): Fetched {
        dir.mkdirs()
        if (item.kind == MediaUrl.FILE) {
            val target = file("v0")
            downloadFile(item.url, target) { done, total ->
                onProgress(if (total > 0) done.toDouble() / total else 0.0, done)
            }
            return Fetched(listOf(target), emptyList(), true)
        }
        val video: List<Part>
        val audio: List<Part>
        var seconds = 0.0
        var singleVideo = false
        var singleAudio = false
        if (item.kind == MediaUrl.DASH) {
            playlistHasQuery = item.url.contains('?')
            val info = page(item.url).let { Dash.parse(it.text, it.url) }
            val v = info.videos.firstOrNull { it.id == item.videoTrack } ?: info.videos.first()
            val a = info.tracks.firstOrNull { !it.video && it.id == item.audioTrack } ?: info.bestAudio
            video = listOf(v.part)
            audio = listOfNotNull(a?.part)
            singleVideo = v.singleFile
            singleAudio = a?.singleFile == true
        } else {
            playlistHasQuery = item.url.contains('?')
            video = page(item.url).let { seconds = Hls.duration(it.text); Hls.parts(it.text, it.url) }
            audio = if (item.audioUrl.isBlank()) emptyList()
                else page(item.audioUrl).let { Hls.parts(it.text, it.url) }
        }
        val muxed = audio.isEmpty()
        val videoParts = video.indices.map { "v$it" }
        val audioParts = audio.indices.map { "a$it" }
        val jobs = video.flatMapIndexed { i, p ->
            p.segments.mapIndexed { s, seg ->
                Job(videoParts[i], seg, singleVideo, required = p.fragmented && s == 0, splitOnSkip = muxed && !p.fragmented)
            }
        } + audio.flatMapIndexed { i, p ->
            p.segments.mapIndexed { s, seg ->
                Job(audioParts[i], seg, singleAudio, required = p.fragmented && s == 0, splitOnSkip = false)
            }
        }
        val replaceable = item.kind == MediaUrl.HLS && muxed && video.none { it.fragmented }
        return coroutineScope {
            if (replaceable && others.isNotEmpty())
                spares = async(Dispatchers.IO, kotlinx.coroutines.CoroutineStart.LAZY) { loadSpares(jobs.size, seconds) }
            try {
                val result = pieces(jobs, videoParts, audioParts)
                Fetched(result.video, result.audio, video.first().fragmented, result.skipped, result.patches, result.patched)
            } finally {
                spares?.cancel()
            }
        }
    }

    /** Only streams cut at the same places can lend a piece: as many pieces, and the same length. */
    private suspend fun loadSpares(count: Int, seconds: Double): List<Spare> = others.mapNotNull { other ->
        if (other.kind != MediaUrl.HLS || other.audioUrl.isNotBlank()) return@mapNotNull null
        try {
            val page = Http.text(other.url, other.referer, other.origin, other.userAgent, client)
            val parts = Hls.parts(page.text, page.url)
            val segments = parts.flatMap { it.segments }
            if (parts.any { it.fragmented } || segments.size != count || kotlin.math.abs(Hls.duration(page.text) - seconds) > 2.0) null
            else Spare(other, segments)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }.also { AppLog.log("下載", item.logName + " 缺片段，可從 " + it.size + "/" + others.size + " 個來源補") }

    /** Fetches piece [index]; returns where it came from: 0 = here, else the number of the spare source. */
    private suspend fun obtain(index: Int, segment: Segment, target: File): Int {
        val waiting = spares
        if (waiting == null) {
            downloadPiece(segment, target)
            return 0
        }
        var missing: HttpStatusException? = null
        // What a server lacks may be there a little later.
        for (round in 0 until SPARE_ROUNDS) {
            if (round > 0) delay(retryDelay * 2)
            try {
                downloadPiece(segment, target, missingTries = if (round == 0) 1 else 2)
                return 0
            } catch (e: HttpStatusException) {
                if (e.code != 404 && e.code != 410) throw e
                missing = e
            }
            for ((i, spare) in waiting.await().withIndex()) try {
                downloadPiece(spare.segments[index], target, spare.item, 1)
                return i + 1
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (isDiskFull(e)) throw e
            }
        }
        throw missing!!
    }

    private suspend fun page(url: String): Http.Page {
        var attempt = 0
        while (true) {
            try {
                return readText(url)
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (e !is HttpStatusException && waitForNetwork()) attempt = 0
                else if (++attempt >= tries(e, 1)) throw e
                delay(pause(e, attempt))
            }
        }
    }

    /** How often to ask, for a problem that may pass by itself; [other] = for all the rest. */
    private fun tries(e: IOException, other: Int) = when {
        connectionLost(e) || (e as? HttpStatusException)?.busy == true -> 8
        e is java.net.SocketTimeoutException || (e as? HttpStatusException)?.code == 500 -> 4
        else -> other
    }

    private fun pause(e: IOException, attempt: Int): Long {
        val code = (e as? HttpStatusException)?.code
        val cap = if (code == 404 || code == 410) 3_000L else 10_000L
        return maxOf(minOf(attempt * retryDelay, cap), ((e as? HttpStatusException)?.wait ?: 0L) * 1000L)
    }

    private suspend fun pieces(jobs: List<Job>, videoParts: List<String>, audioParts: List<String>): PiecesResult = coroutineScope {
        fun partFile(part: String, split: Int) = file(if (split == 0) part else "${part}_$split")
        // Where the last run stopped: pieces written, and the length of the file being written.
        val signature = item.kind + jobs.size + "/" + (videoParts.size + audioParts.size)
        val saved = runCatching { JSONObject(stateFile.readText()) }.getOrNull()
            ?.takeIf { it.optString("signature") == signature }
        var done = (saved?.optInt("done") ?: 0).coerceIn(0, jobs.size)
        val splits = HashMap<String, Int>()
        saved?.optJSONObject("splits")?.let { obj ->
            obj.keys().forEach { k -> obj.optInt(k).takeIf { it > 0 }?.let { splits[k] = it } }
        }
        var skipped = saved?.optInt("skipped") ?: 0
        var needSplit = saved?.optBoolean("needSplit") ?: false
        // Which source the last piece came from, and the files that hold pieces of another one than this.
        var source = saved?.optInt("source") ?: 0
        var patched = saved?.optInt("patched") ?: 0
        val patches = LinkedHashSet<String>()
        saved?.optJSONArray("patches")?.let { a -> (0 until a.length()).forEach { patches += a.getString(it) } }
        var lastFile: File? = null
        if (done > 0) {
            val lastName = saved!!.optString("last")
            val last = if (lastName.isNotEmpty()) File(dir, lastName)
                else partFile(jobs[done - 1].part, splits[jobs[done - 1].part] ?: 0)
            val length = saved.optLong("length")
            if (!last.isFile || last.length() < length ||
                (skipped == 0 && jobs.take(done).map { it.part }.distinct().any { !partFile(it, 0).isFile })) {
                done = 0
                splits.clear()
                skipped = 0
                needSplit = false
                source = 0
                patched = 0
                patches.clear()
            } else {
                RandomAccessFile(last, "rw").use { it.setLength(length) }
                lastFile = last
            }
        }
        val doneParts = jobs.take(done).map { it.part }.toSet()
        for (part in videoParts + audioParts) {
            val maxKept = if (part in doneParts) (splits[part] ?: 0) else -1
            if (maxKept < 0) {
                partFile(part, 0).delete()
                File(partFile(part, 0).path + ".fit.mp4").delete()
            }
            val start = file(part).name + "_"
            dir.listFiles { f -> f.name.startsWith(start) }.orEmpty().forEach { f ->
                val idx = f.name.removePrefix(start).substringBefore('.').toIntOrNull()
                if (idx == null || idx > maxKept) f.delete()
            }
        }

        var bytes = doneParts.sumOf { part ->
            (0..(splits[part] ?: 0)).sumOf { partFile(part, it).takeIf(File::isFile)?.length() ?: 0L }
        }
        var reported = 0L
        val ahead = ArrayDeque<Pair<File, Deferred<Result<Int>>>>()
        var next = done
        val maxSkips = if (others.isEmpty()) maxSkips(jobs.size) else maxSkips(jobs.size) * 5 / 2
        val maxStreak = if (others.isEmpty()) MAX_CONSECUTIVE_SKIPS else MAX_CONSECUTIVE_SKIPS * 2
        var streak = 0
        // Replaced in one step: half a file, when Android ends the app right here, would mean starting all over.
        val newState = file("state.new")
        fun save() {
            val splitsJson = JSONObject()
            splits.forEach { (k, v) -> if (v > 0) splitsJson.put(k, v) }
            newState.writeText(
                JSONObject()
                    .put("signature", signature)
                    .put("done", done)
                    .put("length", lastFile?.length() ?: 0L)
                    .put("last", lastFile?.name.orEmpty())
                    .put("skipped", skipped)
                    .put("splits", splitsJson)
                    .put("needSplit", needSplit)
                    .put("source", source).put("patched", patched).put("patches", org.json.JSONArray(patches.toList()))
                    .toString()
            )
            if (!newState.renameTo(stateFile)) throw IOException("無法儲存下載進度")
        }

        try {
            while (done < jobs.size) {
                currentCoroutineContext().ensureActive()
                if (done > 0 && jobs[done - 1].part != jobs[done].part) needSplit = false
                val job = jobs[done]
                if (job.single) {
                    val target = partFile(job.part, 0)
                    // A whole track in one file can be gigabytes: continue it by Range instead.
                    val part = File(dir, target.name + ".single")
                    downloadFile(job.segment.url, part) { have, total ->
                        onProgress((done + if (total > 0) have.toDouble() / total else 0.0) / jobs.size, bytes + have)
                    }
                    target.delete()
                    if (!part.renameTo(target)) throw IOException("無法儲存暫存檔")
                    lastFile = target
                    streak = 0
                    needSplit = false
                    bytes += target.length()
                    done++
                    next = done
                    save()
                    continue
                }
                // Fetch a few pieces ahead at once, but always write them in order.
                // Once the CDN starts returning 404/410, slow down to sequential like a browser player.
                val limit = if (flaky.get() && spares == null) 1 else PARALLEL
                while (ahead.size < limit && next < jobs.size && !jobs[next].single) {
                    val piece = file("piece" + next % (PARALLEL + 1))
                    val segment = jobs[next].segment
                    val index = next
                    // A failure is handled when its turn comes; thrown here it would end all the others.
                    ahead += piece to async(Dispatchers.IO) { runCatching { obtain(index, segment, piece) } }
                    next++
                }
                val (piece, work) = ahead.removeFirst()
                val answer = work.await()
                val error = answer.exceptionOrNull()
                if (error != null) {
                    piece.delete()
                    if (error is CancellationException) throw error
                    val is404 = (error as? HttpStatusException)?.code.let { it == 404 || (it == 410 && others.isNotEmpty()) }
                    if (maySkip && is404 && !job.required && skipped + 1 <= maxSkips && streak + 1 <= maxStreak) {
                        skipped++
                        streak++
                        val curFile = partFile(job.part, splits[job.part] ?: 0)
                        if (job.splitOnSkip && curFile.isFile && curFile.length() > 0L) needSplit = true
                        AppLog.log("下載", "略過 " + item.logName + " 第 " + (done + 1) + "/" + jobs.size + " 段（HTTP 404）")
                        done++
                        if (done == jobs.size) onProgress(1.0, bytes)
                        continue
                    }
                    throw IOException("第 " + (done + 1) + "/" + jobs.size + " 段下載失敗：" + error.message, error)
                }
                streak = 0
                val from = answer.getOrThrow()
                // Another picture size or encoder: never in one file with what came before.
                if (from != source) needSplit = true
                source = from
                if (needSplit && job.splitOnSkip) {
                    val cur = splits[job.part] ?: 0
                    if (partFile(job.part, cur).let { it.isFile && it.length() > 0L }) splits[job.part] = cur + 1
                    needSplit = false
                }
                val target = partFile(job.part, splits[job.part] ?: 0)
                append(piece, target)
                if (from > 0) {
                    patched++
                    patches += target.name
                }
                lastFile = target
                bytes += piece.length()
                piece.delete()
                done++
                val now = System.nanoTime() / 1_000_000L
                if (now - reported > 400L || done == jobs.size) {
                    reported = now
                    save()
                    onProgress(done.toDouble() / jobs.size, bytes)
                }
            }
            if (done == jobs.size && lastFile != null && streak > 0) save()
            fun collect(parts: List<String>) = parts.flatMap { part ->
                (0..(splits[part] ?: 0)).map { partFile(part, it) }.filter { it.isFile && it.length() > 0L }
            }
            val vFiles = collect(videoParts)
            val aFiles = collect(audioParts)
            if (vFiles.isEmpty()) throw IOException("沒有可下載的影片片段")
            PiecesResult(vFiles, aFiles, skipped, vFiles.filter { it.name in patches }.toSet(), patched)
        } finally {
            ahead.forEach { it.second.cancel() }
        }
    }

    /**
     * Where the transport stream begins in a piece. Some sites put a small picture in front, so
     * that their video pieces look like images. 0 = nothing to skip.
     */
    private fun disguise(piece: File): Int {
        val data = ByteArray(minOf(piece.length(), 262_144L).toInt())
        java.io.DataInputStream(piece.inputStream()).use { it.readFully(data) }
        fun starts(vararg bytes: Int) = data.size > 16 && bytes.indices.all { data[it] == bytes[it].toByte() }
        val picture = starts(0x89, 0x50, 0x4E, 0x47) || starts(0xFF, 0xD8, 0xFF) || starts(0x47, 0x49, 0x46, 0x38) ||
            starts(0x42, 0x4D) || starts(0x52, 0x49, 0x46, 0x46)
        if (!picture) return 0
        val sync = 0x47.toByte()
        return (8 until data.size - 188 * 3).firstOrNull { i -> (0..3).all { data[i + it * 188] == sync } } ?: 0
    }

    /** Adds a piece to the end; ID3 tags in front of raw AAC pieces would break the sound. */
    private fun append(piece: File, target: File) {
        val hidden = disguise(piece)
        piece.inputStream().buffered().use { input ->
            if (hidden > 0) java.io.DataInputStream(input).skipBytes(hidden)
            input.mark(16)
            val head = ByteArray(10)
            val n = input.read(head)
            input.reset()
            if (n == 10 && head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
                var skip = 10L + ((head[6].toLong() and 0x7f) shl 21) + ((head[7].toLong() and 0x7f) shl 14) +
                    ((head[8].toLong() and 0x7f) shl 7) + (head[9].toLong() and 0x7f)
                while (skip > 0) skip -= input.skip(skip).also { if (it <= 0) return }
            }
            FileOutputStream(target, true).use { input.copyTo(it, 65536) }
        }
    }

    private fun logSegmentDiag(segment: Segment, response: okhttp3.Response, fresh: Boolean) {
        val flag = if (fresh) loggedRetryDiag else loggedInitialDiag
        if (!flag.compareAndSet(false, true)) return
        val hasCookie = (response.networkResponse?.request?.header("Cookie")
            ?: response.request.header("Cookie")).orEmpty().isNotBlank()
        fun h(name: String) = response.header(name)?.take(40).orEmpty().ifBlank { "-" }
        AppLog.log(
            "診斷",
            "${item.logName} code=${response.code} http=${response.protocol} fresh=$fresh " +
                "server=${h("Server")} via=${h("Via")} cf=${h("CF-Cache-Status")} xcache=${h("X-Cache")} " +
                "ct=${h("Content-Type")} cl=${h("Content-Length")} " +
                "segQ=${if (segment.url.contains('?')) "有" else "無"} " +
                "listQ=${if (playlistHasQuery) "有" else "無"} " +
                "ref=${if (item.referer.isNotBlank()) "有" else "無"} " +
                "orig=${if (item.origin.isNotBlank()) "有" else "無"} " +
                "ck=${if (hasCookie) "有" else "無"}"
        )
    }

    private suspend fun downloadPiece(segment: Segment, target: File, from: DownloadRecord = item, missingTries: Int = 0) {
        var attempt = 0
        var useFresh = false
        while (true) {
            val fresh = useFresh
            try {
                val request = Http.request(segment.url, from.referer, from.origin, from.userAgent)
                if (segment.length >= 0)
                    request.header("Range", "bytes=" + segment.offset + "-" + (segment.offset + segment.length - 1))
                if (fresh) {
                    request.header("Cache-Control", "no-cache")
                    request.header("Pragma", "no-cache")
                    request.header("Connection", "close")
                }
                val activeClient = if (fresh) (retryClient ?: client) else client
                Http.load(activeClient, request.build()) { response ->
                    if (!response.isSuccessful) {
                        if (response.code == 404 || response.code == 410) logSegmentDiag(segment, response, fresh)
                        throw HttpStatusException(response)
                    }
                    val body = response.body ?: throw IOException("空白片段")
                    val input = body.byteStream()
                    if (segment.length >= 0 && response.code == 200) {
                        // The server ignored Range and sent everything from the start.
                        var skip = segment.offset
                        while (skip > 0) skip -= input.skip(skip).also { if (it <= 0) throw IOException("片段不完整") }
                    }
                    var left = if (segment.length >= 0) segment.length else Long.MAX_VALUE
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(65536)
                        while (left > 0) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            left -= n
                        }
                    }
                    if (segment.length >= 0 && left > 0) throw IOException("片段不完整")
                    if (target.length() == 0L) throw IOException("空白片段")
                    if (isWebPage(target)) throw IOException("網站回傳網頁而不是影片，連結可能已過期；請回到網頁重新播放再試")
                }
                return
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                val status = (e as? HttpStatusException)?.code
                val retryable404Or410 = status == 404 || status == 410
                if (retryable404Or410) {
                    flaky.set(true)
                    useFresh = true
                }
                if (((e as? HttpStatusException)?.permanent == true && !retryable404Or410) || isDiskFull(e)) throw e
                val maxTries = when (status) {
                    404 -> if (missingTries > 0) missingTries else PIECE_404_TRIES
                    410 -> if (missingTries > 0) missingTries else PIECE_410_TRIES
                    else -> tries(e, 4)
                }
                // Changing between Wi-Fi and mobile data takes a while: more patience than with a bad answer.
                if (e !is HttpStatusException && waitForNetwork()) attempt = 0
                else if (++attempt >= maxTries) throw e
                delay(pause(e, attempt))
            }
        }
    }

    /** Told by its content: some sites label real pieces as text or pictures. */
    private fun isWebPage(piece: File): Boolean {
        val head = ByteArray(256)
        val n = piece.inputStream().use { it.read(head) }
        val text = String(head, 0, n.coerceAtLeast(0), Charsets.ISO_8859_1).removePrefix("\u00EF\u00BB\u00BF").trimStart()
        return text.startsWith("<!doctype html", true) || text.startsWith("<html", true)
    }

    /** What tells one version of a file on the server from another. */
    private data class Version(val total: Long, val modified: String, val etag: String) {
        fun sameMarks(other: Version) = when {
            // Servers that share the work often give the same file different ETags, so the date goes first.
            modified.isNotEmpty() && other.modified.isNotEmpty() -> modified == other.modified
            etag.isNotEmpty() && other.etag.isNotEmpty() -> etag == other.etag
            else -> true
        }
        fun sameLength(other: Version) = total <= 0 || other.total <= 0 || total == other.total
        fun save(file: File) = file.writeText(listOf(total.toString(), modified, etag).joinToString("\n"))

        companion object {
            fun read(file: File): Version? = runCatching { file.readText().split('\n') }.getOrNull()
                ?.takeIf { it.size == 3 }?.let { Version(it[0].toLongOrNull() ?: -1L, it[1], it[2]) }
        }
    }

    /** One complete file, continued with Range; survives servers that only send chunks. */
    private suspend fun downloadFile(url: String, target: File, report: (Long, Long) -> Unit) {
        val complete = File(target.path + ".ok")
        val versionFile = File(target.path + ".version")
        var replaced = false
        if (complete.isFile && target.isFile) return
        var drops = 0
        var restarted = false
        // The server never says how long the file is: it ends where nothing more comes.
        var open = false
        var lastSize = -1L
        var reported = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            var have = target.length()
            try {
                val request = Http.request(url, item.referer, item.origin, item.userAgent)
                    .header("Range", "bytes=$have-")
                    // Compressed replies have no usable length or positions.
                    .header("Accept-Encoding", "identity").build()
                val finished = Http.load(client, request) { response ->
                    if (response.code == 416) {
                        val total = response.header("Content-Range")?.substringAfter("*/", "")?.toLongOrNull()
                        if (have > 0 && (total == have || (open && total == null))) return@load true
                        if (restarted) throw HttpStatusException(416)
                        restarted = true
                        target.delete()
                        return@load false
                    }
                    if (!response.isSuccessful) throw HttpStatusException(response)
                    val mime = response.header("Content-Type").orEmpty()
                    if (mime.contains("text/html", true) || mime.contains("json", true))
                        throw FatalException("網站回傳網頁而不是影片，連結可能已過期；請回到網頁重新播放再試")
                    val body = response.body ?: throw IOException("空白內容")
                    val total: Long
                    val before = have
                    if (response.code == 206) {
                        val range = Http.contentRange(response.header("Content-Range"))
                        if (range == null || range.first != have) throw FatalException("伺服器的續傳位置不一致")
                        total = range.second
                        open = total <= 0
                    } else {
                        have = 0L
                        total = body.contentLength()
                    }
                    val version = Version(total, response.header("Last-Modified").orEmpty(), response.header("ETag").orEmpty())
                    if (have == 0L) version.save(versionFile)
                    else Version.read(versionFile)?.let { old ->
                        // Another file than the one begun with: its end does not fit the beginning on the phone.
                        // Marks that keep changing mean nothing, a changing length does.
                        if (!old.sameLength(version) || (!replaced && !old.sameMarks(version))) {
                            if (replaced) throw FatalException("伺服器上的影片一直改變，無法下載")
                            replaced = true
                            target.delete()
                            return@load false
                        }
                    }
                    FileOutputStream(target, response.code == 206).use { output ->
                        val input = body.byteStream()
                        val buffer = ByteArray(131072)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            have += n
                            val now = System.nanoTime() / 1_000_000L
                            if (now - reported > 400L) {
                                reported = now
                                report(have, total)
                            }
                        }
                    }
                    if (total > 0) have >= total else response.code != 206 || have == before
                }
                if (finished) {
                    if (target.length() < 1024L) throw FatalException("下載到的內容不是完整影片")
                    complete.writeText("")
                    report(target.length(), target.length())
                    return
                }
                if (target.length() == lastSize) throw IOException("伺服器沒有送出更多資料")
                lastSize = target.length()
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (e is FatalException || isDiskFull(e) || (e as? HttpStatusException)?.permanent == true) throw e
                if (e !is HttpStatusException && waitForNetwork()) {
                    drops = 0
                    lastSize = target.length()
                    continue
                }
                // Progress since the last drop means the connection is just unstable.
                if (target.length() > lastSize) drops = 0
                lastSize = target.length()
                if (++drops > 5) throw e
                delay(maxOf(drops * 2000L, ((e as? HttpStatusException)?.wait ?: 0L) * 1000L))
            }
        }
    }

    private class FatalException(message: String) : IOException(message)

    companion object {
        private const val PARALLEL = 4
        private const val SPARE_ROUNDS = 2
        private const val PIECE_404_TRIES = 3
        private const val PIECE_410_TRIES = 2
        private const val MIN_SKIP_SEGMENTS = 20
        private const val MAX_CONSECUTIVE_SKIPS = 3

        /** At most 2% of segments may be missing (and none on short streams under 20 segments). */
        internal fun maxSkips(total: Int): Int = if (total < MIN_SKIP_SEGMENTS) 0 else maxOf(1, total * 2 / 100)

        /** The way to the server broke; it did not give a wrong answer. */
        fun connectionLost(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(5).any {
            it is java.net.SocketException || it is java.net.UnknownHostException || it is java.io.EOFException ||
                it.message.orEmpty().contains("unexpected end of stream")
        }

        fun isDiskFull(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(5).any {
            it.message.orEmpty().contains("ENOSPC") || it.message.orEmpty().contains("No space left", true)
        }

        /** Files of downloads that are not in [ids]. */
        fun leftovers(dir: File, ids: Set<Long>): List<File> = dir.listFiles().orEmpty().filter { f ->
            f.name.substringBefore('.').toLongOrNull()?.let { it !in ids } == true
        }

        fun deleteAll(dir: File, id: Long) {
            dir.listFiles { f -> f.name.startsWith("$id.") }?.forEach { it.delete() }
        }
    }
}
