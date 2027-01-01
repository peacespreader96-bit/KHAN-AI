package com.akhm.app.util

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

object AkhmLogger {
    private const val LOG_FILE_NAME = "akhm_debug_log.txt"
    private const val MAX_RING_ENTRIES = 250

    private val HF_TOKEN_REGEX = Regex("hf_[A-Za-z0-9_\\-]{8,}")
    private val AUTH_HEADER_REGEX = Regex("(Bearer|Basic|Token)\\s+[A-Za-z0-9._\\-+/=]+", RegexOption.IGNORE_CASE)
    private val CRLF_REGEX = Regex("[\\r\\n]+")

    @Volatile private var appContext: Context? = null
    private val lock = Any()
    private val ring = ArrayDeque<String>(MAX_RING_ENTRIES)
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val diskExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "akhm-log-io").apply { priority = Thread.MIN_PRIORITY }
    }

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        diskExecutor.execute {
            runCatching {
                val localFile = File(File(ctx.filesDir, "logs"), LOG_FILE_NAME)
                if (localFile.exists() && localFile.length() > 0L) {
                    val tail = localFile.readText().takeLast(12_000)
                    if (tail.isNotBlank()) {
                        synchronized(lock) {
                            if (ring.isEmpty()) {
                                tail.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                                    AkhmValidators.appendRingLog(ring, line + "\n", MAX_RING_ENTRIES)
                                }
                            }
                        }
                    }
                }
            }
        }
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            writeLine("ERROR", "CRASH", "Uncaught exception on thread '${thread.name}'", throwable, syncDisk = true)
            prevHandler?.uncaughtException(thread, throwable)
        }
        logInfo("INIT", "KHAN-AI Engine ready (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT}, ${Build.MODEL})")
    }

    fun logInfo(tag: String, message: String) {
        writeLine("INFO", tag, sanitizeLogMessage(message), null, syncDisk = false)
    }

    fun logError(tag: String, message: String, throwable: Throwable? = null) {
        writeLine("ERROR", tag, sanitizeLogMessage(message), throwable, syncDisk = false)
    }

    internal fun sanitizeLogMessage(message: String): String {
        return message
            .replace(HF_TOKEN_REGEX, "hf_[REDACTED]")
            .replace(AUTH_HEADER_REGEX) { "${it.groupValues[1]} [REDACTED]" }
            .replace(CRLF_REGEX, " ")
    }

    private fun sanitizeStackTrace(trace: String): String {
        return trace
            .replace(HF_TOKEN_REGEX, "hf_[REDACTED]")
            .replace(AUTH_HEADER_REGEX) { "${it.groupValues[1]} [REDACTED]" }
    }

    private fun writeLine(level: String, tag: String, message: String, throwable: Throwable?, syncDisk: Boolean) {
        val ctx = appContext ?: return
        val cleanTag = tag.replace(CRLF_REGEX, "_")
        val ts: String
        val entry: String
        synchronized(lock) {
            ts = timeFmt.format(Date())
            entry = buildString {
                append("[$ts] [$level] [$cleanTag] $message\n")
                if (throwable != null) {
                    val sw = StringWriter()
                    throwable.printStackTrace(PrintWriter(sw))
                    append(sanitizeStackTrace(sw.toString()))
                    if (!endsWith("\n")) append("\n")
                }
            }
            AkhmValidators.appendRingLog(ring, entry, MAX_RING_ENTRIES)
        }

        val persistTask = {
            runCatching {
                val logDir = File(ctx.filesDir, "logs").apply { mkdirs() }
                val localFile = File(logDir, LOG_FILE_NAME)
                if (localFile.exists() && localFile.length() > 512L * 1024) {
                    localFile.writeText("--- Log rotated at $ts ---\n")
                }
                localFile.appendText(entry)
            }
            Unit
        }
        if (syncDisk) {
            persistTask()
        } else {
            diskExecutor.execute(persistTask)
        }
    }

    fun readRecentLogs(maxChars: Int = 16_000): String {
        val text = synchronized(lock) {
            if (ring.isEmpty()) return "No logs recorded yet."
            buildString {
                ring.forEach { append(it) }
            }
        }
        return if (text.length <= maxChars) text else "...\n" + text.takeLast(maxChars)
    }

    fun clearLogs(context: Context) {
        synchronized(lock) { ring.clear() }
        val ctx = context.applicationContext
        diskExecutor.execute {
            runCatching {
                val localFile = File(File(ctx.filesDir, "logs"), LOG_FILE_NAME)
                if (localFile.exists()) localFile.writeText("")
            }
        }
    }
}
