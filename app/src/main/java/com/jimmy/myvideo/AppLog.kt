package com.jimmy.myvideo

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Takes names of videos out of a line for the log: they appear in addresses and paths, also in
 * those inside error messages. The site, the kind of file and the rest stay, to find the cause.
 */
object LogMask {
    private const val TYPES = "mp4|m4v|m4a|mov|webm|mkv|ts|m4s|m3u8|m3u|mpd"
    private val address = Regex("(?i)\\b(https?|content)://([^/\\s\"'<>?#]*)([^\\s\"'<>]*)")
    private val type = Regex("(?i)\\.($TYPES)$")
    // Names on the phone may contain spaces: up to the last file type in the line, else all of it.
    private val path = Regex("(?i)(?:(?:file://)?/(?:storage|sdcard|mnt|data/media)/|\\b(?:primary|[0-9a-f]{4}-[0-9a-f]{4}):)" +
        "(?:[^\\n]*\\.($TYPES)(?![a-z0-9])|[^\\n]*)")

    fun mask(text: String): String = text.replace(address) { m ->
        val (scheme, host, rest) = m.destructured
        when {
            // Only a number in the phone's own media list.
            scheme.equals("content", true) && host == "media" -> m.value
            rest.length <= 1 -> m.value
            else -> scheme + "://" + host + "/***" + type.find(rest.substringBefore('?').substringBefore('#'))?.value.orEmpty()
        }
    }.replace(path) { m -> "***" + m.groupValues[1].let { if (it.isEmpty()) "" else ".$it" } }
}

/**
 * Small on-device diagnostic log (複製 Log). Kept private to the app,
 * trimmed to a few hundred KB, and meant to be copied into a bug report.
 */
object AppLog {
    private const val FILE = "app-log.txt"
    /** Written by versions up to 1.0.x that still named the videos. */
    private const val OLD_FILE = "app.log"
    private const val MAX_BYTES = 200_000L
    private val lock = Any()
    private val format = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        val first = appContext == null
        appContext = context.applicationContext
        if (first) {
            writer.execute { File(context.applicationContext.filesDir, OLD_FILE).delete() }
            logCrashes(context.applicationContext)
            logLastExit(context.applicationContext)
        }
    }

    /** Keep the reason of a crash in the log (written at once), then crash as usual. */
    private fun logCrashes(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                write(context, SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date()) +
                    " [當機] " + thread.name + "\n" + error.stackTraceToString().take(6_000) + "\n")
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Why Android ended the previous run (low memory, not responding, crash...). */
    private fun logLastExit(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        writer.execute {
            runCatching {
                val manager = context.getSystemService(android.app.ActivityManager::class.java)
                val last = manager.getHistoricalProcessExitReasons(null, 0, 1).firstOrNull()
                if (last != null) log("啟動", "上次結束 原因=" + last.reason + " " +
                    (last.description ?: "") + " 時間=" + Date(last.timestamp))
            }
        }
    }

    // Page scripts log taps/layout from WebView callbacks on the UI thread; file I/O there
    // (and the occasional trim, which rewrites the whole file) caused touch jank. All writes
    // go to one background thread, which keeps their order.
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "AppLog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    fun log(tag: String, message: String) {
        val context = appContext ?: return
        val at = System.currentTimeMillis()
        // SimpleDateFormat is not thread-safe: format on the single writer thread only.
        writer.execute { write(context, format.format(Date(at)) + " [" + tag + "] " + message + "\n") }
    }

    private fun write(context: Context, line: String) {
        synchronized(lock) {
            runCatching {
                val file = File(context.filesDir, FILE)
                if (file.length() > MAX_BYTES) {
                    // Keep only the newest half.
                    file.writeText(file.readText().takeLast((MAX_BYTES / 2).toInt()))
                }
                file.appendText(LogMask.mask(line))
            }
        }
    }

    fun error(tag: String, message: String, error: Throwable) {
        log(
            tag,
            message + "：" + error.javaClass.simpleName + " " + (error.message ?: "") +
                "\n" + error.stackTraceToString().lineSequence().take(14).joinToString("\n")
        )
    }

    fun read(context: Context): String = synchronized(lock) {
        runCatching { File(context.filesDir, FILE).readText() }.getOrDefault("")
    }.ifBlank { "（目前沒有記錄）" }

    /** The log with what is needed to understand it. */
    fun report(context: Context): String {
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val web = runCatching { android.webkit.WebView.getCurrentWebViewPackage()?.versionName }.getOrNull()
        return "myVideo " + info?.versionName + " · " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL +
            " · Android " + android.os.Build.VERSION.RELEASE + " · WebView " + web + "\n" + read(context).takeLast(100_000)
    }

    fun copy(context: Context) = context.getSystemService(android.content.ClipboardManager::class.java)
        .setPrimaryClip(android.content.ClipData.newPlainText("myVideo Log", report(context)))

    fun size(context: Context): Long = File(context.filesDir, FILE).length()

    fun clear(context: Context) {
        // Lines still waiting to be written belong to the old log as well.
        runCatching { writer.submit {}.get(1, java.util.concurrent.TimeUnit.SECONDS) }
        synchronized(lock) { runCatching { File(context.filesDir, FILE).delete() } }
    }
}
