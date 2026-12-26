package com.jimmy.myvideo

import org.junit.Assert.assertEquals
import org.junit.Test

class LogMaskTest {
    private fun check(expected: String, line: String) = assertEquals(expected, LogMask.mask(line))

    @Test fun addresses() {
        check("hls https://cdn.a.com/***.m3u8 失敗：HTTP 404", "hls https://cdn.a.com/v/我的影片/index.m3u8?name=x.mp4 失敗：HTTP 404")
        check("https://a.com/***", "https://a.com/watch/secret-title")
        check("https://a.com/", "https://a.com/")
        check("content://com.android.externalstorage.documents/***.mp4",
            "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2F%E7%89%87.mp4")
        check("content://media/external/video/media/42", "content://media/external/video/media/42")
    }

    @Test fun pathsWithSpaces() {
        check("***.mp4: open failed: ENOENT\n\tat a.b(C.kt:1)",
            "/storage/emulated/0/Movies/MyVideo/我的 影片.mp4 第 2 集_20260101-101010.mp4: open failed: ENOENT\n\tat a.b(C.kt:1)")
        check("***.mkv", "file:///sdcard/a b.mkv")
        check("Missing file for ***.webm", "Missing file for primary:Movies/片 名.webm at /storage/emulated/0/Movies/片 名.webm")
        check("***", "/storage/1234-ABCD/some name")
    }

    @Test fun otherLinesStay() {
        val line = "12-26 10:00:00 [下載] 開始 影片#12345 hls 720P\n\tat com.jimmy.myvideo.Fetcher.fetch(Fetcher.kt:60)"
        check(line, line)
        assertEquals("影片#12345", DownloadRecord(1_700_000_012_345, "片名", "", "hls", "").logName)
    }
}
