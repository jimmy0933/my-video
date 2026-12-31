package com.jimmy.myvideo

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedPage(val url: String, val title: String)

/** A page to come back to, and how far down it was being looked at. */
data class Bookmark(
    val url: String, val title: String,
    /** Distance from the top in CSS pixels; [percent] is the same for the user. */
    val top: Int = 0, val percent: Int = 0,
    /** When it was saved; 0 for those of versions that did not keep it. */
    val at: Long = 0L,
    /** The user chose the title; it then stays when the page has another one. */
    val named: Boolean = false
) {
    val detail: String get() = listOfNotNull(
        BrowserAddress.host(url), if (top > 0) "看到 $percent%" else null,
        if (at > 0) SimpleDateFormat("yyyy/MM/dd", Locale.TAIWAN).format(Date(at)) else null
    ).joinToString(" · ")

    fun matches(search: String) = search.isBlank() || title.contains(search.trim(), true) || url.contains(search.trim(), true)

    fun toJson(): JSONObject = JSONObject().put("url", url).put("title", title.take(200)).put("top", top).put("percent", percent).put("at", at)
        .put("named", named)

    companion object {
        fun fromJson(j: JSONObject) = Bookmark(j.optString("url"), j.optString("title"),
            j.optInt("top").coerceAtLeast(0), j.optInt("percent").coerceIn(0, 100), j.optLong("at"),
            // Version 21 did not write down who chose the title, so there it stays as it is.
            j.optBoolean("named", j.optLong("at") > 0))
    }
}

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

    /** Changes with every change of the bookmarks, so that the screens showing them follow. */
    var bookmarkChanges by mutableIntStateOf(0)
        private set

    fun bookmarks(context: Context): List<Bookmark> = runCatching {
        val array = JSONArray(prefs(context).getString("bookmarks", "[]"))
        (0 until array.length()).map { Bookmark.fromJson(array.getJSONObject(it)) }.filter { BrowserAddress.isWebUrl(it.url) }
    }.getOrDefault(emptyList())

    private fun writeBookmarks(context: Context, bookmarks: List<Bookmark>) {
        val array = JSONArray()
        bookmarks.forEach { array.put(it.toJson()) }
        prefs(context).edit().putString("bookmarks", array.toString()).apply()
        bookmarkChanges++
    }

    /** New ones, and those with a new place, come first. A name the user gave stays. */
    fun saveBookmark(context: Context, bookmark: Bookmark) {
        val (same, others) = bookmarks(context).partition { it.url == bookmark.url }
        val old = same.firstOrNull()?.takeIf { it.named }
        writeBookmarks(context, listOf(if (old != null) bookmark.copy(title = old.title, named = true) else bookmark) + others)
    }
    fun renameBookmark(context: Context, url: String, title: String) =
        writeBookmarks(context, bookmarks(context).map { if (it.url == url) it.copy(title = title, named = true) else it })
    fun removeBookmark(context: Context, url: String) =
        writeBookmarks(context, bookmarks(context).filterNot { it.url == url })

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
