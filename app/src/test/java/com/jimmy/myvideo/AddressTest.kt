package com.jimmy.myvideo

import org.junit.Assert.*
import org.junit.Test

class AddressTest {
    @Test fun wordsAreGoogled() {
        assertEquals("https://www.google.com/search?q=%E8%B2%93+%E5%BD%B1%E7%89%87", BrowserAddress.navigateInput(" 貓 影片 "))
        assertEquals("https://www.google.com/search?q=3.14", BrowserAddress.navigateInput("3.14"))
        assertEquals("https://www.google.com/search?q=what+is+a.b", BrowserAddress.navigateInput("what is a.b"))
        assertTrue(BrowserAddress.googleSearch("a", true).endsWith("&tbm=vid"))
    }

    @Test fun addressesAreOpened() {
        assertEquals("https://vimeo.com/1", BrowserAddress.navigateInput("vimeo.com/1"))
        assertEquals("http://a.b/c?d=e|f", BrowserAddress.navigateInput("http://a.b/c?d=e|f"))
        assertNull(BrowserAddress.navigateInput("javascript:alert(1)"))
        assertNull(BrowserAddress.navigateInput("file:///sdcard/a"))
        assertNull(BrowserAddress.navigateInput("  "))
        assertFalse(BrowserAddress.isWebUrl("https://user@host/"))
    }

    @Test fun sharedLinkIsFound() =
        assertEquals("https://a.com/v?x=1", BrowserAddress.firstLink("看這個 https://a.com/v?x=1 很好看"))

    @Test fun sharedLinkEndsAtChinesePunctuation() {
        assertEquals("https://a.com/v/1", BrowserAddress.firstLink("好看 https://a.com/v/1，快來看"))
        assertEquals("https://a.com/v/1", BrowserAddress.firstLink("（https://a.com/v/1）"))
        assertEquals("https://a.com/wiki/貓", BrowserAddress.firstLink("https://a.com/wiki/貓。"))
    }

    @Test fun cookiesThatCannotBeSentAreLeftOut() =
        assertEquals(listOf("a=1", "b=x=y"), Http.cookies("a=1; name=中文; b=x=y; 名=1; broken", "a.com").map { it.name + "=" + it.value })

    @Test fun downloadedBefore() {
        fun same(a: String, b: String) = PastDownload.sameAddress("https://a.com/$a", "https://a.com/$b")
        assertTrue(same("v.mp4?token=1&e=5", "v.mp4?token=2&e=6"))
        assertTrue(same("play.php?id=1&sig=x", "play.php?sig=y&ID=1#t"))
        assertFalse(same("play.php?id=1", "play.php?id=2"))
        assertFalse(same("play.php?id=1", "play.php"))
        assertFalse(same("v1.mp4", "v2.mp4"))
        assertTrue(same("p?url=https%3A%2F%2Fb.com%2Fv.m3u8%3Fk%3D1", "p?url=https%3A%2F%2Fb.com%2Fv.m3u8%3Fk%3D2"))
        assertFalse(same("p?url=https%3A%2F%2Fb.com%2Fv.m3u8%3Fk%3D1", "p?url=https%3A%2F%2Fb.com%2Fw.m3u8%3Fk%3D1"))
    }

    @Test fun addressesInPlaylists() {
        val base = "https://a.com/v/list.m3u8?k=1#t"
        for ((relative, whole) in listOf("seg{1}.ts" to "v/seg%7B1%7D.ts", "a^b.ts" to "v/a%5Eb.ts", "100%.ts" to "v/100%.ts",
            "a b.ts" to "v/a%20b.ts", "../x.ts?q=1" to "x.ts?q=1", "/y.ts" to "y.ts", "?k=2" to "v/list.m3u8?k=2"))
            assertEquals("https://a.com/$whole", Hls.resolve(base, relative))
        assertEquals("https://b.com/x.ts", Hls.resolve(base, "//b.com/x.ts"))
        assertEquals("https://a.com/%7Bid%7D/x.ts", Hls.resolve("https://a.com/{id}/l.m3u8", "x.ts"))
        assertThrows(java.io.IOException::class.java) { Hls.resolve(base, "part:1.ts") }
    }

    @Test fun serverSaysHowLongToWait() {
        assertEquals(12L, Http.waitSeconds(" 12 "))
        assertEquals(60L, Http.waitSeconds("3600"))
        val now = 1_445_412_480_000L // Wed, 21 Oct 2015 07:28:00 GMT
        assertEquals(30L, Http.waitSeconds("Wed, 21 Oct 2015 07:28:30 GMT", now))
        for (bad in listOf(null, "", "-5", "soon", "Wed, 21 Oct 2015 07:27:00 GMT")) assertEquals(0L, Http.waitSeconds(bad, now))
    }

