package com.akhm.app.hub

import com.akhm.app.util.AkhmValidators
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

data class DownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long
)

sealed class DownloadResult {
    data class Success(val file: File, val sha256: String, val sizeBytes: Long) : DownloadResult()
    data class Paused(val downloadedBytes: Long) : DownloadResult()
    data class Cancelled(val reason: String = "Cancelled") : DownloadResult()
    data class Failed(val statusCode: Int, val message: String) : DownloadResult()
}

/**
 * Resumable, verified GGUF download engine.
 * - Uses `.part` temporary files and HTTP `Range: bytes=<n>-`.
 * - Appends ONLY on `206 Partial Content` with matching `Content-Range`; restarts on `200 OK`.
 * - Follows redirects manually, strips `Authorization` on cross-origin (scheme/host/port) redirects,
 *   and blocks HTTPS-to-HTTP downgrades.
 * - Verifies byte size, optional SHA-256, and GGUF magic header before atomic rename.
 */
object DownloadEngine {
    const val MIN_FREE_BUFFER_BYTES = 256L * 1024L * 1024L
    private const val MAX_REDIRECTS = 6
    private const val IO_BUFFER_BYTES = 64 * 1024
    private val CONTENT_RANGE_REGEX = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)

    fun hasSufficientStorage(targetDir: File, remainingBytes: Long): Boolean {
        val free = targetDir.usableSpace
        return free >= remainingBytes + MIN_FREE_BUFFER_BYTES
    }

    /**
     * Parses `Content-Range: bytes <start>-<end>/<total>` and returns Triple(start, end, total) or null.
     */
    fun parseContentRange(header: String?): Triple<Long, Long, Long>? {
        if (header.isNullOrBlank()) return null
        val m = CONTENT_RANGE_REGEX.matchEntire(header.trim()) ?: return null
        val start = m.groupValues[1].toLongOrNull() ?: return null
        val end = m.groupValues[2].toLongOrNull() ?: return null
        val total = if (m.groupValues[3] == "*") -1L else (m.groupValues[3].toLongOrNull() ?: return null)
        return Triple(start, end, total)
    }

    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(IO_BUFFER_BYTES)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Opens an HTTP connection following redirects manually.
     * Strips `Authorization` header whenever the redirect destination differs in scheme, host, or port,
     * and blocks HTTPS-to-HTTP protocol downgrades.
     */
    internal fun openWithSafeRedirects(
        initialUrl: String,
        token: String,
        rangeStart: Long,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 30_000
    ): HttpURLConnection {
        val originUrl = URL(initialUrl)
        var currentUrl = originUrl
        for (hop in 0..MAX_REDIRECTS) {
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("User-Agent", "KHAN-AI/3.5 (Android)")
                if (rangeStart > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStart-")
                }
                if (token.isNotBlank() && HfApiClient.isSameOrigin(originUrl, currentUrl)) {
                    setRequestProperty("Authorization", "Bearer ${token.trim()}")
                }
            }
            val code = conn.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) {
                    throw IllegalStateException("Redirect (HTTP $code) missing Location header")
                }
                val nextUrl = URL(currentUrl, loc)
                if (originUrl.protocol.equals("https", ignoreCase = true) &&
                    !nextUrl.protocol.equals("https", ignoreCase = true)
                ) {
                    throw SecurityException("Blocked insecure HTTPS-to-${nextUrl.protocol.uppercase()} redirect")
                }
                currentUrl = nextUrl
                continue
            }
            return conn
        }
        throw IllegalStateException("Too many redirects while downloading")
    }

    fun downloadFile(
        url: String,
        partFile: File,
        destFile: File,
        expectedSize: Long = -1L,
        expectedSha256: String = "",
        token: String = "",
        verifyGgufMagic: Boolean = true,
        checkStorage: Boolean = true,
        pauseFlag: AtomicBoolean = AtomicBoolean(false),
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (DownloadProgress) -> Unit = {}
    ): DownloadResult {
        partFile.parentFile?.mkdirs()
        destFile.parentFile?.mkdirs()

        if (cancelFlag.get()) {
            partFile.delete()
            return DownloadResult.Cancelled()
        }

        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        if (expectedSize > 0L && existingBytes > expectedSize) {
            partFile.delete()
            existingBytes = 0L
        }

        if (checkStorage && expectedSize > 0L) {
            val remaining = (expectedSize - existingBytes).coerceAtLeast(0L)
            val parent = destFile.parentFile ?: File(".")
            if (!hasSufficientStorage(parent, remaining)) {
                return DownloadResult.Failed(
                    statusCode = -2,
                    message = "Insufficient storage space. Free at least ${(remaining + MIN_FREE_BUFFER_BYTES) / (1024 * 1024)} MB and retry."
                )
            }
        }

        if (expectedSize > 0L && existingBytes == expectedSize) {
            return verifyAndCommit(partFile, destFile, expectedSize, expectedSha256, verifyGgufMagic)
        }

        var conn: HttpURLConnection? = null
        try {
            conn = openWithSafeRedirects(url, token, existingBytes)
            val code = conn.responseCode

            if (code == 416) {
                conn.disconnect()
                partFile.delete()
                existingBytes = 0L
                conn = openWithSafeRedirects(url, token, 0L)
            }

            val activeCode = conn.responseCode
            if (activeCode == 401 || activeCode == 403) {
                return DownloadResult.Failed(
                    activeCode,
                    "Access denied (HTTP $activeCode). Accept the model license on Hugging Face and check your read token."
                )
            }
            if (activeCode == 404) {
                return DownloadResult.Failed(404, "File not found on server (HTTP 404).")
            }
            if (activeCode == 429) {
                return DownloadResult.Failed(429, "Rate limited by server (HTTP 429). Please retry shortly.")
            }

            var appendMode = false
            var totalExpected = expectedSize

            when (activeCode) {
                206 -> {
                    val range = parseContentRange(conn.getHeaderField("Content-Range"))
                    if (existingBytes > 0L && range != null && range.first == existingBytes) {
                        appendMode = true
                        if (totalExpected <= 0L && range.third > 0L) {
                            totalExpected = range.third
                        }
                    } else {
                        conn.disconnect()
                        partFile.delete()
                        existingBytes = 0L
                        conn = openWithSafeRedirects(url, token, 0L)
                        if (conn.responseCode != 200) {
                            return DownloadResult.Failed(conn.responseCode, "Server rejected restart (HTTP ${conn.responseCode}).")
                        }
                        appendMode = false
                        val cl = conn.contentLengthLong
                        if (totalExpected <= 0L && cl > 0L) totalExpected = cl
                    }
                }
                200 -> {
                    appendMode = false
                    existingBytes = 0L
                    val cl = conn.contentLengthLong
                    if (totalExpected <= 0L && cl > 0L) totalExpected = cl
                }
                else -> {
                    return DownloadResult.Failed(activeCode, "Download failed (HTTP $activeCode).")
                }
            }

            var downloaded = if (appendMode) existingBytes else 0L
            val startNs = System.nanoTime()
            val startDownloaded = downloaded
            var lastEmitMs = 0L

            conn.inputStream.use { input ->
                if (appendMode) {
                    RandomAccessFile(partFile, "rw").use { raf ->
                        raf.seek(existingBytes)
                        val buf = ByteArray(IO_BUFFER_BYTES)
                        while (true) {
                            if (cancelFlag.get()) {
                                partFile.delete()
                                return DownloadResult.Cancelled()
                            }
                            if (pauseFlag.get()) {
                                return DownloadResult.Paused(downloaded)
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            raf.write(buf, 0, n)
                            downloaded += n
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastEmitMs >= 150L) {
                                lastEmitMs = nowMs
                                val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                                val speed = ((downloaded - startDownloaded) / elapsedSec).toLong()
                                onProgress(DownloadProgress(downloaded, totalExpected, speed))
                            }
                        }
                    }
                } else {
                    FileOutputStream(partFile, false).use { out ->
                        val buf = ByteArray(IO_BUFFER_BYTES)
                        while (true) {
                            if (cancelFlag.get()) {
                                partFile.delete()
                                return DownloadResult.Cancelled()
                            }
                            if (pauseFlag.get()) {
                                return DownloadResult.Paused(downloaded)
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            downloaded += n
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastEmitMs >= 150L) {
                                lastEmitMs = nowMs
                                val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                                val speed = ((downloaded - startDownloaded) / elapsedSec).toLong()
                                onProgress(DownloadProgress(downloaded, totalExpected, speed))
                            }
                        }
                    }
                }
            }

            onProgress(DownloadProgress(downloaded, totalExpected, 0L))
            return verifyAndCommit(partFile, destFile, totalExpected, expectedSha256, verifyGgufMagic)
        } catch (t: Throwable) {
            if (cancelFlag.get()) {
                partFile.delete()
                return DownloadResult.Cancelled()
            }
            if (pauseFlag.get()) {
                return DownloadResult.Paused(if (partFile.exists()) partFile.length() else 0L)
            }
            return DownloadResult.Failed(-1, t.message ?: "Network error during download")
        } finally {
            conn?.disconnect()
        }
    }

    private fun verifyAndCommit(
        partFile: File,
        destFile: File,
        expectedSize: Long,
        expectedSha256: String,
        verifyGgufMagic: Boolean
    ): DownloadResult {
        val actualSize = partFile.length()
        if (expectedSize > 0L && actualSize != expectedSize) {
            return DownloadResult.Failed(
                -3,
                "Downloaded file is truncated ($actualSize of $expectedSize bytes). Tap Retry to resume."
            )
        }
        if (verifyGgufMagic) {
            val magic = ByteArray(4)
            val read = runCatching { FileInputStream(partFile).use { it.read(magic) } }.getOrDefault(0)
            if (read < 4 || !AkhmValidators.validateGgufMagic(magic)) {
                partFile.delete()
                return DownloadResult.Failed(-4, "Downloaded file is not a valid GGUF model (invalid magic header).")
            }
        }
        val actualSha = computeSha256(partFile)
        if (expectedSha256.isNotBlank() && !actualSha.equals(expectedSha256.trim(), ignoreCase = true)) {
            partFile.delete()
            return DownloadResult.Failed(-5, "SHA-256 verification failed. The corrupted file was discarded.")
        }
        // Atomic POSIX rename replaces destFile directly without pre-deleting it first.
        var renamed = partFile.renameTo(destFile)
        if (!renamed) {
            if (destFile.exists()) destFile.delete()
            renamed = partFile.renameTo(destFile)
        }
        if (!renamed) {
            partFile.copyTo(destFile, overwrite = true)
            partFile.delete()
        }
        return DownloadResult.Success(destFile, actualSha, actualSize)
    }
}
