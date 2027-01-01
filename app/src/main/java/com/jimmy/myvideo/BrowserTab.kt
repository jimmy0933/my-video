package com.jimmy.myvideo

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.coroutines.resume

/** One browser tab: its WebView (created when first shown) and what was seen on its page. */
class BrowserTab(
    private val browser: Browser, startUrl: String, startTitle: String, val openedBy: BrowserTab? = null
) {
    companion object { private val ids = AtomicLong() }

    val id = ids.incrementAndGet()
    var url by mutableStateOf(startUrl)
    var title by mutableStateOf(startTitle)
    var progress by mutableIntStateOf(100)
    var canBack by mutableStateOf(false)
    var canForward by mutableStateOf(false)
    var videos by mutableStateOf(PageVideos(0f, emptyList()))
    /** Number of playlists / files seen; drives the general download button. */
    var sourceCount by mutableIntStateOf(0)
    var webView by mutableStateOf<WebView?>(null)
        private set
    /** Starts with the moment it was opened, so that a new tab nobody has looked at yet is not the oldest. */
    var lastShown = System.currentTimeMillis()

    private val sources = ConcurrentHashMap<String, MediaSource>()
    private val activity get() = browser.activity

    /** Host of the page in the address bar; read by the request thread. */
    @Volatile private var pageHost = ""
    private var adScript: ScriptHandler? = null
    /** Opened by a page and not shown yet: first its real address has to be known. */
    var waiting = false
    /** Signing in moves between sites by itself; other pop-ups have no reason to. */
    private var signingIn = false
    private var lastWindowAt = 0L

    private fun guardsPopups() = browser.adBlock && browser.popupBlock && !AdFilter.allowed(pageHost.ifEmpty { opener }, browser.adSites)
    private val opener: String = openedBy?.pageHost.orEmpty()

    private fun isAd(host: String?): Boolean {
        val page = pageHost.ifEmpty { opener }
        return host != null && browser.adBlock && !AdFilter.allowed(page, browser.adSites) &&
            AdFilter.site(host) != AdFilter.site(page) && AdFilter.blocks(host)
    }

    /** Puts the current ad settings into the page; takes effect with the next page load. */
    fun applyAdScript() {
        val view = webView ?: return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        adScript?.remove()
        adScript = if (browser.adBlock) WebViewCompat.addDocumentStartJavaScript(view, browser.adScript(), setOf("*")) else null
    }

    val isHome get() = url == BrowserAddress.HOME

    /** Place of a bookmark to go to once its page is there: address and distance from the top. */
    private var returnTo: Pair<String, Int>? = null

    fun comeBackTo(bookmark: Bookmark) { returnTo = if (bookmark.top > 0) bookmark.url to bookmark.top else null }

    private fun goBackToPlace(view: WebView, address: String) {
        val (page, top) = returnTo ?: return
        // Sites may send phones to another host, but a different path is a different page.
        fun path(a: String) = android.net.Uri.parse(a).path.orEmpty().trimEnd('/')
        if (path(page) != path(address)) return
        returnTo = null
        view.evaluateJavascript(PageScript.returnTo(top), null)
    }

    /** This page as a bookmark, with the place it is scrolled to. */
    fun asBookmark(done: (Bookmark) -> Unit) {
        val page = Bookmark(url, title, at = System.currentTimeMillis())
        val view = webView ?: return done(page)
        view.evaluateJavascript(PageScript.PLACE) { raw ->
            val json = runCatching { JSONObject(JSONArray("[$raw]").getString(0)) }.getOrDefault(JSONObject())
            val top = json.optInt("top").coerceAtLeast(0)
            val all = json.optInt("all")
            // Address and title from the page itself: while it changes, those of the tab may belong to two pages.
            val address = json.optString("url").takeIf(BrowserAddress::isWebUrl) ?:
                return@evaluateJavascript done(page.copy(title = BrowserAddress.displayName(url)))
            done(page.copy(url = address, title = json.optString("title").trim().ifBlank { BrowserAddress.displayName(address) },
                top = top, percent = if (all > 0) (top * 100L / all).toInt().coerceIn(0, 100) else 0))
        }
    }

    fun load(address: String) {
        if (returnTo?.first != address) returnTo = null
        url = address
        if (address == BrowserAddress.HOME) {
            title = "新分頁"
            forget()
            release()
        } else (webView ?: create()).loadUrl(address)
    }

    /** Make sure there is a live page to show. */
    fun wake() {
        lastShown = System.currentTimeMillis()
        if (webView == null && !isHome) create().loadUrl(url)
    }

    private var shownAt = 0L

    /** May this window, opened by [openedBy], come to the front with [address]? */
    fun mayShow(address: String): Boolean {
        val host = android.net.Uri.parse(address).host.orEmpty()
        signingIn = signingIn || PopupFilter.isSignIn(host)
        return signingIn || (PopupFilter.allows(opener, host) && !(browser.adBlock && AdFilter.site(opener) != AdFilter.site(host) && AdFilter.blocks(host)))
    }

    fun shown() {
        waiting = false
        shownAt = System.currentTimeMillis()
    }

    fun release() {
        val view = webView ?: return
        webView = null
        adScript = null
        videos = PageVideos(0f, emptyList())
        canBack = false
        canForward = false
        (view.parent as? ViewGroup)?.removeView(view)
        view.stopLoading()
        view.destroy()
    }

    /** When the current page was asked for: anything newer already belongs to it. */
    @Volatile private var requestedAt = 0L
    private var startedAt = 0L
    /** Media the page itself could not get; only the first few are logged. */
    private var missing = 0

    private fun forget() {
        val now = System.currentTimeMillis()
        val since = if (requestedAt > startedAt) requestedAt else now
        startedAt = now
        missing = 0
        // Requests are seen on another thread, possibly before the page start is reported.
        sources.values.removeAll { it.seenAt < since }
        sourceCount = sources.size
        videos = PageVideos(0f, emptyList())
    }

    private fun remember(source: MediaSource) {
        val old = sources[source.url]
        // The real request knows the exact headers; the page script only knows the frame.
        if (old != null && old.referer.isNotBlank() && source.origin.isBlank() && old.origin.isNotBlank()) return
        if (sources.size > 300) sources.values.sortedBy { it.seenAt }.take(100).forEach { sources.remove(it.url) }
        sources[source.url] = if (old != null) source.copy(kind = source.kind, seenAt = old.seenAt) else source
        val count = sources.size
        activity.runOnUiThread { sourceCount = count }
    }

    private fun add(address: String, kind: String, frame: String, agent: String, headers: Map<String, String>?) {
        fun header(name: String) = headers?.entries?.firstOrNull { it.key.equals(name, true) }?.value.orEmpty()
        remember(MediaSource(
            clean(address), kind,
            referer = header("Referer").ifBlank { frame },
            origin = header("Origin"), userAgent = agent, seenAt = System.currentTimeMillis()
        ))
    }

    /** Facebook / Instagram ask for slices of a file through the address itself. */
    private fun clean(address: String) =
        address.replace(Regex("(?<=[?&])(bytestart|byteend)=\\d+&?"), "").trimEnd('&', '?')

    private fun onMessage(text: String) {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (json.optString("t")) {
            "videos" -> videos = PageScript.decodeVideos(json)
            "popup" -> json.optString("url").takeIf(BrowserAddress::isWebUrl)?.let {
                lastWindowAt = System.currentTimeMillis()
                if (browser.active == this) browser.onPopup(it)
            }
            "floating" -> AppLog.log("廣告", "已隱藏浮動廣告 " + pageHost + " " + json.optString("what").take(80))
            "media" -> {
                val address = json.optString("url")
                val kind = json.optString("kind")
                if (BrowserAddress.isWebUrl(address) && kind in setOf(MediaUrl.FILE, MediaUrl.HLS, MediaUrl.DASH) &&
                    !sources.containsKey(clean(address)))
                    add(address, kind, json.optString("frame"), webView?.settings?.userAgentString.orEmpty(), null)
            }
        }
    }

    /**
     * Finds the addresses of [video] (null = whatever is on this page). A player that was never
     * started may not have one yet; it is then started silently for a moment. [force] does that
     * even though some addresses are known.
     */
    fun detect(video: PageVideo?, force: Boolean = false, done: (DetectRequest) -> Unit): Job = activity.lifecycleScope.launch {
        val view = webView ?: return@launch
        val unknown = video != null && !video.started && video.url.isBlank() && video.seconds == 0.0
        val first = collect(video)
        if (isYouTube(first.pageUrl) || isYouTube(first.frameUrl) || !(force || unknown || first.sources.isEmpty())) {
            done(first)
            return@launch
        }
        val before = sources.keys.toSet()
        fun current() = if (video != null) videos.videos.firstOrNull { it.id == video.id } else videos.videos.firstOrNull { it.playing }
        view.evaluateJavascript(PageScript.begin(video?.id.orEmpty()), null)
        try {
            for (i in 1..40) {
                delay(250)
                if (webView !== view) return@launch
                val now = current()
                if (now?.url?.isNotBlank() == true || (now != null && now.seconds > 0 && sources.isNotEmpty())) break
                // The player is somewhere it cannot be seen: wait a little for its second request.
                if (now == null && i > 12 && sources.keys.any { it !in before }) break
            }
            delay(500)
            done(collect(current() ?: video).copy(started = true))
        } finally {
            if (webView === view) view.evaluateJavascript(PageScript.END, null)
        }
    }

    private suspend fun collect(video: PageVideo?): DetectRequest = suspendCancellableCoroutine { next ->
        collect(video) { if (next.isActive) next.resume(it) }
    }

    private fun collect(video: PageVideo?, done: (DetectRequest) -> Unit) {
        val view = webView ?: return done(DetectRequest(title, url, emptyList()))
        val page = url
        val agent = view.settings.userAgentString
        view.evaluateJavascript(PageScript.DETAILS) { raw ->
            val json = runCatching { JSONObject(JSONArray("[$raw]").getString(0)) }.getOrDefault(JSONObject())
            fun list(name: String) = json.optJSONArray(name).let { a ->
                (0 until (a?.length() ?: 0)).map { a!!.optString(it) }
            }
            val playing = video?.url.orEmpty()
            val all = LinkedHashMap<String, MediaSource>()
            sources.values.forEach { all[it.url] = it }
            fun more(address: String, frame: String) {
                val cleaned = clean(address)
                if (cleaned.isNotBlank() && cleaned !in all) all[cleaned] = MediaSource(
                    cleaned, MediaUrl.kind(cleaned) ?: MediaUrl.FILE, frame, "", agent)
            }
            if (playing.isNotBlank()) more(playing, video!!.frameUrl)
            list("urls").filter { MediaUrl.kind(it) != null }.forEach { more(it, page) }
            done(DetectRequest(
                VideoTitle.choose(list("titles") + listOf(title, video?.frameTitle.orEmpty()), page),
                page, all.values.toList(), clean(playing), video?.seconds ?: 0.0, video?.frameUrl.orEmpty()
            ))
        }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun postMessage(text: String) { activity.runOnUiThread { onMessage(text) } }
    }

    /** Long press: true when there is a link under the finger, which is then offered to the user. */
    private fun onLongPress(view: WebView): Boolean {
        val hit = view.hitTestResult
        if (hit.type != WebView.HitTestResult.SRC_ANCHOR_TYPE && hit.type != WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) return false
        // Around a picture, the result above names the picture; the link itself comes with this message.
        val known = hit.extra.orEmpty().takeIf { hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE }.orEmpty()
        val answer = android.os.Handler(android.os.Looper.getMainLooper()) { message ->
            val address = message.data.getString("url").orEmpty().ifBlank { known }
            if (webView === view && browser.active == this && BrowserAddress.isWebUrl(address))
                browser.onLink(PageLink(this, address, message.data.getString("title").orEmpty().trim()))
            true
        }
        view.requestFocusNodeHref(answer.obtainMessage())
        return true
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun create(): WebView {
        val view = WebView(activity)
        webView = view
        view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        view.setBackgroundColor(android.graphics.Color.WHITE)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // Many players give pages marked as "embedded in an app" a reduced version.
            userAgentString = userAgentString.replace("; wv", "").replace(Regex("Version/\\S+ "), "")
        }
        val agent = view.settings.userAgentString
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(view, PageScript.BRIDGE, setOf("*")) { _, message, _, _, _ ->
                // Pages can send anything here; data throws for messages that are not text.
                runCatching { message.data }.getOrNull()?.let(::onMessage)
            }
        } else view.addJavascriptInterface(Bridge(), PageScript.BRIDGE)
        val everyFrame = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (everyFrame) WebViewCompat.addDocumentStartJavaScript(view, PageScript.WATCH, setOf("*"))
        else AppLog.log("瀏覽器", "WebView 版本較舊，無法偵測嵌入式播放器的位置")

        applyAdScript()
        // Older WebViews: the main page only, once it has started.
        fun scripts(v: WebView) {
            v.evaluateJavascript(PageScript.WATCH, null)
            if (browser.adBlock) v.evaluateJavascript(browser.adScript(), null)
        }

        view.setOnLongClickListener { onLongPress(view) }
        view.setDownloadListener { address, _, _, mime, _ ->
            val kind = MediaUrl.kindOfMime(mime.orEmpty()) ?: MediaUrl.kind(address)
            if (kind != null) {
                add(address, kind, url, agent, null)
                browser.detect(this, null)
            } else browser.message("這不是影片檔，myVideo 只下載影片")
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse? {
                val address = request.url.toString()
                if (request.isForMainFrame) {
                    requestedAt = System.currentTimeMillis()
                    pageHost = request.url.host.orEmpty()
                } else if (isAd(request.url.host))
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                if (request.method == "GET" && !request.isForMainFrame)
                    MediaUrl.kind(address)?.let { add(address, it, "", agent, request.requestHeaders) }
                return null
            }

            /** Tells whether the web player misses the same pieces as a download does. */
            override fun onReceivedHttpError(v: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if ((response.statusCode == 404 || response.statusCode == 410) && !request.isForMainFrame &&
                    Regex("(?i)\\.(ts|m4s|m3u8|mpd|mp4)$").containsMatchIn(request.url.path.orEmpty()) && missing++ < 5)
                    AppLog.log("診斷", "網頁播放器也收到 HTTP " + response.statusCode + " " +
                        request.url.path.orEmpty().substringAfterLast('.') + " server=" +
                        response.responseHeaders?.entries?.firstOrNull { it.key.equals("Server", true) }?.value.orEmpty().take(40))
            }

            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                // intent://, market:// ... would leave the app; ads use them without asking.
                if (scheme != "http" && scheme != "https") return scheme != "about" && scheme != "blob" && scheme != "data"
                if (!request.isForMainFrame) return false
                val host = request.url.host.orEmpty()
                if (waiting) return if (browser.decide(this@BrowserTab, address = request.url.toString(), final = false)) false else true
                // Shown as a window of the same site, then moving on to another one without a tap.
                if (openedBy != null && !v.canGoBack() && !signingIn && !request.hasGesture() && guardsPopups() &&
                    System.currentTimeMillis() - shownAt < 15_000 && !PopupFilter.allows(opener, host)) {
                    v.post { browser.close(this@BrowserTab) }
                    browser.onPopup(request.url.toString())
                    return true
                }
                // The other trick: the page opens itself in a new window and turns into the ad here.
                if (System.currentTimeMillis() - lastWindowAt < 1000 && guardsPopups() && !PopupFilter.allows(pageHost, host)) {
                    browser.onPopup(request.url.toString())
                    return true
                }
                if (!isAd(host)) return false
                AppLog.log("廣告", "已阻擋 " + request.url.host)
                browser.message("已阻擋廣告網頁：" + request.url.host)
                return true
            }

            override fun onPageStarted(v: WebView, address: String, favicon: Bitmap?) {
                forget()
                if (address != "about:blank") {
                    url = address
                    pageHost = android.net.Uri.parse(address).host.orEmpty()
                    // Known after redirects, so an ad behind a link of the same site is seen too.
                    if (waiting) browser.decide(this@BrowserTab, address, final = true)
                }
            }

            override fun doUpdateVisitedHistory(v: WebView, address: String, isReload: Boolean) {
                if (BrowserAddress.isWebUrl(address)) url = address
                canBack = v.canGoBack()
                canForward = v.canGoForward()
                browser.saveTabs()
            }

            // Long before everything is loaded: the user may begin to read, and to scroll, right away.
            override fun onPageCommitVisible(v: WebView, address: String) = goBackToPlace(v, address)

            override fun onPageFinished(v: WebView, address: String) {
                if (!everyFrame) scripts(v)
                canBack = v.canGoBack()
                canForward = v.canGoForward()
                v.title?.takeIf { it.isNotBlank() }?.let { title = it }
                goBackToPlace(v, address)
                returnTo = null
                if (!waiting && webView === v && BrowserAddress.isWebUrl(address)) BrowserStore.visit(activity, address, title)
                browser.saveTabs()
            }

            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                AppLog.log("瀏覽器", "網頁程序結束 當機=" + detail.didCrash())
                browser.leaveFullscreen()
                release()
                browser.message("網頁占用過多記憶體已關閉，請重新整理")
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView, value: Int) {
                progress = value
                if (!everyFrame && value > 30) scripts(v)
            }

            override fun onReceivedTitle(v: WebView, value: String?) {
                if (!value.isNullOrBlank()) title = value
            }

            override fun onShowCustomView(v: View, callback: CustomViewCallback) =
                browser.enterFullscreen(this@BrowserTab, v, callback)

            override fun onHideCustomView() = browser.leaveFullscreen()

            override fun onCreateWindow(v: WebView, isDialog: Boolean, isUserGesture: Boolean, result: Message): Boolean {
                if (!isUserGesture) return false
                val transport = result.obj as? WebView.WebViewTransport ?: return false
                lastWindowAt = System.currentTimeMillis()
                transport.webView = browser.openFrom(this@BrowserTab, hold = guardsPopups()).create()
                result.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView) = browser.close(this@BrowserTab)
        }
        return view
    }
}

