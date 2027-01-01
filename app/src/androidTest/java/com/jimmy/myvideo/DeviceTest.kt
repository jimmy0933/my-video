package com.jimmy.myvideo

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real WebView, real download service, real MediaMuxer, against a small site on the device. */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets
    private val site = MockWebServer()
    private val player = MockWebServer() // another origin, for the embedded player

    @Before fun start() {
        for (server in listOf(site, player)) {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path!!.substringBefore('?')
                    if (path == "/go") return MockResponse().setResponseCode(302)
                        .setHeader("Location", java.net.URLDecoder.decode(request.path!!.substringAfter('?'), "UTF-8"))
                    // Qualities of which the server has lost a piece: the small one the second, the big one the third.
                    if (path.startsWith("/lost/") || path.startsWith("/lostbig/")) {
                        val big = path.startsWith("/lostbig/")
                        val name = path.substringAfterLast('/')
                        if (name == (if (big) "v2.ts" else "v1.ts")) return MockResponse().setResponseCode(404)
                        return MockResponse().setHeader("Content-Type", if (name == "v.m3u8") "application/vnd.apple.mpegurl" else "video/mp2t")
                            .setBody(Buffer().write(assets.open((if (big && name != "v.m3u8") "site/big/" else "site/ts/") + name).readBytes()))
                    }
                    if (path == "/slow.png") return MockResponse().setResponseCode(404).setHeadersDelay(15, java.util.concurrent.TimeUnit.SECONDS)
                    val data = runCatching { assets.open("site$path").readBytes() }.getOrNull()
                        ?: return MockResponse().setResponseCode(404)
                    val reply = MockResponse().setHeader("Access-Control-Allow-Origin", "*").setHeader("Accept-Ranges", "bytes")
                        .setHeader("Content-Type", when (path.substringAfterLast('.')) {
                            "html" -> "text/html"
                            "js" -> "text/javascript"
                            "m3u8" -> "application/vnd.apple.mpegurl"
                            "mpd" -> "application/dash+xml"
                            "ts" -> "video/mp2t"
                            "png" -> "image/png"
                            "jpeg" -> "image/jpeg"
                            "webm" -> "video/webm"
                            else -> "video/mp4"
                        })
                    val range = request.getHeader("Range")?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) }
                        ?: return reply.setBody(Buffer().write(data))
                    val from = range.groupValues[1].toInt()
                    if (from >= data.size) return reply.setResponseCode(416).setHeader("Content-Range", "bytes */" + data.size)
                    val to = minOf(range.groupValues[2].toIntOrNull() ?: Int.MAX_VALUE, data.size - 1)
                    return reply.setResponseCode(206).setHeader("Content-Range", "bytes $from-$to/${data.size}")
                        .setBody(Buffer().write(data, from, to - from + 1))
                }
            }
            server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        }
    }

    @After fun stop() { site.shutdown(); player.shutdown() }

    private fun url(path: String) = "http://127.0.0.1:" + site.port + path

    private fun <T : Any> waitFor(what: String, seconds: Int = 240, get: () -> T?): T {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < end) {
            get()?.let { return it }
            Thread.sleep(250)
        }
        throw AssertionError("沒有等到：$what\n" + AppLog.read(context).takeLast(3000))
    }

    /** What is on the screen now. The system keeps labels it has read, also after they have changed. */
    private fun screen(): android.view.accessibility.AccessibilityNodeInfo? {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        if (android.os.Build.VERSION.SDK_INT >= 34) automation.clearCache()
        return automation.rootInActiveWindow
    }

    /** Kept in the app's files for looking at the result by hand. */
    private fun screenshot(name: String) {
        Thread.sleep(1500)
        val picture = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        java.io.File(context.filesDir, "$name.png").outputStream().use {
            picture.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun resolve(kind: String, path: String): StreamChoice = runBlocking {
        val result = Resolver.resolve(DetectRequest("測試", url("/"), listOf(MediaSource(url(path), kind, referer = url("/")))))
        assertTrue(result.failures.toString(), result.choices.isNotEmpty())
        result.choices.first()
    }

    /** AAC frames in the file times their length; less than the film means the player will starve. */
    private fun secondsOfSound(uri: Uri): Double {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
            extractor.selectTrack(track)
            var frames = 0
            // Not by time: the first frame of an ordinary MP4 may lie before zero.
            while (extractor.sampleTrackIndex >= 0) { frames++; if (!extractor.advance()) break }
            return frames * 1024.0 / extractor.getTrackFormat(track).getInteger(MediaFormat.KEY_SAMPLE_RATE)
        } finally {
            extractor.release()
        }
    }

    /** Downloads, then checks that the saved file has picture, sound and the right length. */
    private fun download(choice: StreamChoice, seconds: IntRange, original: String? = null, offered: List<StreamChoice> = emptyList(), keep: Boolean = false): DownloadRecord {
        DownloadStore.init(context)
        val id = DownloadStore.add(context, choice, url("/"), offered).id
        InstrumentationRegistry.getInstrumentation().runOnMainSync { DownloadService.start(context, id) }
        val done = waitFor("下載完成") {
            DownloadStore.get(id)!!.takeIf { it.state == State.DONE || it.state == State.FAILED }
        }
        assertEquals(done.message + "\n" + AppLog.read(context).takeLast(3000), State.DONE, done.state)
        val uri = Uri.parse(done.uri)
        if (original != null) assertTrue("same bytes as the original",
            InstrumentationRegistry.getInstrumentation().context.assets.open(original).use { it.readBytes() }
                .contentEquals(context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }))
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        val types = (0 until extractor.trackCount).map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!! }
        extractor.release()
        assertEquals(types.toString(), listOf("audio", "video"), types.map { it.substringBefore('/') }.sorted())
        val sound = secondsOfSound(uri)
        assertTrue("sound for $sound s", sound >= seconds.first - 1.0)
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(context, uri)
        val length = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toInt() / 1000
        assertTrue("length $length", length in seconds)
        // Android gives up on a slow decoder (just after start-up); a broken file fails every time.
        val frame = (1..3).firstNotNullOfOrNull {
            retriever.getFrameAtTime((seconds.first - 1) * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST)
        }
        assertNotNull("no picture", frame)
        retriever.release()
        assertTrue(DownloadService.tempDir(context).list().orEmpty().none { it.startsWith("$id.") })
        if (!keep) DownloadService.delete(context, done, true)
        return done
    }

    @Test fun plainFile() {
        val choice = resolve("file", "/movie_180p.mp4")
        assertTrue(choice.sizeBytes > 50_000)
        download(choice, 8..9, "site/movie_180p.mp4")
    }

    @Test fun hlsTransportStream() {
        val choice = resolve("hls", "/ts/master.m3u8")
        assertEquals("180P", choice.label)
        download(choice, 8..9)
    }

    @Test fun incompleteQualityIsReplacedByAnother() {
        val complete = resolve("hls", "/ts/master.m3u8")
        val lost = resolve("hls", "/lost/v.m3u8").copy(label = "720P", height = 720)
        val done = download(lost, 8..9, offered = listOf(lost, complete))
        assertEquals("180P", done.label)
        assertTrue(done.message, "已改用 180P" in done.message)
    }

    /** What the site of the user does: no quality is complete, but together they have everything. */
    /**
     * Some pictures of a download: which one of the film (15 a second, all different) it is, how many ms after its place
     * it comes, and how much it differs. Taken by number: seeking by time is not exact everywhere.
     */
    private fun pictures(uri: Uri, film: MediaMetadataRetriever): List<Triple<Int, Long, Int>> {
        fun difference(a: android.graphics.Bitmap, b: android.graphics.Bitmap): Int {
            var sum = 0
            var count = 0
            for (x in 4 until 316 step 8) for (y in 4 until 176 step 8) {
                val p = a.getPixel(x, y)
                val q = b.getPixel(x, y)
                for (shift in listOf(0, 8, 16)) { sum += kotlin.math.abs((p shr shift and 255) - (q shr shift and 255)); count++ }
            }
            return sum / count
        }
        val times = mutableListOf<Long>()
        MediaExtractor().run {
            setDataSource(context, uri, null)
            selectTrack((0 until trackCount).first { getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") })
            while (sampleTime >= 0) { times += sampleTime / 1000; advance() }
            release()
        }
        times.sort()
        val saved = MediaMetadataRetriever().apply { setDataSource(context, uri) }
        return listOf(20, 50, 60, 68, 85, 110).map { number ->
            val picture = saved.getFrameAtIndex(number)!!
            val (place, difference) = (number - 4..number + 4).map { it to difference(film.getFrameAtIndex(it)!!, picture) }.minByOrNull { it.second }!!
            Triple(place, times[number] - place * 1000L / 15, difference)
        }.also { saved.release() }
    }

    @Test fun probeOld() {
        val dir = context.filesDir
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        fun copy(name: String) = java.io.File(dir, name.replace('/', '-')).also { f -> assets.open("site/$name").use { i -> f.outputStream().use { i.copyTo(it) } } }
        val film = MediaMetadataRetriever().apply { setDataSource(copy("movie_180p.mp4").path) }
        val parts = (0..2).map { copy("ts/v$it.ts") }
        val one = java.io.File(dir, "one.ts").apply { outputStream().use { o -> parts.forEach { p -> p.inputStream().use { it.copyTo(o) } } } }
        val out = java.io.File(dir, "out.mp4")
        val result = StringBuilder()
        for ((name, files) in listOf("one" to listOf(one), "parts" to parts)) {
            com.jimmy.myvideo.old.Remuxer({}) {}.remux(files, emptyList(), out)
            result.append("\nv29 $name ${pictures(Uri.fromFile(out), film)}")
            Remuxer({}) {}.remux(files, emptyList(), out)
            result.append("\nnew $name ${pictures(Uri.fromFile(out), film)}")
        }
        throw AssertionError("RESULT$result\nEND")
    }

    @Test fun missingPieceIsTakenFromAnotherQuality() {
        val lost = resolve("hls", "/lost/v.m3u8").copy(label = "180P", height = 180)
        val big = resolve("hls", "/lostbig/v.m3u8").copy(label = "360P", height = 360)
        DownloadStore.init(context)
        val id = DownloadStore.add(context, lost, url("/"), listOf(lost, big)).id
        InstrumentationRegistry.getInstrumentation().runOnMainSync { DownloadService.start(context, id) }
        val done = waitFor("下載完成") { DownloadStore.get(id)!!.takeIf { it.state == State.DONE || it.state == State.FAILED } }
        val log = done.message + "\n" + AppLog.read(context).takeLast(3000)
        assertEquals(log, State.DONE, done.state)
        assertTrue(log, "1 個片段已用其他畫質補上" in done.message && "略過" !in done.message)
        val uri = Uri.parse(done.uri)
        assertEquals(320 to 180, MediaCheck.size(context, uri))
        assertTrue("sound", secondsOfSound(uri) >= 8.5)
        val original = MediaMetadataRetriever()
        InstrumentationRegistry.getInstrumentation().context.assets.openFd("site/movie_180p.mp4").use {
            original.setDataSource(it.fileDescriptor, it.startOffset, it.length)
        }
        val saved = MediaMetadataRetriever().apply { setDataSource(context, uri) }
        val length = saved.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toInt()
        assertTrue("length $length", length in 8900..9200)
        // Before, inside and after the borrowed piece. Android 14 passes over the edit list MediaMuxer writes and says
        // that every picture of any such file is equally late, so an ordinary download of the film is what to compare with.
        val whole = download(resolve("hls", "/ts/master.m3u8"), 8..9, keep = true)
        val ordinary = pictures(Uri.parse(whole.uri), original)
        val found = pictures(uri, original)
        assertTrue("(picture of the film, ms off, difference) $found, ordinary $ordinary, length $length\n$log",
            found.all { f -> f.third < 12 && ordinary.all { kotlin.math.abs(f.second - it.second) <= 80 } } &&
                found.map { it.first }.zipWithNext().all { (a, b) -> a < b })
        DownloadService.delete(context, whole, true)
        original.release()
        saved.release()
        DownloadService.delete(context, done, true)
    }

    @Test fun incompleteQualityIsReplacedByTheFile() {
        val file = resolve("file", "/movie_180p.mp4").let { it.copy(url = it.url + "?a=1") }
        val lost = resolve("hls", "/lost/v.m3u8").copy(label = "720P", height = 720)
        val item = Alternate.of(file)
        DownloadStore.init(context)
        val id = DownloadStore.add(context, lost, url("/")).id
        DownloadStore.patch(context, id) { it.copy(alternates = listOf(item)) }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { DownloadService.start(context, id) }
        val done = waitFor("下載完成") { DownloadStore.get(id)!!.takeIf { it.state == State.DONE || it.state == State.FAILED } }
        assertEquals(done.message, State.DONE, done.state)
        assertTrue(done.message, done.message.endsWith("已改用 原始檔案"))
        DownloadService.delete(context, done, true)
    }

    @Test fun hlsWithSeparateSound() {
        val choice = resolve("hls", "/fmp4/master.m3u8")
        assertTrue(choice.audioUrl.isNotBlank())
        download(choice, 8..9)
    }

    @Test fun dash() { download(resolve("dash", "/dash/m.mpd"), 8..9) }

    /** 3 s film + 3 s advertisement in another size + 6 s film. */
    @Test fun discontinuityWithAdvertisement() {
        assertTrue(download(resolve("hls", "/disc/d.m3u8"), 8..9).message.contains("略過 1 段"))
    }

    @Test fun webPageVideosAreFoundAndDownloaded() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var browser: Browser
            scenario.onActivity {
                browser = it.browser
                browser.open(url("/index.html#" + player.port))
            }
            val tab = browser.active!!
            val direct = waitFor("一般影片") { tab.videos.videos.firstOrNull { it.url.endsWith("/movie_180p.mp4") && it.seconds > 1 } }
            fun detect(video: PageVideo): Resolver.Result {
                var request: DetectRequest? = null
                scenario.onActivity { tab.detect(video) { r -> request = r } }
                return runBlocking { Resolver.resolve(waitFor("偵測") { request }) }
            }
            screenshot("buttons")
            scenario.onActivity { browser.detect(tab, direct) }
            Thread.sleep(4000)
            screenshot("picker")
            val first = detect(direct).choices.first()
            assertEquals("測試影片 頁面", first.title)
            assertEquals(direct.url, first.url)
            assertTrue(first.playing)

            assumeTrue("needs a current WebView", androidx.webkit.WebViewFeature.isFeatureSupported(
                androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT))
            val embedded = waitFor("嵌入式播放器") { tab.videos.videos.firstOrNull { it.id.startsWith("f0-") && it.seconds > 1 } }
            assertEquals(10f, embedded.left, 1f)
            assertEquals(300f, embedded.width, 1f)
            assertTrue(embedded.top < direct.top)
            val stream = detect(embedded).choices.first()
            assertEquals("hls", stream.kind)
            assertTrue(stream.playing)
            // The player's server must be told about the player's page, not the page around it.
            assertTrue(stream.referer, stream.referer.startsWith("http://127.0.0.1:" + player.port))
            download(stream, 8..9)
        }
    }

    @Test fun adsAreBlocked() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var browser: Browser
            scenario.onActivity {
                browser = it.browser
                browser.setAdBlocking(true)
                browser.setPopupBlocking(true)
                browser.allowAds("127.0.0.1", false)
                browser.open(url("/ads.html"))
            }
            val tab = browser.active!!
            fun ask(script: String): String {
                var answer: String? = null
                scenario.onActivity { tab.webView!!.evaluateJavascript(script) { answer = it } }
                return waitFor("網頁回答") { answer }
            }
            fun state() = ask("document.readyState==='complete' ? adState + ' ' + document.querySelector('ins').offsetHeight : ''").trim('"')

            waitFor("廣告被擋") { if (androidx.webkit.WebViewFeature.isFeatureSupported(
                androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) state().takeIf { it == "blocked 0" }
                else state().takeIf { it.startsWith("blocked") } }
            // Of the boxes over the page only the ad goes, and only while the setting is on.
            fun floating() = ask("document.readyState==='complete' && window.float ? (float.offsetHeight > 0) + ' ' + (cookie.offsetHeight > 0) : ''").trim('"')
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                waitFor("浮動廣告消失", 30) { floating().takeIf { it == "false true" } }
                screenshot("float-on")
                scenario.onActivity { browser.setFloatBlocking(false) }
                Thread.sleep(4000)
                waitFor("關閉後保留", 30) { floating().takeIf { it == "true true" } }
                screenshot("float-off")
                assertTrue(!Settings.floatBlock(context))
                scenario.onActivity { browser.setFloatBlocking(true) }
                waitFor("重新開啟", 30) { floating().takeIf { it == "false true" } }
            }
            val tabs = browser.tabs.size
            assertEquals("null", ask("window.open('http://pop.example/')"))
            ask("document.getElementById('other').click()")
            Thread.sleep(1500)
            assertEquals(tabs, browser.tabs.size)

            scenario.onActivity { browser.allowAds("127.0.0.1", true) }
            waitFor("此網站不擋") { state().takeIf { it == "requested 120" } }
            scenario.onActivity { browser.allowAds("127.0.0.1", false) }
            waitFor("恢復阻擋") { state().takeIf { it.startsWith("blocked") } }
            scenario.onActivity { it.page = Page.SETTINGS }
            screenshot("settings")
        }
    }

    @Test fun videosAreFoundWithoutPlayingThem() {
        org.junit.Assume.assumeTrue(androidx.webkit.WebViewFeature.isFeatureSupported(
            androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var browser: Browser
            scenario.onActivity {
                browser = it.browser
                browser.open(url("/idle.html#" + player.port))
            }
            val tab = browser.active!!
            val videos = waitFor("兩部影片") { tab.videos.videos.takeIf { it.size == 2 } }
            assertTrue(videos.none { it.started || it.playing })
            screenshot("idle")
            fun detect(video: PageVideo): Resolver.Result {
                var request: DetectRequest? = null
                scenario.onActivity { tab.detect(video) { r -> request = r } }
                return runBlocking { Resolver.resolve(waitFor("偵測", 30) { request }) }
            }
            val file = detect(videos.first { !it.id.startsWith("f") }).choices.first()
            assertTrue(file.url, file.playing && file.url.endsWith("/movie_180p.mp4"))
            assertTrue("not started for a known address", tab.videos.videos.none { it.started })
            // The address of this one only exists after its own play button was pressed.
            val stream = detect(videos.first { it.id.startsWith("f") }).choices.first()
            assertEquals("hls", stream.kind)
            assertTrue(stream.playing)
            waitFor("停下來", 10) { tab.videos.videos.takeIf { v -> v.none { it.playing } } }
            download(stream, 8..9)
        }
    }

    @Test fun newWindowsOfOtherSitesStayAway() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var browser: Browser
            scenario.onActivity {
                browser = it.browser
                browser.setAdBlocking(true)
                browser.setPopupBlocking(true)
                browser.allowAds("127.0.0.1", false)
                browser.open(url("/popups.html"))
            }
            val tab = browser.active!!
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun tap(id: String, long: Boolean = false) {
                var place: String? = null
                val at = IntArray(2)
                scenario.onActivity {
                    tab.webView!!.getLocationOnScreen(at)
                    tab.webView!!.evaluateJavascript("(function(){var r=document.getElementById('$id').getBoundingClientRect()," +
                        "d=devicePixelRatio;return Math.round((r.left+50)*d)+' '+Math.round((r.top+30)*d)})()") { place = it }
                }
                val (x, y) = waitFor("位置") { place }.trim('"').split(' ').map { it.toInt() }
                val point = "${at[0] + x} ${at[1] + y}"
                automation.executeShellCommand(if (long) "input swipe $point $point 900" else "input tap $point").close()
                // The finger has to be up again before the next touch.
                if (long) Thread.sleep(2000)
            }
            fun choose(text: String) {
                // The system's own search by text does not look into Compose.
                fun find(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? =
                    if (node == null || node.text?.toString() == text) node
                    else (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it)) }
                val node = waitFor("選項 $text", 30) { find(screen()) }
                val area = android.graphics.Rect().also(node::getBoundsInScreen)
                automation.executeShellCommand("input tap ${area.centerX()} ${area.centerY()}").close()
            }
            waitFor("頁面") { tab.takeIf { it.title == "彈出視窗" && it.progress == 100 } }
            Thread.sleep(1500)
            val offered = java.util.Collections.synchronizedList(mutableListOf<String>())
            scenario.onActivity { val show = browser.onPopup; browser.onPopup = { offered += it; show(it) } }
            val tabs = browser.tabs.size
            for ((n, id) in listOf("cover", "blank", "go").withIndex()) {
                tap(id)
                waitFor("已擋 $id", 30) { offered.takeIf { it.size > n } }
                if (n == 0) screenshot("popup")
                Thread.sleep(1500)
                assertEquals(id, tabs, browser.tabs.size)
                assertEquals(id, tab, browser.active)
                assertTrue(offered.toString(), offered.size == n + 1 && offered.last().startsWith("http://localhost:"))
            }

            // Long press on a link, also one to another site and one around a picture.
            tap("cover", long = true)
            screenshot("link")
            choose("在背景開新頁")
            waitFor("背景的新頁", 30) { browser.tabs.firstOrNull { it.url.startsWith("http://localhost:") } }
            assertEquals(tab, browser.active)
            assertEquals(tabs + 1, browser.tabs.size)
            Thread.sleep(1500)
            tap("picture", long = true)
            choose("另開新頁")
            val opened = waitFor("另開的新頁", 30) { browser.active?.takeIf { it != tab && it.url.endsWith("/idle.html") && it.progress == 100 } }
            assertEquals(tabs + 2, browser.tabs.size)
            scenario.onActivity { browser.close(opened) }
            assertEquals(tab, browser.active)
            scenario.onActivity { browser.close(browser.tabs.first { it.url.startsWith("http://localhost:") }) }
            Thread.sleep(1500)

            tap("own")
            waitFor("同站的新分頁", 30) { browser.active?.takeIf { it != tab && it.url.endsWith("/index.html") } }
            assertEquals(tabs + 1, browser.tabs.size)
        }
    }

    /** Downloads [path] and returns the finished (or failed) entry. */
    private fun fetch(kind: String, path: String, seconds: Int = 60): DownloadRecord {
        val choice = resolve(kind, path)
        DownloadStore.init(context)
        val id = DownloadStore.add(context, choice.copy(title = path.trim('/').replace('/', ' ')), url("/")).id
        InstrumentationRegistry.getInstrumentation().runOnMainSync { DownloadService.start(context, id) }
        return waitFor("下載 $path", seconds) { DownloadStore.get(id)!!.takeIf { it.state == State.DONE || it.state == State.FAILED } }
    }

    /** Opens the newest download like a user does and looks whether the picture is really on the screen. */
    private fun colorsInPlayer(name: String): Int {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val intent = android.content.Intent(context, MainActivity::class.java).putExtra(MainActivity.OPEN_DOWNLOADS, true)
        ActivityScenario.launch<MainActivity>(intent).use {
            Thread.sleep(2500)
            val density = context.resources.displayMetrics.density
            automation.executeShellCommand("input tap ${(150 * density).toInt()} ${(110 * density).toInt()}").close()
            Thread.sleep(3000)
            screenshot("play-$name")
            val picture = automation.takeScreenshot().copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            val y = picture.height / 2
            return (0 until picture.width step 4).map { x -> picture.getPixel(x, y) and 0xE0E0E0 }.distinct().size
        }
    }

    @Test fun commonFormatsPlay() {
        val report = mutableListOf<String>()
        for ((kind, path) in listOf("file" to "/movie_180p.mp4", "hls" to "/ts/v.m3u8", "hls" to "/mask/m.m3u8",
            "hls" to "/hevc/m.m3u8", "hls" to "/mp3/m.m3u8", "hls" to "/mp3/ac3.m3u8", "file" to "/vp9/v.webm")) {
            val name = path.trim('/').replace('/', '-').substringBeforeLast('.')
            report += name + ": " + runCatching {
                val item = fetch(kind, path)
                if (item.state != State.DONE) "FAILED " + item.message
                else {
                    val uri = Uri.parse(item.uri)
                    val type = context.contentResolver.getType(uri)
                    val seen = colorsInPlayer(name) >= 4
                    val wanted = if (name.startsWith("vp9")) "video/webm" else "video/mp4"
                    // Without a Dolby decoder there is nothing to make other sound from.
                    val fine = type == wanted || (name == "mp3-ac3" && MediaCheck.missing(context, uri).isNotEmpty())
                    (if (!seen) "BLACK " else if (!fine) "TYPE " else "ok ") + type + " " + MediaCheck.describe(context, uri) + " " + item.message
                }
            }.getOrElse { "ERROR " + it.message?.take(300) }
        }
        report += "convert: " + runCatching {
            val item = DownloadStore.items.value.first { it.url.endsWith("v.webm") }
            InstrumentationRegistry.getInstrumentation().runOnMainSync { DownloadService.convert(context, item.id) }
            val done = waitFor("轉檔", 90) { DownloadStore.get(item.id)!!.takeIf { it.state == State.DONE && !it.converting } }
            val inside = MediaCheck.describe(context, Uri.parse(done.uri))
            (if (done.uri != item.uri && "video/avc" in inside && "audio/mp4a-latm" in inside && colorsInPlayer("converted") >= 4) "ok " else "WRONG ") +
                inside + " " + done.message
        }.getOrElse { "ERROR " + it.message?.take(300) }
        val text = report.joinToString("\n")
        android.util.Log.i("FORMATS", text)
        assertTrue(text + "\n" + AppLog.read(context).takeLast(6000), report.all { ": ok " in it })
    }

    private fun <T> withNewestInPlayer(use: (ActivityScenario<MainActivity>) -> T): T {
        val intent = android.content.Intent(context, MainActivity::class.java).putExtra(MainActivity.OPEN_DOWNLOADS, true)
        return ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            Thread.sleep(2500)
            val density = context.resources.displayMetrics.density
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("input tap ${(150 * density).toInt()} ${(110 * density).toInt()}").close()
            use(scenario)
        }
    }

    private fun assertRuns(scenario: ActivityScenario<MainActivity>, what: String) {
        fun position(): Long { var p = -1L; scenario.onActivity { p = currentPlayer?.currentPosition ?: -1L }; return p }
        Thread.sleep(6000)
        val from = position()
        Thread.sleep(8000)
        val to = position()
        screenshot("long-" + what)
        assertTrue("$what $from -> $to\n" + AppLog.report(context).takeLast(5000), from >= 0 && to - from > 5000)
    }

    /** Presses the button with this description, with a tap for the controls if they are hidden. */
    private fun press(description: String) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun find(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
            if (node == null || node.contentDescription?.toString() == description) return node
            return (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it)) }
        }
        fun tree(node: android.view.accessibility.AccessibilityNodeInfo?): String = if (node == null) "-" else
            listOfNotNull(node.text, node.contentDescription).joinToString("/") + (0 until node.childCount).joinToString("") { " " + tree(node.getChild(it)) }
        var seen = ""
        try {
            waitFor("按鈕 $description", 30) {
                val root = screen()
                val found = find(root)
                if (found == null) {
                    seen = root?.packageName.toString() + ": " + tree(root)
                    automation.executeShellCommand("input tap 20 300").close()
                    Thread.sleep(700)
                }
                found
            }
        } catch (e: Throwable) {
            screenshot("press-failed")
            throw AssertionError("$description: $seen", e)
        }.let { node ->
            val area = android.graphics.Rect().also(node::getBoundsInScreen)
            automation.executeShellCommand("input tap ${area.centerX()} ${area.centerY()}").close()
        }
    }

    /** Whether the timeline is on the screen; looks only, without touching it. */
    private fun barShown(): Boolean {
        fun has(node: android.view.accessibility.AccessibilityNodeInfo?): Boolean = node != null &&
            (node.contentDescription?.toString() in setOf("播放", "暫停") || (0 until node.childCount).any { has(node.getChild(it)) })
        return has(screen())
    }

    /** The controls go away after the chosen time, also while paused, and stay with "never". */
    @Test fun controlsHide() {
        val before = Settings.barHide(context)
        try {
            assertEquals(State.DONE, fetch("hls", "/long/video.m3u8", 240).state)
            for (seconds in listOf(3, 10, 0)) {
                Settings.setBarHide(context, seconds)
                withNewestInPlayer { scenario ->
                    press("暫停")
                    val from = android.os.SystemClock.uptimeMillis()
                    Thread.sleep(500)
                    scenario.onActivity { assertTrue(!currentPlayer!!.playWhenReady) }
                    assertTrue("shown at first, $seconds", barShown())
                    while (barShown() && android.os.SystemClock.uptimeMillis() - from < 14_000) Thread.sleep(200)
                    val shown = android.os.SystemClock.uptimeMillis() - from
                    if (seconds == 0) assertTrue("never: gone after $shown", shown >= 14_000)
                    else assertTrue("$seconds s: gone after $shown", shown in seconds * 1000L - 700..seconds * 1000L + 2_500)
                }
            }
            Settings.setBarHide(context, 7)
            assertEquals(5, Settings.barHide(context))
        } finally {
            Settings.setBarHide(context, before)
        }
    }

    /** Missing the timeline by a little must not pause; the middle of the picture still does. */
    @Test fun tapsNearTimelineDoNotPause() {
        val offset = Settings.barOffset(context)
        val thickness = Settings.barThickness(context)
        val hide = Settings.barHide(context)
        try {
            Settings.setBarHide(context, 0)
            assertEquals(State.DONE, fetch("hls", "/long/video.m3u8", 240).state)
            val metrics = context.resources.displayMetrics
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun find(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? =
                if (node == null || node.contentDescription?.toString() == "暫停") node
                else (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it)) }
            for (place in listOf(0f, 160f)) {
                Settings.setBar(context, thickness, place)
                withNewestInPlayer { scenario ->
                    fun plays(): Boolean { var p = false; scenario.onActivity { p = currentPlayer!!.playWhenReady }; return p }
                    val bar = android.graphics.Rect().also(waitFor("進度條", 30) { find(screen()) }::getBoundsInScreen)
                    var size = 0 to 0
                    scenario.onActivity { size = it.window.decorView.width to it.window.decorView.height }
                    val near = (12 * metrics.density).toInt()
                    for (y in listOf(bar.top - 3 * near, bar.top - near, bar.bottom + near).filter { it < size.second - 2 }) {
                        automation.executeShellCommand("input tap ${size.first / 2} $y").close()
                        Thread.sleep(1200)
                        assertTrue("bar $bar at $place, tap at $y of $size", plays())
                    }
                    automation.executeShellCommand("input tap ${size.first / 2} ${size.second * 2 / 5}").close()
                    waitFor("中間點一下暫停", 10) { (!plays()).takeIf { it } }
                    // Right after a jump the player is still loading; pause has to work then as well.
                    for (i in 1..5) {
                        scenario.onActivity { currentPlayer!!.play() }
                        // The label just went back and forth; the system may still hold the one in between.
                        val button = try {
                            waitFor("暫停鈕", 10) {
                                find(screen())
                            }
                        } catch (e: Throwable) { screenshot("no-pause-button"); throw e }
                        scenario.onActivity { currentPlayer!!.seekTo(i * 100_000L) }
                        // The label is a node of its own inside of the button.
                        assertTrue(generateSequence(button) { it.parent }.first { it.isClickable }.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                        Thread.sleep(700)
                        assertTrue("pause while loading, $i", !plays())
                    }
                }
            }
        } finally {
            Settings.setBar(context, thickness, offset)
            Settings.setBarHide(context, hide)
        }
    }

    /** A finished download stays in the record after the video is deleted, and is named when it is found again. */
    @Test fun pastDownloadsAreKept() {
        val item = fetch("file", "/movie_180p.mp4")
        assertEquals(State.DONE, item.state)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { DownloadService.delete(context, item, true) }
        waitFor("刪除", 10) { (DownloadStore.get(item.id) == null).takeIf { it } }
        val past = DownloadHistory.items.value.first()
        assertEquals(item.id, past.id)
        assertEquals(item.bytes, past.bytes)
        assertTrue(java.io.File(context.filesDir, "download-history.txt").readLines().last().contains("\"id\":" + item.id))

        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun texts(node: android.view.accessibility.AccessibilityNodeInfo?): String = if (node == null) "" else
            listOfNotNull(node.text).joinToString("") + "\n" + (0 until node.childCount).joinToString("") { texts(node.getChild(it)) }
        fun onScreen(text: String) = waitFor("畫面上的 $text", 30) {
            texts(screen()).takeIf { text in it }
        }
        val intent = android.content.Intent(context, MainActivity::class.java).putExtra(MainActivity.OPEN_DOWNLOADS, true)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            onScreen("下載管理")
            fun find(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? =
                if (node == null || node.text?.toString() == "下載紀錄") node
                else (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it)) }
            generateSequence(waitFor("下載紀錄鈕", 10) { find(screen()) }) { it.parent }
                .first { it.isClickable }.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            onScreen("已不在清單中，點一下開啟網頁")
            screenshot("history")
            // The same video once more: the picker says so, and which quality it was.
            val source = MediaSource(item.url, MediaUrl.FILE, "", "", "test", System.currentTimeMillis())
            scenario.onActivity { it.browser.onDetect(DetectRequest(item.title, item.pageUrl, listOf(source), item.url)) }
            onScreen("這部影片下載過")
            onScreen("✓ 已下載過 " + past.date)
            screenshot("history-picker")
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { DownloadHistory.remove(context, item.id) }
        assertTrue(DownloadHistory.items.value.none { it.id == item.id })
    }

    private fun nodes(): List<android.view.accessibility.AccessibilityNodeInfo> {
        fun all(node: android.view.accessibility.AccessibilityNodeInfo?): List<android.view.accessibility.AccessibilityNodeInfo> =
            if (node == null) emptyList() else listOf(node) + (0 until node.childCount).flatMap { all(node.getChild(it)) }
        return all(screen())
    }

    private fun label(node: android.view.accessibility.AccessibilityNodeInfo) = (node.text ?: node.contentDescription)?.toString().orEmpty()

    private fun tap(text: String) = generateSequence(waitFor("畫面上的 $text", 30) { nodes().firstOrNull { label(it) == text } }) { it.parent }
        .first { it.isClickable }.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)

    /** A file that is no video must not stay, or "continue" would only find it again. */
    @Test fun unplayableFileIsNotKept() {
        val item = fetch("file", "/hls.min.js")
        assertEquals(State.FAILED, item.state)
        assertTrue(item.message, "重新下載" in item.message)
        assertEquals(emptyList<String>(), DownloadService.tempDir(context).list().orEmpty().filter { it.startsWith("${item.id}.") })
        InstrumentationRegistry.getInstrumentation().runOnMainSync { DownloadService.delete(context, item, true) }
    }

    /** Deleted elsewhere = gone; on a card that is not in the phone = not gone. */
    @Test fun onlyDeletedVideosAreGone() {
        val item = fetch("file", "/movie_180p.mp4")
        val uri = Uri.parse(item.uri)
        assertFalse(VideoSaver.isGone(context, uri))
        VideoSaver.delete(context, uri)
        assertTrue(VideoSaver.isGone(context, uri))
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.adoptShellPermissionIdentity(android.Manifest.permission.MANAGE_DOCUMENTS)
        try {
            val card = Uri.parse("content://com.android.externalstorage.documents/tree/1234-ABCD%3AMovies/document/1234-ABCD%3AMovies%2Fa.mp4")
            val problem = runCatching { context.contentResolver.openFileDescriptor(card, "r")?.close() }.exceptionOrNull()
            android.util.Log.i("CARD", "missing card: $problem")
            assertNotNull(problem)
            assertFalse(VideoSaver.isGone(context, card))
        } finally {
            automation.dropShellPermissionIdentity()
        }
    }

    /** The log can be read in the settings and never names a video. */
    @Test fun logIsShownWithoutNames() {
        val item = fetch("file", "/movie_180p.mp4")
        assertEquals(State.DONE, item.state)
        val log = waitFor("Log", 10) { AppLog.read(context).takeIf { "完成" in it && item.logName in it } }
        assertFalse(log, item.title in log || "movie_180p" in log)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.page = Page.SETTINGS }
            waitFor("查看 Log 鈕", 30) {
                nodes().firstOrNull { label(it) == "查看 Log" }
                    ?: null.also { nodes().firstOrNull { it.isScrollable && it.actionList.contains(
                        android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD) }
                        ?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
            }
            tap("查看 Log")
            waitFor("Log 內容", 30) { nodes().firstOrNull { "[" in label(it) && "]" in label(it) } }
            screenshot("log")
        }
    }

    /** The bin next to a video being converted stops that and keeps the video. */
    @Test fun cancellingAConversionKeepsTheVideo() {
        val item = fetch("file", "/movie_180p.mp4")
        assertEquals(State.DONE, item.state)
        ActivityScenario.launch<MainActivity>(android.content.Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.OPEN_DOWNLOADS, true)).use {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                DownloadStore.patch(context, item.id) { it.copy(state = State.RUNNING, converting = true, message = "轉檔中") }
            }
            waitFor("轉檔中", 30) { nodes().firstOrNull { "轉檔中" in label(it) } }
            tap("刪除") // the newest one is the first in the list
            waitFor("說明", 30) { nodes().firstOrNull { "原本的影片會保留" in label(it) } }
            screenshot("cancel-convert")
            tap("取消轉檔")
            waitFor("轉檔取消", 10) { DownloadStore.get(item.id)?.takeIf { it.state == State.DONE && !it.converting } }
            context.contentResolver.openFileDescriptor(Uri.parse(item.uri), "r")!!.close()
        }
    }

    /** Two fingers moving apart on the picture, [shift] = both also moving down by that much. */
    private fun twoFingers(x: Float, y: Float, from: Float, to: Float, shift: Float = 0f) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val start = android.os.SystemClock.uptimeMillis()
        fun send(action: Int, count: Int, distance: Float, down: Float) {
            val properties = Array(count) { android.view.MotionEvent.PointerProperties().apply {
                id = it; toolType = android.view.MotionEvent.TOOL_TYPE_FINGER } }
            val places = Array(count) { android.view.MotionEvent.PointerCoords().apply {
                this.x = x + (if (it == 0) -distance else distance); this.y = y + down; pressure = 1f; size = 1f } }
            val event = android.view.MotionEvent.obtain(start, android.os.SystemClock.uptimeMillis(), action, count, properties, places,
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            automation.injectInputEvent(event, true)
            event.recycle()
        }
        val second = 1 shl android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(android.view.MotionEvent.ACTION_DOWN, 1, from, 0f)
        send(android.view.MotionEvent.ACTION_POINTER_DOWN or second, 2, from, 0f)
        for (i in 1..12) { send(android.view.MotionEvent.ACTION_MOVE, 2, from + (to - from) * i / 12, shift * i / 12); Thread.sleep(16) }
        send(android.view.MotionEvent.ACTION_POINTER_UP or second, 2, to, shift)
        send(android.view.MotionEvent.ACTION_UP, 1, to, shift)
    }

    /** Swiping seeks and changes the video also while the picture is zoomed. */
    @Test fun swipesWorkWhileZoomed() {
        assertEquals(State.DONE, fetch("file", "/movie_180p.mp4").state)
        assertEquals(State.DONE, fetch("hls", "/long/video.m3u8", 240).state)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        withNewestInPlayer { scenario ->
            Thread.sleep(2000)
            var position = 0L
            var video = ""
            var size = 0 to 0
            fun look() = scenario.onActivity {
                position = currentPlayer!!.currentPosition
                video = currentPlayer!!.currentMediaItem!!.localConfiguration!!.uri.toString()
                size = it.window.decorView.width to it.window.decorView.height
            }
            scenario.onActivity { currentPlayer!!.pause(); currentPlayer!!.seekTo(100_000) }
            Thread.sleep(1000)
            look()
            val (w, h) = size
            val first = video
            twoFingers(w / 2f, h * .45f, w * .1f, w * .3f)
            Thread.sleep(500)
            val zoom = currentZoom
            assertTrue("zoom $zoom", zoom > 1.8f)
            screenshot("zoomed")
            // Two fingers move the picture, and nothing else.
            twoFingers(w / 2f, h * .4f, w * .2f, w * .2f, h * .2f)
            Thread.sleep(500)
            look()
            assertEquals(first, video)
            assertEquals(100_000L, position)

            automation.executeShellCommand("input swipe ${w * 3 / 10} ${h * 2 / 5} ${w * 7 / 10} ${h * 2 / 5} 500").close()
            Thread.sleep(2000)
            look()
            // As far as the finger went, exactly as without zoom.
            val distance = PlayerMath.seek(0, w * .4f, 600_000)
            assertEquals("forward", 100_000.0 + distance, position.toDouble(), 1_000.0)
            val forward = position
            automation.executeShellCommand("input swipe ${w * 7 / 10} ${h * 2 / 5} ${w * 3 / 10} ${h * 2 / 5} 500").close()
            Thread.sleep(2000)
            look()
            assertEquals("back", (forward - distance).toDouble(), position.toDouble(), 1_000.0)
            assertEquals(zoom, currentZoom)
            assertEquals(first, video)

            automation.executeShellCommand("input swipe ${w / 2} ${h * 3 / 5} ${w / 2} ${h * 3 / 10} 300").close()
            Thread.sleep(2500)
            look()
            assertTrue("next video", video != first)
            twoFingers(w / 2f, h * .45f, w * .1f, w * .3f)
            Thread.sleep(500)
            assertTrue("zoom $currentZoom", currentZoom > 1.8f)
            automation.executeShellCommand("input swipe ${w / 2} ${h * 3 / 10} ${w / 2} ${h * 3 / 5} 300").close()
            Thread.sleep(2500)
            look()
            assertEquals(first, video)

            // Back in the list, the video on last is pointed out: here the second one.
            automation.executeShellCommand("input swipe ${w / 2} ${h * 3 / 5} ${w / 2} ${h * 3 / 10} 300").close()
            Thread.sleep(2500)
            look()
            val shown = DownloadStore.items.value.first { it.uri == video }
            assertTrue(video != first)
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            fun count(node: android.view.accessibility.AccessibilityNodeInfo?): Int = if (node == null) 0 else
                (if (node.text?.toString() == "剛才播放") 1 else 0) + (0 until node.childCount).sumOf { count(node.getChild(it)) }
            waitFor("清單標示", 20) { count(screen()).takeIf { it == 1 } }
            assertEquals(shown.id, Settings.lastPlayed(context))
            screenshot("last-played")
        }
    }

    /** A bookmark remembers the place on the page, also when the page only gets that long while it loads. */
    @Test fun bookmarkReturnsToItsPlace() {
        val address = url("/tall.html")
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var browser: Browser
                scenario.onActivity { browser = it.browser; browser.open(address) }
                var result = ""
                fun ask(script: String): String {
                    result = ""
                    scenario.onActivity { browser.active!!.webView!!.evaluateJavascript(script) { r -> result = r } }
                    return waitFor("網頁回答", 20) { result.takeIf { it.isNotEmpty() } }
                }
                waitFor("長頁面", 60) { ask("document.documentElement.scrollHeight").toIntOrNull()?.takeIf { it > 5000 } }
                ask("scrollTo(0, 3000)")
                Thread.sleep(500)
                press("加入書籤")
                val saved = waitFor("書籤", 20) { BrowserStore.bookmarks(context).firstOrNull { it.url == address } }
                assertEquals(3000.0, saved.top.toDouble(), 3.0)
                assertEquals("很長的頁面", saved.title)
                assertTrue("${saved.percent}", saved.percent in 40..80)
                screenshot("bookmark-saved")

                scenario.onActivity { it.page = Page.BOOKMARKS }
                Thread.sleep(1000)
                screenshot("bookmarks")
                scenario.onActivity { it.page = Page.BROWSER; browser.open(saved) }
                waitFor("回到位置", 30) { ask("Math.round(scrollY)").toIntOrNull()?.takeIf { kotlin.math.abs(it - 3000) < 4 } }

                // Saving again keeps a name the user gave, and takes the new place.
                BrowserStore.renameBookmark(context, address, "我的名稱")
                // The place is held for a second against the page's own scrolling, which this looks like.
                Thread.sleep(3000)
                ask("scrollTo(0, 500)")
                Thread.sleep(1500)
                assertEquals("500", ask("Math.round(scrollY)"))
                scenario.onActivity { browser.bookmark(browser.active!!) }
                val again = waitFor("新位置", 20) { BrowserStore.bookmarks(context).single { it.url == address }.takeIf { it.top < 600 } }
                assertEquals("我的名稱", again.title)
            }
        } finally {
            BrowserStore.removeBookmark(context, address)
        }
    }

    /** The place is there before the page is complete, and the user's own scrolling has the last word. */
    @Test fun bookmarkDoesNotPullAgainstTheUser() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var browser: Browser
            var size = 0 to 0
            scenario.onActivity {
                browser = it.browser
                size = it.window.decorView.width to it.window.decorView.height
                browser.open(Bookmark(url("/slow.html"), "t", 3000))
            }
            var result = ""
            fun ask(script: String): String {
                result = ""
                scenario.onActivity { browser.active!!.webView!!.evaluateJavascript(script) { r -> result = r } }
                return waitFor("網頁回答", 20) { result.takeIf { it.isNotEmpty() } }
            }
            fun place() = ask("Math.round(scrollY)").toIntOrNull() ?: -1
            waitFor("回到位置", 30) { place().takeIf { kotlin.math.abs(it - 3000) < 4 } }
            assertTrue("already complete", ask("document.readyState") != "\"complete\"")
            val (w, h) = size
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("input swipe ${w / 2} ${h * 7 / 10} ${w / 2} ${h * 4 / 10} 300").close()
            Thread.sleep(3000)
            val chosen = place()
            assertTrue("$chosen", chosen > 3050)
            waitFor("載入完成", 60) { ask("document.readyState").takeIf { it == "\"complete\"" } }
            Thread.sleep(2000)
            assertEquals(chosen.toDouble(), place().toDouble(), 3.0)
        }
    }

    /** Between two pages the tab still has the title of the old one. */
    @Test fun bookmarkHasTheTitleOfItsOwnPage() {
        val address = url("/late-title.html")
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var browser: Browser
                scenario.onActivity { browser = it.browser; browser.open(url("/tall.html")) }
                val tab = browser.active!!
                waitFor("第一頁", 60) { tab.title.takeIf { it == "很長的頁面" } }
                scenario.onActivity { tab.load(address) }
                fun saved() = BrowserStore.bookmarks(context).firstOrNull { it.url == address }
                waitFor("書籤", 60) {
                    scenario.onActivity { browser.bookmark(tab) }
                    Thread.sleep(200)
                    saved()
                }
                assertTrue(saved()!!.title, saved()!!.title != "很長的頁面")
                waitFor("新標題", 60) {
                    scenario.onActivity { browser.bookmark(tab) }
                    Thread.sleep(200)
                    saved()!!.title.takeIf { it == "晚到的標題" }
                }
            }
        } finally {
            for (path in listOf("/late-title.html", "/tall.html")) BrowserStore.removeBookmark(context, url(path))
        }
    }

    @Test fun placeInADeletedVideoIsForgotten() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val item = DownloadStore.add(context, StreamChoice("t", "l", "file", "https://a.test/x.mp4"), "")
            Positions.set(context, item.id, 5_000L)
            assertEquals(5_000L, Positions.get(context, item.id))
            DownloadStore.remove(context, item.id)
            assertEquals(0L, Positions.get(context, item.id))
        }
    }

    /** Muting silences the video at once and stays for the next one, until it is taken back. */
    @Test fun muteStaysForTheNextVideo() {
        val before = Settings.muted(context)
        try {
            Settings.setMuted(context, false)
            assertEquals(State.DONE, fetch("file", "/movie_180p.mp4").state)
            assertEquals(State.DONE, fetch("hls", "/long/video.m3u8", 240).state)
            withNewestInPlayer { scenario ->
                var volume = -1f
                var video = ""
                var size = 0 to 0
                fun look() = scenario.onActivity {
                    volume = currentPlayer!!.volume
                    video = currentPlayer!!.currentMediaItem!!.localConfiguration!!.uri.toString()
                    size = it.window.decorView.width to it.window.decorView.height
                }
                waitFor("播放器", 20) { currentPlayer }
                look()
                assertEquals(1f, volume)
                val first = video
                press("靜音")
                waitFor("靜音") { look(); (volume == 0f).takeIf { it } }
                screenshot("muted")
                val (w, h) = size
                InstrumentationRegistry.getInstrumentation().uiAutomation
                    .executeShellCommand("input swipe ${w / 2} ${h * 3 / 5} ${w / 2} ${h * 3 / 10} 300").close()
                waitFor("下一部", 20) { look(); (video != first).takeIf { it } }
                assertEquals(0f, volume)
                assertTrue(Settings.muted(context))
                press("取消靜音")
                waitFor("取消靜音") { look(); (volume == 1f).takeIf { it } }
                assertTrue(!Settings.muted(context))
            }
        } finally {
            Settings.setMuted(context, before)
        }
    }

    /** The timeline settings take effect in the player. */
    @Test fun timelineSettings() {
        val before = Settings.barThickness(context) to Settings.barOffset(context)
        try {
            Settings.setBar(context, 12f, 120f)
            Settings.setBarClear(context, .5f)
            assertEquals(State.DONE, fetch("file", "/movie_180p.mp4").state)
            withNewestInPlayer { scenario ->
                Thread.sleep(1500)
                scenario.onActivity { currentPlayer!!.pause() }
                Thread.sleep(1000)
                screenshot("bar-player")
                scenario.onActivity {
                    val insets = it.window.decorView.rootWindowInsets
                    assertTrue("status bar", insets.isVisible(android.view.WindowInsets.Type.statusBars()))
                    // A device with real keys has none at all, whatever the app does.
                    val navigation = android.view.WindowInsets.Type.navigationBars()
                    val exists = insets.getInsetsIgnoringVisibility(navigation) != android.graphics.Insets.NONE
                    android.util.Log.i("BARS", "navigation bar exists=$exists visible=" + insets.isVisible(navigation))
                    if (exists) assertTrue("navigation bar", insets.isVisible(navigation))
                }
                press("播放")
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed(); it.page = Page.SETTINGS }
                Thread.sleep(1500)
                InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("input swipe 160 560 160 240 600").close()
                Thread.sleep(1500)
                screenshot("bar-settings")
            }
            Settings.setBar(context, 99f, -5f)
            assertEquals(14f to 0f, Settings.barThickness(context) to Settings.barOffset(context))
        } finally {
            Settings.setBar(context, before.first, before.second)
            Settings.setBarClear(context, 0f)
        }
    }

    /** A film of realistic size: short clips fit into the player's buffer and hide a starving player. */
    @Test fun longVideoKeepsPlaying() {
        val item = fetch("hls", "/long/video.m3u8", 240)
        assertEquals(item.message, State.DONE, item.state)
        val sound = secondsOfSound(Uri.parse(item.uri))
        assertTrue("sound for $sound s", sound > 598)
        withNewestInPlayer { scenario ->
            assertRuns(scenario, "start")
            scenario.onActivity { currentPlayer!!.seekTo(300_000) }
            assertRuns(scenario, "middle")
            fun wanted(): Boolean { var p = false; scenario.onActivity { p = currentPlayer!!.playWhenReady }; return p }
            press("暫停")
            waitFor("暫停") { (!wanted()).takeIf { it } }
            press("播放")
            waitFor("播放") { wanted().takeIf { it } }
        }
    }

    /** Files of version 1.0.4 and before have their sound in packets; opening one repairs it. */
    @Test fun oldDownloadIsRepaired() {
        Remuxer.keepPackets = true
        val old = try { fetch("hls", "/long/video.m3u8", 240) } finally { Remuxer.keepPackets = false }
        assertEquals(old.message, State.DONE, old.state)
        assertTrue(Remuxer.needsRepair(context, Uri.parse(old.uri)))
        withNewestInPlayer {
            val fixed = waitFor("修復", 180) { DownloadStore.get(old.id)!!.takeIf { it.uri != old.uri && it.state == State.DONE } }
            assertEquals("已修復", fixed.message)
            assertTrue(!Remuxer.needsRepair(context, Uri.parse(fixed.uri)))
            assertTrue(secondsOfSound(Uri.parse(fixed.uri)) > 598)
        }
        withNewestInPlayer { assertRuns(it, "repaired") }
    }
}
