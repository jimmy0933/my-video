package com.jimmy.myvideo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

/** Runs up to [MAX_RUNNING] downloads at a time; the rest wait in the list. */
class DownloadService : Service() {
    companion object {
        private const val CHANNEL = "downloads"
        private const val DONE_CHANNEL = "done"
        private const val NOTIFICATION_ID = 2027
        private const val MAX_RUNNING = 2

        fun tempDir(context: Context) = File(context.filesDir, "downloads")

        /** Queue (or continue) a download. */
        fun start(context: Context, id: Long) {
            DownloadStore.patch(context, id) { it.copy(state = State.QUEUED, message = "") }
            try {
                context.startForegroundService(Intent(context, DownloadService::class.java))
            } catch (e: IllegalStateException) {
                AppLog.error("下載", "系統不允許背景下載", e)
                DownloadStore.patch(context, id) {
                    it.stopped(State.PAUSED, "系統暫時不允許背景下載，請稍後再試")
                }
            }
        }

        fun pause(context: Context, id: Long) =
            DownloadStore.patch(context, id) { it.stopped(State.PAUSED, "") }

        /** Make an ordinary H.264 MP4 of a finished download; it takes the place of the old file. */
        fun convert(context: Context, id: Long) {
            DownloadStore.patch(context, id) { it.copy(converting = true, progress = 0) }
            start(context, id)
        }

        /** Stops only the conversion; the finished video stays. Nothing happens when it is already over. */
        fun cancelConvert(context: Context, id: Long) =
            DownloadStore.patch(context, id) { if (it.converting) it.stopped(State.PAUSED, "") else it }

        fun delete(context: Context, item: DownloadRecord, withFile: Boolean) {
            // A running job notices that its record is gone and cleans up after itself.
            DownloadStore.remove(context, item.id)
            Fetcher.deleteAll(tempDir(context), item.id)
            if (withFile && item.uri.isNotBlank()) VideoSaver.delete(context, android.net.Uri.parse(item.uri))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = HashMap<Long, Job>()
    private var lastStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        DownloadStore.init(this)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "下載進度", NotificationManager.IMPORTANCE_LOW))
        notifications.createNotificationChannel(
            NotificationChannel(DONE_CHANNEL, "下載完成", NotificationManager.IMPORTANCE_DEFAULT))
        // The list is the single source of truth: jobs follow the states in it.
        scope.launch { DownloadStore.items.collect { sync(it) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        try {
            startForeground(NOTIFICATION_ID, notification(DownloadStore.items.value))
        } catch (e: IllegalStateException) {
            AppLog.error("下載", "系統不允許背景下載", e)
            pauseAll("系統暫時不允許背景下載，請稍後按「繼續」")
        }
        sync(DownloadStore.items.value)
        return START_NOT_STICKY
    }

    private fun sync(items: List<DownloadRecord>) {
        val active = items.filter { it.state == State.RUNNING || it.state == State.QUEUED }.map { it.id }.toSet()
        jobs.filterKeys { it !in active }.values.forEach { it.cancel() }
        // Paused and continued so quickly that the job never noticed: it is still running.
        items.filter { it.state == State.QUEUED && jobs[it.id]?.isActive == true }.forEach { item ->
            DownloadStore.patch(this, item.id) { it.copy(state = State.RUNNING) }
        }
        // A job that is still stopping keeps its place, so two never write the same files.
        val waiting = items.filter { it.state == State.QUEUED && it.id !in jobs }.sortedBy { it.id }
        for (item in waiting.take((MAX_RUNNING - jobs.size).coerceAtLeast(0))) launchJob(item)
        if (jobs.isEmpty() && active.isEmpty()) {
            wakeLock?.takeIf { it.isHeld }?.release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(lastStartId)
        } else {
            if (wakeLock?.isHeld != true) wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "myVideo:download")
                .apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
            notifications.notify(NOTIFICATION_ID, notification(items))
        }
    }

