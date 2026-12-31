package com.jimmy.myvideo

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** From the playlist to the finished pieces, against a real local web server. */
class ResolverTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val pages = HashMap<String, MockResponse>()
    private val media = "#EXTM3U\n#EXTINF:100,\ns0.ts\n#EXT-X-ENDLIST"

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = pages[request.path!!] ?: MockResponse().setResponseCode(404)
        }
        server.start()
    }

    @After fun stop() = server.shutdown()

    private fun page(path: String, text: String) { pages[path] = MockResponse().setBody(text) }
    private fun moved(path: String, to: String) { pages[path] = MockResponse().setResponseCode(302).setHeader("Location", to) }

    /** In the order in which a player asks for them. */
    private fun resolve(vararg paths: String) = runBlocking {
        Resolver.resolve(DetectRequest("t", "https://p", paths.mapIndexed { i, path ->
            MediaSource(server.url(path).toString(), "hls", seenAt = i + 1L) })).choices
    }

    @Test fun qualitiesWithoutResolutionAreOffered() {
        page("/master.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000\nhi.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=300000\nlo.m3u8\n")
        page("/hi.m3u8", media)
        page("/lo.m3u8", media)
        assertEquals(listOf("900 kbps", "300 kbps"), resolve("/master.m3u8", "/hi.m3u8").map { it.label })
    }

    @Test fun qualityKeepsItsSeparateSound() {
        page("/master.m3u8", "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",DEFAULT=YES,URI=\"sound.m3u8\"\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=9,RESOLUTION=1280x720,AUDIO=\"a\"\n720p.m3u8\n")
        page("/720p.m3u8", media)
        page("/sound.m3u8", media)
        val choice = resolve("/master.m3u8", "/720p.m3u8", "/sound.m3u8").single()
        assertTrue(choice.audioUrl.endsWith("/sound.m3u8"))
    }

    @Test fun piecesFollowRedirectedPlaylists() {
        page("/v/master.m3u8", "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",DEFAULT=YES,URI=\"sound.m3u8\"\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=9,RESOLUTION=1280x720,AUDIO=\"a\"\nhi.m3u8\n")
        moved("/v/hi.m3u8", "/cdn/x/hi.m3u8")
        moved("/v/sound.m3u8", "/cdn/y/sound.m3u8")
        page("/cdn/x/hi.m3u8", media)
        page("/cdn/y/sound.m3u8", media)
        page("/cdn/x/s0.ts", "picture")
        page("/cdn/y/s0.ts", "sound")
        val choice = resolve("/v/master.m3u8", "/cdn/x/hi.m3u8").single()
        val item = DownloadRecord(7, "t", "", "hls", choice.url, choice.audioUrl)
        val done = runBlocking {
            Fetcher(folder.root, item, OkHttpClient(), { Http.text(it, "", "", "") }, { _, _ -> }).fetch()
        }
        assertEquals("picture", done.video.single().readText())
        assertEquals("sound", done.audio.single().readText())
    }
}