    @Test fun mainSoundIsChosen() {
        fun sound(id: String, rate: Int, inside: String) = "<AdaptationSet mimeType=\"audio/mp4\">$inside" +
            "<Representation id=\"$id\" bandwidth=\"$rate\"><BaseURL>$id.mp4</BaseURL></Representation></AdaptationSet>"
        fun best(vararg sounds: String) = Dash.parse("<MPD mediaPresentationDuration=\"PT9S\"><Period><AdaptationSet mimeType=\"video/mp4\">" +
            "<Representation id=\"v\" bandwidth=\"9\"><BaseURL>v.mp4</BaseURL></Representation></AdaptationSet>" +
            sounds.joinToString("") + "</Period></MPD>", "https://a.com/m.mpd").bestAudio?.id
        val comment = sound("comment", 192, "<Role value=\"commentary\"/>")
        assertEquals("main", best(comment, sound("main", 128, "<Role value=\"main\"/>"), sound("low", 64, "<Role value=\"main\"/>")))
        assertEquals("plain", best(comment, sound("plain", 128, "")))
        assertEquals("comment", best(comment))
    }

    @Test fun shortenedConversionIsNoticed() {
        assertTrue(MediaCheck.cutShort(600.0, 300.0))
        assertFalse(MediaCheck.cutShort(600.0, 598.0))
        assertFalse(MediaCheck.cutShort(5.0, 4.0))
        assertFalse(MediaCheck.cutShort(0.0, 300.0))
        assertFalse(MediaCheck.cutShort(600.0, 0.0))
    }

    @Test fun bookmarksKeepTheirPlace() {
        val page = Bookmark("https://a.com/x", "好片", 1200, 35, 1_700_000_000_000)
        assertEquals(page, Bookmark.fromJson(page.toJson()))
        assertTrue(page.detail, page.detail.startsWith("a.com · 看到 35% · 2023/11/1"))
        // As versions up to 1.0.19 saved them.
        assertTrue(Bookmark.fromJson(page.copy(named = true).toJson()).named)
        // Version 21 let the user rename them, but did not write that down.
        assertTrue(Bookmark.fromJson(page.toJson().apply { remove("named") }).named)
        val old = Bookmark.fromJson(org.json.JSONObject("{\"url\":\"https://a.com/x\",\"title\":\"t\"}"))
        assertEquals(Bookmark("https://a.com/x", "t"), old)
        assertEquals("a.com", old.detail)
        assertTrue(page.matches(" 好 ") && page.matches("A.COM") && page.matches("") && !page.matches("b.com"))
    }

    @Test fun storageOfPickedFolder() {
        assertNull(VideoSaver.volume("primary:Movies"))
        assertNull(VideoSaver.volume("home:"))
        assertEquals("/storage/1234-ABCD", VideoSaver.volume("1234-ABCD:Movies/a"))
    }

    @Test fun mediaKinds() {
        assertEquals("hls", MediaUrl.kind("https://a.com/x/master.m3u8?token=1"))
        assertEquals("dash", MediaUrl.kind("https://a.com/x/manifest.mpd"))
        assertEquals("file", MediaUrl.kind("https://a.com/movie_720p.mp4?e=1"))
        assertEquals("hls", MediaUrl.kind("https://a.com/proxy?url=https%3A%2F%2Fb.com%2Fv.m3u8%3Fk%3D1"))
        for (no in listOf("https://a.com/seg-1.ts", "https://a.com/seg-1.mp4", "https://a.com/init.mp4",
            "https://a.com/chunk_12.webm", "https://a.com/a.m4s", "https://a.com/log?page=watch.mp4",
            "blob:https://a.com/1", "https://a.com/poster.mp4.jpg", "https://a.com/"))
            assertNull(no, MediaUrl.kind(no))
        assertEquals("file", MediaUrl.kind("https://a.com/partners.mp4"))
        assertEquals("hls", MediaUrl.kindOfMime("application/vnd.apple.mpegurl; charset=utf-8"))
    }

    @Test fun titles() {
        assertEquals("a b c", VideoTitle.clean(" a/b\n: c. "))
        assertEquals("好片", VideoTitle.choose(listOf("首頁", "", "好片"), "https://a.com/"))
        assertEquals("a.com 影片", VideoTitle.choose(listOf("X"), "https://www.a.com/"))
        assertTrue(VideoTitle.clean("😀".repeat(80)).let { it.length <= 78 && !it.last().isHighSurrogate() })
    }