/** A link the user pressed for long. */
data class PageLink(val tab: BrowserTab, val url: String, val text: String)

data class Fullscreen(val tab: BrowserTab, val view: View, val callback: WebChromeClient.CustomViewCallback)

/** All tabs. Lives as long as the activity. */
class Browser(val activity: ComponentActivity) {
    companion object {
        private const val MAX_TABS = 20
        private const val MAX_LIVE = 4
    }

    val tabs = mutableStateListOf<BrowserTab>()
    var active by mutableStateOf<BrowserTab?>(null)
        private set
    var fullscreen by mutableStateOf<Fullscreen?>(null)
        private set
    var adBlock by mutableStateOf(Settings.adBlock(activity))
        private set
    var popupBlock by mutableStateOf(Settings.popupBlock(activity))
        private set
    /** Ads floating over the page. */
    var floatBlock by mutableStateOf(Settings.floatBlock(activity))
        private set
    /** Sites (see AdFilter.site) on which ads are left alone. */
    var adSites by mutableStateOf(Settings.adSites(activity))
        private set

    /** Looking for the video has begun; onDetect follows. */
    var onSearch: (DetectRequest) -> Unit = {}
    var onDetect: (DetectRequest) -> Unit = {}
    var onMessage: (String) -> Unit = {}
    /** A pop-up window was stopped; the user may still want it. */
    var onPopup: (String) -> Unit = {}

