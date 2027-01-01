package com.jimmy.myvideo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random

/** The download engine against a real local web server. */
class FetcherTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val limit: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)
    private val server = MockWebServer()
    private val hits = ConcurrentLinkedQueue<String>()
    private val base get() = server.url("/").toString().removeSuffix("/")
    private val movie = Random(1).nextBytes(900_000)
    private fun piece(i: Int) = Random(i).nextBytes(10_000 + i)
    @Volatile private var broken = false
    /** The first so many requests for every address end without an answer. */
    @Volatile private var dropped = 0
    private val tries = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Every answer has another ETag. */
    @Volatile private var nervous = false
    @Volatile private var custom: ((RecordedRequest) -> MockResponse?)? = null

    private fun reply(code: Int, data: ByteArray = ByteArray(0), type: String = "video/mp4") =
        MockResponse().setResponseCode(code).setHeader("Content-Type", type).setBody(Buffer().write(data))

    private fun answer(x: RecordedRequest): MockResponse {
        val path = x.path!!
        val range = x.getHeader("Range")
        hits += path + " " + (range ?: "")
        custom?.invoke(x)?.let { return it }
        val from = range?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
        return when {
            tries.merge(path, 1, Int::plus)!! <= (if (path == "/list.m3u8") minOf(dropped, dropped / 2 + 1) else dropped) ->
                refusal?.clone() ?: MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            x.getHeader("Referer") != "https://site.test/watch" -> reply(403)
            path == "/html.mp4" -> reply(200, "<html>".toByteArray(), "text/html")
            path == "/movie.mp4" -> if (from >= movie.size)
                reply(416).setHeader("Content-Range", "bytes */" + movie.size)
            else {
                // Sends at most 300 kB per answer, like some video servers do.
                val to = minOf(movie.size, from + 300_000)
                reply(206, movie.copyOfRange(from, to)).setHeader("Content-Range", "bytes $from-${to - 1}/${movie.size}")
            }
            path == "/open.mp4" || path == "/open-plain.mp4" -> if (from >= movie.size)
                reply(416).apply { if (path == "/open.mp4") setHeader("Content-Range", "bytes */" + movie.size) }
            else {
                val to = minOf(movie.size, from + 300_000)
                reply(206, movie.copyOfRange(from, to)).setHeader("Content-Range", "bytes $from-${to - 1}/*")
            }
            path == "/open-empty.mp4" -> {
                val to = minOf(movie.size, from + 300_000)
                reply(206, movie.copyOfRange(from, to)).setHeader("Content-Range", "bytes $from-${maxOf(from, to - 1)}/*")
            }
            path == "/versions.mp4" -> {
                val to = minOf(movie.size, from + 300_000)
                reply(206, movie.copyOfRange(from, to)).setHeader("Content-Range", "bytes $from-${to - 1}/${movie.size}")
                    .setHeader("ETag", if (nervous) "\"${hits.size}\"" else "\"new\"")
            }
            path == "/web.m3u8" -> reply(200, "#EXTM3U\n#EXTINF:2,\np0.ts\n#EXTINF:2,\nweb.ts\n#EXT-X-ENDLIST".toByteArray())
            path == "/web.ts" -> reply(200, "\n<!DOCTYPE HTML><p>expired".toByteArray(), "video/mp2t")
            path.startsWith("/stuck") -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            path == "/norange.mp4" -> reply(200, movie)
            path == "/list.m3u8" -> reply(200, ("#EXTM3U\n" + (0 until 12).joinToString("") {
                (if (it == 8) "#EXT-X-DISCONTINUITY\n" else "") + "#EXTINF:2,\np$it.ts\n" } + "#EXT-X-ENDLIST").toByteArray())
            path.startsWith("/p") -> {
                val i = path.removePrefix("/p").removeSuffix(".ts").toInt()
                if (broken && i >= 5) reply(404) else reply(200, piece(i))
            }
            else -> reply(404)
        }
    }

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request)
        }
        server.start()
    }

    @After fun stop() = server.shutdown()

    private fun fetch(kind: String, path: String, progress: (Double, Long) -> Unit = { _, _ -> }): Fetched {
        val item = DownloadRecord(7, "t", "", kind, base + path, referer = "https://site.test/watch")
        return runBlocking {
            Fetcher(folder.root, item, OkHttpClient(),
                { Http.text(it, item.referer, "", "") }, progress).fetch()
        }
    }

    @Test fun fileInChunks() {
        assertArrayEquals(movie, fetch("file", "/movie.mp4").video.single().readBytes())
        assertEquals(3, hits.size)
    }

    @Test fun fileOfUnknownLengthIsFetchedToTheEnd() {
        for (path in listOf("/open.mp4", "/open-plain.mp4", "/open-empty.mp4")) {
            hits.clear()
            Fetcher.deleteAll(folder.root, 7)
            assertArrayEquals(path, movie, fetch("file", path).video.single().readBytes())
            assertEquals(path, 4, hits.size)
        }
    }

    @Test fun leftoversBelongToNoEntry() {
        for (name in listOf("7.v0", "7.v0.ok", "8.state", "note.txt")) File(folder.root, name).writeText("x")
        assertEquals(listOf("8.state"), Fetcher.leftovers(folder.root, setOf(7L)).map { it.name })
        assertTrue(Fetcher.leftovers(File(folder.root, "missing"), emptySet()).isEmpty())
    }

    @Test fun fileContinuesWhereItStopped() {
        File(folder.root, "7.v0").writeBytes(movie.copyOf(650_000))
        assertArrayEquals(movie, fetch("file", "/movie.mp4").video.single().readBytes())
        assertEquals(listOf("/movie.mp4 bytes=650000-"), hits.toList())
    }

    @Test fun changedFileStartsAgain() {
        for ((version, starts) in listOf("900000\n\n\"old\"" to 0, "800000\n\n\"new\"" to 0, "900000\n\n\"new\"" to 650_000)) {
            hits.clear()
            Fetcher.deleteAll(folder.root, 7)
            File(folder.root, "7.v0").writeBytes(if (starts > 0) movie.copyOf(650_000) else ByteArray(650_000))
            File(folder.root, "7.v0.version").writeText(version)
            assertArrayEquals(version, movie, fetch("file", "/versions.mp4").video.single().readBytes())
            assertEquals(version, starts == 0, hits.any { it.endsWith("bytes=0-") })
        }
    }

    @Test fun alwaysChangingMarksDoNotStopADownload() {
        nervous = true
        assertArrayEquals(movie, fetch("file", "/versions.mp4").video.single().readBytes())
    }

    private fun fetchWhileDropping(path: String, kind: String, drops: Int, wait: suspend () -> Boolean): Fetched {
        dropped = drops
        tries.clear()
        val item = DownloadRecord(7, "t", "", kind, base + path, referer = "https://site.test/watch")
        return runBlocking {
            Fetcher(folder.root, item, OkHttpClient(),
                { Http.text(it, item.referer, "", "") }, { _, _ -> }, wait, 1L).fetch()
        }
    }

    @Test fun shortOutageIsSurvived() {
        val done = fetchWhileDropping("/list.m3u8", "hls", 5) { false }
        assertArrayEquals((0 until 12).map(::piece).reduce { a, b -> a + b }, done.video[0].readBytes() + done.video[1].readBytes())
    }

    /** So many requests for every address are answered with this. */
    @Volatile private var refusal: MockResponse? = null

    @Test fun busyServerIsAskedAgain() {
        for ((code, times) in listOf(429 to 5, 503 to 5, 500 to 2)) {
            Fetcher.deleteAll(folder.root, 7)
            refusal = reply(code)
            assertEquals("$code", 2, fetchWhileDropping("/list.m3u8", "hls", times) { false }.video.size)
        }
        // The server says how long to wait.
        Fetcher.deleteAll(folder.root, 7)
        refusal = reply(429).setHeader("Retry-After", "1")
        val start = System.nanoTime()
        fetchWhileDropping("/list.m3u8", "hls", 1) { false }
        assertTrue(System.nanoTime() - start > 1_900_000_000L)
    }

    @Test fun refusedPlaylistIsNotAskedForAgain() {
        for (code in listOf(403, 404)) {
            refusal = reply(code)
            hits.clear()
            assertThrows(IOException::class.java) { fetchWhileDropping("/list.m3u8", "hls", 9) { false } }
            assertEquals(1, hits.size)
        }
    }

    @Test fun playlistIsAskedForAgainAfterATimeout() {
        var asked = 0
        val item = DownloadRecord(7, "t", "", "hls", "$base/list.m3u8", referer = "https://site.test/watch")
        fun fetch(fails: Int) = runBlocking {
            asked = 0
            Fetcher(folder.root, item, OkHttpClient(), {
                if (asked++ < fails) throw java.net.SocketTimeoutException("timeout") else Http.text(it, item.referer, "", "")
            }, { _, _ -> }, { false }, 1L).fetch()
        }
        assertEquals(2, fetch(3).video.size)
        assertThrows(IOException::class.java) { fetch(99) }
        assertEquals(4, asked)
    }

    @Test fun waitsWhileThePhoneHasNoNetwork() {
        for ((kind, path) in listOf("hls" to "/list.m3u8", "file" to "/movie.mp4")) {
            Fetcher.deleteAll(folder.root, 7)
            var waited = 0
            val done = fetchWhileDropping(path, kind, Int.MAX_VALUE) { waited++; if (waited > 20) dropped = 0; true }
            assertTrue(waited > 20)
            if (kind == "file") assertArrayEquals(movie, done.video.single().readBytes()) else assertEquals(2, done.video.size)
        }
    }

    @Test fun progressIsReplacedInOneStep() {
        broken = true
        assertThrows(IOException::class.java) { fetch("hls", "/list.m3u8") }
        // The app was ended while the next state was being written.
        File(folder.root, "7.state.new").writeText("{\"sig")
        broken = false
        hits.clear()
        fetch("hls", "/list.m3u8")
        assertFalse(hits.any { it.startsWith("/p0.ts") })
    }

    @Test fun webPageIsNotAPiece() {
        val e = assertThrows(IOException::class.java) { fetch("hls", "/web.m3u8") }
        assertTrue(e.message, e.message!!.startsWith("第 2/2 段") && e.message!!.contains("網頁"))
    }

    @Test fun fileWithoutRangeSupportStartsAgain() {
        File(folder.root, "7.v0").writeBytes(ByteArray(1000))
        assertArrayEquals(movie, fetch("file", "/norange.mp4").video.single().readBytes())
    }

    @Test fun webPageIsNotAVideo() {
        val e = assertThrows(IOException::class.java) { fetch("file", "/html.mp4") }
        assertTrue(e.message!!.contains("網頁"))
    }

    @Test fun streamKeepsOrderAndParts() {
        val done = fetch("hls", "/list.m3u8")
        assertArrayEquals((0 until 8).map(::piece).reduce { a, b -> a + b }, done.video[0].readBytes())
        assertArrayEquals((8 until 12).map(::piece).reduce { a, b -> a + b }, done.video[1].readBytes())
        assertFalse(done.fragmented)
        assertTrue(folder.root.list()!!.none { it.contains("piece") })
    }

    @Test fun streamContinuesAfterFailure() {
        broken = true
        val e = assertThrows(IOException::class.java) { fetch("hls", "/list.m3u8") }
        assertTrue(e.message, e.message!!.startsWith("第 6/12 段") && e.message!!.contains("404"))
        broken = false
        hits.clear()
        val done = fetch("hls", "/list.m3u8")
        assertArrayEquals((0 until 12).map(::piece).reduce { a, b -> a + b }, done.video[0].readBytes() + done.video[1].readBytes())
        assertFalse("already downloaded pieces are kept", hits.any { it.startsWith("/p0.ts") })
    }

    @Test fun pausedStreamContinues() {
        assertThrows(CancellationException::class.java) {
            fetch("hls", "/list.m3u8") { d, _ -> if (d > 0) throw CancellationException("pause") }
        }
        val done = fetch("hls", "/list.m3u8")
        assertArrayEquals((0 until 12).map(::piece).reduce { a, b -> a + b }, done.video[0].readBytes() + done.video[1].readBytes())
    }

    @Test fun pauseDoesNotWaitForAStuckServer() = runBlocking {
        for ((kind, path) in listOf("file" to "/stuck.mp4", "hls" to "/stuck.m3u8", "hls" to "/stuck-pieces")) {
            val item = DownloadRecord(7, "t", "", kind, base + path, referer = "https://site.test/watch")
            val job = launch(Dispatchers.IO) {
                Fetcher(folder.root, item, OkHttpClient(), {
                    if (path == "/stuck-pieces") Http.Page(it, "#EXTM3U\n#EXTINF:2,\nstuck0.ts\n#EXT-X-ENDLIST")
                    else Http.text(it, item.referer, "", "")
                }, { _, _ -> }).fetch()
            }
            delay(500)
            val from = System.nanoTime()
            job.cancelAndJoin()
            assertTrue(path, System.nanoTime() - from < 2_000_000_000L)
        }
    }

    private fun fetchFast(path: String, progress: (Double, Long) -> Unit = { _, _ -> }): Fetched {
        val item = DownloadRecord(7, "t", "", "hls", base + path, referer = "https://site.test/watch")
        return runBlocking {
            Fetcher(folder.root, item, OkHttpClient(),
                { Http.text(it, item.referer, "", "") }, progress, { false }, 1L).fetch()
        }
    }

    private fun playlist(count: Int, init: String? = null) =
        ("#EXTM3U\n" + (init?.let { "#EXT-X-MAP:URI=\"$it\"\n" }.orEmpty()) +
            (0 until count).joinToString("") { "#EXTINF:2,\np$it.ts\n" } + "#EXT-X-ENDLIST").toByteArray()

    @Test fun transientPiece404RecoversOnRetry() {
        val seen = java.util.concurrent.ConcurrentHashMap<String, Int>()
        custom = { req ->
            when (val p = req.path!!) {
                "/s25.m3u8" -> reply(200, playlist(25))
                "/p5.ts" -> if (seen.merge(p, 1, Int::plus)!! <= 2) reply(404) else reply(200, piece(5))
                else -> null
            }
        }
        val done = fetchFast("/s25.m3u8")
        assertEquals(0, done.skipped)
        assertEquals(1, done.video.size)
        assertEquals(3, seen["/p5.ts"])
        assertArrayEquals((0 until 25).map(::piece).reduce { a, b -> a + b }, done.video.single().readBytes())
    }

    @Test fun isolatedPiece404IsSkippedAndSplitsMuxedStream() {
        val missing = setOf("/p0.ts", "/p5.ts")
        custom = { req ->
            when (val p = req.path!!) {
                "/s100.m3u8" -> reply(200, playlist(100))
                in missing -> reply(404)
                else -> null
            }
        }
        val done = fetchFast("/s100.m3u8")
        assertEquals(2, done.skipped)
        assertEquals(2, done.video.size)
        assertArrayEquals((1..4).map(::piece).reduce { a, b -> a + b }, done.video[0].readBytes())
        assertArrayEquals((6 until 100).map(::piece).reduce { a, b -> a + b }, done.video[1].readBytes())
    }

    @Test fun tooManyConsecutivePiece404sAbort() {
        val missing = setOf("/p5.ts", "/p6.ts", "/p7.ts", "/p8.ts")
        custom = { req ->
            when (req.path!!) {
                "/s200.m3u8" -> reply(200, playlist(200))
                in missing -> reply(404)
                else -> null
            }
        }
        val e = assertThrows(IOException::class.java) { fetchFast("/s200.m3u8") }
        assertTrue(e.message, e.message!!.contains("404"))
    }

    @Test fun tooManyTotalPiece404sAbort() {
        val missing = setOf("/p5.ts", "/p20.ts")
        custom = { req ->
            when (req.path!!) {
                "/s50.m3u8" -> reply(200, playlist(50))
                in missing -> reply(404)
                else -> null
            }
        }
        val e = assertThrows(IOException::class.java) { fetchFast("/s50.m3u8") }
        assertTrue(e.message, e.message!!.startsWith("第 21/50 段") && e.message!!.contains("404"))
    }

    @Test fun fragmentedInitSegment404IsNeverSkipped() {
        custom = { req ->
            when (req.path!!) {
                "/frag.m3u8" -> reply(200, playlist(50, init = "init.mp4"))
                "/init.mp4" -> reply(404)
                else -> null
            }
        }
        val e = assertThrows(IOException::class.java) { fetchFast("/frag.m3u8") }
        assertTrue(e.message, e.message!!.startsWith("第 1/51 段") && e.message!!.contains("404"))
    }

    @Test fun resumeAfterSkippedSegmentKeepsSplitClean() {
        var delayed = false
        custom = { req ->
            when (req.path!!) {
                "/s60.m3u8" -> reply(200, playlist(60))
                "/p5.ts" -> reply(404)
                "/p10.ts" -> {
                    if (!delayed) { delayed = true; Thread.sleep(600) }
                    reply(200, piece(10))
                }
                else -> null
            }
        }
        assertThrows(CancellationException::class.java) {
            fetchFast("/s60.m3u8") { d, _ -> if (d >= 10.0 / 60.0) throw CancellationException("pause") }
        }
        hits.clear()
        val done = fetchFast("/s60.m3u8")
        assertEquals(1, done.skipped)
        assertEquals(2, done.video.size)
        assertArrayEquals((0..4).map(::piece).reduce { a, b -> a + b }, done.video[0].readBytes())
        assertArrayEquals((6 until 60).map(::piece).reduce { a, b -> a + b }, done.video[1].readBytes())
        assertFalse("already downloaded pieces are kept", hits.any { it.startsWith("/p0.ts") })
    }

    @Test fun piece404RetryUsesFreshNoCacheHeaders() {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Pair<String?, String?>>()
        var usesRetryClient = false
        val retryClient = OkHttpClient.Builder().addInterceptor { chain ->
            usesRetryClient = true
            chain.proceed(chain.request())
        }.build()
        custom = { req ->
            when (req.path!!) {
                "/f25.m3u8" -> reply(200, playlist(25))
                "/p5.ts" -> {
                    seen += req.getHeader("Cache-Control") to req.getHeader("Connection")
                    if (seen.size == 1) reply(404) else reply(200, piece(5))
                }
                else -> null
            }
        }
        val item = DownloadRecord(7, "t", "", "hls", "$base/f25.m3u8", referer = "https://site.test/watch")
        val done = runBlocking {
            Fetcher(folder.root, item, OkHttpClient(),
                { Http.text(it, item.referer, "", "") }, { _, _ -> }, { false }, 1L, retryClient).fetch()
        }
        assertEquals(0, done.skipped)
        assertTrue(usesRetryClient)
        assertEquals(2, seen.size)
        assertNull(seen[0].first)
        assertEquals("no-cache", seen[1].first)
        assertEquals("close", seen[1].second)
    }

    @Test fun piece410RetriesOnceOnFreshConnection() {
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val cacheHeaders = java.util.concurrent.CopyOnWriteArrayList<String?>()
        custom = { req ->
            when (req.path!!) {
                "/g25.m3u8" -> reply(200, playlist(25))
                "/p2.ts" -> {
                    cacheHeaders += req.getHeader("Cache-Control")
                    if (attempts.incrementAndGet() == 1) reply(410) else reply(200, piece(2))
                }
                else -> null
            }
        }
        val recovered = fetchFast("/g25.m3u8")
        assertEquals(0, recovered.skipped)
        assertEquals(2, attempts.get())
        assertNull(cacheHeaders[0])
        assertEquals("no-cache", cacheHeaders[1])

        Fetcher.deleteAll(folder.root, 7)
        attempts.set(0)
        cacheHeaders.clear()
        custom = { req ->
            when (req.path!!) {
                "/g25.m3u8" -> reply(200, playlist(25))
                "/p2.ts" -> {
                    attempts.incrementAndGet()
                    reply(410)
                }
                else -> null
            }
        }
        val e = assertThrows(IOException::class.java) { fetchFast("/g25.m3u8") }
        assertTrue(e.message, e.message!!.contains("410"))
        assertEquals(2, attempts.get())
    }

    @Test fun flakyHostDropsToSequentialFetching() {
        val p0Tries = java.util.concurrent.atomic.AtomicInteger(0)
        val activeLate = java.util.concurrent.atomic.AtomicInteger(0)
        val maxActiveLate = java.util.concurrent.atomic.AtomicInteger(0)
        custom = { req ->
            when (val p = req.path!!) {
                "/seq12.m3u8" -> reply(200, playlist(12))
                "/p0.ts" -> if (p0Tries.incrementAndGet() == 1) reply(404) else reply(200, piece(0))
                else -> if (p.startsWith("/p")) {
                    val i = p.removePrefix("/p").removeSuffix(".ts").toInt()
                    if (i >= 4) {
                        val now = activeLate.incrementAndGet()
                        maxActiveLate.accumulateAndGet(now, ::maxOf)
                        try {
                            Thread.sleep(100)
                        } finally {
                            activeLate.decrementAndGet()
                        }
                    }
                    reply(200, piece(i))
                } else null
            }
        }
        val done = fetchFast("/seq12.m3u8")
        assertEquals(0, done.skipped)
        assertEquals(1, maxActiveLate.get())
        assertArrayEquals((0 until 12).map(::piece).reduce { a, b -> a + b }, done.video.single().readBytes())
    }
}
