package com.jimmy.myvideo

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

enum class State { QUEUED, RUNNING, PAUSED, FAILED, DONE }

data class DownloadRecord(
    val id: Long,
    val title: String,
    val label: String,
    val kind: String,
    val url: String,
    val audioUrl: String = "",
    val videoTrack: String = "",
    val audioTrack: String = "",
    val extension: String = "mp4",
    val referer: String = "",
    val origin: String = "",
    val userAgent: String = "",
    val pageUrl: String = "",
    val folder: String = "",
    val state: State = State.QUEUED,
    /** What is happening now, or why it stopped. */
    val message: String = "",
    val progress: Int = 0,
    val bytes: Long = 0L,
    val uri: String = "",
    /** A finished video is being converted; when that stops early, the video itself is kept. */
    val converting: Boolean = false,
    /** Length of the video as its playlist says; 0 = unknown. */
    val seconds: Double = 0.0,
    /** Tried in this order when [url] turns out to be incomplete. */
    val alternates: List<Alternate> = emptyList()
) {
    /** Stands for the video in the log, which must not name it. */
    val logName get() = "影片#" + id % 100_000

    /** The web page this download came from, so the user can come back to it. */
    val sourcePage: String get() = listOf(
        pageUrl,
        referer,
        url.takeIf { kind == MediaUrl.YT }.orEmpty()
    ).firstOrNull(BrowserAddress::isWebUrl).orEmpty()

    fun stopped(state: State, message: String) =
        if (converting) copy(state = State.DONE, converting = false, progress = 100,
            message = "沒有完成轉檔，原本的影片仍保留" + if (message.isBlank()) "" else "：$message")
        else copy(state = state, message = message)

    fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title).put("label", label)
        .put("kind", kind).put("url", url).put("audioUrl", audioUrl).put("videoTrack", videoTrack)
        .put("audioTrack", audioTrack).put("extension", extension).put("referer", referer)
        .put("origin", origin).put("userAgent", userAgent).put("pageUrl", pageUrl).put("folder", folder)
        .put("state", state.name).put("message", message).put("progress", progress)
        .put("bytes", bytes).put("uri", uri).put("converting", converting)
        .put("seconds", seconds).put("alternates", JSONArray().also { a -> alternates.forEach { a.put(it.toJson()) } })

    companion object {
        fun fromJson(j: JSONObject) = DownloadRecord(
            j.getLong("id"), j.optString("title"), j.optString("label"), j.optString("kind"),
            j.optString("url"), j.optString("audioUrl"), j.optString("videoTrack"),
            j.optString("audioTrack"), j.optString("extension", "mp4"), j.optString("referer"),
            j.optString("origin"), j.optString("userAgent"), j.optString("pageUrl"), j.optString("folder"),
            State.entries.firstOrNull { it.name == j.optString("state") } ?: State.PAUSED,
            j.optString("message"), j.optInt("progress"), j.optLong("bytes"), j.optString("uri"),
            j.optBoolean("converting"), j.optDouble("seconds", 0.0),
            j.optJSONArray("alternates").let { a ->
                (0 until (a?.length() ?: 0)).mapNotNull { i -> a!!.optJSONObject(i)?.let(Alternate::fromJson) }
            }
        )
    }
}

/** The download list: in memory for the screens, saved on every change of state. */
object DownloadStore {
    private const val PREF = "downloads"
    private const val KEY = "items"
    private val flow = MutableStateFlow<List<DownloadRecord>>(emptyList())
    val items: StateFlow<List<DownloadRecord>> = flow
    private var loaded = false

