package com.jimmy.myvideo

import kotlin.math.roundToInt
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.Brush
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun PageHeader(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        actions()
    }
}

@Composable
fun DownloadsScreen(items: List<DownloadRecord>, lastPlayed: Long, onBack: () -> Unit, onPlay: (DownloadRecord) -> Unit, onOpenPage: (String, Long?) -> Unit) {
    val context = LocalContext.current
    var deleting by remember { mutableStateOf<DownloadRecord?>(null) }
    var showPast by rememberSaveable { mutableStateOf(false) }
    if (showPast) return PastDownloadsScreen(items, lastPlayed, { showPast = false }, onPlay) { onOpenPage(it, null) }
    BackHandler(onBack = onBack)
    // Drop entries whose file was deleted in another app, so the list has no dead items.
    LaunchedEffect(Unit) {
        val gone = withContext(Dispatchers.IO) {
            DownloadStore.items.value.filter { it.state == State.DONE && it.uri.isNotBlank() }
                .filter { VideoSaver.isGone(context, Uri.parse(it.uri)) }
        }
        gone.forEach { DownloadStore.remove(context, it.id) }
    }
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        PageHeader("下載管理", onBack) { TextButton({ showPast = true }) { Text("下載紀錄") } }
        if (items.isEmpty()) Text(
            "還沒有下載。開啟影片網頁後，按影片右上角的綠色按鈕即可下載。",
            color = Soft, modifier = Modifier.padding(20.dp))
        val list = rememberLazyListState()
        // After changing videos in the player, the last one may be far down.
        LaunchedEffect(lastPlayed) {
            val at = items.indexOfFirst { it.id == lastPlayed }
            if (at >= 0 && list.layoutInfo.visibleItemsInfo.none { it.index == at && it.offset >= 0 &&
                    it.offset + it.size <= list.layoutInfo.viewportEndOffset }) list.scrollToItem(at)
        }
        LazyColumn(state = list, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items, key = { it.id }) { item ->
                val done = item.state == State.DONE
                val sourcePage = item.sourcePage
                val openSource = { onOpenPage(sourcePage, item.id.takeIf { item.state == State.FAILED }) }
                Row(
                    Modifier.animateItem().fillMaxWidth().entry(item.id == lastPlayed)
                        .clickable(enabled = done || sourcePage.isNotBlank()) {
                            if (done) onPlay(item) else openSource()
                        }.padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Thumbnail(item)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        if (item.id == lastPlayed) LastPlayedLabel()
                        val status = when (item.state) {
                            State.QUEUED -> "等待中"
                            State.RUNNING -> item.message + " " + item.progress + "%"
                            State.PAUSED -> "已暫停 " + item.progress + "%"
                            State.FAILED -> "失敗"
                            State.DONE -> "完成"
                        }
                        Text(listOfNotNull(status, item.label, item.bytes.takeIf { it > 0 }?.let(Sizes::label))
                            .joinToString(" · "), color = Soft, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall)
                        if (item.state == State.RUNNING) LinearProgressIndicator(
                            { item.progress / 100f }, Modifier.fillMaxWidth().padding(top = 4.dp))
                        if (item.message.isNotBlank() && item.state != State.RUNNING) Text(
                            item.message, color = if (done) Soft else Warm, maxLines = 4,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                        if (item.state == State.FAILED && sourcePage.isNotBlank()) Text(
                            "點一下回到原網頁重新下載", color = Green,
                            style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 2.dp))
                    }
                    when (item.state) {
                        State.DONE -> if (sourcePage.isNotBlank()) IconButton(openSource) {
                            Icon(AppIcons.OpenPage, "回到原網頁", tint = Soft)
                        }
                        State.PAUSED, State.FAILED -> IconButton({ DownloadService.start(context, item.id) }) {
                            Icon(Icons.Default.PlayArrow, "繼續", tint = Green)
                        }
                        else -> IconButton({ DownloadService.pause(context, item.id) }) {
                            Icon(AppIcons.Pause, "暫停", tint = Green)
                        }
                    }
                    IconButton({ deleting = item }) { Icon(Icons.Default.Delete, "刪除", tint = Red) }
                }
            }
        }
    }
    deleting?.let { item ->
        // Its video is finished and stays; only the conversion can be cancelled here.
        if (item.converting) AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("取消轉檔？") },
            text = { Text(item.title + "\n\n原本的影片會保留。") },
            confirmButton = { TextButton({ DownloadService.cancelConvert(context, item.id); deleting = null }) { Text("取消轉檔", color = Red) } },
            dismissButton = { TextButton({ deleting = null }) { Text("繼續轉檔") } }
        ) else AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(if (item.state == State.DONE) "刪除這部影片？" else "取消這個下載？") },
            text = { Text(item.title) },
            confirmButton = {
                TextButton({ DownloadService.delete(context, item, true); deleting = null }) {
                    Text(if (item.state == State.DONE) "刪除影片檔" else "刪除", color = Red)
                }
            },
            dismissButton = {
                if (item.state == State.DONE) TextButton({
                    DownloadService.delete(context, item, false); deleting = null
                }) { Text("只從清單移除") }
                TextButton({ deleting = null }) { Text("取消") }
            }
        )
    }
}

