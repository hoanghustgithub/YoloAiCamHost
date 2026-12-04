package com.tontonyuta.yoloaicam

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

object AppLogger {
    private const val MAX_LINES = 120
    private const val CRASH_FILE = "last_crash.txt"

    private val lines = ArrayDeque<String>(MAX_LINES)
    private var crashFile: File? = null
    private var lastCrashInMemory: String? = null
    private var installed = false

    @Synchronized
    fun install(context: Context) {
        if (crashFile == null) {
            crashFile = File(context.applicationContext.filesDir, CRASH_FILE)
        }
        if (installed) return
        installed = true

        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            recordCrash(thread.name, throwable)
            prevHandler?.uncaughtException(thread, throwable)
        }
        log("AppLogger installed (${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE})")
    }

    @Synchronized
    fun log(message: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val entry = "[$ts] $message"
        if (lines.size >= MAX_LINES) {
            lines.removeFirst()
        }
        lines.addLast(entry)
    }

    fun logError(contextLabel: String, t: Throwable) {
        log("ERROR [$contextLabel]: ${t::class.java.simpleName}: ${t.message}")
    }

    @Synchronized
    fun recordCrash(threadName: String, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val report = buildString {
            appendLine("=== CRASH $ts (Thread: $threadName) ===")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine(sw.toString())
            appendLine("=== RECENT LOGS ===")
            lines.forEach { appendLine(it) }
        }
        try {
            crashFile?.writeText(report)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun consumeLastCrash(): String? {
        val f = crashFile ?: return null
        if (!f.exists()) return null
        return try {
            val content = f.readText()
            lastCrashInMemory = content
            f.delete()
            content
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun getLogsText(): String {
        val f = crashFile
        val crashBanner = when {
            f != null && f.exists() -> try { f.readText() + "\n" } catch (_: Exception) { "" }
            !lastCrashInMemory.isNullOrBlank() -> lastCrashInMemory + "\n"
            else -> ""
        }
        return crashBanner + lines.joinToString("\n")
    }
}
