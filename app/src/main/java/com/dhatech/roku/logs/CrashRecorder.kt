package com.dhatech.roku.logs

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persists uncaught exceptions (and critical handled errors) to app-private
 * storage so [Logs.collect] still carries the exact stack trace after Android
 * kills and restarts the process.
 */
object CrashRecorder {

    private const val TAG = "CrashRecorder"
    private const val CRASH_FILE_NAME = "crash_log.txt"
    private const val MAX_CRASH_BYTES = 32 * 1024

    private val installed = AtomicBoolean(false)
    private val fileLock = Any()

    /** Installs the default uncaught-exception handler once per process. */
    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            recordEntry(appContext, "FATAL", thread.name, throwable)
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    /** Records a recovered or caught error that would otherwise be hidden after restart. */
    fun recordNonFatal(context: Context, source: String, throwable: Throwable) {
        Log.e(TAG, "Non-fatal error in $source", throwable)
        recordEntry(context.applicationContext, "NON-FATAL", source, throwable)
    }

    /** Returns recorded crash entries (newest first), or null if none exist. */
    fun read(context: Context): String? = synchronized(fileLock) {
        runCatching {
            val file = File(context.filesDir, CRASH_FILE_NAME)
            if (!file.exists()) return@runCatching null
            file.readText().ifBlank { null }
        }.getOrNull()
    }

    private fun recordEntry(context: Context, severity: String, threadOrSource: String, throwable: Throwable) {
        runCatching {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())
            val stack = stackTraceOf(throwable)
            val entry = buildString {
                appendLine("=== $severity @ $stamp ===")
                appendLine(
                    "App: ${appVersion(context)} | " +
                        "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | " +
                        "${Build.MANUFACTURER} ${Build.MODEL}",
                )
                appendLine("Thread/Source: $threadOrSource")
                appendLine(stack.trimEnd())
                appendLine()
            }
            synchronized(fileLock) {
                val file = File(context.filesDir, CRASH_FILE_NAME)
                val existing = if (file.exists()) file.readText() else ""
                val combined = (entry + existing).let { text ->
                    if (text.length > MAX_CRASH_BYTES) text.substring(0, MAX_CRASH_BYTES) else text
                }
                file.writeText(combined)
            }
        }
    }

    private fun stackTraceOf(throwable: Throwable): String {
        val writer = StringWriter()
        throwable.printStackTrace(PrintWriter(writer))
        return writer.toString()
    }

    private fun appVersion(context: Context): String = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager
            .getPackageInfo(context.packageName, 0)
            .versionName
            .orEmpty()
            .ifBlank { "?" }
    }.getOrDefault("?")
}
