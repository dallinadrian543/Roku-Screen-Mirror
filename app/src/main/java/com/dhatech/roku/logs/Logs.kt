package com.dhatech.roku.logs

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Bundles the information a problem report needs: this app's recent logcat
 * output plus the device context, power/background state, and historical exit
 * reasons, written to one shareable text file.
 *
 * An unprivileged `logcat` invocation only returns entries logged by our own
 * UID — everything else is filtered by logd — so the dump stays small and
 * contains no other apps' data by construction.
 */
object Logs {

    /** Writes the log bundle to the cache dir and returns the file for sharing. */
    fun collect(context: Context): File {
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "roku-cast-logs-$stamp.txt")

        file.bufferedWriter().use { out ->
            out.appendLine("Roku Screen Mirroring ${appVersion(context)}")
            out.appendLine(
                "Device: ${Build.MANUFACTURER} ${Build.MODEL}, " +
                    "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            )
            out.appendLine("Collected: ${Date()}")
            out.appendLine()
            out.appendLine("---- runtime state ----")
            out.appendLine(dumpRuntimeState(context))
            out.appendLine()
            out.appendLine("---- recorded crashes ----")
            out.appendLine(CrashRecorder.read(context) ?: "none")
            out.appendLine()
            out.appendLine("---- recent process exits ----")
            out.appendLine(dumpExitReasons(context))
            out.appendLine()
            out.appendLine("---- logcat crash buffer (uid) ----")
            out.appendLine(dumpCrashBuffer() ?: "none")
            out.appendLine()
            out.appendLine("---- logcat (pid ${Process.myPid()}) ----")
            out.appendLine(dumpLogcat())
        }
        return file
    }

    private fun dumpRuntimeState(context: Context): String = buildString {
        val power = context.getSystemService(PowerManager::class.java)
        val activity = context.getSystemService(ActivityManager::class.java)
        val usage = context.getSystemService(UsageStatsManager::class.java)
        appendLine("ignoringBatteryOptimizations=${power?.isIgnoringBatteryOptimizations(context.packageName)}")
        appendLine("powerSaveMode=${power?.isPowerSaveMode}")
        appendLine("backgroundRestricted=${activity?.isBackgroundRestricted}")
        appendLine("appStandbyBucket=${standbyBucketName(usage?.appStandbyBucket)}")
        appendLine("RECORD_AUDIO=${isGranted(context, Manifest.permission.RECORD_AUDIO)}")
        appendLine("POST_NOTIFICATIONS=${isGranted(context, Manifest.permission.POST_NOTIFICATIONS)}")
        appendLine("NEARBY_WIFI_DEVICES=${isGranted(context, Manifest.permission.NEARBY_WIFI_DEVICES)}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            appendLine("ACCESS_LOCAL_NETWORK=${isGranted(context, Manifest.permission.ACCESS_LOCAL_NETWORK)}")
        }
    }.trimEnd()

    private fun dumpExitReasons(context: Context): String = runCatching {
        val activity = context.getSystemService(ActivityManager::class.java) ?: return "unavailable"
        val exits = activity.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_REASONS)
        if (exits.isEmpty()) return "none"
        exits.joinToString("\n") { info ->
            val whenText = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(info.timestamp))
            val tracePreview = readExitTracePreview(info)
            buildString {
                append(
                    "$whenText pid=${info.pid} reason=${exitReasonName(info.reason)} " +
                        "status=${info.status} importance=${info.importance} " +
                        "pss=${info.pss}KB rss=${info.rss}KB desc=${info.description}",
                )
                if (!tracePreview.isNullOrBlank()) {
                    append('\n')
                    append(tracePreview)
                }
            }
        }
    }.getOrElse { "error: ${it.message}" }

    private fun readExitTracePreview(info: ApplicationExitInfo): String? = runCatching {
        info.traceInputStream?.bufferedReader()?.use { reader ->
            val buffer = CharArray(MAX_EXIT_TRACE_CHARS)
            val count = reader.read(buffer)
            if (count > 0) String(buffer, 0, count).trim() else null
        }
    }.getOrNull()

    private fun isGranted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun standbyBucketName(bucket: Int?): String = when (bucket) {
        STANDBY_BUCKET_EXEMPTED -> "EXEMPTED"
        UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "ACTIVE"
        UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "WORKING_SET"
        UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "FREQUENT"
        UsageStatsManager.STANDBY_BUCKET_RARE -> "RARE"
        UsageStatsManager.STANDBY_BUCKET_RESTRICTED -> "RESTRICTED"
        else -> bucket?.toString() ?: "unknown"
    }

    private fun exitReasonName(reason: Int): String = EXIT_REASON_NAMES[reason] ?: "CODE_$reason"

    private val EXIT_REASON_NAMES: Map<Int, String> = mapOf(
        ApplicationExitInfo.REASON_ANR to "ANR",
        ApplicationExitInfo.REASON_CRASH to "CRASH",
        ApplicationExitInfo.REASON_CRASH_NATIVE to "CRASH_NATIVE",
        ApplicationExitInfo.REASON_DEPENDENCY_DIED to "DEPENDENCY_DIED",
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to "EXCESSIVE_RESOURCE_USAGE",
        ApplicationExitInfo.REASON_EXIT_SELF to "EXIT_SELF",
        ApplicationExitInfo.REASON_FREEZER to "FREEZER",
        ApplicationExitInfo.REASON_LOW_MEMORY to "LOW_MEMORY",
        ApplicationExitInfo.REASON_OTHER to "OTHER",
        ApplicationExitInfo.REASON_PERMISSION_CHANGE to "PERMISSION_CHANGE",
        ApplicationExitInfo.REASON_SIGNALED to "SIGNALED",
        ApplicationExitInfo.REASON_USER_REQUESTED to "USER_REQUESTED",
        ApplicationExitInfo.REASON_USER_STOPPED to "USER_STOPPED",
    )

    private fun appVersion(context: Context): String = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager
            .getPackageInfo(context.packageName, 0)
            .versionName
            .orEmpty()
            .ifBlank { "?" }
    }.getOrDefault("?")

    private fun dumpCrashBuffer(): String? = runCatching {
        val process = Runtime.getRuntime().exec(arrayOf("logcat", "-b", "crash", "-d", "-v", "time"))
        val output = process.inputStream.use { it.readBytes().decodeToString() }
        process.waitFor()
        process.destroy()
        output.ifBlank { null }
    }.getOrNull()

    /**
     * `logcat -d` (dump and exit). Returns null on failure so the bundle keeps
     * whatever context it already has — a missing log should not block sharing.
     */
    private fun dumpLogcat(): String? = runCatching {
        val process = Runtime.getRuntime().exec(
            arrayOf("logcat", "-d", "-v", "time", "--pid=${Process.myPid()}"),
        )
        val output = process.inputStream.use { it.readBytes().decodeToString() }
        process.waitFor()
        process.destroy()
        output.ifBlank { null }
    }.getOrNull()

    private const val MAX_EXIT_REASONS = 10
    private const val MAX_EXIT_TRACE_CHARS = 4_096
    private const val STANDBY_BUCKET_EXEMPTED = 5
}
