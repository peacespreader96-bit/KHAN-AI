package com.akhm.app.engine

import java.io.File

/**
 * Manages persisted per-chat KV cache state files in private app storage.
 * - Tied to conversation ID + model fingerprint
 * - Total directory size capped (default 512 MB), evicting oldest files first (LRU)
 * - Deleted automatically when a chat or model is deleted
 */
class KvStateStore(
    private val baseDir: File,
    private val maxTotalBytes: Long = 512L * 1024L * 1024L
) {
    init {
        baseDir.mkdirs()
    }

    fun stateFileFor(conversationId: Long, modelFingerprint: String): File {
        val safeFp = modelFingerprint.replace(Regex("[^A-Za-z0-9_-]"), "").take(24).ifBlank { "none" }
        return File(baseDir, "kv_${conversationId}_${safeFp}.bin")
    }

    fun deleteForConversation(conversationId: Long) {
        val prefix = "kv_${conversationId}_"
        baseDir.listFiles()?.forEach { f ->
            if (f.name.startsWith(prefix)) runCatching { f.delete() }
        }
    }

    fun deleteForModel(modelFingerprint: String) {
        val safeFp = modelFingerprint.replace(Regex("[^A-Za-z0-9_-]"), "").take(24)
        if (safeFp.isBlank()) return
        val suffix = "_${safeFp}.bin"
        baseDir.listFiles()?.forEach { f ->
            if (f.name.endsWith(suffix)) runCatching { f.delete() }
        }
    }

    fun enforceCap(protectFile: File? = null) {
        val files = baseDir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxTotalBytes) return
        val protectedPath = protectFile?.absolutePath
        for (f in files) {
            if (total <= maxTotalBytes) break
            if (f.absolutePath == protectedPath) continue
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                total -= len
            }
        }
    }

    fun totalSizeBytes(): Long = baseDir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
}
