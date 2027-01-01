package com.jimmy.myvideo

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object { const val OPEN_DOWNLOADS = "open_downloads" }

    internal lateinit var browser: Browser
        private set
    internal var page by mutableStateOf(Page.BROWSER)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            androidx.activity.SystemBarStyle.dark(Color.Transparent.toArgb()),
            androidx.activity.SystemBarStyle.dark(Color.Transparent.toArgb()))
        AppLog.init(this)
        DownloadStore.init(this)
        browser = Browser(this)
        if (savedInstanceState == null) handle(intent)
        setContent { MyVideoTheme { App(browser, page) { page = it } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        if (intent?.getBooleanExtra(OPEN_DOWNLOADS, false) == true) page = Page.DOWNLOADS
        if (intent?.action == Intent.ACTION_SEND) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val address = BrowserAddress.firstLink(text) ?: BrowserAddress.navigateInput(text) ?: return
            page = Page.BROWSER
            browser.open(address)
        }
    }

    override fun onPause() {
        browser.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (page == Page.BROWSER) browser.resume()
    }

    override fun onDestroy() {
        browser.destroy()
        super.onDestroy()
    }
}

/** What the quality picker shows. */
private data class Picker(val request: DetectRequest, val result: Resolver.Result? = null, val problem: String = "")

internal fun isYouTube(url: String): Boolean {
    val host = BrowserAddress.host(url).lowercase()
    return host == "youtu.be" || listOf("youtube.com", "youtube-nocookie.com").any { host == it || host.endsWith(".$it") }
}

