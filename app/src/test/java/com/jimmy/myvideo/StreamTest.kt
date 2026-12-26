package com.jimmy.myvideo

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class StreamTest {
    private val base = "https://cdn.a.com/v/1/index.m3u8?t=x"

    private fun failure(block: () -> Unit) = try { block(); "" } catch (e: IOException) { e.message.orEmpty() }

    @Test fun masterPlaylist() {
        val v = Hls.variants("""#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="x, y",DEFAULT=YES,URI="audio/en.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=900000,AVERAGE-BANDWIDTH=800000,RESOLUTION=640x360,CODECS="avc1.4d401e,mp4a.40.2",AUDIO="a"
low.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720
/hi/hi.m3u8?q=1
#EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS="mp4a.40.2"
sound.m3u8""", base)
        assertEquals(listOf(720, 360), v.map { it.height })
        assertEquals("https://cdn.a.com/hi/hi.m3u8?q=1", v[0].url)
        assertEquals("https://cdn.a.com/v/1/audio/en.m3u8", v[1].audioUrl)
        assertEquals(800000L, v[1].bandwidth)
    }

    @Test fun defaultSoundIsChosen() {
        fun sound(vararg media: String) = Hls.variants("#EXTM3U\n" +
            media.joinToString("") { "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",$it\n" } +
            "#EXT-X-STREAM-INF:BANDWIDTH=9,AUDIO=\"a\"\nv.m3u8", "https://a.com/m.m3u8").single().audioUrl
        val spanish = "LANGUAGE=\"es\",DEFAULT=NO,URI=\"es.m3u8\""
        // Without an address the sound is inside the video itself.
        assertEquals("", sound("LANGUAGE=\"zh\",DEFAULT=YES", spanish))
        assertEquals("", sound(spanish, "LANGUAGE=\"zh\",DEFAULT=YES"))
        assertEquals("https://a.com/zh.m3u8", sound(spanish, "LANGUAGE=\"zh\",DEFAULT=YES,URI=\"zh.m3u8\""))
        assertEquals("https://a.com/es.m3u8", sound(spanish))
    }

    @Test fun mediaPlaylistParts() {
        val text = """#EXTM3U
#EXT-X-MAP:URI="init.mp4",BYTERANGE="100@0"
#EXTINF:4.0,
#EXT-X-BYTERANGE:200@100
all.mp4
#EXTINF:4.5,title
#EXT-X-BYTERANGE:300
all.mp4
#EXT-X-DISCONTINUITY
#EXTINF:1,
b.m4s
#EXT-X-ENDLIST"""
        val parts = Hls.parts(text, base)
        assertEquals(2, parts.size)
        assertEquals(listOf(0L to 100L, 100L to 200L, 300L to 300L), parts[0].segments.map { it.offset to it.length })
        // The initialisation segment is needed again after a discontinuity.
        assertEquals(listOf("https://cdn.a.com/v/1/init.mp4", "https://cdn.a.com/v/1/b.m4s"), parts[1].segments.map { it.url })
        assertTrue(parts[0].fragmented)
        assertEquals(9.5, Hls.duration(text), 0.001)
    }

    @Test fun liveAndEncryptedAreRefused() {
        assertTrue(failure { Hls.parts("#EXTM3U\n#EXTINF:1,\na.ts", base) }.contains("直播"))
        assertTrue(failure { Hls.parts("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:1,\na.ts\n#EXT-X-ENDLIST", base) }.contains("加密"))
        assertEquals(1, Hls.parts("#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:1,\na.ts\n#EXT-X-ENDLIST", base).size)
        assertTrue(failure { Hls.parts("#EXTM3U\n#EXT-X-ENDLIST", base) }.isNotEmpty())
    }

    @Test fun addresses() {
        assertEquals("https://cdn.a.com/v/1/index.m3u8?s=2", Hls.resolve(base, "?s=2"))
        assertEquals("https://b.com/x", Hls.resolve(base, "//b.com/x"))
        assertEquals("https://cdn.a.com/v/a%20b.ts", Hls.resolve(base, "../a b.ts"))
    }

    @Test fun dashTemplateAndTimeline() {
        val info = Dash.parse("""<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT0H0M10.0S">
<Period><AdaptationSet mimeType="video/mp4"><SegmentTemplate timescale="1000" initialization="${'$'}RepresentationID${'$'}/i.mp4" media="${'$'}RepresentationID${'$'}/${'$'}Number%03d${'$'}.m4s" duration="4000" startNumber="1"/>
<Representation id="v1" width="640" height="360" bandwidth="500"/><Representation id="v2" width="1280" height="720" bandwidth="900"/></AdaptationSet>
<AdaptationSet mimeType="audio/mp4"><Representation id="a" bandwidth="64"><SegmentTemplate timescale="10" initialization="ai.mp4" media="a-${'$'}Time${'$'}.m4s"><SegmentTimeline><S t="0" d="40" r="1"/><S d="20"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet>
<AdaptationSet mimeType="video/webm"><Representation id="w" height="1080"/></AdaptationSet></Period></MPD>""", "https://a.com/d/m.mpd")
        assertEquals(listOf("v2", "v1"), info.videos.map { it.id })
        assertEquals(listOf("v2/i.mp4", "v2/001.m4s", "v2/002.m4s", "v2/003.m4s").map { "https://a.com/d/$it" },
            info.videos[0].part.segments.map { it.url })
        assertEquals(listOf("ai.mp4", "a-0.m4s", "a-40.m4s", "a-80.m4s").map { "https://a.com/d/$it" },
            info.bestAudio!!.part.segments.map { it.url })
        assertEquals(10.0, info.seconds, 0.001)
    }

    @Test fun dashRefusals() {
        fun mpd(attributes: String, inside: String) =
            "<MPD $attributes><Period><AdaptationSet mimeType=\"video/mp4\">$inside<Representation id=\"1\"><BaseURL>v.mp4</BaseURL></Representation></AdaptationSet></Period></MPD>"
        assertTrue(failure { Dash.parse(mpd("", "<ContentProtection/>"), "https://a.com/") }.contains("DRM"))
        assertTrue(failure { Dash.parse(mpd("type=\"dynamic\"", ""), "https://a.com/") }.contains("直播"))
        assertTrue(failure { Dash.parse("<!DOCTYPE a><MPD/>", "https://a.com/") }.isNotEmpty())
        val single = Dash.parse(mpd("", ""), "https://a.com/x/m.mpd").videos.single()
        assertTrue(single.singleFile)
        assertEquals("https://a.com/x/v.mp4", single.part.segments.single().url)
    }

    @Test fun rankingPutsThePlayingVideoFirst() {
        fun choice(url: String, height: Int, seconds: Double) =
            StreamChoice("t", "", "hls", url, height = height, seconds = seconds)
        val request = DetectRequest("t", "https://p", emptyList(), playingSeconds = 100.3)
        val r = Resolver.rank(listOf(choice("https://a/ad", 1080, 15.0), choice("https://a/lo", 360, 100.0),
            choice("https://a/hi", 720, 100.0)), request)
        assertEquals(listOf("https://a/hi", "https://a/lo", "https://a/ad"), r.map { it.url })
        assertEquals(listOf(true, true, false), r.map { it.playing })
        // Another video of the same length must not be put before the file that is playing.
        val file = choice("https://b/x.mp4", 0, 0.0)
        val e = Resolver.rank(listOf(choice("https://a/hi", 720, 100.0), file), request.copy(playingUrl = file.url))
        assertEquals(listOf(true, false), e.map { it.playing })
        assertEquals(file.url, e.first().url)
        assertEquals(720, Resolver.heightIn("https://a.com/1/movie_720p.mp4"))
        assertEquals(480, Resolver.heightIn("https://a.com/vid/854x480/x.mp4"))
        assertEquals(0, Resolver.heightIn("https://a.com/12345720.mp4"))
    }

    @Test fun mp4FragmentsAreNotOffered() {
        val pieces = (1..9).map { MediaSource("https://a.com/s/$it.mp4", "file") }
        val stream = MediaSource("https://a.com/m.m3u8", "hls")
        assertEquals(listOf(stream), Resolver.withoutFragments(pieces + stream, ""))
    }
}