    @Test fun adFilter() {
        assertTrue(AdFilter.blocks("ads.adsterra.com"))
        assertFalse(AdFilter.blocks("notadsterra.com"))
        assertFalse(AdFilter.blocks("example.com"))
    }

    @Test fun adListInTheApp() {
        assertFalse(AdFilter.blocks("region1.google-analytics.com"))
        AdFilter.load(java.io.File("src/main/assets/adhosts.bin").inputStream())
        for (ad in listOf("ads.doubleclick.net", "cdn.taboola.com", "a.exoclick.com", "region1.google-analytics.com", "www.googletagmanager.com", "a50.g2.akamai.net", "x.A50.g2.akamai.net."))
            assertTrue(ad, AdFilter.blocks(ad))
        for (site in listOf("www.google.com", "accounts.google.com", "vimeo.com", "player.vimeo.com", "cdn.jsdelivr.net",
            "g2.akamai.net", "imasdk.googleapis.com", "video.twimg.com", "archive.org", "localhost", "127.0.0.1", ""))
            assertFalse(site, AdFilter.blocks(site))
        assertFalse(AdFilter.blocks(null))
    }

    @Test fun adSites() {
        assertEquals("example.com", AdFilter.site("a.b.Example.com"))
        assertEquals("example.com.tw", AdFilter.site("www.example.com.tw"))
        assertEquals("127.0.0.1", AdFilter.site("127.0.0.1"))
        // Short names are sites of their own, not a kind of ending.
        for (host in listOf("abc.tv", "www.abc.tv", "cdn.www.abc.tv")) assertEquals("abc.tv", AdFilter.site(host))
        assertEquals("bbc.co.uk", AdFilter.site("www.bbc.co.uk"))
        assertTrue(PopupFilter.allows("www.abc.tv", "abc.tv"))
        assertFalse(PopupFilter.allows("one.com.tw", "two.com.tw"))
        assertTrue(AdFilter.allowed("m.example.com", setOf("example.com")))
        assertFalse(AdFilter.allowed("example.org", setOf("example.com")))
    }

    @Test fun newWindows() {
        assertTrue(PopupFilter.allows("www.example.com", "m.example.com"))
        assertTrue(PopupFilter.allows("example.com", "accounts.google.com"))
        assertTrue(PopupFilter.allows("www.google.com.tw", "example.com"))
        assertFalse(PopupFilter.allows("example.com", "other.com"))
        assertFalse(PopupFilter.allows("example.com", "notfacebook.com"))
        assertFalse(PopupFilter.allows("notgoogle.com", "other.com"))
        assertFalse(PopupFilter.allows("google.evil.com", "other.com"))
    }

    @Test fun fileTypeFromContent() {
        fun type(name: String) = MediaUrl.realExtension(java.io.File("src/androidTest/assets/site/$name"))
        assertEquals("mp4", type("movie_180p.mp4"))
        assertEquals("ts", type("ts/v0.ts"))
        assertEquals("webm", type("vp9/v.webm"))
        assertNull(type("mask/p0.png"))
    }

    @Test fun playerGestures() {
        assertEquals(16_500L, PlayerMath.seek(10_000, 100f, 60_000))
        assertEquals(60_000L, PlayerMath.seek(59_000, 100f, 60_000))
        assertEquals(-1, PlayerMath.side(10f, 300f))
        assertEquals(0, PlayerMath.side(150f, 300f))
        assertTrue(PlayerMath.pauses(500f, 1000f, 850f..950f, 50f))
        // Below, above and between: near the timeline nothing pauses, wherever it was put.
        assertFalse(PlayerMath.pauses(980f, 1000f, 850f..950f, 50f))
        assertFalse(PlayerMath.pauses(820f, 1000f, 850f..950f, 50f))
        assertFalse(PlayerMath.pauses(560f, 1000f, 600f..700f, 50f))
        assertFalse(PlayerMath.pauses(100f, 1000f, null, 50f))
        assertEquals(30_000L, PlayerMath.resume(30_000, 60_000))
        assertEquals(0L, PlayerMath.resume(59_000, 60_000))
    }