    var onLink: (PageLink) -> Unit = {}

    fun message(text: String) = onMessage(text)

    init {
        thread(name = "ad-hosts") {
            runCatching { AdFilter.load(activity.assets.open("adhosts.bin")) }
                .onFailure { AppLog.log("廣告", "無法讀取廣告清單 " + it.message) }
        }
        BrowserStore.tabs(activity).take(MAX_TABS).forEach { tabs += BrowserTab(this, it.url, it.title) }
        if (tabs.isEmpty()) tabs += BrowserTab(this, BrowserAddress.HOME, "新分頁")
        select(tabs.getOrElse(BrowserStore.activeTab(activity)) { tabs.first() })
    }

    fun saveTabs() = BrowserStore.saveTabs(
        activity, tabs.map { SavedPage(it.url, it.title) }, tabs.indexOf(active).coerceAtLeast(0))

    fun select(tab: BrowserTab) {
        leaveFullscreen()
        active?.takeIf { it != tab }?.webView?.onPause()
        active = tab
        tab.wake()
        tab.webView?.onResume()
        // Old pages are dropped from memory and loaded again when they are shown.
        tabs.filter { it.webView != null && it != tab }.sortedByDescending { it.lastShown }
            .drop(MAX_LIVE - 1).forEach { it.release() }
        saveTabs()
    }

