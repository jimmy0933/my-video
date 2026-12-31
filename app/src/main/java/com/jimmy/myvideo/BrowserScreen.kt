package com.jimmy.myvideo

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt

enum class Page { BROWSER, DOWNLOADS, BOOKMARKS, HISTORY, SETTINGS }

@Composable
fun BrowserScreen(browser: Browser, running: Int, openPage: (Page) -> Unit) {
    val tab = browser.active ?: return
    var showTabs by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Toolbar(browser, tab, running, { showTabs = true }, openPage)
        if (tab.progress in 1..99 && !tab.isHome) LinearProgressIndicator(
            progress = { tab.progress / 100f }, modifier = Modifier.fillMaxWidth().height(2.dp))
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val web = tab.webView
            if (tab.isHome) HomePage(browser, tab)
            else if (web == null) Column(
                Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("網頁已關閉", color = Soft)
                TextButton(onClick = { tab.wake() }) { Text("重新載入") }
            } else {
                // The same frame is reused; only the page inside it changes with the tab.
                AndroidView(
                    factory = { FrameLayout(it) }, modifier = Modifier.fillMaxSize(),
                    update = { frame ->
                        if (web.parent !== frame) {
                            frame.removeAllViews()
                            (web.parent as? ViewGroup)?.removeView(web)
                            frame.addView(web)
                        }
                    },
                    onRelease = { it.removeAllViews() }
                )
                VideoButtons(tab, constraints.maxWidth, constraints.maxHeight) { browser.detect(tab, it) }
            }
        }
    }
    if (showTabs) TabsSheet(browser) { showTabs = false }
}

/** A download button on every video, played or not, and a general one when a video cannot be located. */
@Composable
private fun BoxScope.VideoButtons(tab: BrowserTab, width: Int, height: Int, onDownload: (PageVideo?) -> Unit) {
    val density = LocalDensity.current
    val size = with(density) { 48.dp.roundToPx() }
    val margin = with(density) { 8.dp.roundToPx() }
    val page = tab.videos
    if (page.viewportWidth > 0f) for (video in page.videos) {
        val scale = width / page.viewportWidth
        val left = video.left * scale
        val top = video.top * scale
        val right = left + video.width * scale
        val bottom = top + video.height * scale
        // Stay on the visible part of the video while it is scrolled partly away.
        if (minOf(bottom, height.toFloat()) - maxOf(top, 0f) < size / 2) continue
        val x = (minOf(right, width.toFloat()) - size - margin).roundToInt().coerceIn(0, (width - size).coerceAtLeast(0))
        val y = (maxOf(top, 0f) + margin).roundToInt().coerceIn(0, (height - size).coerceAtLeast(0))
        key(video.id) {
            DownloadButton(Modifier.offset { IntOffset(x, y) }) { onDownload(video) }
        }
    }
    if (page.videos.isEmpty() && (tab.sourceCount > 0 || page.player)) Row(
        Modifier.align(Alignment.BottomEnd).padding(16.dp).shadow(8.dp, CircleShape).clip(CircleShape)
            .background(Color(0xF216181C)).border(1.dp, PanelHigh, CircleShape)
            .clickable { onDownload(null) }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(AppIcons.Download, null, tint = Green)
        Spacer(Modifier.width(8.dp))
        Text("下載影片", color = Bright, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun DownloadButton(modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.size(48.dp).alpha(0.92f).shadow(6.dp, CircleShape).clip(CircleShape)
            .background(Green).border(2.dp, Color.White, CircleShape).clickable(onClickLabel = "下載這部影片", onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Icon(AppIcons.Download, "下載這部影片", tint = Color.White, modifier = Modifier.size(26.dp)) }
}

@Composable
private fun Toolbar(
    browser: Browser, tab: BrowserTab, running: Int, onTabs: () -> Unit, openPage: (Page) -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().background(Color.Black).padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = { browser.back() }, enabled = !tab.isHome, modifier = Modifier.size(40.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "上一頁")
        }
        AddressField(tab.id.toString() + tab.url, if (tab.isHome) "" else tab.url, Modifier.weight(1f), { BookmarkButton(browser, tab) }) {
            tab.load(it)
        }
        IconButton(onClick = { openPage(Page.DOWNLOADS) }, modifier = Modifier.size(42.dp)) {
            BadgedBox(badge = { if (running > 0) Badge(containerColor = Green) { Text(running.toString()) } }) {
                Icon(AppIcons.Library, "下載管理")
            }
        }
        IconButton(onClick = onTabs, modifier = Modifier.size(40.dp)) {
            Box(Modifier.size(22.dp).border(2.dp, Bright, RoundedCornerShape(5.dp)), contentAlignment = Alignment.Center) {
                Text(browser.tabs.size.toString(), fontSize = 11.sp, lineHeight = 11.sp, fontWeight = FontWeight.Bold)
            }
        }
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.size(38.dp)) { Icon(Icons.Default.MoreVert, "更多") }
            DropdownMenu(menu, { menu = false }) {
                @Composable
                fun entry(text: String, enabled: Boolean = true, action: () -> Unit) =
                    DropdownMenuItem({ Text(text) }, { menu = false; action() }, enabled = enabled)
                entry("下載此頁影片", tab.webView != null) { browser.detect(tab, null) }
                entry("重新整理", !tab.isHome) { tab.webView?.reload() ?: tab.wake() }
                entry("下一頁", tab.canForward) { tab.webView?.goForward() }
                if (browser.adBlock && !tab.isHome) {
                    val site = AdFilter.site(android.net.Uri.parse(tab.url).host.orEmpty())
                    val allowed = browser.allowsAds(tab.url)
                    entry(if (allowed) "恢復擋此網站廣告" else "此網站不擋廣告", site.isNotEmpty()) {
                        browser.allowAds(site, !allowed)
                        browser.message(if (allowed) "已恢復阻擋 $site 的廣告" else "$site 不再阻擋廣告")
                    }
                }
                HorizontalDivider()
                entry("首頁") { tab.load(BrowserAddress.HOME); browser.saveTabs() }
                entry("新分頁") { browser.open() }
                entry("我的書籤") { openPage(Page.BOOKMARKS) }
                entry("瀏覽紀錄") { openPage(Page.HISTORY) }
                entry("設定") { openPage(Page.SETTINGS) }
            }
        }
    }
}

