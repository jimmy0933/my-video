package com.jimmy.myvideo

import android.content.Context
import android.content.pm.ActivityInfo
import android.net.Uri
import android.view.LayoutInflater
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** Arithmetic of the player gestures, as in my-player. */
object PlayerMath {
    fun seek(base: Long, deltaPx: Float, duration: Long): Long =
        if (duration <= 0) base.coerceAtLeast(0) else (base + (deltaPx * 65f).toLong()).coerceIn(0, duration)

    /** -1 = left 30%, 1 = right 30%, 0 = middle. */
    fun side(x: Float, width: Float): Int = when {
        width <= 0f -> 0
        x < width * .30f -> -1
        x >= width * .70f -> 1
        else -> 0
    }

    /**
     * Only a tap in the middle of the picture pauses, and never one next to the timeline
     * ([bar] = its top and bottom while it is shown), where it was meant to be hit.
     */
    fun pauses(y: Float, height: Float, bar: ClosedFloatingPointRange<Float>?, margin: Float): Boolean =
        height > 0f && y in height * .28f..height * .64f && (bar == null || y < bar.start - margin || y > bar.endInclusive + margin)

    /** Continue near the last position, but start again when it was nearly over. */
    fun resume(position: Long, duration: Long): Long {
        if (duration <= 0L) return position.coerceAtLeast(0L)
        val margin = minOf(3_000L, (duration / 20L).coerceAtLeast(500L))
        return if (position >= duration - margin) 0L else position.coerceAtLeast(0L)
    }
}

/** Without sound there is no reason to interrupt what another app is playing. */
@OptIn(UnstableApi::class)
private fun ExoPlayer.mute(on: Boolean) {
    volume = if (on) 0f else 1f
    setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), !on)
}

/** The player on the screen, for the device tests. */
@Volatile internal var currentPlayer: Player? = null
@Volatile internal var currentZoom = 1f

/** Where each video was left. */
internal object Positions {
    private fun prefs(context: Context) = context.getSharedPreferences("positions", Context.MODE_PRIVATE)
    fun get(context: Context, id: Long) = prefs(context).getLong(id.toString(), 0L)
    /** Only those of videos in the list are of any use. */
    fun keepOnly(context: Context, ids: Set<Long>) = prefs(context).edit().apply {
        prefs(context).all.keys.filter { it.toLongOrNull() !in ids }.forEach { remove(it) }
    }.apply()
    fun set(context: Context, id: Long, position: Long) = prefs(context).edit().apply {
        if (position <= 0L) remove(id.toString()) else putLong(id.toString(), position)
    }.apply()
}

/**
 * Plays downloads like my-player: tap for controls, tap the middle to pause, swipe sideways to
 * seek, up / down for the next video, double-tap the edges for 10 seconds, two fingers to zoom and to
 * move the zoomed picture.
 */
