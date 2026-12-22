package com.jimmy.myvideo

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedPage(val url: String, val title: String)

/** Open tabs, bookmarks and history. No cookies or passwords. */
object BrowserStore {
    private const val MAX_HISTORY = 200

    private fun prefs(context: Context) = context.getSharedPreferences("browser", Context.MODE_PRIVATE)

    private fun read(context: Context, key: String): List<SavedPage> = runCatching {
        val array = JSONArray(prefs(context).getString(key, "[]"))
        (0 until array.length()).map { array.getJSONObject(it) }
            .map { SavedPage(it.optString("url"), it.optString("title")) }
            .filter { BrowserAddress.isWebUrl(it.url) || it.url == BrowserAddress.HOME }
    }.getOrDefault(emptyList())

    private fun write(context: Context, key: String, pages: List<SavedPage>) {
        val array = JSONArray()
        pages.forEach { array.put(JSONObject().put("url", it.url).put("title", it.title.take(200))) }
        prefs(context).edit().putString(key, array.toString()).apply()
    }

    fun tabs(context: Context) = read(context, "tabs")
    fun activeTab(context: Context) = prefs(context).getInt("active", 0)
    fun saveTabs(context: Context, tabs: List<SavedPage>, active: Int) {
        write(context, "tabs", tabs)
        prefs(context).edit().putInt("active", active).apply()
    }

    fun bookmarks(context: Context) = read(context, "bookmarks")
    fun toggleBookmark(context: Context, url: String, title: String): Boolean {
        val old = bookmarks(context)
        val had = old.any { it.url == url }
        write(context, "bookmarks", if (had) old.filterNot { it.url == url } else listOf(SavedPage(url, title)) + old)
        return !had
    }

    fun history(context: Context) = read(context, "history")
    fun visit(context: Context, url: String, title: String) {
        if (!BrowserAddress.isWebUrl(url)) return
        write(context, "history",
            (listOf(SavedPage(url, title)) + history(context).filterNot { it.url == url }).take(MAX_HISTORY))
    }
    fun removeHistory(context: Context, url: String) =
        write(context, "history", history(context).filterNot { it.url == url })
    fun clearHistory(context: Context) = write(context, "history", emptyList())
}
