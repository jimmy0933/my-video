package com.jimmy.myvideo

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeTest {
    @Test fun recognizesYouTubeHosts() {
        assertTrue(isYouTube("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(isYouTube("https://m.youtube.com/shorts/abc123"))
        assertTrue(isYouTube("https://youtu.be/dQw4w9WgXcQ"))
        assertTrue(isYouTube("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"))
        assertFalse(isYouTube("https://notyoutube.com/watch?v=1"))
        assertFalse(isYouTube("https://example.com/video.mp4"))
    }

    @Test fun parsesMp4VideoAndM4aAudioFormats() {
        val json = JSONObject(
            """
            {
              "title": "Demo Video",
              "webpage_url": "https://www.youtube.com/watch?v=abc123",
              "duration": 100.0,
              "is_live": false,
              "formats": [
                {"format_id":"sb0","ext":"mhtml","protocol":"mhtml","vcodec":"none","acodec":"none"},
                {"format_id":"18","ext":"mp4","vcodec":"avc1.42001E","acodec":"mp4a.40.2","height":360,"fps":30,"tbr":500,"filesize":6250000,"protocol":"https"},
                {"format_id":"136","ext":"mp4","vcodec":"avc1.4d401f","acodec":"none","height":720,"fps":30,"tbr":1500,"filesize":18000000,"protocol":"https"},
                {"format_id":"398","ext":"mp4","vcodec":"av01.0.05M.08","acodec":"none","height":720,"fps":30,"tbr":900,"filesize":11000000,"protocol":"https"},
                {"format_id":"137","ext":"mp4","vcodec":"avc1.640028","acodec":"none","height":1080,"fps":30,"tbr":3000,"filesize_approx":37500000,"protocol":"https"},
                {"format_id":"401","ext":"mp4","vcodec":"av01.0.12M.08","acodec":"none","height":2160,"fps":60,"tbr":12000,"filesize":150000000,"protocol":"https"},
                {"format_id":"248","ext":"webm","vcodec":"vp9","acodec":"none","height":1080,"fps":30,"tbr":2500,"protocol":"https"},
                {"format_id":"251","ext":"webm","vcodec":"none","acodec":"opus","abr":160,"filesize":2000000,"protocol":"https"},
                {"format_id":"140","ext":"m4a","vcodec":"none","acodec":"mp4a.40.2","abr":128,"filesize":1600000,"protocol":"https"},
                {"format_id":"drm1","ext":"mp4","vcodec":"avc1.640028","acodec":"none","height":1440,"has_drm":true,"protocol":"https"},
                {"format_id":"hls1","ext":"mp4","vcodec":"avc1.640028","acodec":"mp4a.40.2","height":1080,"protocol":"m3u8_native"}
              ]
            }
            """.trimIndent()
        )

        val result = YouTube.parse(json, "https://www.youtube.com/watch?v=abc123", "Fallback")
        assertTrue(result.failures.isEmpty())
        val labels = result.choices.map { it.label }
        assertEquals(listOf("2160P60（AV1）", "1080P", "720P", "360P", "純音訊 128k"), labels)

        // 720p must pick H.264 (136) over AV1 (398).
        val p720 = result.choices.first { it.height == 720 }
        assertEquals("136", p720.videoTrack)
        assertEquals("140", p720.audioTrack)
        assertEquals(19_600_000L, p720.sizeBytes)
        assertFalse(p720.sizeEstimated)
        assertEquals("mp4", p720.extension)
        assertTrue(p720.detail.startsWith("MP4 · 1:40"))

        // 1080p size uses filesize_approx so sizeEstimated must be true.
        val p1080 = result.choices.first { it.height == 1080 }
        assertEquals("137", p1080.videoTrack)
        assertEquals("140", p1080.audioTrack)
        assertEquals(39_100_000L, p1080.sizeBytes)
        assertTrue(p1080.sizeEstimated)

        // 360p is progressive so no separate audio track.
        val p360 = result.choices.first { it.height == 360 }
        assertEquals("18", p360.videoTrack)
        assertEquals("", p360.audioTrack)

        // Pure audio M4A choice.
        val audio = result.choices.last()
        assertEquals("140", audio.videoTrack)
        assertEquals("", audio.audioTrack)
        assertEquals("m4a", audio.extension)
        assertTrue(audio.detail.startsWith("M4A · 1:40"))
        assertEquals("audio/mp4", MediaUrl.mimeOf("m4a"))
    }

    @Test fun rejectsLiveAndUpcomingStreams() {
        val live = JSONObject("""{"title":"Live","is_live":true,"formats":[]}""")
        assertTrue(YouTube.parse(live, "https://www.youtube.com/watch?v=1", "f").choices.isEmpty())

        val upcoming = JSONObject("""{"title":"Soon","live_status":"is_upcoming","formats":[]}""")
        assertTrue(YouTube.parse(upcoming, "https://www.youtube.com/watch?v=2", "f").choices.isEmpty())
    }

    @Test fun masksM4aInLogs() {
        assertEquals("https://a.test/***.m4a", LogMask.mask("https://a.test/secret-song.m4a?sig=1"))
    }
}
