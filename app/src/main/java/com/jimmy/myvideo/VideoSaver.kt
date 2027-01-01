package com.jimmy.myvideo

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Copies a finished file to the user's folder, or removes one. */
object VideoSaver {
    fun save(
        context: Context, item: DownloadRecord, file: File, extension: String,
        checkActive: () -> Unit, onProgress: (Double) -> Unit
    ): Uri {
        val mime = MediaUrl.mimeOf(extension)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = item.title.ifBlank { "影片" } + "_" + stamp + "." + extension
        val resolver = context.contentResolver

        fun copy(output: OutputStream?) {
            output ?: throw IOException("無法寫入影片檔")
            val total = file.length().coerceAtLeast(1L)
            var done = 0L
            output.use { target ->
                file.inputStream().use { input ->
                    val buffer = ByteArray(262144)
                    while (true) {
                        checkActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        target.write(buffer, 0, n)
                        done += n
                        onProgress(done.toDouble() / total)
                    }
                }
            }
        }

        if (item.folder.isNotBlank()) {
            val uri = try {
                val tree = Uri.parse(item.folder)
                DocumentsContract.createDocument(
                    resolver, DocumentsContract.buildDocumentUriUsingTree(
                        tree, DocumentsContract.getTreeDocumentId(tree)), mime, name
                ) ?: throw IOException("無法在所選資料夾新增影片")
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("下載資料夾的授權已失效，請到設定重新選擇資料夾", e)
            }
            try {
                copy(resolver.openOutputStream(uri, "w"))
                return uri
            } catch (e: Exception) {
                runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                throw e
            }
        }
        val isAudio = mime.startsWith("audio/")
        val collection = if (isAudio) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val relativePath = (if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES) + "/MyVideo"
        val uri = resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw IOException(if (isAudio) "無法建立音訊檔" else "無法建立影片檔")
        try {
            copy(resolver.openOutputStream(uri))
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /** Where the storage of a picked folder ("1234-ABCD:Movies") is; null = the phone's own. */
    fun volume(documentId: String): String? = documentId.substringBefore(':')
        .takeIf { it != "primary" && it != "home" }?.let { "/storage/$it" }

    /** Free bytes where [folder] is; null when that cannot be told. */
    fun freeSpace(context: Context, folder: String): Long? = runCatching {
        val path = if (folder.isBlank()) null else {
            val tree = Uri.parse(folder)
            if (tree.authority != "com.android.externalstorage.documents") return null
            volume(DocumentsContract.getTreeDocumentId(tree))
        }
        StatFs(path ?: context.filesDir.absolutePath).availableBytes
    }.getOrNull()

    /** True only when the file was really deleted, not while the card it is on is just taken out. */
    fun isGone(context: Context, uri: Uri): Boolean {
        val resolver = context.contentResolver
        val problem = runCatching { resolver.openFileDescriptor(uri, "r")?.close() }.exceptionOrNull()
        if (problem !is java.io.FileNotFoundException) return false
        if (!DocumentsContract.isTreeUri(uri)) return true
        return runCatching {
            val folder = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            resolver.query(folder, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
                ?.use { it.moveToFirst() } == true
        }.getOrDefault(false)
    }

    fun delete(context: Context, uri: Uri) {
        runCatching {
            if (DocumentsContract.isDocumentUri(context, uri))
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            else context.contentResolver.delete(uri, null, null)
        }
    }
}