    @Test fun aacPacketsAreTakenApart() {
        fun frame(body: Int): ByteArray {
            val size = body + 7
            return byteArrayOf(0xff.toByte(), 0xf1.toByte(), 0x4c, (0x80 or (size shr 11)).toByte(),
                (size shr 3).toByte(), ((size and 7 shl 5) or 0x1f).toByte(), 0xfc.toByte()) + ByteArray(body) { 5 }
        }
        val packet = frame(300) + frame(20) + frame(1000)
        val found = Adts.frames(java.nio.ByteBuffer.wrap(packet), packet.size)!!
        assertEquals(listOf(7 to 300, 314 to 20, 341 to 1000), found.map { it.offset to it.size })
        assertTrue(found.all { it.sampleRate == 48000 })
        // Ordinary AAC samples and cut-off packets stay as they are.
        assertNull(Adts.frames(java.nio.ByteBuffer.wrap(ByteArray(300) { 33 }), 300))
        assertNull(Adts.frames(java.nio.ByteBuffer.wrap(packet), packet.size - 1))
    }

    @Test fun pastDownloadIsRecognized() {
        val old = PastDownload(1_700_000_000_000_123, "片名", "720P", "https://a.example/v.m3u8?t=1", "", "https://site.example/w#x", 5, 9)
        assertEquals(old, PastDownload.fromJson(old.toJson()))
        assertTrue(old.isFrom("https://site.example/w", "片名"))
        assertFalse(old.isFrom("https://site.example/w", "另一部"))
        assertFalse(old.copy(pageUrl = "").isFrom("", "片名"))
    }

    @Test fun failedDownloadCanReturnToSourceAndBeReplaced() {
        val base = DownloadRecord(10L, "t", "720P", MediaUrl.HLS, "https://cdn.example/v/1.m3u8?exp=1",
            referer = "https://ref.example/watch?id=1", pageUrl = "https://site.example/video/1")
        assertEquals("https://site.example/video/1", base.sourcePage)
        assertEquals("https://ref.example/watch?id=1", base.copy(pageUrl = "").sourcePage)
        assertEquals("https://ref.example/watch?id=1", base.copy(pageUrl = "about:blank").sourcePage)
        assertEquals("https://www.youtube.com/watch?v=abc",
            base.copy(kind = MediaUrl.YT, url = "https://www.youtube.com/watch?v=abc", pageUrl = "", referer = "").sourcePage)
        assertEquals("", base.copy(kind = MediaUrl.HLS, url = "not-a-url", pageUrl = "", referer = "about:blank").sourcePage)

        assertTrue(DownloadStore.samePage("https://www.example.com/v/1/#top", "https://m.example.com/v/1"))
        assertTrue(DownloadStore.samePage("https://example.com/watch?v=1", "https://www.example.com/watch?v=1#t=5"))
        assertFalse(DownloadStore.samePage("https://example.com/v/1", "https://example.com/v/2"))
        assertFalse(DownloadStore.samePage("https://example.com/watch?v=1", "https://example.com/watch?v=2"))
        assertFalse(DownloadStore.samePage("about:blank", "about:blank"))

        val failedSamePage = base.copy(id = 1L, state = State.FAILED)
        val failedSameStream = base.copy(id = 2L, state = State.FAILED, pageUrl = "https://other.example/p",
            url = "https://cdn.example/v/1.m3u8?exp=9")
        val doneSamePage = base.copy(id = 3L, state = State.DONE)
        val runningSamePage = base.copy(id = 4L, state = State.RUNNING)
        val pausedSamePage = base.copy(id = 5L, state = State.PAUSED)
        val failedOtherPage = base.copy(id = 6L, state = State.FAILED, pageUrl = "https://other.example/x",
            url = "https://cdn.example/v/other.m3u8")
        val all = listOf(failedSamePage, failedSameStream, doneSamePage, runningSamePage, pausedSamePage, failedOtherPage)

        val differentQuality = StreamChoice("t", "480P", MediaUrl.HLS, "https://cdn.example/v/1-480.m3u8")
        assertEquals(listOf(1L),
            DownloadStore.failedToReplace(all, differentQuality, "https://m.site.example/video/1/#play", fromId = 1L).map { it.id })
        assertTrue(DownloadStore.failedToReplace(all, differentQuality, "https://site.example/video/2", fromId = 1L).isEmpty())

        val renewedSameStream = StreamChoice("t", "720P", MediaUrl.HLS, "https://cdn.example/v/1.m3u8?exp=999")
        assertEquals(listOf(1L, 2L),
            DownloadStore.failedToReplace(all, renewedSameStream, "https://unrelated.example/page", fromId = null).map { it.id })
        assertEquals(listOf(1L, 2L),
            DownloadStore.failedToReplace(all, renewedSameStream, "https://m.site.example/video/1/", fromId = 1L).map { it.id })
        assertEquals(listOf(1L, 2L),
            DownloadStore.failedToReplace(all, renewedSameStream, "https://site.example/video/1", fromId = 3L).map { it.id })
    }
}
