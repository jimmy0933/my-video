package com.jimmy.myvideo

import org.w3c.dom.Element
import java.io.IOException
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil

data class DashTrack(
    val id: String, val video: Boolean, val height: Int, val width: Int, val bandwidth: Long,
    val part: Part,
    /** True when the whole track is one plain file. */
    val singleFile: Boolean,
    /** 0 = marked as the main one, 1 = not marked, 2 = something else, like a commentary. */
    val role: Int = 1
)

data class DashInfo(val seconds: Double, val tracks: List<DashTrack>) {
    val videos get() = tracks.filter { it.video }.sortedWith(
        compareByDescending<DashTrack> { it.height }.thenByDescending { it.bandwidth })
    val bestAudio get() = tracks.filter { !it.video }
        .sortedWith(compareBy<DashTrack> { it.role }.thenByDescending { it.bandwidth }).firstOrNull()
}

/** The common subset of MPEG-DASH: one finished, unprotected, single-period video in MP4. */
object Dash {
    fun seconds(iso: String): Double {
        val m = Regex("P(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:([\\d.]+)S)?)?").matchEntire(iso.trim())
            ?: return 0.0
        fun n(i: Int) = m.groupValues[i].toDoubleOrNull() ?: 0.0
        return n(1) * 86400 + n(2) * 3600 + n(3) * 60 + n(4)
    }

    private fun Element.children(name: String): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
            .filter { it.tagName.substringAfter(':') == name }

    private fun Element.child(name: String) = children(name).firstOrNull()

    private fun fill(template: String, id: String, bandwidth: Long, number: Long, time: Long): String =
        Regex("\\$(RepresentationID|Bandwidth|Number|Time)?(?:%0(\\d+)d)?\\$").replace(template) { m ->
            val value = when (m.groupValues[1]) {
                "RepresentationID" -> id
                "Bandwidth" -> bandwidth.toString()
                "Number" -> number.toString()
                "Time" -> time.toString()
                else -> "$"
            }
            m.groupValues[2].toIntOrNull()?.let { value.padStart(it, '0') } ?: value
        }

    fun parse(xml: String, manifestUrl: String): DashInfo {
        if (xml.contains("<!DOCTYPE", true) || xml.contains("<!ENTITY", true)) throw IOException("DASH 清單格式錯誤")
        val root = try {
            DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(xml.removePrefix("\uFEFF").trim().byteInputStream()).documentElement
        } catch (e: Exception) {
            throw IOException("DASH 清單格式錯誤", e)
        }
        if (root.tagName.substringAfter(':') != "MPD") throw IOException("DASH 清單格式錯誤")
        if (root.getAttribute("type") == "dynamic") throw IOException("這是直播，無法下載")
        val periods = root.children("Period")
        val period = periods.firstOrNull() ?: throw IOException("DASH 清單沒有內容")
        if (periods.size > 1) throw IOException("尚未支援多段式 DASH 影片")
        val total = seconds(root.getAttribute("mediaPresentationDuration").ifBlank { period.getAttribute("duration") })

        fun base(from: String, element: Element) =
            element.child("BaseURL")?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { Hls.resolve(from, it) } ?: from

        val tracks = mutableListOf<DashTrack>()
        var protected = false
        val periodBase = base(base(manifestUrl, root), period)
        for (set in period.children("AdaptationSet")) {
            val setBase = base(periodBase, set)
            val roles = set.children("Role").map { it.getAttribute("value").lowercase() }
            val role = when {
                "main" in roles && set.child("Accessibility") == null -> 0
                roles.isEmpty() && set.child("Accessibility") == null -> 1
                else -> 2
            }
            for (rep in set.children("Representation")) {
                if (set.child("ContentProtection") != null || rep.child("ContentProtection") != null) {
                    protected = true
                    continue
                }
                fun attribute(name: String) = rep.getAttribute(name).ifBlank { set.getAttribute(name) }
                val mime = attribute("mimeType")
                val video = mime.startsWith("video/") || attribute("contentType") == "video"
                // Android can only put MP4 tracks together again.
                if (!mime.endsWith("/mp4") || !(video || mime.startsWith("audio/"))) continue
                val id = rep.getAttribute("id")
                val bandwidth = rep.getAttribute("bandwidth").toLongOrNull() ?: 0L
                val repBase = base(setBase, rep)
                val own = rep.child("SegmentTemplate")
                val shared = set.child("SegmentTemplate") ?: period.child("SegmentTemplate")
                val list = rep.child("SegmentList") ?: set.child("SegmentList")
                val segments = when {
                    own != null || shared != null -> template(own, shared, repBase, id, bandwidth, total)
                    list != null -> listSegments(list, repBase)
                    else -> listOf(Segment(repBase))
                }
                tracks += DashTrack(
                    id, video, attribute("height").toIntOrNull() ?: 0, attribute("width").toIntOrNull() ?: 0,
                    bandwidth, Part(segments, true), own == null && shared == null && list == null, role
                )
            }
        }
        if (tracks.none { it.video }) throw IOException(
            if (protected) "這個影片有 DRM 保護，無法下載" else "DASH 清單沒有可下載的 MP4 影片"
        )
        return DashInfo(total, tracks)
    }

