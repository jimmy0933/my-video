package com.jimmy.myvideo

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * AAC in transport streams: Android hands out whole packets of several frames, each still with
 * its ADTS header. In an MP4 every frame has to be a sample of its own, without that header;
 * otherwise players decode only the first of them, run out of sound and stand still.
 */
object Adts {
    class Frame(val offset: Int, val size: Int, val sampleRate: Int)

    private val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    /** The frames in the first [length] bytes, or null when this is not exactly a row of ADTS frames. */
    fun frames(data: ByteBuffer, length: Int): List<Frame>? {
        fun byte(i: Int) = data.get(i).toInt() and 0xff
        val found = mutableListOf<Frame>()
        var at = 0
        while (at < length) {
            if (at + 7 > length || byte(at) != 0xff || byte(at + 1) and 0xf6 != 0xf0) return null
            val header = if (byte(at + 1) and 1 == 0) 9 else 7
            val size = (byte(at + 3) and 3 shl 11) or (byte(at + 4) shl 3) or (byte(at + 5) shr 5)
            val rate = rates.getOrNull(byte(at + 2) shr 2 and 15) ?: return null
            if (size <= header || at + size > length) return null
            found += Frame(at + header, size - header, rate)
            at += size
        }
        return found.ifEmpty { null }
    }
}

object H264 {
    /** Does this picture (with start codes) bring its own sequence parameters? They stand in front of it. */
    fun hasParameters(data: ByteBuffer, length: Int): Boolean {
        var i = 0
        while (i + 3 < length) {
            if (data.get(i).toInt() == 0 && data.get(i + 1).toInt() == 0 && data.get(i + 2).toInt() == 1) {
                when (data.get(i + 3).toInt() and 31) {
                    7 -> return true
                    1, 5 -> return false
                }
                i += 4
            } else i++
        }
        return false
    }
}