    @Synchronized
    fun init(context: Context) {
        if (loaded) return
        loaded = true
        val saved = runCatching {
            JSONArray(context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, "[]"))
        }.getOrNull()
        val json = saved ?: JSONArray()
        flow.value = (0 until json.length()).mapNotNull { i ->
            runCatching { DownloadRecord.fromJson(json.getJSONObject(i)) }.getOrNull()
        }.map {
            // A new process has nothing running: these were cut off when Android ended the app.
            if (it.state == State.RUNNING || it.state == State.QUEUED)
                it.stopped(State.PAUSED, if (it.converting) "App 已被關閉" else "上次下載被中斷，請按「繼續」")
            else it
        }
        // Nothing runs yet, so what belongs to no entry was left behind.
        if (saved != null && json.length() == flow.value.size) {
            val left = Fetcher.leftovers(DownloadService.tempDir(context), flow.value.map { it.id }.toSet())
            if (left.isNotEmpty()) kotlin.concurrent.thread(name = "leftovers") { left.forEach { it.delete() } }
            Positions.keepOnly(context, flow.value.map { it.id }.toSet())
        }
        DownloadHistory.init(context, flow.value.filter { it.state == State.DONE })
    }

    private fun persist(context: Context) {
        val array = JSONArray()
        flow.value.forEach { array.put(it.toJson()) }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY, array.toString()).apply()
    }

    /** [offered]: everything found together with [choice]. */
    @Synchronized
    fun add(context: Context, choice: StreamChoice, pageUrl: String, offered: List<StreamChoice> = emptyList()): DownloadRecord {
        val others = Alternate.among(offered, choice)
        val item = DownloadRecord(
            id = System.currentTimeMillis() * 1000 + Random.nextInt(1000),
            title = choice.title, label = choice.label, kind = choice.kind, url = choice.url,
            audioUrl = choice.audioUrl, videoTrack = choice.videoTrack, audioTrack = choice.audioTrack,
            extension = choice.extension, referer = choice.referer, origin = choice.origin,
            userAgent = choice.userAgent, pageUrl = pageUrl, folder = Settings.folder(context),
            seconds = choice.seconds.takeIf { it > 0 } ?: others.maxOfOrNull { it.seconds } ?: 0.0,
            alternates = others.map(Alternate::of)
        )
        flow.value = listOf(item) + flow.value
        persist(context)
        return item
    }

    fun get(id: Long): DownloadRecord? = flow.value.firstOrNull { it.id == id }

    /** [save] = false for frequent progress updates that need not survive a restart. */
    @Synchronized
    fun patch(context: Context, id: Long, save: Boolean = true, change: (DownloadRecord) -> DownloadRecord) {
        flow.value = flow.value.map { if (it.id == id) change(it) else it }
        if (save) persist(context)
    }

    @Synchronized
    fun remove(context: Context, id: Long) {
        flow.value = flow.value.filterNot { it.id == id }
        Positions.set(context, id, 0L)
        persist(context)
    }

    /** True when two addresses point to the same web page (ignoring #fragment, trailing /, and m./www.). */
    internal fun samePage(a: String, b: String): Boolean {
        if (!BrowserAddress.isWebUrl(a) || !BrowserAddress.isWebUrl(b)) return false
        fun norm(raw: String): String {
            val clean = raw.substringBefore('#')
            val u = runCatching { java.net.URI(clean) }.getOrNull() ?: return clean.trimEnd('/')
            val host = (u.host ?: "").lowercase().removePrefix("www.").removePrefix("m.")
            val path = (u.rawPath ?: "").trimEnd('/')
            val query = u.rawQuery?.let { "?$it" }.orEmpty()
            return "$host$path$query"
        }
        return norm(a) == norm(b)
    }

    /**
     * Failed entries that a fresh download of [choice] on [pageUrl] replaces:
     * the failed item [fromId] the user returned from (if still on that same page),
     * plus any failed entry for the exact same stream.
     */
    internal fun failedToReplace(
        items: List<DownloadRecord>, choice: StreamChoice, pageUrl: String, fromId: Long? = null
    ): List<DownloadRecord> = items.filter { item ->
        item.state == State.FAILED && (
            (fromId != null && item.id == fromId && samePage(item.sourcePage, pageUrl)) ||
            PastDownload.of(item).isSame(choice)
        )
    }
}