@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    item: DownloadRecord, list: List<DownloadRecord>, onItem: (DownloadRecord) -> Unit, onClose: () -> Unit,
    message: (String) -> Unit, onOpenPage: (String) -> Unit, onExternal: (DownloadRecord) -> Unit
) {
    val context = LocalContext.current
    val activity = context as ComponentActivity
    val scope = rememberCoroutineScope()
    var problem by remember(item.uri) { mutableStateOf("") }
    var muted by remember { mutableStateOf(Settings.muted(context)) }
    val player = remember(item.uri) {
        // When the phone's hardware decoder gives up, its software one takes over.
        ExoPlayer.Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true))
            .setHandleAudioBecomingNoisy(true).build().apply { mute(muted) }
    }
    fun savePosition() {
        if (player.playbackState == Player.STATE_IDLE) return
        Positions.set(context, item.id, if (player.playbackState == Player.STATE_ENDED) 0L
            else PlayerMath.resume(player.currentPosition, player.duration))
    }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(player, owner) {
        currentPlayer = player
        fun state() = " 狀態=" + listOf("", "閒置", "緩衝", "就緒", "結束").getOrElse(player.playbackState) { "?" } +
            " 位置=" + player.currentPosition + " 已緩衝=" + player.bufferedPosition + " 長度=" + player.duration +
            " 播放=" + player.playWhenReady + "/" + player.isPlaying + " 暫停原因=" + player.playbackSuppressionReason
        AppLog.log("播放", "開啟 " + item.logName + " " + item.uri)
        val watch = scope.launch {
            // Says in the log why a video that should be running stands still.
            var last = -1L
            while (isActive) {
                delay(4_000)
                val at = player.currentPosition
                if (player.playWhenReady && player.playbackState in 2..3 && at == last) AppLog.log("播放", "停住了" + state())
                last = at
            }
        }
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) = AppLog.log("播放", "變更" + state())
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) =
                AppLog.log("播放", (if (playWhenReady) "播放" else "暫停") + " 原因=" + reason + state())
            override fun onPlayerError(error: PlaybackException) {
                AppLog.error("播放", item.logName + "（" + error.errorCodeName + "）" + MediaCheck.describe(context, Uri.parse(item.uri)), error)
                problem = when (error.errorCode) {
                    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "找不到影片檔，可能已被移動或刪除。"
                    in 4000..4999 -> "手機無法解碼這部影片。" +
                        MediaCheck.missing(context, Uri.parse(item.uri)).let { if (it.isEmpty()) "" else "（不支援 $it）" }
                    else -> "影片檔的格式無法讀取。"
                } + "\n" + error.errorCodeName
            }
        })
        player.setMediaItem(MediaItem.fromUri(item.uri), Positions.get(context, item.id))
        player.prepare()
        player.playWhenReady = true
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) { savePosition(); player.pause() }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            watch.cancel()
            currentPlayer = null
            savePosition()
            player.release()
        }
    }
    LaunchedEffect(item.uri) {
        if (withContext(Dispatchers.IO) { Remuxer.needsRepair(context, Uri.parse(item.uri)) }) {
            DownloadService.convert(context, item.id)
            message("這部影片由舊版下載，正在修復聲音，不用重新下載；完成後就能播放")
            onClose()
        }
    }
    DisposableEffect(Unit) {
        // The system's bars stay, as in my-player: back and home are always at hand.
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        onDispose {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    BackHandler(onBack = onClose)

    var zoom by remember(item.uri) { mutableFloatStateOf(1f) }
    var pan by remember(item.uri) { mutableStateOf(Offset.Zero) }
    var now by remember(item.uri) { mutableLongStateOf(0L) }
    var duration by remember(item.uri) { mutableLongStateOf(0L) }
    var playing by remember(item.uri) { mutableStateOf(true) }
    var controls by remember(item.uri) { mutableStateOf(true) }
    var touched by remember(item.uri) { mutableIntStateOf(0) }
    var menu by remember(item.uri) { mutableStateOf(false) }
    var scrubbing by remember(item.uri) { mutableStateOf(false) }
    var hint by remember { mutableIntStateOf(0) }

    // Where the timeline is, kept outside of the state: only read when a finger comes down.
    val barArea = remember(item.uri) { arrayOfNulls<ClosedFloatingPointRange<Float>>(1) }

    fun show() { controls = true; touched++ }
    // Not isPlaying: that is false while loading, and pause would then do nothing.
    fun runs() = player.playWhenReady && player.playbackState != Player.STATE_ENDED
    fun toggle() {
        if (runs()) player.pause() else {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            player.play()
        }
        show()
    }
    fun seek(target: Long, done: Boolean) { now = target; scrubbing = !done; player.seekTo(target) }
    val videos by rememberUpdatedState(list)
    fun change(step: Int): Boolean {
        val at = videos.indexOfFirst { it.id == item.id }
        val next = (if (at < 0) null else videos.getOrNull(at + step)) ?: return false
        player.pause()
        hint = step
        onItem(next)
        return true
    }

    LaunchedEffect(player) {
        while (isActive) {
            if (!scrubbing) now = player.currentPosition.coerceAtLeast(0L)
            duration = player.duration.coerceAtLeast(0L)
            playing = runs()
            delay(250)
        }
    }
    // As in my-player: also while paused. Any tap brings the controls back.
    val hideAfter = remember { Settings.barHide(context) }
    LaunchedEffect(player, controls, touched, menu, scrubbing) {
        if (controls && !menu && !scrubbing && hideAfter > 0) { delay(hideAfter * 1_000L); controls = false }
    }
    LaunchedEffect(hint) { if (hint != 0) { delay(520); hint = 0 } }

    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { LayoutInflater.from(it).inflate(R.layout.view_player, null, false) as PlayerView },
            update = { it.player = player },
            onRelease = { it.player = null },
            modifier = Modifier.fillMaxSize().graphicsLayer {
                currentZoom = zoom
                scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y
            }
        )
        Box(Modifier.fillMaxSize().pointerInput(item.uri) {
            var lastTap = -1L
            var lastSide = 0
            val slop = 18.dp.toPx()
            fun bounded(p: Offset): Offset {
                val x = (zoom - 1f).coerceAtLeast(0f) * size.width / 2f
                val y = (zoom - 1f).coerceAtLeast(0f) * size.height / 2f
                return Offset(p.x.coerceIn(-x, x), p.y.coerceIn(-y, y))
            }
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                var dx = 0f
                var dy = 0f
                var fingers = false
                var from = -1L
                do {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.filter { it.pressed }
                    if (pressed.size >= 2) {
                        fingers = true
                        val (a, b) = pressed
                        val before = (a.previousPosition - b.previousPosition).getDistance()
                        val after = (a.position - b.position).getDistance()
                        if (before > 1f && after > 1f) zoom = (zoom * after / before).coerceIn(1f, 5f)
                        pan = if (zoom <= 1.01f) Offset.Zero
                            else bounded(pan + (a.position + b.position - a.previousPosition - b.previousPosition) / 2f)
                        event.changes.forEach { it.consume() }
                    } else if (pressed.size == 1 && !fingers) {
                        val delta = pressed[0].position - pressed[0].previousPosition
                        dx += delta.x
                        dy += delta.y
                        // The same whether zoomed or not; two fingers move the zoomed picture.
                        if (from >= 0 || (abs(dx) > slop && abs(dx) > abs(dy) * 1.15f)) {
                            if (from < 0) { from = player.currentPosition; show() }
                            seek(PlayerMath.seek(from, dx, duration), false)
                            pressed[0].consume()
                        }
                    }
                } while (event.changes.any { it.pressed })
                val moved = abs(dx) > 10.dp.toPx() || abs(dy) > 10.dp.toPx()
                if (from >= 0) seek(now, true)
                else if (!fingers && abs(dy) > 85.dp.toPx() && abs(dy) > abs(dx) * 1.2f) change(if (dy < 0) 1 else -1)
                else if (!fingers && !moved) {
                    val side = PlayerMath.side(down.position.x, size.width.toFloat())
                    val again = lastTap >= 0 && down.uptimeMillis - lastTap <= 330L && side == lastSide
                    lastTap = if (again) -1L else down.uptimeMillis
                    lastSide = side
                    when {
                        again && zoom > 1.01f -> { zoom = 1f; pan = Offset.Zero }
                        again && side != 0 -> {
                            seek((player.currentPosition + side * 10_000L).coerceIn(0L, duration.coerceAtLeast(0L)), true)
                            show()
                        }
                        !controls -> show()
                        side == 0 && PlayerMath.pauses(down.position.y, size.height.toFloat(), barArea[0], 48.dp.toPx()) -> toggle()
                        else -> show()
                    }
                }
            }
        })
        if (hint != 0) Icon(if (hint > 0) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null,
            Modifier.background(Color.Black.copy(alpha = .4f), CircleShape).padding(8.dp).size(32.dp), tint = Color.White)
        else if (controls && !playing && problem.isEmpty()) Icon(Icons.Default.PlayArrow, null,
            Modifier.background(Color.Black.copy(alpha = .45f), CircleShape).padding(12.dp).size(44.dp), tint = Color.White)

        fun convert() {
            DownloadService.convert(context, item.id)
            message("開始轉成相容的 MP4，可在下載管理看進度")
            onClose()
        }
        if (problem.isNotEmpty()) Column(
            Modifier.padding(24.dp).background(Panel, MaterialTheme.shapes.large).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(problem, color = Warm)
            Button(::convert, Modifier.padding(top = 12.dp)) { Text("轉成相容的 MP4") }
            if (item.sourcePage.isNotBlank()) TextButton({ onOpenPage(item.sourcePage) }) { Text("回到原網頁重新下載") }
            TextButton({ onExternal(item) }) { Text("用其他播放器開啟") }
            Text("原因已記在 Log，可到「設定」複製。", color = Soft, style = MaterialTheme.typography.bodySmall)
        }
        if (controls || problem.isNotEmpty()) Row(
            Modifier.fillMaxWidth().align(Alignment.TopCenter)
                .safeDrawingPadding().padding(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClose) { EdgedIcon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
            Text(item.title, Modifier.weight(1f), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium.copy(shadow = EDGE))
            IconButton({
                muted = !muted
                Settings.setMuted(context, muted)
                player.mute(muted)
                show()
            }) { EdgedIcon(if (muted) AppIcons.Muted else AppIcons.Sound, if (muted) "取消靜音" else "靜音") }
            Box {
                IconButton({ show(); menu = true }) { EdgedIcon(Icons.Default.MoreVert, "更多") }
                DropdownMenu(menu, { menu = false }) {
                    if (item.sourcePage.isNotBlank())
                        DropdownMenuItem({ Text("回到原網頁") }, { menu = false; onOpenPage(item.sourcePage) })
                    DropdownMenuItem({ Text("用其他播放器開啟") }, { menu = false; onExternal(item) })
                    if (item.extension != "m4a")
                        DropdownMenuItem({ Text("轉成相容的 MP4（H.264）") }, { menu = false; convert() })
                }
            }
        }
        if (controls && problem.isEmpty()) Column(
            Modifier.fillMaxWidth().align(Alignment.BottomCenter)
                .safeDrawingPadding().padding(horizontal = 12.dp)
                .padding(bottom = remember { Settings.barOffset(context) }.dp)
                .onGloballyPositioned { barArea[0] = it.boundsInRoot().run { top..bottom } }
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(Sizes.time((if (duration > 0) minOf(now, duration) else now) / 1000.0), color = Color.White, style = MaterialTheme.typography.labelMedium.copy(shadow = EDGE))
                Text(Sizes.time(duration / 1000.0), color = Color.White, style = MaterialTheme.typography.labelMedium.copy(shadow = EDGE))
            }
            PlayerBar(
                if (duration > 0) now.toFloat() / duration else 0f, playing, remember { Settings.barThickness(context) },
                1f - remember { Settings.barClear(context) }, ::toggle,
                onChange = { if (duration > 0) { seek((it * duration).toLong(), false); touched++ } },
                onChangeFinished = { seek(now, true); show() }
            )
        }
    }
}

