package com.jimmy.myvideo

import java.io.IOException
import java.net.URI

/** One piece to fetch. [length] < 0 means the whole address. */
data class Segment(val url: String, val offset: Long = 0L, val length: Long = -1L)

/**
 * Pieces that can simply be written one after another into one file. A new part starts at
 * every discontinuity / new initialisation segment, because timestamps restart there.
 */
data class Part(val segments: List<Segment>, val fragmented: Boolean)

data class HlsVariant(
    val url: String,
    val height: Int = 0,
    val width: Int = 0,
    /** Average (or else peak) bits per second; 0 = unknown. */
    val bandwidth: Long = 0L,
    /** Separate audio playlist; "" when the sound is inside the video stream. */
    val audioUrl: String = ""
)

object Hls {
    private const val MAX_SEGMENTS = 30_000

    fun isPlaylist(text: String) = text.removePrefix("\uFEFF").trimStart().startsWith("#EXTM3U")
    fun isMaster(text: String) = text.contains("#EXT-X-STREAM-INF:")

    /** Total length in seconds. */
    fun duration(text: String): Double = text.lineSequence().map(String::trim)
        .filter { it.startsWith("#EXTINF:") }
        .sumOf { it.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0 }

    fun isLive(text: String): Boolean = !isMaster(text) &&
        !text.contains("#EXT-X-ENDLIST") && !text.contains("#EXT-X-PLAYLIST-TYPE:VOD")

    /** Protected streams are not downloaded (same rule as myX). METHOD=NONE is not protection. */
    fun isEncrypted(text: String): Boolean = text.lineSequence().map(String::trim).any {
        (it.startsWith("#EXT-X-KEY:") || it.startsWith("#EXT-X-SESSION-KEY:")) &&
            attributes(it)["METHOD"]?.uppercase() != "NONE"
    }

    fun resolve(base: String, relative: String): String {
        val raw = relative.trim()
        if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) return raw
        // Unescaped characters are common in playlists; java.net.URI is strict about them.
        val safe = raw.replace(" ", "%20").replace("|", "%7C").replace("[", "%5B").replace("]", "%5D")
        val cleanBase = base.substringBefore('#')
        if (safe.startsWith("?")) return cleanBase.substringBefore('?') + safe
        return URI(cleanBase.substringBefore('?').replace(" ", "%20").replace("|", "%7C"))
            .resolve(safe).toString()
    }

    fun attributes(line: String): Map<String, String> =
        Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)").findAll(line.substringAfter(':'))
            .associate { it.groupValues[1] to it.groupValues[2].trim('"') }

    fun variants(text: String, base: String): List<HlsVariant> {
        val lines = text.lines().map(String::trim)
        // Per group the default sound, else the first. Without an address it is inside the video itself.
        val audio = HashMap<String, String>()
        val defaults = HashSet<String>()
        for (line in lines) {
            if (!line.startsWith("#EXT-X-MEDIA:")) continue
            val a = attributes(line)
            if (a["TYPE"] != "AUDIO") continue
            val group = a["GROUP-ID"] ?: continue
            val default = a["DEFAULT"] == "YES" && defaults.add(group)
            if (group !in audio || default) audio[group] = a["URI"]?.let { resolve(base, it) }.orEmpty()
        }
        val found = mutableListOf<HlsVariant>()
        lines.forEachIndexed { i, line ->
            if (!line.startsWith("#EXT-X-STREAM-INF:")) return@forEachIndexed
            val next = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: return@forEachIndexed
            val a = attributes(line)
            // Sound-only renditions are not a video quality.
            val codecs = a["CODECS"].orEmpty()
            if (a["RESOLUTION"] == null && codecs.isNotEmpty() &&
                codecs.split(',').all { it.trim().startsWith("mp4a") }) return@forEachIndexed
            val size = a["RESOLUTION"].orEmpty().lowercase().split('x')
            found += HlsVariant(
                url = resolve(base, next),
                width = size.getOrNull(0)?.toIntOrNull() ?: 0,
                height = size.getOrNull(1)?.toIntOrNull() ?: 0,
                bandwidth = a["AVERAGE-BANDWIDTH"]?.toLongOrNull()
                    ?: a["BANDWIDTH"]?.toLongOrNull() ?: 0L,
                audioUrl = a["AUDIO"]?.let { audio[it] }.orEmpty()
            )
        }
        return found.distinctBy { it.url }
            .sortedWith(compareByDescending<HlsVariant> { it.height }.thenByDescending { it.bandwidth })
    }

    /** Every piece of a media playlist, in order. */
    fun parts(text: String, base: String): List<Part> {
        if (!isPlaylist(text)) throw IOException("播放清單格式錯誤")
        if (isEncrypted(text)) throw IOException("這個影片使用加密串流，無法下載")
        if (isLive(text)) throw IOException("這是直播，無法下載")
        val parts = mutableListOf<Part>()
        var current = mutableListOf<Segment>()
        var init: Segment? = null
        var media = 0
        var pendingRange: Pair<Long, Long>? = null // length, offset (-1 = after the previous one)
        var lastEnd = 0L
        var lastRangeUrl = ""

        fun range(value: String): Pair<Long, Long> {
            val length = value.substringBefore('@').trim().toLongOrNull()
                ?: throw IOException("播放清單的片段範圍錯誤")
            return length to (value.substringAfter('@', "").trim().toLongOrNull() ?: -1L)
        }
        fun close() {
            // Only the initialisation segment: nothing to play in it.
            if (current.size > (if (init != null) 1 else 0)) parts += Part(current, init != null)
            current = mutableListOf()
        }
        for (line in text.lineSequence().map(String::trim)) {
            when {
                line.startsWith("#EXT-X-MAP:") -> {
                    val a = attributes(line)
                    val url = resolve(base, a["URI"] ?: throw IOException("缺少初始化片段"))
                    val bytes = a["BYTERANGE"]?.let(::range)
                    val next = Segment(url, bytes?.second?.coerceAtLeast(0L) ?: 0L, bytes?.first ?: -1L)
                    if (next != init) {
                        close()
                        init = next
                    }
                }
                line.startsWith("#EXT-X-DISCONTINUITY") &&
                    !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") -> close()
                line.startsWith("#EXT-X-BYTERANGE:") -> pendingRange = range(line.substringAfter(':'))
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val url = resolve(base, line)
                    if (current.isEmpty()) init?.let { current += it }
                    val r = pendingRange
                    current += if (r == null) Segment(url) else {
                        val offset = if (r.second >= 0) r.second else if (url == lastRangeUrl) lastEnd else 0L
                        lastEnd = offset + r.first
                        lastRangeUrl = url
                        Segment(url, offset, r.first)
                    }
                    pendingRange = null
                    if (++media > MAX_SEGMENTS) throw IOException("影片片段數量過多")
                }
            }
        }
        close()
        if (media == 0) throw IOException("播放清單沒有影片片段")
        return parts
    }
}
