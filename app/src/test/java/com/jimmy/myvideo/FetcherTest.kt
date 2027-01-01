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

    private fun sources(item: DownloadRecord, switched: MutableList<String> = mutableListOf(),
        accept: (DownloadRecord, Fetched) -> Unit = { _, _ -> }, progress: (Double) -> Unit = {}) =
        Sources(folder.root, item, { source, prefix, maySkip ->
            Fetcher(folder.root, source, OkHttpClient(), { Http.text(it, source.referer, "", "") }, { d, _ -> progress(d) },
                { false }, 1L, prefix = prefix, maySkip = maySkip,
                others = if (maySkip) Sources.others(source) else emptyList())
        }, accept, { switched += it.label })

    /** 720P (25 pieces) lacks [missing]; 480P has other pieces of its own, and there is a plain file. */
    private fun incomplete(missing: Set<Int>, other480: Boolean = true, file: Boolean = true): DownloadRecord {
        custom = { req ->
            val path = req.path!!
            when {
                path == "/720.m3u8" -> reply(200, playlist(25))
                path == "/480.m3u8" -> reply(200, playlist(25).toString(Charsets.UTF_8).replace("p", "q").toByteArray())
                path.startsWith("/q") -> if (!other480 && path == "/q9.ts") reply(404)
                    else reply(200, piece(100 + path.removePrefix("/q").removeSuffix(".ts").toInt()))
                path in missing.map { "/p$it.ts" } -> reply(404)
                path == "/movie.mp4" && !file -> reply(404)
                else -> null
            }
        }
        val site = "https://site.test/watch"
        return DownloadRecord(7, "t", "720P", "hls", "$base/720.m3u8", referer = site, alternates = listOf(
            Alternate("480P", "hls", "$base/480.m3u8", referer = site), Alternate("240P", "file", "$base/movie.mp4", referer = site)))
    }

    private val whole720 get() = (0 until 25).map(::piece).reduce { a, b -> a + b }
    private val whole480 get() = (100 until 125).map(::piece).reduce { a, b -> a + b }

    @Test fun completeVideoStaysWithThePickedSource() {
        val (used, done) = runBlocking { sources(incomplete(emptySet())).fetch() }
        assertEquals("720P", used.label)
        assertArrayEquals(whole720, done.video.single().readBytes())
        assertTrue(hits.none { it.startsWith("/480") || it.startsWith("/movie") })
    }

    @Test fun missingPiecesAreTakenFromAnotherSource() {
        val switched = mutableListOf<String>()
        val item = incomplete(setOf(5, 7, 13, 14, 15))
        val (used, done) = runBlocking { sources(item, switched).fetch() }
        assertEquals("480P", used.label)
        assertEquals(listOf("480P"), switched)
        assertEquals(0, done.skipped)
        assertArrayEquals("nothing of the first quality in it", whole480, done.video.single().readBytes())
        assertEquals("480P", sources(item).current.label)
        Fetcher.deleteAll(folder.root, 7)
        assertEquals(emptyList<String>(), folder.root.list().orEmpty().toList())
    }

    @Test fun refusedSourceMovesOnToTheFile() {
        val (used, done) = runBlocking { sources(incomplete(setOf(5), other480 = false)).fetch() }
        assertEquals("file", used.kind)
        assertArrayEquals(movie, done.video.single().readBytes())
    }

    @Test fun aPieceIsBorrowedWhenNoSourceIsComplete() {
        val (used, done) = runBlocking { sources(incomplete(setOf(5), other480 = false, file = false)).fetch() }
        assertEquals("720P", used.label)
        assertEquals(0, done.skipped)
        assertEquals(1, done.patched)
    }

    @Test fun wrongFileIsNotTaken() {
        val (used, _) = runBlocking {
            sources(incomplete(setOf(5), other480 = false), accept = { _, _ -> throw IOException("長度不同") }).fetch()
        }
        assertEquals("720P", used.label)
        assertTrue(folder.root.list().orEmpty().none { "alt" in it })
    }

    @Test fun nothingWorksSaysSoAndBeginsAgainLater() {
        val item = incomplete((5..12).toSet(), file = false)
        val normal = custom!!
        custom = { if (it.path == "/480.m3u8") reply(404) else normal(it) }
        val e = assertThrows(IOException::class.java) { runBlocking { sources(item).fetch() } }
        assertTrue(e.message, "404" in e.message!! && "另外 2 個來源" in e.message!!)
        incomplete((5..12).toSet())
        assertEquals("480P", runBlocking { sources(item).fetch() }.first.label)
    }

    @Test fun pausedOtherSourceContinues() {
        val item = incomplete(setOf(2))
        val slow = custom!!
        custom = { if (it.path == "/q12.ts") Thread.sleep(600); slow(it) }
        assertThrows(CancellationException::class.java) {
            runBlocking { sources(item, progress = { if (it > .4) throw CancellationException("pause") }).fetch() }
        }
        hits.clear()
        val (used, done) = runBlocking { sources(item).fetch() }
        assertEquals("480P", used.label)
        assertArrayEquals(whole480, done.video.single().readBytes())
        assertTrue(hits.toString(), hits.none { it.startsWith("/720") || it.startsWith("/q0.ts") })
    }

    @Test fun outageIsNoReasonForAnotherSource() {
        val item = incomplete(emptySet())
        custom = { if (it.path == "/720.m3u8") MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else null }
        assertThrows(IOException::class.java) { runBlocking { sources(item).fetch() } }
        assertEquals("720P", sources(item).current.label)
        assertTrue(hits.none { it.startsWith("/480") })
    }

    @Test fun otherSourcesOfTheSameVideo() {
        fun hls(height: Int, name: String, seconds: Double = 1800.0, host: String = "hls.cdn.test") =
            StreamChoice("t", "${height}P", "hls", "https://$host/1/2/$name/index.m3u8?k=1", height = height, seconds = seconds)
        fun file(height: Int, name: String) =
            StreamChoice("t", "${height}P", "file", "https://dl.cdn.test/1/2/$name.mp4?k=2", height = height)
        val picked = hls(720, "12345678-720p.mp4")
        val same = listOf(file(720, "12345678-720p"), hls(480, "12345678-480p.mp4", 1800.4), hls(1080, "12345678-1080p.mp4"),
            file(240, "12345678-240p"))
        val others = listOf(hls(720, "87654321-720p.mp4", 1810.0), file(720, "87654321-720p"), file(720, "clip_1280x720"),
            hls(720, "x", host = "ads.test"))
        assertEquals(same.map { it.url }, Alternate.among(others + same.reversed() + picked, picked).map { it.url })
        // From the file to the stream as well.
        assertEquals(3, Alternate.among(same + others + picked, same[0]).count { it.kind == "hls" })
        // A folder by month says nothing about the video.
        val a = StreamChoice("t", "", "file", "https://a.test/202612/one.mp4")
        assertTrue(Alternate.among(listOf(a.copy(url = "https://a.test/202612/two.mp4")), a).isEmpty())
    }

    @Test fun otherSourcesAreKeptInTheList() {
        val item = incomplete(emptySet()).copy(seconds = 50.5)
        assertEquals(item, DownloadRecord.fromJson(org.json.JSONObject(item.toJson().toString())))
        val old = item.toJson().apply { remove("alternates"); remove("seconds") }
        assertEquals(item.copy(seconds = 0.0, alternates = emptyList()), DownloadRecord.fromJson(old))
    }

    private fun join(numbers: IntRange) = numbers.map(::piece).reduce { a, b -> a + b }

    @Test fun missingPiecesComeFromTheOtherQuality() {
        // As on the real site: pieces are missing everywhere, but not the same ones. 480P lacks 9.
        val item = incomplete(setOf(3, 5, 6, 20), other480 = false, file = false)
        val (used, done) = runBlocking { sources(item).fetch() }
        assertEquals("720P", used.label)
        assertEquals(0, done.skipped)
        assertEquals(4, done.patched)
        val expected = listOf(0..2, 103..103, 4..4, 105..106, 7..19, 120..120, 21..24)
        assertEquals(expected.size, done.video.size)
        expected.forEachIndexed { i, numbers -> assertArrayEquals("file $i", join(numbers), done.video[i].readBytes()) }
        assertEquals(listOf(1, 3, 5), done.video.indices.filter { done.video[it] in done.patches })
    }

    @Test fun pieceMissingEverywhereIsLeftOut() {
        val (_, done) = runBlocking { sources(incomplete(setOf(5, 9), other480 = false, file = false)).fetch() }
        assertEquals(1, done.patched)
        assertEquals(1, done.skipped)
        assertEquals(listOf(join(0..4), join(105..105), join(6..8), join(10..24)).map { it.size }, done.video.map { it.readBytes().size })
    }

    @Test fun borrowedPiecesSurviveAPause() {
        val item = incomplete(setOf(3, 5, 20), other480 = false, file = false)
        val normal = custom!!
        custom = { if (it.path == "/p12.ts") Thread.sleep(600); normal(it) }
        var final = false
        assertThrows(CancellationException::class.java) {
            runBlocking {
                sources(item, progress = { if (File(folder.root, "7.source").let { f -> f.isFile && f.readText() == "3" } && it > .5) {
                    final = true; throw CancellationException("pause") } }).fetch()
            }
        }
        assertTrue(final)
        hits.clear()
        val (_, done) = runBlocking { sources(item).fetch() }
        assertEquals(3, done.patched)
        assertEquals(3, done.patches.size)
        assertEquals(listOf(0..2, 103..103, 4..4, 105..105, 6..19, 120..120, 21..24).map { join(it).size }, done.video.map { it.length().toInt() })
        assertTrue(hits.none { it.startsWith("/p0.ts") })
    }

    @Test fun streamCutElsewhereLendsNothing() {
        val item = incomplete(setOf(5), other480 = false, file = false)
        val normal = custom!!
        custom = { if (it.path == "/480.m3u8") reply(200, playlist(26).toString(Charsets.UTF_8).replace("p", "q").toByteArray()) else normal(it) }
        val (_, done) = runBlocking { sources(item).fetch() }
        assertEquals(0, done.patched)
        assertEquals(1, done.skipped)
    }

    @Test fun sameAddressIsOfferedOnce() {
        val a = StreamChoice("t", "720P", "hls", "https://a.test/v/1.m3u8?k=1", height = 720, seconds = 60.0)
        val b = a.copy(url = "https://a.test/v/2.m3u8?k=1", height = 480)
        assertEquals(listOf(b), Alternate.among(listOf(a, a.copy(url = a.url + "2"), b, b.copy(url = b.url + "3")), a))
    }

    @Test fun parametersOfAPictureAreSeen() {
        fun has(vararg units: Int) = units.flatMap { listOf(0, 0, 0, 1, it, 9, 9, 9) }.map { it.toByte() }.toByteArray()
            .let { H264.hasParameters(java.nio.ByteBuffer.wrap(it), it.size) }
        assertTrue(has(0x09, 0x67, 0x68, 0x65))
        assertFalse(has(0x09, 0x06, 0x65))
        assertFalse(has(0x65, 0x67))
    }
}
