package com.jimmy.myvideo

import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Where else the same video can be had: another quality, or the plain file next to the stream. */
data class Alternate(
    val label: String, val kind: String, val url: String, val audioUrl: String = "",
    val videoTrack: String = "", val audioTrack: String = "", val extension: String = "mp4",
    val referer: String = "", val origin: String = "", val userAgent: String = ""
) {
    fun toJson(): JSONObject = JSONObject().put("label", label).put("kind", kind).put("url", url)
        .put("audioUrl", audioUrl).put("videoTrack", videoTrack).put("audioTrack", audioTrack)
        .put("extension", extension).put("referer", referer).put("origin", origin).put("userAgent", userAgent)

    companion object {
        fun fromJson(j: JSONObject) = Alternate(
            j.optString("label"), j.optString("kind"), j.optString("url"), j.optString("audioUrl"),
            j.optString("videoTrack"), j.optString("audioTrack"), j.optString("extension", "mp4"),
            j.optString("referer"), j.optString("origin"), j.optString("userAgent"))

        fun of(c: StreamChoice) = Alternate(c.label, c.kind, c.url, c.audioUrl, c.videoTrack, c.audioTrack,
            c.extension, c.referer, c.origin, c.userAgent)

        private val quality = Regex("(?i)\\d+(k|kbps|p\\d*|x\\d+)")
        private val date = Regex("20\\d\\d(0\\d|1[0-2])([0-2]\\d|3[01])?")

        /** Parts of an address that look like the number of a video. */
        private fun numbers(path: String) = path.split(Regex("[^A-Za-z0-9]+")).filter {
            it.length >= 6 && it.any(Char::isDigit) && !quality.matches(it) && !date.matches(it)
        }.toSet()

        private fun sameNumber(a: StreamChoice, b: StreamChoice): Boolean {
            fun path(c: StreamChoice) = c.url.substringBefore('#').substringBefore('?').substringAfter("://").substringAfter('/')
            val files = listOf(a, b).filter { it.kind == MediaUrl.FILE }
            // A folder can hold many videos; the name of a file belongs to one.
            return files.isNotEmpty() && files.all { file ->
                val other = if (file === a) b else a
                numbers(path(file).substringAfterLast('/')).any { it in numbers(path(other)) }
            }
        }

        private fun sameVideo(a: StreamChoice, b: StreamChoice) =
            if (a.seconds > 0 && b.seconds > 0)
                kotlin.math.abs(a.seconds - b.seconds) <= 1.0 && BrowserAddress.host(a.url) == BrowserAddress.host(b.url)
            else sameNumber(a, b)

        /** The other sources of [chosen]; the same quality first, then the nearest ones. */
        fun among(all: List<StreamChoice>, chosen: StreamChoice): List<StreamChoice> {
            if (chosen.kind == MediaUrl.YT) return emptyList()
            fun distance(c: StreamChoice) = if (c.height <= 0 || chosen.height <= 0) Double.MAX_VALUE
                else maxOf(c.height, chosen.height).toDouble() / minOf(c.height, chosen.height)
            return all.filter {
                it.kind != MediaUrl.YT && (it.url != chosen.url || it.videoTrack != chosen.videoTrack) && sameVideo(chosen, it)
            }.sortedWith(compareBy(::distance, { it.height }))
                // Pages name the same address several times, with another key each.
                .fold(listOf(chosen)) { kept, c ->
                    if (kept.any { it.videoTrack == c.videoTrack && PastDownload.sameAddress(it.url, c.url) }) kept else kept + c
                }.drop(1).take(8)
        }
    }
}

/**
 * Downloads from the address the user picked. When the server does not have all of it, the same video
 * is taken from its other addresses, as a web player does. When none is complete, single pieces are taken from the others.
 */
class Sources(
    private val dir: File,
    private val item: DownloadRecord,
    /** (what to fetch, prefix of its files, may replace or leave out missing pieces) */
    private val fetcher: (DownloadRecord, String, Boolean) -> Fetcher,
    /** Throws an IOException when this is not the video wanted. Only asked about other sources. */
    private val accept: (DownloadRecord, Fetched) -> Unit = { _, _ -> },
    private val onSwitch: (DownloadRecord) -> Unit = {}
) {
    private val marker = File(dir, item.id.toString() + ".source")
    private val last = item.alternates.size

    private fun record(i: Int) = if (i == 0) item else others(item)[i - 1]

    private fun prefix(i: Int) = if (i == 0) "" else "alt$i."
    private fun saved() = runCatching { marker.readText().trim().toInt() }.getOrDefault(0)
    private fun delete(wanted: (String) -> Boolean) {
        val start = item.id.toString() + "."
        dir.listFiles { f -> f.name.startsWith(start) && f != marker && wanted(f.name.removePrefix(start)) }?.forEach { it.delete() }
    }

    /** What the files on the phone were fetched from. */
    val current: DownloadRecord get() = record(saved().takeIf { it in 0..last } ?: 0)

    suspend fun fetch(): Pair<DownloadRecord, Fetched> {
        if (last == 0) return item to fetcher(item, "", true).fetch()
        dir.mkdirs()
        // last + 1 = no source is complete: the first one again, with pieces of the others.
        var i = saved().coerceIn(0, last + 1)
        while (i <= last) {
            val source = record(i)
            if (i > 0) onSwitch(source)
            try {
                val fetched = fetcher(source, prefix(i), false).fetch()
                if (i > 0) {
                    accept(source, fetched)
                    delete { !it.startsWith(prefix(i)) }
                }
                return source to fetched
            } catch (e: IOException) {
                if (Fetcher.isDiskFull(e) || (i == 0 && !refused(e))) throw e
                AppLog.log("下載", item.logName + " " + source.kind + " " + source.label + " 無法完整下載，" +
                    (if (i < last) "改用其他來源" else "沒有其他來源了") + "：" + e.message)
                if (i > 0) delete { it.startsWith(prefix(i)) }
                marker.writeText((++i).toString())
            }
        }
        onSwitch(item)
        try {
            return item to fetcher(item, "", true).fetch()
        } catch (e: IOException) {
            // "Continue" looks at all of them again: what is missing may be back by then.
            if (refused(e)) {
                marker.delete()
                throw IOException(e.message + "；另外 $last 個來源也無法下載", e)
            }
            throw e
        }
    }

    /** The server answered, and does not have it or does not give it. */
    private fun refused(e: Throwable) =
        generateSequence(e) { it.cause }.take(5).any { (it as? HttpStatusException)?.permanent == true }

    companion object {
        fun others(item: DownloadRecord): List<DownloadRecord> = item.alternates.map {
            item.copy(label = it.label, kind = it.kind, url = it.url, audioUrl = it.audioUrl, videoTrack = it.videoTrack,
                audioTrack = it.audioTrack, extension = it.extension, referer = it.referer, origin = it.origin, userAgent = it.userAgent)
        }
    }
}