/** One tap saves the page and the place on it; for a saved page the choice is a new place or none. */
@Composable
private fun BookmarkButton(browser: Browser, tab: BrowserTab) {
    val context = LocalContext.current
    var menu by remember(tab.url) { mutableStateOf(false) }
    val saved = remember(tab.url, BrowserStore.bookmarkChanges) { BrowserStore.bookmarks(context).any { it.url == tab.url } }
    Box {
        Icon(if (saved) AppIcons.Bookmark else AppIcons.BookmarkEmpty, if (saved) "已加入書籤" else "加入書籤",
            tint = if (saved) Green else Soft,
            modifier = Modifier.size(40.dp).clip(CircleShape)
                .clickable { if (saved) menu = true else browser.bookmark(tab) }.padding(9.dp))
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text("記住目前位置") }, { menu = false; browser.bookmark(tab) })
            DropdownMenuItem({ Text("移除書籤") }, {
                menu = false
                BrowserStore.removeBookmark(context, tab.url)
                browser.message("已移除書籤")
            })
        }
    }
}

/** Address and Google search in one field. */
@Composable
private fun AddressField(resetKey: String, address: String, modifier: Modifier, button: @Composable () -> Unit, onGo: (String) -> Unit) {
    val focus = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    var text by remember(resetKey) { mutableStateOf(TextFieldValue(address)) }
    Row(
        modifier.height(40.dp).clip(RoundedCornerShape(20.dp)).background(Panel).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BasicTextField(
            value = if (focused || address.isEmpty()) text else TextFieldValue(BrowserAddress.host(address)),
            onValueChange = { if (focused) text = it },
            singleLine = true,
            textStyle = TextStyle(color = Bright, fontSize = 15.sp),
            cursorBrush = SolidColor(Green),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = {
                BrowserAddress.navigateInput(text.text)?.let(onGo)
                focus.clearFocus()
            }),
            modifier = Modifier.weight(1f).onFocusChanged {
                if (it.isFocused && !focused) text = TextFieldValue(address, TextRange(0, address.length))
                focused = it.isFocused
            },
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (text.text.isEmpty() && (focused || address.isEmpty()))
                        Text("搜尋 Google 或輸入網址", color = Soft, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    field()
                }
            }
        )
        if (focused && text.text.isNotEmpty()) Icon(
            Icons.Default.Close, "清除", tint = Soft,
            modifier = Modifier.padding(end = 12.dp).size(24.dp).clickable { text = TextFieldValue("") }.padding(3.dp))
        else if (!focused && address.isNotEmpty()) button()
    }
}

