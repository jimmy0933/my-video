package com.jimmy.myvideo

import java.net.URLDecoder

/** A media address seen while a page was playing, with what its server expects to be sent. */
data class MediaSource(
    val url: String,
    val kind: String,
    val referer: String = "",
    val origin: String = "",
    val userAgent: String = "",
    val seenAt: Long = 0L
)

/** Recognises complete, downloadable media addresses; never single stream fragments. */
object MediaUrl {
    const val FILE = "file"
    const val HLS = "hls"
    const val DASH = "dash"
    const val YT = "yt"

    private val fileTypes = setOf("mp4", "m4v", "mov", "webm", "mkv")
    // Fragmented streams are often named seg-3.mp4 / init.mp4 / chunk_12.webm.
    private val fragment = Regex(
        "(?i)(^|[-_./])(init|seg|segment|chunk|frag|fragment|part)([-_.]?\\d+|[-_./]|$)"
    )

    private fun pathOf(url: String) = url.substringBefore('#').substringBefore('?')

    private fun byExtension(path: String): String? {
        val name = path.substringAfterLast('/')
        return when (name.substringAfterLast('.', "").lowercase()) {
            "m3u8", "m3u" -> HLS
            "mpd" -> DASH
            in fileTypes -> FILE.takeUnless { fragment.containsMatchIn(name) }
            else -> null
        }
    }

    fun kind(url: String): String? {
        if (!BrowserAddress.isWebUrl(url)) return null
        val path = pathOf(url)
        byExtension(path)?.let { return it }
        // "master.m3u8/index", "/hls/movie.m3u8:hls:manifest" and the like.
        if (Regex("(?i)\\.m3u8([/:;,]|$)").containsMatchIn(path) && !path.endsWith(".ts", true)) return HLS
        if (Regex("(?i)\\.(ts|m4s|jpg|jpeg|png|gif|webp|js|css|html?|svg|vtt|key)$").containsMatchIn(path)) return null
        // "/proxy?url=https%3A%2F%2Fcdn%2Fa.m3u8": only parameters that are the media itself.
        val query = url.substringAfter('?', "").substringBefore('#')
        for (pair in query.split('&')) {
            val name = pair.substringBefore('=').lowercase()
            if (name !in setOf("url", "file", "src", "source", "video", "video_url", "path", "u", "link", "stream")) continue
            val value = runCatching { URLDecoder.decode(pair.substringAfter('='), "UTF-8") }.getOrNull() ?: continue
            byExtension(pathOf(value))?.let { return it }
        }
        return null
    }

    fun kindOfMime(mime: String): String? {
        val type = mime.substringBefore(';').trim().lowercase()
        return when {
            type.contains("mpegurl") -> HLS
            type == "application/dash+xml" -> DASH
            type in setOf("video/mp4", "video/webm", "video/quicktime", "video/x-m4v", "video/x-matroska") -> FILE
            else -> null
        }
    }

    fun extension(url: String, mime: String): String {
        val type = mime.substringBefore(';').trim().lowercase()
        return when {
            type == "video/webm" -> "webm"
            type == "video/quicktime" -> "mov"
            type == "video/x-matroska" -> "mkv"
            type.startsWith("video/mp4") -> "mp4"
            else -> pathOf(url).substringAfterLast('.', "").lowercase().takeIf { it in fileTypes } ?: "mp4"
        }
    }

    /** From the first bytes: addresses and servers often name the wrong type. */
    fun realExtension(file: java.io.File): String? {
        val head = ByteArray(64)
        val n = file.inputStream().use { it.read(head) }
        if (n < 12) return null
        val text = String(head, 0, n, Charsets.ISO_8859_1)
        return when {
            text.startsWith("\u001A\u0045\u00DF\u00A3") -> if ("webm" in text) "webm" else "mkv"
            text.startsWith("ftypqt", 4) -> "mov"
            text.substring(4, 8) in setOf("ftyp", "styp", "moov", "moof") -> "mp4"
            head[0] == 0x47.toByte() -> "ts"
            else -> null
        }
    }

    fun mimeOf(extension: String) = when (extension) {
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "ts" -> "video/mp2t"
        "m4a" -> "audio/mp4"
        else -> "video/mp4"
    }
}

object VideoTitle {
    private val generic = setOf("", "video", "影片", "home", "首頁", "x", "player", "embed", "untitled")

    fun clean(input: String): String = input
        .replace(Regex("[\\u0000-\\u001F\\u007F\\u200B-\\u200F\\u202A-\\u202E]+"), " ")
        .replace(Regex("[\\\\/:*?\"<>|]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim(' ', '.')
        .let { if (it.length <= 78) it else it.take(if (it[77].isHighSurrogate()) 77 else 78) }
        .trimEnd()

    /** First useful title; else the site and the file's own name. */
    fun choose(candidates: List<String>, pageUrl: String): String =
        candidates.map(::clean).firstOrNull { it.lowercase() !in generic }
            ?: clean(BrowserAddress.host(pageUrl) + " 影片")
}

object Sizes {
    fun label(bytes: Long): String = when {
        bytes <= 0L -> "大小未知"
        bytes < 1024L * 1024L -> (bytes / 1024L).coerceAtLeast(1L).toString() + " KB"
        bytes < 1024L * 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
        else -> String.format(java.util.Locale.US, "%.2f GB", bytes / 1073741824.0)
    }

    fun time(seconds: Double): String {
        val s = seconds.toLong()
        return if (s >= 3600) String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60)
    }
}