    private fun insert(tab: BrowserTab, show: Boolean = true) {
        while (tabs.size >= MAX_TABS) {
            val oldest = tabs.filter { it != active }.minByOrNull { it.lastShown } ?: break
            tabs.remove(oldest)
            oldest.release()
            message("最多 $MAX_TABS 個分頁，已關閉最久沒看的「" + oldest.title.take(30) + "」")
        }
        tabs.add(tabs.indexOf(active) + 1, tab)
        if (show) select(tab) else saveTabs()
    }

    /** The user's own choice, so pop-up blocking has no say. In the background it loads once shown. */
    fun openLink(link: PageLink, show: Boolean) =
        insert(BrowserTab(this, link.url, link.text.ifBlank { BrowserAddress.displayName(link.url) }, link.tab), show)

    fun open(address: String = BrowserAddress.HOME) =
        insert(BrowserTab(this, address, BrowserAddress.displayName(address)))

    /** In a new tab, unless [tab] is given. */
    fun open(bookmark: Bookmark, tab: BrowserTab? = null) {
        val target = tab ?: BrowserTab(this, bookmark.url, bookmark.title)
        target.comeBackTo(bookmark)
        if (tab == null) insert(target) else tab.load(bookmark.url)
    }

    /** Saves the page, or for one already saved the place it is at now. */
    fun bookmark(tab: BrowserTab) = tab.asBookmark {
        if (!BrowserAddress.isWebUrl(it.url)) return@asBookmark
        val had = BrowserStore.bookmarks(activity).any { old -> old.url == it.url }
        BrowserStore.saveBookmark(activity, it)
        message((if (had) "已更新書籤位置" else "已加入書籤") + if (it.top > 0) "（看到 ${it.percent}%）" else "")
    }

