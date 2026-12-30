package com.jimmy.myvideo

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException

object Settings {
    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** "" = Movies/MyVideo; otherwise a folder the user picked (SAF tree). */
    fun folder(context: Context): String = prefs(context).getString("folder", "").orEmpty()

    fun setFolder(context: Context, uri: Uri?) =
        prefs(context).edit().putString("folder", uri?.toString().orEmpty()).apply()

    fun folderLabel(context: Context): String {
        val saved = folder(context).ifBlank { return "影片 / MyVideo（預設）" }
        return runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(saved)) }.getOrNull()
            ?.let { if (it.startsWith("primary:")) "內部儲存 / " + it.removePrefix("primary:") else it }
            ?: "自訂資料夾"
    }

    /** Try to really create a file, so a bad folder is found now and not after a long download. */
    fun testFolder(context: Context, tree: Uri) {
        val resolver = context.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val document = DocumentsContract.createDocument(
            resolver, parent, "application/octet-stream", ".myvideo-check-" + System.currentTimeMillis()
        ) ?: throw IOException("這個資料夾不能建立檔案")
        try {
            resolver.openOutputStream(document, "w")?.use { it.write(1) }
                ?: throw IOException("這個資料夾不能寫入")
        } finally {
            runCatching { DocumentsContract.deleteDocument(resolver, document) }
        }
    }

    fun adBlock(context: Context) = prefs(context).getBoolean("adblock", true)
    fun setAdBlock(context: Context, on: Boolean) = prefs(context).edit().putBoolean("adblock", on).apply()

    fun popupBlock(context: Context) = prefs(context).getBoolean("popupblock", true)
    fun setPopupBlock(context: Context, on: Boolean) = prefs(context).edit().putBoolean("popupblock", on).apply()

    fun floatBlock(context: Context) = prefs(context).getBoolean("floatblock", true)
    fun setFloatBlock(context: Context, on: Boolean) = prefs(context).edit().putBoolean("floatblock", on).apply()

    /** Sites on which ads are left alone. */
    fun adSites(context: Context): Set<String> =
        // Versions up to 1.0.13 kept short names with the part before them, like www.abc.tv.
        prefs(context).getStringSet("adsites", null).orEmpty().map(AdFilter::site).toSet()
    fun setAdSites(context: Context, sites: Set<String>) =
        prefs(context).edit().putStringSet("adsites", sites.toSet()).apply()

    /** Timeline of the player, in dp: how thick, and how far above the bottom of the screen. */
    val BAR_THICKNESS = 2f..14f
    val BAR_OFFSET = 0f..160f
    fun barThickness(context: Context) = prefs(context).getFloat("barthickness", 4f).coerceIn(BAR_THICKNESS)
    fun barOffset(context: Context) = prefs(context).getFloat("baroffset", 0f).coerceIn(BAR_OFFSET)
    fun setBar(context: Context, thickness: Float, offset: Float) = prefs(context).edit()
        .putFloat("barthickness", thickness.coerceIn(BAR_THICKNESS)).putFloat("baroffset", offset.coerceIn(BAR_OFFSET)).apply()

    /** Seconds until the controls of the player hide by themselves; 0 = never. As in my-player. */
    val BAR_HIDE = listOf(1, 2, 3, 5, 10, 15, 30, 0)
    fun barHide(context: Context) = prefs(context).getInt("barhide", 5).takeIf { it in BAR_HIDE } ?: 5
    fun setBarHide(context: Context, seconds: Int) = prefs(context).edit().putInt("barhide", seconds).apply()

    /** How far the timeline lets the picture through: 0 = not at all. */
    val BAR_CLEAR = 0f..0.85f
    fun barClear(context: Context) = prefs(context).getFloat("barclear", 0f).coerceIn(BAR_CLEAR)
    fun setBarClear(context: Context, value: Float) = prefs(context).edit().putFloat("barclear", value.coerceIn(BAR_CLEAR)).apply()

    /** The player stays silent, also for the next video, until the sound is turned on again. */
    fun muted(context: Context) = prefs(context).getBoolean("muted", false)
    fun setMuted(context: Context, on: Boolean) = prefs(context).edit().putBoolean("muted", on).apply()

    /** The download played last; the list points it out. */
    fun lastPlayed(context: Context) = prefs(context).getLong("lastplayed", 0L)
    fun setLastPlayed(context: Context, id: Long) = prefs(context).edit().putLong("lastplayed", id).apply()
}