/** The picture is not darkened behind the controls; a dark edge keeps them readable on bright ones. */
private val EDGE = Shadow(Color.Black, Offset(0f, 1f), 6f)

@Composable
private fun EdgedIcon(icon: ImageVector, name: String, size: Dp = 24.dp, opacity: Float = 1f) = Box {
    Icon(icon, null, Modifier.size(size).scale(1.08f).blur(2.dp, BlurredEdgeTreatment.Unbounded), tint = Color.Black.copy(alpha = .7f * opacity))
    Icon(icon, name, Modifier.size(size), tint = Color.White.copy(alpha = opacity))
}

/** Play / pause button and timeline; the settings show the same one as a preview. */
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerBar(
    value: Float, playing: Boolean, thickness: Float, opacity: Float, onToggle: () -> Unit, onChange: (Float) -> Unit, onChangeFinished: () -> Unit = {}
) = Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    IconButton(onToggle) {
        EdgedIcon(if (playing) AppIcons.Pause else Icons.Default.PlayArrow, if (playing) "暫停" else "播放", 30.dp, opacity)
    }
    Slider(
        value.coerceIn(0f, 1f), onChange, onValueChangeFinished = onChangeFinished,
        // The line may be thin, but it stays tall enough to hit with a finger.
        modifier = Modifier.weight(1f).height(56.dp),
        thumb = { Box(Modifier.size((thickness + 8f).dp).background(Green.copy(alpha = opacity), CircleShape)) },
        track = { state ->
            Box(Modifier.fillMaxWidth().height(thickness.dp)
                .drawBehind {
                    val edge = 1.dp.toPx()
                    drawRoundRect(Color.Black.copy(alpha = .35f * opacity), Offset(-edge, -edge),
                        Size(size.width + 2 * edge, size.height + 2 * edge), CornerRadius(size.height / 2 + edge))
                }
                .background(Color.White.copy(alpha = .45f * opacity), CircleShape)) {
                Box(Modifier.fillMaxWidth(state.value.coerceIn(0f, 1f)).fillMaxHeight().background(Green.copy(alpha = opacity), CircleShape))
            }
        }
    )
}