/** Puts downloaded stream parts into one seekable MP4 without re-encoding. */
class Remuxer(
    private val checkActive: () -> Unit,
    private val setSource: (MediaExtractor, File) -> Unit = { extractor, file -> extractor.setDataSource(file.path) },
    private val onProgress: (Double) -> Unit
) {
    companion object {
        /** Only for the device test, which needs a file as versions up to 1.0.4 made them. */
        @Volatile internal var keepPackets = false

        /** True for a file saved by a version that did not take the sound packets apart. */
        fun needsRepair(context: android.content.Context, uri: android.net.Uri): Boolean = runCatching {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
                } ?: return false
                // In a transport stream file this is normal and players know it.
                context.contentResolver.openInputStream(uri)!!.use { input ->
                    val head = ByteArray(8)
                    if (input.read(head) < 8 || String(head, 4, 4, Charsets.ISO_8859_1) != "ftyp") return false
                }
                extractor.selectTrack(track)
                val buffer = ByteBuffer.allocateDirect(1 shl 20)
                val size = extractor.readSampleData(buffer, 0)
                size > 0 && Adts.frames(buffer, size) != null
            } finally {
                extractor.release()
            }
        }.getOrDefault(false)
    }

    private class Track(val out: Int, val audio: Boolean) {
        var last = -1L
        private var first = -1L
        private var latest = -1L
        private var count = 0L

        fun wrote(time: Long) {
            if (first < 0) first = time
            latest = maxOf(latest, time)
            count++
        }

        /** Where the next sample belongs; -1 = nothing written yet. */
        val next get() = if (count == 0L) -1L else latest + (if (count > 1) (latest - first) / (count - 1) else 33_000L)
    }

    /** A list of files played one after another. */
    private inner class Chain(val files: List<File>, val video: Boolean, val audio: Boolean) {
        var index = -1
        var extractor: MediaExtractor? = null
        var tracks = emptyMap<Int, Track>()
        var base = 0L
        var start = 0L
        var end = 0L
        var file: File? = null
        /** How to decode this file, when it must be said in front of every key frame. */
        var setup: ByteArray? = null
        val time get() = start + ((extractor?.sampleTime ?: 0L) - base).coerceAtLeast(0L)

        fun open(at: Long): Boolean {
            close()
            file = files.getOrNull(++index) ?: return false
            start = at
            end = at
            extractor = MediaExtractor().also { setSource(it, file!!) }
            return true
        }

        fun close() {
            extractor?.release()
            extractor = null
        }
    }

    private fun mime(format: MediaFormat) = format.getString(MediaFormat.KEY_MIME).orEmpty()

    private fun <T> read(file: File, use: (MediaExtractor) -> T): T {
        val extractor = MediaExtractor()
        try {
            setSource(extractor, file)
            return use(extractor)
        } finally {
            extractor.release()
        }
    }

    /** Format of the first wanted track, and the time of its first sample. */
    private fun first(file: File, prefix: String): Pair<MediaFormat, Long>? = read(file) { extractor ->
        (0 until extractor.trackCount).firstOrNull { mime(extractor.getTrackFormat(it)).startsWith(prefix) }?.let {
            extractor.selectTrack(it)
            extractor.getTrackFormat(it) to extractor.sampleTime
        }
    }

    private fun shape(format: MediaFormat) = mime(format) + " " +
        (if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0) + "x" +
        (if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0)

    /** The parameter sets of an H.264 track, as they stand in a stream. */
    private fun setup(format: MediaFormat): ByteArray? {
        if (mime(format) != MediaFormat.MIMETYPE_VIDEO_AVC) return null
        val parts = listOf("csd-0", "csd-1").mapNotNull { key ->
            format.getByteBuffer(key)?.duplicate()?.let { b -> b.rewind(); ByteArray(b.remaining()).also(b::get) }
        }
        return if (parts.size == 2) parts[0] + parts[1] else null
    }

    /** Returns a remark for the user, or "". */
    fun remux(video: List<File>, audio: List<File>, output: File, totalBytes: Long = 0L): String {
        var note = ""
        val firsts = video.map { runCatching { first(it, "video/") }.getOrNull() }
        // The longest part is the film itself; short parts in another format are usually ads.
        val main = video.indices.filter { firsts[it] != null }.maxByOrNull { video[it].length() }
            ?: throw IOException("找不到影像")
        val videoFormat = firsts[main]!!.first
        val same = video.indices.filter { i -> firsts[i]?.let { shape(it.first) == shape(videoFormat) } == true }
        if (same.size < video.size) note = "已略過 " + (video.size - same.size) + " 段格式不同的內容（通常是廣告）"
        val paired = audio.isEmpty() || audio.size == video.size
        val videoFiles = same.map { video[it] }
        val audioFiles = if (audio.size == video.size) same.map { audio[it] } else audio

        val audioFormat = if (audioFiles.isEmpty()) first(video[main], "audio/")?.first
            else audioFiles.maxByOrNull { it.length() }?.let { first(it, "audio/")?.first }
        if (audioFiles.isNotEmpty() && audioFormat == null) throw IOException("音訊檔沒有聲音")
        if (audioFormat == null && note.isEmpty()) note = "這個影片沒有聲音"

        // An MP4 describes its picture once. Parts of different encoders each have to bring their own description.
        val setups = same.associate { video[it] to setup(firsts[it]!!.first) }
        val mixed = setups.values.filterNotNull().distinctBy { it.toList() }.size > 1
        val chains = listOfNotNull(
            Chain(videoFiles, true, audioFiles.isEmpty()),
            if (audioFiles.isNotEmpty()) Chain(audioFiles, false, true) else null
        )
        val total = maxOf(totalBytes, (videoFiles + audioFiles).sumOf { it.length() }, 1L)
        output.delete()
        val muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val videoTrack = Track(muxer.addTrack(videoFormat), false)
            val audioTrack = audioFormat?.let { Track(muxer.addTrack(it), true) }
            muxer.start()

            fun openNext(targets: List<Chain>, at: Long): Boolean {
                val opened = targets.filter { it.open(at) }
                val firstOf = opened.map { chain ->
                    (if (chain.video) first(chain.file!!, "video/")?.second else null)?.takeIf { it >= 0 } to
                        (if (chain.audio) first(chain.file!!, "audio/")?.second else null)?.takeIf { it >= 0 }
                }
                val starts = firstOf.map { listOfNotNull(it.first, it.second).minOrNull() ?: 0L }
                // Video and sound normally share a clock, so keep their offset; raw AAC has
                // its own clock starting at 0 and is lined up with the start instead.
                val shared = starts.isNotEmpty() && starts.max() - starts.min() < 2_000_000L
                opened.forEachIndexed { i, chain ->
                    chain.base = if (shared) starts.min() else starts[i]
                    // In pieces of a stream the sound begins and ends a little before the picture. Put end to end
                    // they would stand still for that long at every joint: each goes on where its own kind stopped.
                    if (chains.size == 1) listOfNotNull(
                        firstOf[i].first?.let { f -> videoTrack.next.takeIf { it >= 0 }?.let { it - (f - chain.base) } },
                        firstOf[i].second?.let { f -> audioTrack?.next?.takeIf { it >= 0 }?.let { it - (f - chain.base) } }
                    ).maxOrNull()?.let { chain.start = it.coerceAtLeast(0L) }
                    val extractor = chain.extractor!!
                    chain.setup = if (mixed && chain.video) setups[chain.file] else null
                    chain.tracks = buildMap {
                        for (t in 0 until extractor.trackCount) {
                            val type = mime(extractor.getTrackFormat(t))
                            val to = when {
                                chain.video && type.startsWith("video/") && values.none { !it.audio } -> videoTrack
                                chain.audio && type.startsWith("audio/") && values.none { it.audio } -> audioTrack
                                else -> null
                            } ?: continue
                            put(t, to)
                            extractor.selectTrack(t)
                        }
                    }
                }
                return opened.isNotEmpty()
            }

            openNext(chains, 0L)
            var buffer = ByteBuffer.allocateDirect(4 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var written = 0L
            var samples = 0L
            while (true) {
                if (samples % 64 == 0L) checkActive()
                val chain = chains.filter { (it.extractor?.sampleTrackIndex ?: -1) >= 0 }.minByOrNull { it.time }
                if (chain == null) {
                    if (!openNext(chains, chains.maxOf { it.end } + (if (samples > 0) 33_000L else 0L))) break
                    continue
                }
                val extractor = chain.extractor!!
                val size = extractor.sampleSize
                if (size > buffer.capacity()) buffer = ByteBuffer.allocateDirect((size * 5 / 4).toInt())
                buffer.clear()
                val read = extractor.readSampleData(buffer, 0)
                val track = chain.tracks[extractor.sampleTrackIndex]
                if (read > 0 && track != null) {
                    var time = chain.time
                    val frames = if (track.audio && !keepPackets) Adts.frames(buffer, read) else null
                    if (frames != null) {
                        val first = time
                        frames.forEachIndexed { i, frame ->
                            time = maxOf(first + i * 1_024_000_000L / frame.sampleRate, track.last + 1)
                            track.last = time
                            track.wrote(time)
                            info.set(frame.offset, frame.size, time, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                            muxer.writeSampleData(track.out, buffer, info)
                        }
                    } else {
                        // MediaMuxer refuses sound that goes back in time.
                        if (track.audio && time <= track.last) time = track.last + 1
                        track.last = time
                        track.wrote(time)
                        val key = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                        val setup = chain.setup
                        if (key && !track.audio && setup != null && !H264.hasParameters(buffer, read)) {
                            val whole = ByteBuffer.allocateDirect(setup.size + read)
                            buffer.position(0).limit(read)
                            whole.put(setup).put(buffer)
                            info.set(0, setup.size + read, time, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                            muxer.writeSampleData(track.out, whole, info)
                        } else {
                            info.set(0, read, time, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                            muxer.writeSampleData(track.out, buffer, info)
                        }
                    }
                    chain.end = maxOf(chain.end, time)
                    written += read
                }
                if (++samples % 256 == 0L) onProgress((written.toDouble() / total).coerceAtMost(1.0))
                // Independent chains continue on their own; paired ones wait for each other.
                if (!extractor.advance() && !paired) openNext(listOf(chain), chain.end + 33_000L)
            }
            if (samples == 0L) throw IOException("沒有可輸出的影格")
            muxer.stop()
        } finally {
            chains.forEach { it.close() }
            runCatching { muxer.release() }
        }
        verify(output)
        return note
    }

    fun verify(file: File, allowAudioOnly: Boolean = false) {
        val prefix = if (allowAudioOnly) "audio/" else "video/"
        val track = runCatching {
            Remuxer(checkActive) {}.first(file, prefix)
        }.getOrNull()
        if (track == null || abs(track.second) > 60_000_000L)
            throw IOException(if (allowAudioOnly) "音訊檔沒有可播放的聲音" else "影片檔沒有可播放的影像")
    }
}