    /** Windows pages asked for that are not shown (yet). */
    private val held = mutableListOf<BrowserTab>()

    private fun drop(tab: BrowserTab) {
        held.remove(tab)
        // Not from inside the WebView's own callback.
        activity.window.decorView.post { tab.release() }
    }

    /** A window the page itself opened. Its address follows from the page. */
    fun openFrom(parent: BrowserTab, hold: Boolean): BrowserTab =
        BrowserTab(this, BrowserAddress.HOME, "新分頁", parent).also { tab ->
            if (hold) {
                tab.waiting = true
                while (held.size >= 3) drop(held.first())
                held += tab
            // Shown once the WebView is attached to the request that opened it.
            } else activity.window.decorView.post { insert(tab) }
        }

    /** False = the held window goes to another site: it is dropped and only offered to the user. */
    fun decide(tab: BrowserTab, address: String, final: Boolean): Boolean {
        if (tab !in held) return false
        if (tab.mayShow(address)) {
            if (final) {
                held.remove(tab)
                tab.shown()
                activity.window.decorView.post { insert(tab) }
            }
            return true
        }
        AppLog.log("廣告", "已擋新視窗 " + BrowserAddress.host(address))
        drop(tab)
        if (tab.openedBy == active) onPopup(address)
        return false
    }