private val shortcuts = listOf(
    "Google" to "https://www.google.com/",
    "Google 影片" to "https://www.google.com/videohp",
    "Vimeo" to "https://vimeo.com/watch",
    "Dailymotion" to "https://www.dailymotion.com/",
    "bilibili" to "https://m.bilibili.com/",
    "X" to "https://x.com/"
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HomePage(browser: Browser, tab: BrowserTab) {
    val context = LocalContext.current
    var text by remember(tab.id) { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val bookmarks = remember(tab.id, tab.url, BrowserStore.bookmarkChanges) { BrowserStore.bookmarks(context).take(12) }
    fun go(videosOnly: Boolean) {
        if (text.isBlank()) return
        focus.clearFocus()
        val address = if (videosOnly) BrowserAddress.googleSearch(text, true) else BrowserAddress.navigateInput(text)
        if (address != null) tab.load(address)
    }
    LazyColumn(
        Modifier.fillMaxSize().background(Color.Black), contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Text("myVideo", fontSize = 32.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 28.dp))
            Text("搜尋影片，播放後按影片右上角的綠色按鈕下載。", color = Soft)
        }
        item {
            OutlinedTextField(
                text, { text = it }, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(28.dp),
                placeholder = { Text("搜尋 Google 或輸入網址") },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { go(false) })
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button({ go(false) }) { Text("Google 搜尋") }
                FilledTonalButton({ go(true) }) { Text("只找影片") }
            }
        }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                shortcuts.forEach { (name, address) -> AssistChip({ tab.load(address) }, { Text(name) }) }
            }
        }
        if (bookmarks.isNotEmpty()) item { Text("我的書籤", fontWeight = FontWeight.Bold) }
        items(bookmarks) { PageRow(it.title, it.url, { browser.open(it, tab) }, null, it.detail) }
    }
}

@Composable
fun PageRow(
    title: String, url: String, onClick: () -> Unit, onRemove: (() -> Unit)?, detail: String = BrowserAddress.host(url),
    onEdit: (() -> Unit)? = null
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Panel).clickable(onClick = onClick)
            .padding(start = 14.dp, end = 4.dp).heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(title.ifBlank { url }, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, color = Soft, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall)
        }
        if (onEdit != null) IconButton(onEdit) { Icon(Icons.Default.Edit, "編輯書籤", tint = Soft) }
        if (onRemove != null) IconButton(onRemove) { Icon(Icons.Default.Close, "移除", tint = Soft) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabsSheet(browser: Browser, onClose: () -> Unit) {
    ModalBottomSheet(onClose, containerColor = Panel) {
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("分頁（" + browser.tabs.size + "）", Modifier.weight(1f), fontWeight = FontWeight.Bold)
                    TextButton({ browser.open(); onClose() }) {
                        Icon(Icons.Default.Add, null)
                        Text("新分頁")
                    }
                }
            }
            items(browser.tabs.toList(), key = { it.id }) { tab ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(if (tab == browser.active) PanelHigh else Color.Black)
                        .clickable { browser.select(tab); onClose() }.padding(start = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        Text(tab.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(BrowserAddress.displayName(tab.url), color = Soft, maxLines = 1,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    IconButton({ browser.close(tab) }) { Icon(Icons.Default.Close, "關閉分頁", tint = Soft) }
                }
            }
        }
    }
}