    private fun launchJob(item: DownloadRecord) {
        val job = scope.launch(Dispatchers.IO, kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                run(item)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.error("下載", "失敗 " + item.logName, e)
                val baseReason = if (Fetcher.isDiskFull(e)) "手機儲存空間不足，請清出空間後按「繼續」"
                    else e.message ?: "下載中斷"
                val reason = if (item.kind == MediaUrl.HLS && ("HTTP 404" in baseReason || "HTTP 410" in baseReason) &&
                    "MP4" !in baseReason) "$baseReason（可回到原網頁改選 MP4 或其他畫質）" else baseReason
                DownloadStore.patch(this@DownloadService, item.id) {
                    if (it.state == State.RUNNING || it.state == State.QUEUED)
                        it.stopped(State.FAILED, reason) else it
                }
            }
        }
        jobs[item.id] = job
        job.invokeOnCompletion {
            scope.launch(Dispatchers.Main) {
                jobs.remove(item.id)
                if (DownloadStore.get(item.id) == null) Fetcher.deleteAll(tempDir(this@DownloadService), item.id)
                sync(DownloadStore.items.value)
            }
        }
        DownloadStore.patch(this, item.id) { it.copy(state = State.RUNNING, message = "正在連線") }
        job.start()
    }

    private suspend fun run(item: DownloadRecord) {
        val context = currentCoroutineContext()
        val dir = tempDir(this)
        val merged = File(dir, item.id.toString() + ".merged.mp4")
        val mergedOk = File(dir, item.id.toString() + ".merged.ok")
        val checkActive = { context.ensureActive() }
        fun status(message: String, percent: Int, bytes: Long? = null) {
            // Never bring back a state the user has just changed.
            DownloadStore.patch(this, item.id, save = false) {
                if (it.state != State.RUNNING) it
                else it.copy(message = message, progress = percent.coerceIn(0, 99), bytes = bytes ?: it.bytes)
            }
        }
        if (item.converting) return convert(item, File(dir, item.id.toString() + ".convert.mp4"), checkActive, ::status)
        AppLog.log("下載", "開始 " + item.logName + " " + item.kind + " " + item.label + " " + item.url)

        /** What cannot be played is not kept: "continue" would only find the same bad file again. */
        fun verify(file: File, allowAudioOnly: Boolean = false) = try {
            Remuxer(checkActive) {}.verify(file, allowAudioOnly)
        } catch (e: IOException) {
            Fetcher.deleteAll(dir, item.id)
            throw IOException(e.message + "；按「繼續」會重新下載", e)
        }

        // The picked address may be incomplete on the server; then the same video comes from another one.
        var working = "下載中"
        val sources = Sources(dir, item, { source, prefix, maySkip ->
            Fetcher(dir, source, Http.client,
                { Http.text(it, source.referer, source.origin, source.userAgent) },
                { done, bytes -> status(working, (done * 90).toInt(), bytes) },
                { waitForNetwork(item.id) },
                retryClient = Http.freshClient, prefix = prefix, maySkip = maySkip,
                others = if (maySkip) Sources.others(item) else emptyList())
        }, { source, fetched ->
            // A plain file was only matched by its name: make sure that it is this video, and all of it.
            if (source.kind == MediaUrl.FILE) fetched.video.single().let { file ->
                Remuxer(checkActive) {}.verify(file)
                val seconds = MediaCheck.seconds(this, android.net.Uri.fromFile(file))
                if (seconds > 0 && item.seconds > 0 && !Resolver.sameLength(seconds, item.seconds))
                    throw IOException("長度不同（" + Sizes.time(seconds) + "），不是同一部影片")
            }
        }, { source ->
            working = if (source.url == item.url && source.videoTrack == item.videoTrack) "下載中" else "下載中（改用 " + source.label + "）"
            status(working, 0, 0L)
        })
        var used = sources.current

        var result = merged
        var extension = "mp4"
        var note = ""
        if (!mergedOk.isFile || !merged.isFile) {
            val fetched = if (item.kind == MediaUrl.YT) {
                YouTube.download(this, item, dir) { done, bytes -> status("下載中", (done * 90).toInt(), bytes) }
            } else sources.fetch().also { used = it.first }.second
            checkActive()
            val (videoFiles, unfit) = fit(item, fetched, checkActive, ::status)
            val skippedNote = listOfNotNull(
                if (fetched.patched > 0) "網站缺少的 ${fetched.patched} 個片段已用其他畫質補上" else null,
                if (fetched.skipped + unfit > 0) "已略過 ${fetched.skipped + unfit} 個損毀片段" else null
            ).joinToString("；")
            fun joinNote(vararg parts: String) = parts.filter(String::isNotEmpty).joinToString("；")
            val switched = used.url != item.url || used.videoTrack != item.videoTrack
            val sourceNote = if (switched) item.label + " 在網站上不完整，已改用 " + used.label +
                (if (used.kind == MediaUrl.FILE && !used.label.endsWith("檔案")) " 檔案" else "") else ""
            if (used.kind == MediaUrl.FILE || (used.kind == MediaUrl.YT && fetched.audio.isEmpty())) {
                note = sourceNote
                result = fetched.video.single()
                val audioOnly = used.extension == "m4a"
                extension = if (audioOnly) "m4a" else MediaUrl.realExtension(result) ?: used.extension
                verify(result, allowAudioOnly = audioOnly)
            } else {
                val size = (fetched.video + fetched.audio).sumOf { it.length() }
                requireSpace(size)
                status("整理成 MP4", 90, size)
                val remuxer = Remuxer(checkActive) { status("整理成 MP4", 90 + (it * 6).toInt()) }
                try {
                    note = joinNote(remuxer.remux(videoFiles, fetched.audio, merged, fitted = videoFiles.toSet() - fetched.video.toSet()), skippedNote, sourceNote)
                    mergedOk.writeText(note)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.error("整理", "無法整理成 MP4", e)
                    merged.delete()
                    // Android's MP4 writer does not take every sound format (MP3, Dolby ...).
                    val converted = try {
                        requireSpace(size)
                        fun uris(files: List<File>) = files.map { android.net.Uri.fromFile(it) }
                        Converter.convert(this, uris(videoFiles), uris(fetched.audio), merged, false) {
                            status("轉檔中", 90 + (it * 6).toInt())
                        }
                        remuxer.verify(merged)
                        AppLog.log("轉檔", "完成 " + Sizes.label(merged.length()))
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLog.error("轉檔", "無法轉檔", e)
                        merged.delete()
                        false
                    }
                    if (converted) {
                        note = joinNote(note, skippedNote, sourceNote)
                        mergedOk.writeText(note)
                    } else {
                        // One plain stream with its own sound can still be saved as it is.
                        if (fetched.audio.isNotEmpty() || fetched.video.size > 1)
                            throw IOException("影片已下載，但手機無法合併這種格式：" + e.message, e)
                        result = fetched.video.single()
                        extension = MediaUrl.realExtension(result) ?: if (fetched.fragmented) "mp4" else "ts"
                        verify(result)
                        note = joinNote("無法整理成標準 MP4，已保留原始串流，部分播放器可能打不開", skippedNote, sourceNote)
                    }
                }
                // Free the pieces before the copy to the download folder needs space.
                if (result == merged) (fetched.video + videoFiles + fetched.audio).forEach { it.delete() }
            }
        } else note = mergedOk.readText()

        val file = android.net.Uri.fromFile(result)
        AppLog.log("下載", "內容 " + extension + "：" + MediaCheck.describe(this, file))
        MediaCheck.missing(this, file).takeIf { it.isNotEmpty() }?.let {
            note = listOf(note, "這支手機不支援 $it，可能無法播放，請改選其他畫質").filter(String::isNotEmpty).joinToString("；")
        }
        requireSpace(result.length(), item.folder)
        status("儲存到手機", 96, result.length())
        val size = result.length()
        val uri = VideoSaver.save(this, item, result, extension, checkActive) {
            status("儲存到手機", 96 + (it * 3).toInt())
        }
        if (DownloadStore.get(item.id) == null) { // deleted at the very last moment
            VideoSaver.delete(this, uri)
            return
        }
        DownloadStore.patch(this, item.id) {
            it.copy(state = State.DONE, progress = 100, message = note, bytes = size, uri = uri.toString(), label = used.label)
        }
        DownloadHistory.add(this, used.copy(bytes = size))
        Fetcher.deleteAll(dir, item.id)
        AppLog.log("下載", "完成 " + Sizes.label(size) + " " + item.logName + if (note.isNotBlank()) "（$note）" else "")
        notifications.notify(10_000 + (item.id % 100_000L).toInt(),
            Notification.Builder(this, DONE_CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("下載完成").setContentText(item.title).setAutoCancel(true)
                .setContentIntent(openApp()).build())
    }

    /**
     * Pieces of another quality are brought to the size of the film, so that they fit into it.
     * Returns the files to join, and how many had to be left out.
     */
    private suspend fun fit(
        item: DownloadRecord, fetched: Fetched, checkActive: () -> Unit, status: (String, Int, Long?) -> Unit
    ): Pair<List<File>, Int> {
        val own = fetched.video.filter { it !in fetched.patches }.maxByOrNull { it.length() }
        val size = if (fetched.patches.isEmpty() || own == null) null else MediaCheck.size(this, android.net.Uri.fromFile(own))
        if (size == null) return fetched.video to 0
        var done = 0
        var unfit = 0
        val files = fetched.video.mapNotNull { file ->
            if (file !in fetched.patches) return@mapNotNull file
            checkActive()
            status("調整補上的片段 " + (++done) + "/" + fetched.patches.size, 90, null)
            if (MediaCheck.size(this, android.net.Uri.fromFile(file)) == size) return@mapNotNull file
            val ready = File(file.path + ".fit.mp4")
            if (ready.isFile) return@mapNotNull ready
            val new = File(file.path + ".fit.new")
            try {
                requireSpace(file.length() * 3)
                Converter.convert(this, listOf(android.net.Uri.fromFile(file)), emptyList(), new, true, size) {}
                val got = MediaCheck.size(this, android.net.Uri.fromFile(new))
                if (got != size) throw IOException("大小是 $got，不是 $size")
                if (!new.renameTo(ready)) throw IOException("無法儲存暫存檔")
                ready
            } catch (e: IOException) {
                if (Fetcher.isDiskFull(e)) throw e
                AppLog.error("轉檔", "無法調整 " + item.logName + " 的片段", e)
                new.delete()
                unfit++
                null
            }
        }
        AppLog.log("下載", item.logName + " 補上 " + fetched.patched + " 段，略過 " + (fetched.skipped + unfit) + " 段")
        return files to unfit
    }

    private suspend fun convert(item: DownloadRecord, target: File, checkActive: () -> Unit, status: (String, Int, Long?) -> Unit) {
        val old = android.net.Uri.parse(item.uri)
        AppLog.log("轉檔", "開始 " + item.logName + "：" + MediaCheck.describe(this, old))
        try {
            requireSpace(item.bytes)
            val repair = Remuxer.needsRepair(this, old)
            if (repair) Remuxer(checkActive, { extractor, _ -> extractor.setDataSource(this, old, null) }) {
                status("修復中", (it * 95).toInt(), null)
            }.remux(listOf(target), emptyList(), target, item.bytes)
            else Converter.convert(this, listOf(old), emptyList(), target, true) { status("轉檔中", (it * 95).toInt(), null) }
            Remuxer(checkActive) {}.verify(target)
            // The old file is deleted at the end, so the new one has to be all of it.
            if (MediaCheck.cutShort(MediaCheck.seconds(this, old), MediaCheck.seconds(this, android.net.Uri.fromFile(target))))
                throw IOException("轉出的影片不完整")
            val size = target.length()
            requireSpace(size, item.folder)
            val uri = VideoSaver.save(this, item, target, "mp4", checkActive) { status("儲存到手機", 95 + (it * 4).toInt(), null) }
            if (DownloadStore.get(item.id) == null) return VideoSaver.delete(this, uri)
            DownloadStore.patch(this, item.id) {
                it.copy(state = State.DONE, converting = false, progress = 100, message = if (repair) "已修復" else "已轉成 H.264 MP4",
                    bytes = size, uri = uri.toString(), extension = "mp4")
            }
            VideoSaver.delete(this, old)
            AppLog.log("轉檔", "完成 " + Sizes.label(size))
        } finally {
            target.delete()
        }
    }

    /** False when there is a network. Else waits for one, but not for ever: waiting keeps the phone awake. */
    private suspend fun waitForNetwork(id: Long): Boolean {
        val manager = getSystemService(ConnectivityManager::class.java)
        fun online() = manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        if (online()) return false
        AppLog.log("下載", "等待網路 影片#" + id % 100_000)
        val end = SystemClock.elapsedRealtime() + 30 * 60_000L
        while (!online()) {
            if (SystemClock.elapsedRealtime() > end) throw IOException("網路中斷太久，連上網路後請按「繼續」")
            DownloadStore.patch(this, id, save = false) { if (it.state == State.RUNNING) it.copy(message = "等待網路") else it }
            delay(2_000)
        }
        return true
    }

    /** [folder]: where the file goes; "" = the phone's own storage, which also holds the temporary files. */
    private fun requireSpace(need: Long, folder: String = "") {
        val free = VideoSaver.freeSpace(this, folder) ?: return
        if (free < need + 32L * 1024L * 1024L) throw IOException(
            (if (folder.isBlank()) "手機" else "下載位置的") + "儲存空間不足：還需要約 " + Sizes.label(need) + "，目前剩 " + Sizes.label(free))
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 1, Intent(this, MainActivity::class.java).putExtra(MainActivity.OPEN_DOWNLOADS, true),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun notification(items: List<DownloadRecord>): Notification {
        val running = items.filter { it.state == State.RUNNING }
        val waiting = items.count { it.state == State.QUEUED }
        val percent = if (running.isEmpty()) 0 else running.sumOf { it.progress } / running.size
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(running.firstOrNull()?.title ?: "準備下載")
            .setContentText("$percent%" + (if (running.size > 1) " · 同時下載 " + running.size + " 部" else "") +
                (if (waiting > 0) " · 等待中 $waiting 部" else ""))
            .setProgress(100, percent, percent == 0)
            .setOnlyAlertOnce(true).setOngoing(true).setContentIntent(openApp()).build()
    }

    private fun pauseAll(reason: String) {
        DownloadStore.items.value.filter { it.state == State.RUNNING || it.state == State.QUEUED }.forEach { item ->
            DownloadStore.patch(this, item.id) { it.stopped(State.PAUSED, reason) }
        }
    }

    /** Android 15 limits background downloads to about 6 hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        pauseAll("系統限制背景下載時間，已暫停；請按「繼續」")
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }
}