@Composable
private fun App(browser: Browser, page: Page, open: (Page) -> Unit) {
    val context = LocalContext.current
    val activity = context as ComponentActivity
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val downloads by DownloadStore.items.collectAsState()
    var picker by remember { mutableStateOf<Picker?>(null) }
    var search by remember { mutableStateOf<Job?>(null) }
    var playing by remember { mutableStateOf<DownloadRecord?>(null) }
    var replacingFailed by remember { mutableStateOf<Long?>(null) }
    var lastPlayed by remember { mutableLongStateOf(Settings.lastPlayed(context)) }
    LaunchedEffect(playing?.id) { playing?.let { lastPlayed = it.id; Settings.setLastPlayed(context, it.id) } }
    val fullscreen = browser.fullscreen
    var link by remember { mutableStateOf<PageLink?>(null) }
    var pageHeld by remember { mutableStateOf(false) }

    fun message(text: String) { scope.launch { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(text) } }

    fun detect(request: DetectRequest) {
        search?.cancel()
        if (isYouTube(request.pageUrl) || isYouTube(request.frameUrl)) {
            picker = Picker(request)
            search = scope.launch {
                val result = YouTube.resolve(context, request)
                val title = result.choices.firstOrNull()?.title?.ifBlank { null } ?: request.title
                picker = Picker(request.copy(title = title), result, if (result.choices.isNotEmpty()) "" else
                    "找不到可以下載的 YouTube 影片。\n" + result.failures.take(4).joinToString("\n"))
            }
            return
        }
        if (request.sources.isEmpty()) {
            picker = Picker(request, problem = "沒有找到影片來源。請先播放影片幾秒，再按一次下載。\n\n" +
                    "如果影片正在播放仍出現這個訊息，代表網站用了無法直接下載的串流方式。")
            return
        }
        picker = Picker(request)
        search = scope.launch {
            val result = Resolver.resolve(request)
            // What the page named beforehand was no use: get the real address from the player.
            if (result.choices.isEmpty() && !request.started) return@launch browser.detectByPlaying()
            picker = Picker(request, result, if (result.choices.isNotEmpty()) "" else
                "找不到可以下載的影片。\n" + result.failures.take(4).joinToString("\n"))
        }
    }
    SideEffect {
        browser.onSearch = { search?.cancel(); picker = Picker(it) }
        browser.onDetect = ::detect
        browser.onMessage = ::message
        browser.onLink = { link = it }
        browser.onPopup = { address ->
            scope.launch {
                snackbar.currentSnackbarData?.dismiss()
                if (snackbar.showSnackbar("已阻擋彈出視窗：" + BrowserAddress.host(address), "開啟", duration = SnackbarDuration.Short)
                    == SnackbarResult.ActionPerformed) browser.open(address)
            }
        }
    }

    fun closePicker() { search?.cancel(); browser.cancelDetect(); picker = null }

    // Stop web videos while another page of the app is in front.
    LaunchedEffect(page) {
        if (page != Page.BROWSER) { browser.pause(); pageHeld = true }
        else if (pageHeld) { browser.resume(); pageHeld = false }
        if (page != Page.DOWNLOADS) playing = null
    }
    LaunchedEffect(fullscreen != null) {
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (fullscreen != null) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
            val video = fullscreen.tab.videos.videos.maxByOrNull { it.width * it.height }
            activity.requestedOrientation = if (video == null || video.width >= video.height)
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else {
            bars.show(WindowInsetsCompat.Type.systemBars())
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    Surface(Modifier.fillMaxSize(), color = Color.Black) {
        Box(Modifier.fillMaxSize()) {
            val go = { address: String -> browser.open(address); open(Page.BROWSER) }
            val reopen = { address: String, failedId: Long? ->
                replacingFailed = failedId
                playing = null
                go(address)
            }
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                BackHandler(enabled = page == Page.BROWSER && (browser.active?.isHome == false)) { browser.back() }
                // The browser stays in place under the other pages, so nothing is reloaded.
                BrowserScreen(browser, downloads.count { it.state == State.RUNNING || it.state == State.QUEUED }, open)
                val back = { open(Page.BROWSER) }
                when (page) {
                    Page.BROWSER -> {}
                    Page.DOWNLOADS -> DownloadsScreen(downloads, lastPlayed, back, { playing = it }, reopen)
                    Page.BOOKMARKS -> BookmarksScreen(back) { browser.open(it); open(Page.BROWSER) }
                    Page.HISTORY -> PagesScreen("瀏覽紀錄", { BrowserStore.history(context) }, back, go,
                        { BrowserStore.removeHistory(context, it.url) }, { BrowserStore.clearHistory(context) })
                    Page.SETTINGS -> SettingsScreen(browser, back, ::message)
                }
            }
            playing?.let { item ->
                PlayerScreen(item, downloads.filter { it.state == State.DONE }, { playing = it }, { playing = null }, ::message,
                    { reopen(it, null) }) {
                    playing = null
                    if (!playOutside(context, it)) message("找不到可以播放的 App")
                }
            }
            if (fullscreen != null) Box(Modifier.fillMaxSize().background(Color.Black)) {
                BackHandler { browser.leaveFullscreen() }
                key(fullscreen) {
                    AndroidView(
                        factory = {
                            FrameLayout(it).apply {
                                (fullscreen.view.parent as? ViewGroup)?.removeView(fullscreen.view)
                                addView(fullscreen.view, FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                                keepScreenOn = true
                            }
                        }, modifier = Modifier.fillMaxSize(), onRelease = { it.removeAllViews() }
                    )
                }
                DownloadButton(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(16.dp)) {
                    val video = fullscreen.tab.videos.videos.maxByOrNull { (if (it.playing) 1e9f else 0f) + it.width * it.height }
                    browser.detect(fullscreen.tab, video)
                }
            }
            picker?.let { current ->
                QualityPicker(current, downloads, ::closePicker, { detect(current.request) }) { choice ->
                    closePicker()
                    if (Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED)
                        activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                    val replaced = DownloadStore.failedToReplace(downloads, choice, current.request.pageUrl, replacingFailed)
                    replaced.forEach { DownloadService.delete(context, it, false) }
                    if (replaced.any { it.id == replacingFailed }) replacingFailed = null
                    val item = DownloadStore.add(context, choice, current.request.pageUrl, current.result?.choices.orEmpty())
                    DownloadService.start(context, item.id)
                    scope.launch {
                        snackbar.currentSnackbarData?.dismiss()
                        if (snackbar.showSnackbar("已開始下載 " + choice.label, "查看", duration = SnackbarDuration.Short)
                            == SnackbarResult.ActionPerformed) {
                            browser.leaveFullscreen()
                            open(Page.DOWNLOADS)
                        }
                    }
                }
            }
            link?.let { pressed ->
                @Composable
                fun choice(text: String, act: () -> Unit) = TextButton({ link = null; act() }, Modifier.fillMaxWidth()) {
                    Text(text, Modifier.fillMaxWidth())
                }
                AlertDialog(
                    onDismissRequest = { link = null },
                    title = if (pressed.text.isBlank()) null else ({
                        Text(pressed.text, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    }),
                    text = {
                        Column {
                            Text(pressed.url, color = Soft, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(8.dp))
                            choice("另開新頁") { browser.openLink(pressed, true) }
                            choice("在背景開新頁") { message("已在背景開新頁"); browser.openLink(pressed, false) }
                            choice("複製連結") {
                                context.getSystemService(android.content.ClipboardManager::class.java)
                                    .setPrimaryClip(android.content.ClipData.newPlainText("連結", pressed.url))
                                message("已複製連結")
                            }
                        }
                    },
                    confirmButton = { TextButton({ link = null }) { Text("取消") } }
                )
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).safeDrawingPadding())
        }
    }
}

private fun playOutside(context: Context, item: DownloadRecord): Boolean = runCatching {
    val uri = Uri.parse(item.uri)
    context.startActivity(Intent.createChooser(
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, context.contentResolver.getType(uri) ?: MediaUrl.mimeOf(item.extension))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "選擇播放器"))
}.isSuccess

/**
 * Drawn in the same window as the page (like myX): a separate sheet window takes the focus
 * away and makes some sites pause or change the video.
 */
@Composable
private fun QualityPicker(
    picker: Picker, downloads: List<DownloadRecord>, onClose: () -> Unit, onRetry: () -> Unit,
    onPick: (StreamChoice) -> Unit
) {
    BackHandler(onBack = onClose)
    val choices = picker.result?.choices.orEmpty()
    val history by DownloadHistory.items.collectAsState()
    val past = remember(history, picker) {
        history.filter { old -> old.isFrom(picker.request.pageUrl, picker.request.title) || choices.any { it.playing && old.isSame(it) } }
    }
    val hasFailedHlsOnPage = remember(downloads, picker) {
        downloads.any {
            it.state == State.FAILED && it.kind == MediaUrl.HLS &&
                DownloadStore.samePage(it.sourcePage, picker.request.pageUrl)
        }
    }
    val known = choices.any { it.playing }
    var showOthers by remember(picker, hasFailedHlsOnPage) { mutableStateOf(hasFailedHlsOnPage) }
    Box(Modifier.fillMaxSize().background(Color(0xA6000000))
        .clickable(remember { MutableInteractionSource() }, null, onClick = onClose))
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Column(
            Modifier.widthIn(max = 640.dp).fillMaxWidth().fillMaxHeight(0.75f).wrapContentHeight(Alignment.Bottom)
                .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)).background(Panel)
                .clickable(remember { MutableInteractionSource() }, null) {}
                .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("選擇下載畫質", Modifier.weight(1f), fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleMedium)
                TextButton(onClose) { Text("關閉") }
            }
            Text(picker.request.title, color = Soft, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (past.isNotEmpty()) Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Warm.copy(alpha = .14f)).padding(12.dp)
            ) {
                Text("這部影片下載過" + if (past.size > 1) " ${past.size} 次" else "", color = Warm, fontWeight = FontWeight.Bold)
                past.take(3).forEach {
                    Text(listOf(it.date, it.label, Sizes.label(it.bytes)).joinToString(" · "), color = Soft,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            if (picker.result == null && picker.problem.isEmpty()) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在讀取影片來源…", color = Soft)
            } else if (choices.isEmpty()) {
                Text(picker.problem)
                if (picker.request.sources.isNotEmpty() || isYouTube(picker.request.pageUrl) || isYouTube(picker.request.frameUrl))
                    OutlinedButton(onRetry) { Text("再試一次") }
            }
            val (main, others) = choices.partition { it.playing || !known }
            if (hasFailedHlsOnPage && choices.any { it.kind == MediaUrl.FILE } && choices.any { it.kind == MediaUrl.HLS })
                Text("這頁的 HLS 曾下載失敗，若有 MP4 可優先改選 MP4。", color = Warm,
                    style = MaterialTheme.typography.bodySmall)
            if (!known && main.isNotEmpty()) Text(
                "這個頁面有多個影片來源，無法確定是哪一個，請依長度和大小選擇。", color = Warm,
                style = MaterialTheme.typography.bodySmall)
            main.forEach { ChoiceCard(it, downloads, history, onPick) }
            if (others.isNotEmpty()) {
                TextButton({ showOthers = !showOthers }) {
                    Text((if (showOthers) "隱藏" else "顯示") + "頁面上的其他影片（" + others.size + "）")
                }
                if (showOthers) others.forEach { ChoiceCard(it, downloads, history, onPick) }
            }
        }
    }
}

@Composable
private fun ChoiceCard(
    choice: StreamChoice, downloads: List<DownloadRecord>, history: List<PastDownload>, onPick: (StreamChoice) -> Unit
) {
    val active = downloads.any { it.state != State.DONE && it.state != State.FAILED && PastDownload.of(it).isSame(choice) }
    val failed = !active && downloads.any { it.state == State.FAILED && PastDownload.of(it).isSame(choice) }
    val past = history.firstOrNull { it.isSame(choice) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(PanelHigh)
            .clickable { onPick(choice) }.padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(choice.label, color = Green, fontWeight = FontWeight.Bold)
            Text(choice.detail, color = Soft, style = MaterialTheme.typography.bodySmall)
            when {
                active -> Text("已在下載清單中", color = Green, style = MaterialTheme.typography.labelMedium)
                failed -> Text("上次下載失敗，點一下重新下載", color = Warm, style = MaterialTheme.typography.labelMedium)
                past != null -> Text("✓ 已下載過 " + past.date, color = Green, style = MaterialTheme.typography.labelMedium)
            }
        }
        Icon(AppIcons.Download, "下載", tint = Green)
    }
}
