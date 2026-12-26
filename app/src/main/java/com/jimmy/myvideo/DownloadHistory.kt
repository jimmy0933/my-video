package com.jimmy.myvideo

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One finished download. It stays when the video or its entry in the list is deleted. */
data class PastDownload(
    val id: Long, val title: String, val label: String, val url: String, val videoTrack: String,
    val pageUrl: String, val bytes: Long, val at: Long
) {
    val date: String get() = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.TAIWAN).format(Date(at))

    fun toJson(): String = JSONObject().put("id", id).put("title", title).put("label", label).put("url", url)
        .put("videoTrack", videoTrack).put("pageUrl", pageUrl).put("bytes", bytes).put("at", at).toString()

    /** Exactly this file in this quality. */
    fun isSame(choice: StreamChoice) = videoTrack == choice.videoTrack && sameAddress(url, choice.url)

    /** The same video, whatever the quality. Players often hand out a new address every time, a page does not. */
    fun isFrom(page: String, title: String) = pageUrl.isNotBlank() && this.title == title &&
        pageUrl.substringBefore('#') == page.substringBefore('#')

    companion object {
        // Parameters that say which video it is ("play.php?id=1"). All others are taken for keys and
        // expiry times, which are new every time the same video is played.
        private val naming = setOf("id", "v", "vid", "video", "video_id", "videoid", "video_url", "file", "filename", "name",
            "url", "src", "source", "path", "link", "stream", "u", "ep", "episode", "part", "p")

        fun base(url: String) = url.substringBefore('#').substringBefore('?')

        /** An address inside a parameter has keys of its own, so it is compared the same way. */
        private fun names(url: String): Map<String, String> = url.substringBefore('#').substringAfter('?', "").split('&')
            .filter { it.substringBefore('=').lowercase() in naming }.associate { pair ->
                val raw = pair.substringAfter('=', "")
                val value = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                pair.substringBefore('=').lowercase() to if ('?' in value) base(value) + names(value) else value
            }

        fun sameAddress(a: String, b: String) = base(a) == base(b) && names(a) == names(b)

        fun fromJson(line: String): PastDownload = JSONObject(line).let {
            PastDownload(it.getLong("id"), it.optString("title"), it.optString("label"), it.optString("url"),
                it.optString("videoTrack"), it.optString("pageUrl"), it.optLong("bytes"), it.optLong("at"))
        }

        /** The number of a download begins with the moment it was started. */
        fun of(item: DownloadRecord, at: Long = item.id / 1000) =
            PastDownload(item.id, item.title, item.label, item.url, item.videoTrack, item.pageUrl, item.bytes, at)
    }
}

/** Everything ever downloaded, newest first; one line of a file each, so that adding stays cheap. */
object DownloadHistory {
    private const val FILE = "download-history.txt"
    private val flow = MutableStateFlow<List<PastDownload>>(emptyList())
    val items: StateFlow<List<PastDownload>> = flow
    private var loaded = false

    private fun file(context: Context) = File(context.filesDir, FILE)

    /** [finished]: downloads of versions that did not keep this record yet. */
    @Synchronized
    fun init(context: Context, finished: List<DownloadRecord>) {
        if (loaded) return
        loaded = true
        val file = file(context)
        val first = !file.exists()
        flow.value = if (first) emptyList() else runCatching { file.readLines() }.getOrDefault(emptyList())
            .mapNotNull { runCatching { PastDownload.fromJson(it) }.getOrNull() }.asReversed().distinctBy { it.id }
        if (first) {
            flow.value = finished.map { PastDownload.of(it) }.sortedByDescending { it.at }
            write(context)
        }
    }

    @Synchronized
    fun add(context: Context, item: DownloadRecord) {
        val entry = PastDownload.of(item, System.currentTimeMillis())
        flow.value = listOf(entry) + flow.value.filterNot { it.id == entry.id }
        runCatching { file(context).appendText(entry.toJson() + "\n") }
            .onFailure { AppLog.error("下載", "無法寫入下載紀錄", it) }
    }

    @Synchronized
    fun remove(context: Context, id: Long) {
        flow.value = flow.value.filterNot { it.id == id }
        write(context)
    }

    @Synchronized
    fun clear(context: Context) {
        flow.value = emptyList()
        write(context)
    }

    private fun write(context: Context) {
        runCatching {
            val new = File(context.filesDir, "$FILE.new")
            new.writeText(flow.value.asReversed().joinToString("") { it.toJson() + "\n" })
            if (!new.renameTo(file(context))) throw java.io.IOException("rename")
        }.onFailure { AppLog.error("下載", "無法寫入下載紀錄", it) }
    }
}