/** Background of an entry; the one played last stands out. */
private fun Modifier.entry(played: Boolean): Modifier {
    val shape = RoundedCornerShape(12.dp)
    val base = clip(shape).background(Panel)
    return if (played) base.background(Green.copy(alpha = .16f)).border(2.dp, Green, shape) else base
}

@Composable
private fun LastPlayedLabel() = Row(verticalAlignment = Alignment.CenterVertically) {
    Icon(Icons.Default.PlayArrow, null, Modifier.size(16.dp), tint = Green)
    Text("剛才播放", color = Green, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
}

/** Everything ever downloaded, also what is no longer on the phone. */
@Composable
private fun PastDownloadsScreen(
    items: List<DownloadRecord>, lastPlayed: Long, onBack: () -> Unit, onPlay: (DownloadRecord) -> Unit, onOpenPage: (String) -> Unit
) {
    val context = LocalContext.current
    val history by DownloadHistory.items.collectAsState()
    var search by rememberSaveable { mutableStateOf("") }
    var clearing by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)
    val shown = remember(history, search) {
        history.filter { search.isBlank() || it.title.contains(search.trim(), true) || it.pageUrl.contains(search.trim(), true) }
    }
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        PageHeader("下載紀錄（${history.size}）", onBack) {
            if (history.isNotEmpty()) TextButton({ clearing = true }) { Text("全部清除") }
        }
        if (history.isEmpty()) Text("還沒有下載過影片。", color = Soft, modifier = Modifier.padding(20.dp))
        else OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            placeholder = { Text("搜尋標題或網站") }, singleLine = true)
        if (history.isNotEmpty() && shown.isEmpty()) Text("沒有符合的紀錄。", color = Soft, modifier = Modifier.padding(20.dp))
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(shown, key = { it.id }) { past ->
                val video = items.firstOrNull { it.id == past.id && it.state == State.DONE }
                Row(
                    Modifier.animateItem().fillMaxWidth().entry(past.id == lastPlayed)
                        .clickable(enabled = video != null || past.pageUrl.isNotBlank()) {
                            if (video != null) onPlay(video) else onOpenPage(past.pageUrl)
                        }.padding(start = 14.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(past.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        if (past.id == lastPlayed) LastPlayedLabel()
                        Text(listOf(past.date, past.label, Sizes.label(past.bytes)).joinToString(" · "), color = Soft,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        Text(if (video != null) "在下載清單中，點一下播放" else "已不在清單中，點一下開啟網頁",
                            color = if (video != null) Green else Soft, style = MaterialTheme.typography.labelSmall)
                    }
                    if (video != null && BrowserAddress.isWebUrl(past.pageUrl))
                        IconButton({ onOpenPage(past.pageUrl) }) { Icon(AppIcons.OpenPage, "回到原網頁", tint = Soft) }
                    IconButton({ DownloadHistory.remove(context, past.id) }) { Icon(Icons.Default.Delete, "移除紀錄", tint = Soft) }
                }
            }
        }
    }
    if (clearing) AlertDialog(
        onDismissRequest = { clearing = false },
        title = { Text("清除全部下載紀錄？") },
        text = { Text("影片檔不會被刪除，但之後不會再提示這些影片下載過。") },
        confirmButton = { TextButton({ DownloadHistory.clear(context); clearing = false }) { Text("清除", color = Red) } },
        dismissButton = { TextButton({ clearing = false }) { Text("取消") } }
    )
}

