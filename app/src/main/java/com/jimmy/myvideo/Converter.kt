package com.jimmy.myvideo

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** What is inside a file, and whether this phone can decode it. */
object MediaCheck {
    private fun <T> formats(context: Context, uri: Uri, use: (List<MediaFormat>) -> T): T {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            return use((0 until extractor.trackCount).map { extractor.getTrackFormat(it) })
        } finally {
            extractor.release()
        }
    }

    /** One line for the log. */
    fun describe(context: Context, uri: Uri): String = runCatching {
        formats(context, uri) { list ->
            list.joinToString(" + ") { f ->
                fun number(key: String) = if (f.containsKey(key)) runCatching { f.getInteger(key) }.getOrNull() else null
                listOfNotNull(
                    f.getString(MediaFormat.KEY_MIME), number(MediaFormat.KEY_WIDTH)?.let { "${it}x" + number(MediaFormat.KEY_HEIGHT) },
                    number(MediaFormat.KEY_PROFILE)?.let { "profile=$it" }, number(MediaFormat.KEY_LEVEL)?.let { "level=$it" },
                    number(MediaFormat.KEY_SAMPLE_RATE)?.let { "${it}Hz" },
                    if (f.containsKey(MediaFormat.KEY_DURATION)) "${f.getLong(MediaFormat.KEY_DURATION) / 1_000_000}s" else null,
                    if (decodable(f)) null else "無解碼器"
                ).joinToString(" ")
            }.ifEmpty { "沒有軌道" }
        }
    }.getOrElse { "無法讀取：" + it.message }

    /** Width and height as stored in the file. */
    fun size(context: Context, uri: Uri): Pair<Int, Int>? = runCatching {
        formats(context, uri) { list ->
            list.firstOrNull { it.containsKey(MediaFormat.KEY_WIDTH) }?.let { it.getInteger(MediaFormat.KEY_WIDTH) to it.getInteger(MediaFormat.KEY_HEIGHT) }
        }
    }.getOrNull()

    /** Length of the longest track; 0 = unknown. */
    fun seconds(context: Context, uri: Uri): Double = runCatching {
        formats(context, uri) { list ->
            list.maxOfOrNull { if (it.containsKey(MediaFormat.KEY_DURATION)) it.getLong(MediaFormat.KEY_DURATION) else 0L } ?: 0L
        } / 1_000_000.0
    }.getOrDefault(0.0)

    /** Is a converted video clearly shorter than the one it was made from? Some files state their length only roughly. */
    fun cutShort(before: Double, after: Double) = before > 0 && after > 0 && before - after > maxOf(2.0, before * .1)

    private fun decodable(format: MediaFormat): Boolean = runCatching {
        // A frame rate in the format makes this lookup fail on some versions.
        val plain = MediaFormat(format).apply { removeKey(MediaFormat.KEY_FRAME_RATE) }
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        list.findDecoderForFormat(plain) != null || list.codecInfos.any { info ->
            // The exact profile is not promised, but players can still try this one.
            !info.isEncoder && info.supportedTypes.any { it.equals(format.getString(MediaFormat.KEY_MIME), true) }
        }
    }.getOrDefault(true)

    /** Codecs this phone has no decoder for, in words for the user; "" = fine. */
    fun missing(context: Context, uri: Uri): String = runCatching {
        formats(context, uri) { list -> list.filterNot(::decodable).joinToString("、") { name(it.getString(MediaFormat.KEY_MIME).orEmpty()) } }
    }.getOrDefault("")

    private fun name(mime: String) = when (mime) {
        "video/av01" -> "AV1 影像"
        "video/hevc" -> "H.265 影像"
        "video/x-vnd.on2.vp9" -> "VP9 影像"
        "video/dolby-vision" -> "Dolby Vision 影像"
        "audio/ac3", "audio/eac3" -> "Dolby 聲音"
        else -> mime
    }
}

/** Turns what MediaMuxer cannot store, or a player cannot show, into an ordinary MP4. */
@OptIn(UnstableApi::class)
object Converter {
    /**
     * [video] parts one after another, with the separate [audio] parts if there are any.
     * Sound becomes AAC. The picture is copied when it is H.264 or H.265, unless [reencode].
     */
    suspend fun convert(
        context: Context, video: List<Uri>, audio: List<Uri>, output: File, reencode: Boolean,
        /** Width and height the picture is brought to; null = as it is. */
        size: Pair<Int, Int>? = null, onProgress: (Double) -> Unit
    ) = withContext(Dispatchers.Main) {
        output.delete()
        fun items(list: List<Uri>, noSound: Boolean, noPicture: Boolean) = list.map {
            EditedMediaItem.Builder(MediaItem.fromUri(it)).setRemoveAudio(noSound).setRemoveVideo(noPicture)
                // A change nobody can see: without one, H.264 would only be copied again.
                .setEffects(if (size != null && !noPicture) Effects(emptyList(), listOf(
                        Presentation.createForWidthAndHeight(size.first, size.second, Presentation.LAYOUT_SCALE_TO_FIT)))
                    else if (reencode && !noPicture) Effects(emptyList(), listOf(RgbAdjustment.Builder().setRedScale(0.999f).build()))
                    else Effects.EMPTY).build()
        }
        val sequences = listOfNotNull(
            EditedMediaItemSequence.Builder(items(video, audio.isNotEmpty(), false)).build(),
            if (audio.isEmpty()) null else EditedMediaItemSequence.Builder(items(audio, false, true)).build()
        )
        val composition = Composition.Builder(sequences)
            .setHdrMode(if (reencode) Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL else Composition.HDR_MODE_KEEP_HDR)
            .build()
        val handler = Handler(Looper.getMainLooper())
        suspendCancellableCoroutine<Unit> { next ->
            val transformer = Transformer.Builder(context).setAudioMimeType(MimeTypes.AUDIO_AAC)
                .apply {
                    if (reencode) setVideoMimeType(MimeTypes.VIDEO_H264)
                    // Else an upright picture would be stored lying down, and not fit its neighbours.
                    if (size != null) setPortraitEncodingEnabled(true)
                }
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, result: ExportResult) {
                        if (next.isActive) next.resume(Unit)
                    }
                    override fun onError(composition: Composition, result: ExportResult, error: ExportException) {
                        if (next.isActive) next.resumeWithException(IOException(error.errorCodeName, error))
                    }
                }).build()
            val holder = ProgressHolder()
            val tick = object : Runnable {
                override fun run() {
                    if (!next.isActive) return
                    if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress / 100.0)
                    handler.postDelayed(this, 500)
                }
            }
            next.invokeOnCancellation { handler.post { transformer.cancel() } }
            transformer.start(composition, output.path)
            handler.post(tick)
        }
    }
}
