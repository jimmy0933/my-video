package com.jimmy.myvideo

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.roundToInt

class PageScriptTest {
    private fun decode(width: String, video: String) =
        PageScript.decodeVideos(JSONObject("{\"width\":$width,\"list\":[{\"id\":\"1\",$video}]}"))

    @Test fun ordinaryPositionsStay() {
        val page = decode("411.4", "\"l\":-20.5,\"t\":-300,\"w\":400,\"h\":225")
        assertEquals(411.4f, page.viewportWidth, 0f)
        assertEquals(listOf(-20.5f, -300f, 400f, 225f), page.videos.single().run { listOf(left, top, width, height) })
    }

    /** The app draws its buttons with these; "not a number" would end it, again at every start. */
    @Test fun impossiblePositionsAreHarmless() {
        val numbers = listOf("0", "1e300", "-1e300", "1e-300", "3.4e38", "-3.4e38")
        for (width in numbers + "1" + "411") for (a in numbers) for (b in numbers) {
            val page = decode(width, "\"l\":$a,\"w\":$b,\"t\":$a,\"h\":$b")
            if (page.viewportWidth <= 0f) continue
            val scale = 1080 / page.viewportWidth
            val video = page.videos.single()
            for (edge in listOf(video.left * scale + video.width * scale, video.top * scale + video.height * scale))
                (minOf(edge, 1080f) - maxOf(video.left * scale, 0f)).roundToInt()
        }
    }

    @Test fun endlessListIsCut() {
        val list = org.json.JSONArray()
        repeat(5_000) { list.put(org.json.JSONObject().put("id", "$it")) }
        assertEquals(12, PageScript.decodeVideos(org.json.JSONObject().put("width", 400).put("list", list)).videos.size)
    }
}
