package com.netforge.booster.util

import android.content.Context
import android.os.Build
import com.netforge.booster.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Global uncaught exception recorder.
 * Atomically persists timestamp, app version, SDK, device model, and stack trace (capped at 16 KB)
 * to filesDir/last_crash.txt while preserving and delegating to the original default handler.
 */
object NetForgeCrashHandler {

    const val CRASH_LOG_FILE_NAME = "last_crash.txt"
    const val MAX_CRASH_LOG_BYTES = 16 * 1024

    private val installed = AtomicBoolean(false)
    private val handlingCrash = AtomicBoolean(false)

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (handlingCrash.compareAndSet(false, true)) {
                try {
                    val report = formatCrashReport(
                        timestampIso = formatUtcTimestamp(System.currentTimeMillis()),
                        appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        sdkInt = Build.VERSION.SDK_INT,
                        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                        threadName = thread.name,
                        throwable = throwable,
                        maxBytes = MAX_CRASH_LOG_BYTES,
                    )
                    writeAtomically(File(appContext.filesDir, CRASH_LOG_FILE_NAME), report)
                } catch (_: Throwable) {
                    // Never throw inside the crash handler.
                } finally {
                    handlingCrash.set(false)
                }
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun readLastCrashLog(context: Context): String? = runCatching {
        val file = File(context.applicationContext.filesDir, CRASH_LOG_FILE_NAME)
        if (!file.exists()) return null
        file.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }
    }.getOrNull()

    fun clearLastCrashLog(context: Context) {
        runCatching {
            val file = File(context.applicationContext.filesDir, CRASH_LOG_FILE_NAME)
            if (file.exists()) {
                file.delete()
            }
            val tmp = File(context.applicationContext.filesDir, "$CRASH_LOG_FILE_NAME.tmp")
            if (tmp.exists()) {
                tmp.delete()
            }
        }
    }

    internal fun formatCrashReport(
        timestampIso: String,
        appVersion: String,
        sdkInt: Int,
        deviceModel: String,
        threadName: String,
        throwable: Throwable,
        maxBytes: Int = MAX_CRASH_LOG_BYTES,
    ): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val raw = buildString {
            appendLine("=== NetForge Crash Report ===")
            appendLine("Timestamp: $timestampIso")
            appendLine("App Version: $appVersion")
            appendLine("Android SDK: $sdkInt")
            appendLine("Device: $deviceModel")
            appendLine("Thread: $threadName")
            appendLine("---")
            append(sw.toString())
        }
        return truncateUtf8(raw, maxBytes)
    }

    internal fun truncateUtf8(text: String, maxBytes: Int = MAX_CRASH_LOG_BYTES): String {
        if (maxBytes <= 0) return ""
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text

        val marker = "\n...[TRUNCATED AT 16 KB]"
        val markerBytes = marker.toByteArray(Charsets.UTF_8)
        val budget = (maxBytes - markerBytes.size).coerceAtLeast(0)
        if (budget == 0) {
            return String(bytes, 0, maxBytes, Charsets.UTF_8)
        }

        // Avoid splitting a multi-byte UTF-8 sequence at the boundary.
        var cut = budget
        while (cut > 0 && (bytes[cut].toInt() and 0xC0) == 0x80) {
            cut--
        }
        return String(bytes, 0, cut, Charsets.UTF_8) + marker
    }

    private fun formatUtcTimestamp(epochMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(epochMs))
    }

    private fun writeAtomically(target: File, content: String) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