private val thumbnails = LruCache<String, Bitmap>(60)

@Composable
private fun Thumbnail(item: DownloadRecord) {
    val context = LocalContext.current
    val picture by produceState(thumbnails.get(item.uri), item.uri) {
        if (value == null && item.uri.isNotBlank()) value = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            runCatching {
                retriever.setDataSource(context, Uri.parse(item.uri))
                retriever.getScaledFrameAtTime(3_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 240, 240)
            }.getOrNull().also { runCatching { retriever.release() } }?.also { thumbnails.put(item.uri, it) }
        }
    }
    Box(Modifier.size(88.dp, 56.dp).clip(RoundedCornerShape(8.dp)).background(Color.Black),
        contentAlignment = Alignment.Center) {
        picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: Icon(AppIcons.Movie, null, tint = Soft)
    }
}

@Composable
fun PagesScreen(title: String, load: () -> List<SavedPage>, onBack: () -> Unit, onOpen: (String) -> Unit,
                onRemove: (SavedPage) -> Unit, onClear: (() -> Unit)?) {
    var pages by remember { mutableStateOf(load()) }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        PageHeader(title, onBack) {
            if (onClear != null && pages.isNotEmpty()) TextButton({ onClear(); pages = load() }) { Text("全部清除") }
        }
        if (pages.isEmpty()) Text("目前沒有內容。", color = Soft, modifier = Modifier.padding(20.dp))
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(pages, key = { it.url }) { page ->
                PageRow(page.title, page.url, { onOpen(page.url) }, { onRemove(page); pages = load() })
            }
        }
    }
}

/** Pages to come back to; opening one goes to the place where it was left. */
@Composable
fun BookmarksScreen(onBack: () -> Unit, onOpen: (Bookmark) -> Unit) {
    val context = LocalContext.current
    val all = remember(BrowserStore.bookmarkChanges) { BrowserStore.bookmarks(context) }
    var search by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<Bookmark?>(null) }
    BackHandler(onBack = onBack)
    val shown = all.filter { it.matches(search) }
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        PageHeader("我的書籤" + if (all.isEmpty()) "" else "（${all.size}）", onBack)
        if (all.isEmpty()) Text("還沒有書籤。看網頁時按網址旁的書籤圖示，就會記住這一頁和看到的位置。",
            color = Soft, modifier = Modifier.padding(20.dp))
        else OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            placeholder = { Text("搜尋名稱或網址") }, singleLine = true)
        if (all.isNotEmpty() && shown.isEmpty()) Text("沒有符合的書籤。", color = Soft, modifier = Modifier.padding(20.dp))
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(shown, key = { it.url }) { PageRow(it.title, it.url, { onOpen(it) }, null, it.detail) { editing = it } }
        }
    }
    editing?.let { bookmark ->
        var name by remember(bookmark) { mutableStateOf(bookmark.title) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("編輯書籤") },
            text = { OutlinedTextField(name, { name = it }, label = { Text("名稱") }, singleLine = true) },
            confirmButton = {
                TextButton({ BrowserStore.renameBookmark(context, bookmark.url, name.trim()); editing = null }, enabled = name.isNotBlank()) { Text("儲存") }
            },
            dismissButton = {
                TextButton({ BrowserStore.removeBookmark(context, bookmark.url); editing = null }) { Text("移除書籤", color = Red) }
                TextButton({ editing = null }) { Text("取消") }
            }
        )
    }
}

