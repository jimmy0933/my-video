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
}

object AdFilter {
    private val domains = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "googletagservices.com", "adnxs.com", "exoclick.com", "exosrv.com",
        "popads.net", "popcash.net", "propellerads.com", "onclickads.net",
        "trafficjunky.net", "juicyads.com", "hilltopads.net", "adsterra.com",
        "adskeeper.com", "ad-maven.com", "galaksion.com", "magsrv.com", "tsyndicate.com",
        "onclckmn.com", "taboola.com", "outbrain.com", "mgid.com"
    )

    fun blocks(host: String?): Boolean {
        var name = host?.lowercase() ?: return false
        while (true) {
            if (name in domains) return true
            name = name.substringAfter('.', "").ifEmpty { return false }
        }
    }
}