    fun close(tab: BrowserTab) {
        if (tab in held) return drop(tab)
        val index = tabs.indexOf(tab)
        if (index < 0) return
        if (fullscreen?.tab == tab) leaveFullscreen()
        tabs.remove(tab)
        tab.release()
        if (tabs.isEmpty()) tabs += BrowserTab(this, BrowserAddress.HOME, "新分頁")
        if (active == tab) {
            active = null
            select(tab.openedBy?.takeIf { it in tabs } ?: tabs[(index - 1).coerceAtLeast(0)])
        } else saveTabs()
    }

    /** True when Back did something inside the browser. */
    fun back(): Boolean {
        val tab = active ?: return false
        when {
            fullscreen != null -> leaveFullscreen()
            tab.webView?.canGoBack() == true -> tab.webView?.goBack()
            tab.openedBy != null && tab.openedBy in tabs -> close(tab)
            !tab.isHome -> {
                tab.load(BrowserAddress.HOME)
                saveTabs()
            }
            else -> return false
        }
        return true
    }

    private var search: Job? = null
    private var searched: Pair<BrowserTab, PageVideo?>? = null

    fun detect(tab: BrowserTab, video: PageVideo?, force: Boolean = false) {
        search?.cancel()
        searched = tab to video
        onSearch(DetectRequest(tab.title, tab.url, emptyList()))
        search = tab.detect(video, force) { onDetect(it) }
    }