/** The log as it would be copied, the newest line at the bottom. */
@Composable
private fun LogScreen(onBack: () -> Unit, message: (String) -> Unit) {
    val context = LocalContext.current
    var round by remember { mutableIntStateOf(0) }
    var lines by remember { mutableStateOf(emptyList<String>()) }
    val list = rememberLazyListState()
    BackHandler(onBack = onBack)
    LaunchedEffect(round) {
        lines = withContext(Dispatchers.IO) { AppLog.report(context).trimEnd().lines() }
        list.scrollToItem(lines.lastIndex)
    }
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        PageHeader("Log", onBack) {
            TextButton({ round++ }) { Text("更新") }
            TextButton({ AppLog.copy(context); message("已複製 Log") }) { Text("複製") }
        }
        SelectionContainer(Modifier.weight(1f)) {
            LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(12.dp)) {
                itemsIndexed(lines) { _, line ->
                    Text(line, color = Soft, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(browser: Browser, onBack: () -> Unit, message: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var folder by remember { mutableStateOf(Settings.folderLabel(context)) }
    val scroll = rememberScrollState()
    var showLog by rememberSaveable { mutableStateOf(false) }
    if (showLog) return LogScreen({ showLog = false }, message)
    BackHandler(onBack = onBack)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            val problem = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    Settings.testFolder(context, uri)
                }.exceptionOrNull()
            }
            if (problem == null) {
                Settings.setFolder(context, uri)
                folder = Settings.folderLabel(context)
                message("之後的影片會存到：$folder")
            } else message("無法使用這個資料夾：" + (problem.message ?: "沒有權限"))
        }
    }
    Column(Modifier.fillMaxSize().background(Color.Black).verticalScroll(scroll)) {
        PageHeader("設定", onBack)
        @Composable
        fun section(title: String, content: @Composable ColumnScope.() -> Unit) = Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp)
                .clip(RoundedCornerShape(12.dp)).background(Panel).padding(16.dp)
        ) {
            Text(title, fontWeight = FontWeight.Bold)
            content()
        }
        section("擋廣告") {
            @Composable
            fun option(title: String, detail: String, on: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) = Row(
                Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(title)
                    Text(detail, color = Soft)
                }
                Switch(on, change, enabled = enabled)
            }
            option("阻擋廣告", "攔截廣告與追蹤網域，並隱藏廣告空白區塊。", browser.adBlock) { browser.setAdBlocking(it) }
            option("阻擋彈出視窗", "不再自動跳到其他網站的新分頁；需要時可按提示的「開啟」。", browser.adBlock && browser.popupBlock, browser.adBlock) {
                browser.setPopupBlocking(it)
            }
            option("阻擋浮動廣告", "隱藏浮在網頁或影片上的廣告圖片、橫幅與視窗。", browser.adBlock && browser.floatBlock, browser.adBlock) {
                browser.setFloatBlocking(it)
            }
            Text("網站不能正常播放時，可在該網頁的「⋮」選單選「此網站不擋廣告」。", color = Soft, modifier = Modifier.padding(top = 10.dp))
            for (site in browser.adSites.sorted()) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("不擋：$site", Modifier.weight(1f))
                TextButton({ browser.allowAds(site, false) }) { Text("移除") }
            }
        }
        section("播放器進度條") {
            var thickness by remember { mutableFloatStateOf(Settings.barThickness(context)) }
            var offset by remember { mutableFloatStateOf(Settings.barOffset(context)) }
            var preview by remember { mutableFloatStateOf(.4f) }
            var playing by remember { mutableStateOf(true) }
            var clear by remember { mutableFloatStateOf(Settings.barClear(context)) }
            var hide by remember { mutableIntStateOf(Settings.barHide(context)) }
            fun save() {
                Settings.setBar(context, thickness, offset)
                Settings.setBarClear(context, clear)
                Settings.setBarHide(context, hide)
            }
            // As high as the bar can go, so that the preview shows the real distances.
            Box(
                Modifier.padding(top = 10.dp).fillMaxWidth().height((Settings.BAR_OFFSET.endInclusive + 60).dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Brush.verticalGradient(listOf(Color(0xFF2A3A5E), Color(0xFF05080F))))
            ) {
                Text("預覽（實際大小與離底部距離）", Modifier.padding(10.dp), color = Soft, style = MaterialTheme.typography.labelMedium)
                Box(Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp).padding(bottom = offset.dp)) {
                    PlayerBar(preview, playing, thickness, 1f - clear, { playing = !playing }, { preview = it })
                }
            }
            Text("自動隱藏", Modifier.padding(top = 12.dp))
            Text("隱藏後點一下畫面就會再出現。", color = Soft)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (seconds in Settings.BAR_HIDE) FilterChip(
                    hide == seconds, { hide = seconds; save() }, { Text(if (seconds == 0) "永不" else "$seconds 秒") })
            }
            @Composable
            fun adjust(title: String, value: Float, range: ClosedFloatingPointRange<Float>, change: (Float) -> Unit) {
                Row(Modifier.padding(top = 10.dp)) {
                    Text(title, Modifier.weight(1f))
                    Text("${value.roundToInt()} dp", color = Soft)
                }
                Slider(value, { change(it.roundToInt().toFloat()) }, onValueChangeFinished = ::save, valueRange = range,
                    modifier = Modifier.semantics { contentDescription = title })
            }
            adjust("粗細", thickness, Settings.BAR_THICKNESS) { thickness = it }
            adjust("位置（離底部距離）", offset, Settings.BAR_OFFSET) { offset = it }
            Row(Modifier.padding(top = 10.dp)) {
                Text("透明度", Modifier.weight(1f))
                Text("${(clear * 100).roundToInt()}%", color = Soft)
            }
            Slider(clear, { clear = it }, onValueChangeFinished = ::save, valueRange = Settings.BAR_CLEAR,
                modifier = Modifier.semantics { contentDescription = "透明度" })
            TextButton({ thickness = 4f; offset = 0f; clear = 0f; hide = 5; save() }) { Text("恢復預設") }
        }
        section("Log") {
            var size by remember { mutableLongStateOf(AppLog.size(context)) }
            Text("下載或播放有問題時，複製 Log 貼給開發者就能查原因。內容含網站名稱；影片名稱已遮蔽，也不含密碼或 Cookie。", color = Soft)
            Text(if (size > 0) "目前 " + Sizes.label(size) else "目前沒有記錄", color = Soft, modifier = Modifier.padding(top = 6.dp))
            Row {
                TextButton({ showLog = true }, enabled = size > 0) { Text("查看 Log") }
                TextButton({ AppLog.copy(context); message("已複製 Log") }, enabled = size > 0) { Text("複製 Log") }
                TextButton({ AppLog.clear(context); size = 0; message("已清除舊的 Log") }, enabled = size > 0) {
                    Text("清除", color = if (size > 0) Red else Soft)
                }
            }
        }
        section("下載位置") {
            Text(folder, color = Soft)
            Row {
                TextButton({ picker.launch(null) }) { Text("選擇資料夾") }
                TextButton({ Settings.setFolder(context, null); folder = Settings.folderLabel(context) }) { Text("恢復預設") }
            }
        }
        section("瀏覽資料") {
            Text("清除 Cookie（會登出網站）、快取與瀏覽紀錄。書籤和下載的影片不受影響。", color = Soft)
            TextButton({ browser.clearData(); message("已清除瀏覽資料") }) { Text("清除", color = Red) }
        }
        section("YouTube（yt-dlp）") {
            val scope = rememberCoroutineScope()
            var busy by remember { mutableStateOf(false) }
            var status by remember { mutableStateOf(YouTube.version(context)?.let { "目前版本 $it" } ?: "首次下載 YouTube 影片時會自動初始化") }
            Text("透過內建 yt-dlp 解析 YouTube MP4 影片與 M4A 純音訊。YouTube 改版導致無法解析時，可點下方更新。", color = Soft)
            Text(status, color = Soft, modifier = Modifier.padding(top = 6.dp))
            TextButton({
                busy = true
                status = "正在檢查更新…"
                scope.launch {
                    val text = runCatching { YouTube.update(context) }
                        .getOrElse { "yt-dlp 更新失敗：" + (it.message ?: "請檢查網路") }
                    status = text
                    busy = false
                    message(text)
                }
            }, enabled = !busy) { Text(if (busy) "更新中…" else "更新 yt-dlp") }
        }
        section("支援範圍") {
            Text("可下載網頁上的 MP4／WebM 檔案、未加密的 HLS（M3U8）和 DASH（MPD）影片，以及 YouTube（MP4 影片／M4A 純音訊）。" +
                "不支援 DRM 或加密影片、需要登入或付費的內容，以及直播。請只下載您有權保存的內容。", color = Soft)
            val version = remember {
                runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
            }
            Text("版本 $version", color = Soft, modifier = Modifier.padding(top = 8.dp))
        }
    }
}