    private fun template(
        own: Element?, shared: Element?, base: String, id: String, bandwidth: Long, total: Double
    ): List<Segment> {
        fun attribute(name: String) = own?.getAttribute(name).orEmpty()
            .ifBlank { shared?.getAttribute(name).orEmpty() }
        val media = attribute("media").ifBlank { throw IOException("DASH 清單缺少片段位址") }
        val timescale = attribute("timescale").toLongOrNull()?.coerceAtLeast(1L) ?: 1L
        var number = attribute("startNumber").toLongOrNull() ?: 1L
        val result = mutableListOf<Segment>()
        attribute("initialization").takeIf { it.isNotBlank() }
            ?.let { result += Segment(Hls.resolve(base, fill(it, id, bandwidth, 0, 0))) }
        fun add(time: Long) {
            if (result.size > 30_000) throw IOException("影片片段數量過多")
            result += Segment(Hls.resolve(base, fill(media, id, bandwidth, number++, time)))
        }
        val timeline = own?.child("SegmentTimeline") ?: shared?.child("SegmentTimeline")
        if (timeline != null) {
            var time = 0L
            val entries = timeline.children("S")
            entries.forEachIndexed { i, s ->
                s.getAttribute("t").toLongOrNull()?.let { time = it }
                val d = s.getAttribute("d").toLongOrNull()?.takeIf { it > 0 } ?: throw IOException("DASH 清單格式錯誤")
                var repeat = s.getAttribute("r").toLongOrNull() ?: 0L
                if (repeat < 0) {
                    val end = entries.getOrNull(i + 1)?.getAttribute("t")?.toLongOrNull()
                        ?: (total * timescale).toLong()
                    repeat = ceil((end - time).toDouble() / d).toLong() - 1
                }
                for (k in 0..repeat) {
                    add(time)
                    time += d
                }
            }
        } else {
            val d = attribute("duration").toLongOrNull()?.takeIf { it > 0 } ?: throw IOException("DASH 清單格式錯誤")
            if (total <= 0.0) throw IOException("DASH 清單沒有影片長度")
            for (k in 0 until ceil(total * timescale / d - 0.001).toLong()) add(k * d)
        }
        return result
    }

    private fun listSegments(list: Element, base: String): List<Segment> {
        fun segment(url: String, range: String): Segment {
            val address = if (url.isBlank()) base else Hls.resolve(base, url)
            val from = range.substringBefore('-').toLongOrNull() ?: return Segment(address)
            val to = range.substringAfter('-').toLongOrNull() ?: return Segment(address)
            return Segment(address, from, to - from + 1)
        }
        val init = list.child("Initialization")?.let {
            segment(it.getAttribute("sourceURL"), it.getAttribute("range"))
        }
        return listOfNotNull(init) + list.children("SegmentURL").map {
            segment(it.getAttribute("media"), it.getAttribute("mediaRange"))
        }
    }
}