    /** Once more, this time by really starting the player. */
    fun detectByPlaying() { searched?.let { (tab, video) -> detect(tab, video, true) } }
    fun cancelDetect() { search?.cancel() }

    fun enterFullscreen(tab: BrowserTab, view: View, callback: WebChromeClient.CustomViewCallback) {
        if (fullscreen != null || tab != active) callback.onCustomViewHidden()
        else fullscreen = Fullscreen(tab, view, callback)
    }

    fun leaveFullscreen() {
        val current = fullscreen ?: return
        fullscreen = null
        (current.view.parent as? ViewGroup)?.removeView(current.view)
        current.callback.onCustomViewHidden()
    }

    fun adScript() = AdScript.build(popupBlock, floatBlock, adSites)

    fun setAdBlocking(on: Boolean) {
        adBlock = on
        Settings.setAdBlock(activity, on)
        adSettingsChanged()
    }

    fun setPopupBlocking(on: Boolean) {
        popupBlock = on
        Settings.setPopupBlock(activity, on)
        adSettingsChanged()
    }

    fun setFloatBlocking(on: Boolean) {
        floatBlock = on
        Settings.setFloatBlock(activity, on)
        adSettingsChanged()
    }

    fun allowsAds(url: String) = AdFilter.allowed(android.net.Uri.parse(url).host.orEmpty(), adSites)

    fun allowAds(site: String, on: Boolean) {
        adSites = if (on) adSites + site else adSites - site
        Settings.setAdSites(activity, adSites)
        adSettingsChanged()
    }

    /** Pages in memory follow the new setting; the one on screen is loaded again. */
    private fun adSettingsChanged() {
        tabs.forEach { it.applyAdScript() }
        active?.webView?.reload()
    }

    fun pause() { active?.webView?.onPause() }
    fun resume() { active?.webView?.onResume() }

    fun clearData() {
        CookieManager.getInstance().removeAllCookies(null)
        android.webkit.WebStorage.getInstance().deleteAllData()
        // The cache belongs to all pages, but only a WebView can clear it.
        val open = tabs.firstNotNullOfOrNull { it.webView }
        val view = open ?: WebView(activity)
        view.clearCache(true)
        if (open == null) view.destroy()
        BrowserStore.clearHistory(activity)
    }

    fun destroy() {
        leaveFullscreen()
        held.forEach { it.release() }
        tabs.forEach { it.release() }
    }
}
