package com.akhm.app

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PrintWriter
import java.io.StringReader
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

fun interface TokenCallback {
    fun onTokenUtf8(bytes: ByteArray)
}

fun interface SdProgressCallback {
    fun onProgress(step: Int, total: Int)
}

object AkhmNative {
    val llmAvailable: Boolean = try {
        System.loadLibrary("akhm_llm")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    val sdAvailable: Boolean = try {
        System.loadLibrary("akhm_sd")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    external fun nativeLlmLoad(
        modelPath: String,
        mmprojPath: String,
        nCtx: Int,
        nThreads: Int,
        nThreadsBatch: Int,
        useMmap: Boolean,
        kvQ8: Boolean,
        nGpuLayers: Int
    ): Boolean

    external fun nativeLlmUnload()
    external fun nativeLlmStop(genId: Long)
    external fun nativeLlmHasVision(): Boolean
    external fun nativeLlmLastError(): String
    external fun nativeLlmFormatChat(
        roles: Array<String>,
        contents: Array<String>,
        addAssistant: Boolean
    ): String

    external fun nativeLlmGenerate(
        genId: Long,
        prompt: String,
        imagePaths: Array<String>,
        maxTokens: Int,
        temp: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
        callback: TokenCallback
    ): Float

    external fun nativeSdLoad(
        modelPath: String,
        vaePath: String,
        taesdPath: String,
        nThreads: Int,
        runOnce: Boolean
    ): Boolean

    external fun nativeSdUnload()
    external fun nativeSdLastError(): String
    external fun nativeSdCancel()
    external fun nativeSdGenerate(
        prompt: String,
        negativePrompt: String,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        seed: Long,
        samplerMethod: String,
        loraPath: String,
        loraStrength: Float,
        vaeTiling: Boolean,
        callback: SdProgressCallback
    ): ByteArray?
}

// --- Global Persistent Error & Crash Logger (SAF User Directory + Local Fallback) ---

object AkhmLogger {
    private const val PREF_LOG_TREE_URI = "log_tree_uri"
    private const val PREF_LOG_FILE_URI = "log_file_uri"
    private const val LOG_FILE_NAME = "akhm_debug_log.txt"

    @Volatile private var appContext: Context? = null
    private val lock = Any()
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            logError("CRASH", "Uncaught exception on thread '${thread.name}'", throwable)
            prevHandler?.uncaughtException(thread, throwable)
        }
        logInfo("INIT", "AKHM Logger initialized (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT}, ${Build.MODEL})")
    }

    fun setLogDirectory(context: Context, treeUri: Uri): Boolean {
        val ctx = context.applicationContext
        appContext = ctx
        return runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { ctx.contentResolver.takePersistableUriPermission(treeUri, flags) }

            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
            // Reuse existing akhm_debug_log.txt if present, otherwise create it
            val existingUri = findExistingLogUri(ctx, treeUri)
            val fileUri = existingUri ?: DocumentsContract.createDocument(
                ctx.contentResolver,
                parentDocUri,
                "text/plain",
                LOG_FILE_NAME
            ) ?: error("DocumentsContract.createDocument returned null")

            ctx.getSharedPreferences("akhm_prefs_v2", Context.MODE_PRIVATE).edit()
                .putString(PREF_LOG_TREE_URI, treeUri.toString())
                .putString(PREF_LOG_FILE_URI, fileUri.toString())
                .apply()

            logInfo("LOGGER", "User selected external log directory: $treeUri")
            true
        }.getOrElse { e ->
            logError("LOGGER", "Failed to bind user log directory", e)
            false
        }
    }

    private fun findExistingLogUri(ctx: Context, treeUri: Uri): Uri? {
        return runCatching {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
            ctx.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val docId = c.getString(0)
                    val name = c.getString(1)
                    if (name == LOG_FILE_NAME) {
                        return@runCatching DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    }
                }
            }
            null
        }.getOrNull()
    }

    fun getLogFolderLabel(context: Context): String {
        val uriStr = context.getSharedPreferences("akhm_prefs_v2", Context.MODE_PRIVATE)
            .getString(PREF_LOG_TREE_URI, null)
        return if (!uriStr.isNullOrBlank()) {
            Uri.decode(uriStr).substringAfterLast("tree/").ifBlank { uriStr }
        } else {
            "App Private Storage (Tap to choose folder)"
        }
    }

    fun logInfo(tag: String, message: String) {
        writeLine("INFO", tag, message, null)
    }

    fun logError(tag: String, message: String, throwable: Throwable? = null) {
        writeLine("ERROR", tag, message, throwable)
    }

    private fun writeLine(level: String, tag: String, message: String, throwable: Throwable?) {
        val ctx = appContext ?: return
        val ts = synchronized(lock) { timeFmt.format(Date()) }
        val entry = buildString {
            append("[$ts] [$level] [$tag] $message\n")
            if (throwable != null) {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                append(sw.toString())
                if (!endsWith("\n")) append("\n")
            }
        }
        synchronized(lock) {
            // 1. Always write to private fallback log
            runCatching {
                val logDir = File(ctx.filesDir, "logs").apply { mkdirs() }
                val localFile = File(logDir, LOG_FILE_NAME)
                if (localFile.exists() && localFile.length() > 2L * 1024 * 1024) {
                    localFile.writeText("--- Log rotated at $ts ---\n")
                }
                localFile.appendText(entry)
            }
            // 2. Also append to user-selected SAF directory if configured
            val prefs = ctx.getSharedPreferences("akhm_prefs_v2", Context.MODE_PRIVATE)
            val fileUriStr = prefs.getString(PREF_LOG_FILE_URI, null)
            if (!fileUriStr.isNullOrBlank()) {
                runCatching {
                    val uri = Uri.parse(fileUriStr)
                    ctx.contentResolver.openOutputStream(uri, "wa")?.use { out ->
                        out.write(entry.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                }
            }
        }
    }

    fun readRecentLogs(context: Context, maxChars: Int = 12_000): String {
        return runCatching {
            val localFile = File(File(context.filesDir, "logs"), LOG_FILE_NAME)
            if (!localFile.exists()) return "No logs recorded yet."
            val text = localFile.readText()
            if (text.length <= maxChars) text else "...\n" + text.takeLast(maxChars)
        }.getOrDefault("Unable to read log file.")
    }

    fun clearLogs(context: Context) {
        synchronized(lock) {
            runCatching {
                val localFile = File(File(context.filesDir, "logs"), LOG_FILE_NAME)
                if (localFile.exists()) localFile.writeText("")
            }
            val fileUriStr = context.getSharedPreferences("akhm_prefs_v2", Context.MODE_PRIVATE)
                .getString(PREF_LOG_FILE_URI, null)
            if (!fileUriStr.isNullOrBlank()) {
                runCatching {
                    context.contentResolver.openOutputStream(Uri.parse(fileUriStr), "wt")?.use { out ->
                        out.write(ByteArray(0))
                        out.flush()
                    }
                }
            }
        }
    }
}

// --- Domain Data Models ---

data class InferenceSettings(
    val temp: Float = 0.6f,
    val topP: Float = 0.90f,
    val topK: Int = 40,
    val repeatPenalty: Float = 1.1f,
    val nCtx: Int = 4096,
    val maxTokens: Int = 1024,
    val kvQ8: Boolean = true,
    val useMmap: Boolean = true,
    val enableThinking: Boolean = false,
    val useVulkan: Boolean = false,
    val systemPrompt: String = ""
)

data class LocalModel(
    val id: Long = 0,
    val name: String,
    val path: String,
    val type: String, // "GGUF", "MMPROJ", "SD_CHECKPOINT", "SD_VAE", "SD_TAESD", "SD_LORA"
    val sizeBytes: Long,
    val mmprojPath: String = ""
)

data class ChatAttachment(
    val name: String,
    val kind: String, // "IMAGE", "PDF", "DOCX", "TXT"
    val localPath: String = "",
    val extractedText: String = ""
)

data class ChatMessage(
    val id: Long = 0,
    val conversationId: Long,
    val role: String, // "user" or "assistant"
    val content: String,
    val thinking: String = "",
    val tps: Float = 0f,
    val attachmentsSummary: String = "",
    val llmPrompt: String = "",
    val imagePaths: List<String> = emptyList(),
    val timestamp: Long = System.currentTimeMillis()
)

data class Conversation(
    val id: Long,
    val title: String,
    val updatedAt: Long
)

data class SdGalleryItem(
    val id: Long = 0,
    val path: String,
    val prompt: String,
    val width: Int,
    val height: Int,
    val steps: Int,
    val seed: Long,
    val createdAt: Long = System.currentTimeMillis()
)

data class DeviceHealth(
    val socLabel: String,
    val bigCoreCount: Int,
    val totalCores: Int,
    val availRamMb: Long,
    val totalRamMb: Long,
    val vulkanVersionLabel: String,
    val vulkanEligible: Boolean,
    val thermalLabel: String,
    val thermalThrottled: Boolean
)

data class ThinkSplit(val thinking: String, val answer: String)

data class SdZipAudit(
    val supported: Boolean,
    val checkpointEntry: String?,
    val vaeEntry: String?,
    val taesdEntry: String?,
    val loraEntry: String?,
    val reason: String
)

// --- Pure, JVM-Testable Engineering Utilities ---

object AkhmValidators {
    private val GGUF_MAGIC = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())
    private const val MEDIA_MARKER = "<__media__>"

    fun validateGgufMagic(header: ByteArray): Boolean {
        if (header.size < 4) return false
        for (i in 0..3) {
            if (header[i] != GGUF_MAGIC[i]) return false
        }
        return true
    }

    fun isSafeZipPath(entryName: String): Boolean {
        if (entryName.isBlank()) return false
        if (entryName.startsWith("/") || entryName.startsWith("\\")) return false
        val normalized = entryName.replace('\\', '/')
        return normalized.split('/').none { it == ".." }
    }

    fun classifySdArchiveEntries(entries: List<String>): SdZipAudit {
        if (entries.any { !isSafeZipPath(it) }) {
            return SdZipAudit(false, null, null, null, null, "Rejected: unsafe path traversal entry in ZIP.")
        }
        val lower = entries.map { it to it.lowercase() }
        val checkpoint = lower.firstOrNull { (_, l) ->
            (l.endsWith(".safetensors") || l.endsWith(".ckpt") || l.endsWith(".gguf")) &&
                !l.contains("vae") && !l.contains("taesd") && !l.contains("lora")
        }?.first
        val vae = lower.firstOrNull { (_, l) ->
            (l.endsWith(".safetensors") || l.endsWith(".pt") || l.endsWith(".ckpt")) && l.contains("vae") && !l.contains("taesd")
        }?.first
        val taesd = lower.firstOrNull { (_, l) ->
            (l.endsWith(".safetensors") || l.endsWith(".pth") || l.endsWith(".pt")) && l.contains("taesd")
        }?.first
        val lora = lower.firstOrNull { (_, l) ->
            l.endsWith(".safetensors") && l.contains("lora")
        }?.first

        if (checkpoint != null) {
            return SdZipAudit(true, checkpoint, vae, taesd, lora, "Valid Stable Diffusion checkpoint package.")
        }
        val hasDiffusers = lower.any { (_, l) -> l.endsWith("model_index.json") }
        val hasOnnx = lower.any { (_, l) -> l.endsWith(".onnx") || l.endsWith(".mnn") }
        return when {
            hasOnnx -> SdZipAudit(false, null, null, null, null, "Unsupported: ONNX/MNN archive cannot run in stable-diffusion.cpp. Import a .safetensors, .ckpt, or .gguf model.")
            hasDiffusers -> SdZipAudit(false, null, null, null, null, "Unsupported: Diffusers folder ZIP detected without a single checkpoint. Convert to .safetensors or .gguf first.")
            else -> SdZipAudit(false, null, null, null, null, "Unsupported ZIP: no .safetensors, .ckpt, or .gguf checkpoint found.")
        }
    }

    fun sanitizeMediaMarkers(text: String): String {
        return text.replace(MEDIA_MARKER, "").trim()
    }

    fun computeInSampleSize(srcWidth: Int, srcHeight: Int, reqMaxEdge: Int): Int {
        var inSampleSize = 1
        val maxDim = maxOf(srcWidth, srcHeight)
        if (maxDim > reqMaxEdge && reqMaxEdge > 0) {
            while ((maxDim / (inSampleSize * 2)) >= reqMaxEdge) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
    }

    private fun stripStrayThinkTags(s: String): String {
        return s
            .replace("<no_think>", "")
            .replace("</no_think>", "")
            .replace("/no_think", "")
            .replace("<think>", "")
            .replace("</think>", "")
            .trim()
    }

    fun splitThinkingBlocks(raw: String, expectOpenThink: Boolean = false): ThinkSplit {
        val cleaned = raw.replace("<no_think>", "").replace("</no_think>", "")
        val start = cleaned.indexOf("<think>")
        if (start != -1) {
            val end = cleaned.indexOf("</think>", start + 7)
            return if (end != -1) {
                val thought = stripStrayThinkTags(cleaned.substring(start + 7, end))
                val answer = stripStrayThinkTags(cleaned.substring(0, start) + cleaned.substring(end + 8))
                ThinkSplit(thought, answer)
            } else {
                val thought = stripStrayThinkTags(cleaned.substring(start + 7))
                val answer = stripStrayThinkTags(cleaned.substring(0, start))
                ThinkSplit(thought, answer)
            }
        }

        val closeOnly = cleaned.indexOf("</think>")
        if (closeOnly != -1) {
            val thought = stripStrayThinkTags(cleaned.substring(0, closeOnly))
            val answer = stripStrayThinkTags(cleaned.substring(closeOnly + 8))
            return ThinkSplit(thought, answer)
        }

        if (expectOpenThink && cleaned.isNotBlank()) {
            return ThinkSplit(stripStrayThinkTags(cleaned), "")
        }

        return ThinkSplit("", stripStrayThinkTags(cleaned))
    }

    fun selectBigCoreCount(cpuMaxFreqsKhz: List<Long>): Int {
        val valid = cpuMaxFreqsKhz.filter { it > 0L }
        if (valid.isEmpty()) return 2
        val maxFreq = valid.max()
        val threshold = (maxFreq * 85L) / 100L
        return valid.count { it >= threshold }.coerceIn(1, 4)
    }

    fun extractDocxXmlText(xmlContent: String, maxChars: Int = 24_000): String {
        val sb = StringBuilder()
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val handler = object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = if (!localName.isNullOrEmpty()) localName else qName?.substringAfter(':') ?: ""
                if (tag == "p" && sb.isNotEmpty() && sb.last() != '\n') {
                    sb.append('\n')
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (sb.length < maxChars) {
                    val remaining = maxChars - sb.length
                    sb.append(ch, start, length.coerceAtMost(remaining))
                }
            }
        }
        factory.newSAXParser().parse(InputSource(StringReader(xmlContent)), handler)
        return sb.toString().trim().take(maxChars)
    }

    fun truncateToCharBudget(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        return text.take(maxChars) + "\n...[truncated to fit context budget]"
    }
}

// --- SQLite Offline Store ---

class AkhmDb(context: Context) : SQLiteOpenHelper(context, "akhm_v2.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE conversations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                conversation_id INTEGER NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                thinking TEXT NOT NULL DEFAULT '',
                tps REAL NOT NULL DEFAULT 0,
                attachments_summary TEXT NOT NULL DEFAULT '',
                llm_prompt TEXT NOT NULL DEFAULT '',
                image_paths TEXT NOT NULL DEFAULT '',
                timestamp INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE models (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                path TEXT NOT NULL UNIQUE,
                type TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                mmproj_path TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE sd_gallery (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                path TEXT NOT NULL,
                prompt TEXT NOT NULL,
                width INTEGER NOT NULL,
                height INTEGER NOT NULL,
                steps INTEGER NOT NULL,
                seed INTEGER NOT NULL,
                created_at INTEGER NOT NULL
            )
        """)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val cols = mutableSetOf<String>()
            db.rawQuery("PRAGMA table_info(messages)", null).use { c ->
                while (c.moveToNext()) cols.add(c.getString(1))
            }
            if ("llm_prompt" !in cols) {
                db.execSQL("ALTER TABLE messages ADD COLUMN llm_prompt TEXT NOT NULL DEFAULT ''")
            }
            if ("image_paths" !in cols) {
                db.execSQL("ALTER TABLE messages ADD COLUMN image_paths TEXT NOT NULL DEFAULT ''")
            }
        }
    }

    fun createConversation(title: String = "New Chat"): Long {
        val cv = ContentValues().apply {
            put("title", title)
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("conversations", null, cv)
    }

    fun listConversations(): List<Conversation> {
        val out = mutableListOf<Conversation>()
        readableDatabase.rawQuery("SELECT id, title, updated_at FROM conversations ORDER BY updated_at DESC", null).use { c ->
            while (c.moveToNext()) {
                out.add(Conversation(c.getLong(0), c.getString(1), c.getLong(2)))
            }
        }
        return out
    }

    fun updateConversationTitle(id: Long, title: String) {
        val cv = ContentValues().apply {
            put("title", title.take(60))
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("conversations", cv, "id = ?", arrayOf(id.toString()))
    }

    fun deleteConversation(id: Long) {
        writableDatabase.delete("messages", "conversation_id = ?", arrayOf(id.toString()))
        writableDatabase.delete("conversations", "id = ?", arrayOf(id.toString()))
    }

    fun insertMessage(msg: ChatMessage): Long {
        val cv = ContentValues().apply {
            put("conversation_id", msg.conversationId)
            put("role", msg.role)
            put("content", msg.content)
            put("thinking", msg.thinking)
            put("tps", msg.tps)
            put("attachments_summary", msg.attachmentsSummary)
            put("llm_prompt", msg.llmPrompt)
            put("image_paths", msg.imagePaths.joinToString("\n"))
            put("timestamp", msg.timestamp)
        }
        val id = writableDatabase.insert("messages", null, cv)
        val upd = ContentValues().apply { put("updated_at", System.currentTimeMillis()) }
        writableDatabase.update("conversations", upd, "id = ?", arrayOf(msg.conversationId.toString()))
        return id
    }

    fun listMessages(conversationId: Long): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT id, conversation_id, role, content, thinking, tps, attachments_summary, llm_prompt, image_paths, timestamp FROM messages WHERE conversation_id = ? ORDER BY id ASC",
            arrayOf(conversationId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val rawImgs = c.getString(8) ?: ""
                val imgs = rawImgs.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                out.add(
                    ChatMessage(
                        id = c.getLong(0),
                        conversationId = c.getLong(1),
                        role = c.getString(2),
                        content = c.getString(3),
                        thinking = c.getString(4),
                        tps = c.getFloat(5),
                        attachmentsSummary = c.getString(6),
                        llmPrompt = c.getString(7),
                        imagePaths = imgs,
                        timestamp = c.getLong(9)
                    )
                )
            }
        }
        return out
    }

    fun deleteMessagesFrom(conversationId: Long, fromMessageId: Long) {
        writableDatabase.delete(
            "messages",
            "conversation_id = ? AND id >= ?",
            arrayOf(conversationId.toString(), fromMessageId.toString())
        )
    }

    fun upsertModel(model: LocalModel): Long {
        val cv = ContentValues().apply {
            put("name", model.name)
            put("path", model.path)
            put("type", model.type)
            put("size_bytes", model.sizeBytes)
            put("mmproj_path", model.mmprojPath)
        }
        return writableDatabase.insertWithOnConflict("models", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun updateModelMmproj(modelId: Long, mmprojPath: String) {
        val cv = ContentValues().apply { put("mmproj_path", mmprojPath) }
        writableDatabase.update("models", cv, "id = ?", arrayOf(modelId.toString()))
    }

    fun listModels(): List<LocalModel> {
        val out = mutableListOf<LocalModel>()
        readableDatabase.rawQuery("SELECT id, name, path, type, size_bytes, mmproj_path FROM models ORDER BY id DESC", null).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(2)
                if (File(p).exists()) {
                    out.add(LocalModel(c.getLong(0), c.getString(1), p, c.getString(3), c.getLong(4), c.getString(5)))
                }
            }
        }
        return out
    }

    fun deleteModel(model: LocalModel) {
        runCatching { File(model.path).delete() }
        writableDatabase.delete("models", "id = ?", arrayOf(model.id.toString()))
    }

    fun insertGalleryItem(item: SdGalleryItem): Long {
        val cv = ContentValues().apply {
            put("path", item.path)
            put("prompt", item.prompt)
            put("width", item.width)
            put("height", item.height)
            put("steps", item.steps)
            put("seed", item.seed)
            put("created_at", item.createdAt)
        }
        return writableDatabase.insert("sd_gallery", null, cv)
    }

    fun listGallery(): List<SdGalleryItem> {
        val out = mutableListOf<SdGalleryItem>()
        readableDatabase.rawQuery("SELECT id, path, prompt, width, height, steps, seed, created_at FROM sd_gallery ORDER BY id DESC", null).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(1)
                if (File(p).exists()) {
                    out.add(SdGalleryItem(c.getLong(0), p, c.getString(2), c.getInt(3), c.getInt(4), c.getInt(5), c.getLong(6), c.getLong(7)))
                }
            }
        }
        return out
    }
}

// --- Main Core Controller: Mutual-Exclusion RAM Guard, Importers & Extractors ---

class AkhmCore(private val context: Context) {
    val db = AkhmDb(context)
    private val prefs = context.getSharedPreferences("akhm_prefs_v2", Context.MODE_PRIVATE)
    private val nativeDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "akhm-native").apply { priority = Thread.NORM_PRIORITY + 1 }
    }.asCoroutineDispatcher()

    private val genCounter = AtomicLong(0L)
    @Volatile var activeLlmPath: String? = null
        private set
    @Volatile var activeSdPath: String? = null
        private set
    @Volatile var activeHasVision: Boolean = false
        private set
    @Volatile var lastTemplateOpenedThink: Boolean = false
        private set

    init {
        AkhmLogger.init(context)
        runCatching { PDFBoxResourceLoader.init(context.applicationContext) }
            .onFailure { AkhmLogger.logError("PDFBOX", "PDFBoxResourceLoader init failed", it) }
    }

    fun nextGenId(): Long = genCounter.incrementAndGet()

    fun loadSettings(): InferenceSettings {
        return InferenceSettings(
            temp = prefs.getFloat("temp", 0.6f),
            topP = prefs.getFloat("top_p", 0.90f),
            topK = prefs.getInt("top_k", 40),
            repeatPenalty = prefs.getFloat("repeat_penalty", 1.1f),
            nCtx = prefs.getInt("n_ctx", 4096),
            maxTokens = prefs.getInt("max_tokens", 1024),
            kvQ8 = prefs.getBoolean("kv_q8", true),
            useMmap = prefs.getBoolean("use_mmap", true),
            enableThinking = prefs.getBoolean("enable_thinking", false),
            useVulkan = prefs.getBoolean("use_vulkan", false),
            systemPrompt = (prefs.getString("system_prompt", "") ?: "").let { saved ->
                if (saved == "You are AKHM, a fast, accurate offline AI assistant. Be concise and direct.") {
                    prefs.edit().putString("system_prompt", "").apply()
                    ""
                } else saved
            }
        )
    }

    fun saveSettings(s: InferenceSettings) {
        prefs.edit()
            .putFloat("temp", s.temp)
            .putFloat("top_p", s.topP)
            .putInt("top_k", s.topK)
            .putFloat("repeat_penalty", s.repeatPenalty)
            .putInt("n_ctx", s.nCtx)
            .putInt("max_tokens", s.maxTokens)
            .putBoolean("kv_q8", s.kvQ8)
            .putBoolean("use_mmap", s.useMmap)
            .putBoolean("enable_thinking", s.enableThinking)
            .putBoolean("use_vulkan", s.useVulkan)
            .putString("system_prompt", s.systemPrompt)
            .apply()
    }

    fun lastNativeError(): String {
        return if (AkhmNative.llmAvailable) {
            runCatching { AkhmNative.nativeLlmLastError() }.getOrDefault("")
        } else ""
    }

    fun resolveMmprojPath(model: LocalModel, allModels: List<LocalModel>): String {
        if (model.mmprojPath == "NONE") return ""
        if (model.mmprojPath.isNotBlank() && File(model.mmprojPath).exists()) return model.mmprojPath
        val mmprojs = allModels.filter { it.type == "MMPROJ" && File(it.path).exists() }
        if (mmprojs.isEmpty()) return ""
        if (mmprojs.size == 1) return mmprojs.first().path
        val stem = model.name.lowercase().replace(Regex("[^a-z0-9]"), "").take(10)
        return mmprojs.firstOrNull { m ->
            m.name.lowercase().replace(Regex("[^a-z0-9]"), "").contains(stem.take(6))
        }?.path ?: mmprojs.first().path
    }

    fun inspectDeviceHealth(): DeviceHealth {
        val totalCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val freqs = (0 until totalCores).map { idx ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$idx/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            }.getOrDefault(0L)
        }
        val bigCores = AkhmValidators.selectBigCoreCount(freqs)

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val availMb = mi.availMem / (1024 * 1024)
        val totalMb = mi.totalMem / (1024 * 1024)

        val pm = context.packageManager
        val hasVk13 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x00403000)
        val hasVk11 = pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x00401000)
        val vkLabel = when {
            hasVk13 -> "Vulkan 1.3 (Eligible)"
            hasVk11 -> "Vulkan 1.1 (CPU Recommended)"
            else -> "No Vulkan Compute"
        }

        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else 0
        val thermalLabel = when (thermal) {
            0 -> "Normal"
            1 -> "Light"
            2 -> "Moderate (Throttle)"
            else -> "Severe (Cooling)"
        }
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.HARDWARE
        return DeviceHealth(
            socLabel = soc.ifBlank { Build.BOARD },
            bigCoreCount = bigCores,
            totalCores = totalCores,
            availRamMb = availMb,
            totalRamMb = totalMb,
            vulkanVersionLabel = vkLabel,
            vulkanEligible = hasVk13,
            thermalLabel = thermalLabel,
            thermalThrottled = thermal >= 2
        )
    }

    fun queryDisplayName(uri: Uri): String {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "imported_${System.currentTimeMillis()}"
    }

    suspend fun importModelAtomic(uri: Uri, expectedType: String): Result<LocalModel> = withContext(nativeDispatcher) {
        runCatching {
            val rawName = queryDisplayName(uri)
            val safeName = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
            val dest = File(modelsDir, safeName)
            val tmp = File(modelsDir, "$safeName.tmp")

            val fileSize: Long = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getLong(0) else -1L
                }
            }.getOrNull() ?: -1L

            if (fileSize > 0L && modelsDir.usableSpace < fileSize + (256L * 1024 * 1024)) {
                error("Insufficient free storage (${modelsDir.usableSpace / (1024 * 1024)} MB free).")
            }

            context.contentResolver.openInputStream(uri)?.use { input ->
                val header = ByteArray(4)
                val readHead = input.read(header)
                if (expectedType == "GGUF" || expectedType == "MMPROJ") {
                    if (readHead < 4 || !AkhmValidators.validateGgufMagic(header)) {
                        error("Invalid GGUF file: missing 'GGUF' magic header.")
                    }
                }
                FileOutputStream(tmp).use { out ->
                    if (readHead > 0) out.write(header, 0, readHead)
                    val buf = ByteArray(1024 * 1024)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            } ?: error("Unable to open selected file stream.")

            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.delete()
                error("Atomic rename failed while saving $safeName.")
            }

            val model = LocalModel(name = rawName, path = dest.absolutePath, type = expectedType, sizeBytes = dest.length())
            db.upsertModel(model)
            AkhmLogger.logInfo("IMPORT", "Imported $expectedType: $rawName (${dest.length() / (1024 * 1024)} MB)")
            model
        }.onFailure {
            AkhmLogger.logError("IMPORT", "Model import failed ($expectedType)", it)
        }
    }

    suspend fun importSdZipValidated(uri: Uri): Result<List<LocalModel>> = withContext(nativeDispatcher) {
        runCatching {
            val entries = mutableListOf<String>()
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ZipInputStream(stream).use { zis ->
                    var e = zis.nextEntry
                    while (e != null) {
                        if (!e.isDirectory) entries.add(e.name)
                        zis.closeEntry()
                        e = zis.nextEntry
                    }
                }
            } ?: error("Cannot read ZIP archive.")

            val audit = AkhmValidators.classifySdArchiveEntries(entries)
            if (!audit.supported) error(audit.reason)

            val sdDir = File(context.filesDir, "sd_models").apply { mkdirs() }
            val imported = mutableListOf<LocalModel>()
            val wanted = mapOf(
                audit.checkpointEntry to "SD_CHECKPOINT",
                audit.vaeEntry to "SD_VAE",
                audit.taesdEntry to "SD_TAESD",
                audit.loraEntry to "SD_LORA"
            ).filterKeys { it != null }

            context.contentResolver.openInputStream(uri)?.use { stream ->
                ZipInputStream(stream).use { zis ->
                    var e = zis.nextEntry
                    while (e != null) {
                        val targetType = wanted[e.name]
                        if (targetType != null && AkhmValidators.isSafeZipPath(e.name)) {
                            val baseName = File(e.name).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                            val dest = File(sdDir, baseName)
                            val tmp = File(sdDir, "$baseName.tmp")
                            FileOutputStream(tmp).use { out ->
                                val buf = ByteArray(1024 * 1024)
                                var n: Int
                                while (zis.read(buf).also { n = it } != -1) {
                                    out.write(buf, 0, n)
                                }
                                out.flush()
                            }
                            if (dest.exists()) dest.delete()
                            if (tmp.renameTo(dest)) {
                                val m = LocalModel(name = baseName, path = dest.absolutePath, type = targetType, sizeBytes = dest.length())
                                db.upsertModel(m)
                                imported.add(m)
                            } else {
                                tmp.delete()
                            }
                        }
                        zis.closeEntry()
                        e = zis.nextEntry
                    }
                }
            }
            if (imported.isEmpty()) error("No runnable weights extracted from ZIP.")
            imported
        }.onFailure {
            AkhmLogger.logError("SD_ZIP", "SD ZIP import failed", it)
        }
    }

    suspend fun prepareAttachment(uri: Uri, kind: String): Result<ChatAttachment> = withContext(Dispatchers.IO) {
        runCatching {
            val name = queryDisplayName(uri)
            when (kind) {
                "IMAGE" -> {
                    val attDir = File(context.filesDir, "attachments").apply { mkdirs() }
                    val outFile = File(attDir, "img_${System.currentTimeMillis()}.jpg")

                    // OOM-proof 2-pass decode: read bounds first, then subsample before allocating Bitmap
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    val boundsStream = context.contentResolver.openInputStream(uri)
                        ?: error("Cannot open selected image stream.")
                    boundsStream.use { inp ->
                        BitmapFactory.decodeStream(inp, null, bounds)
                    }

                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                        error("Selected file is not a supported image format.")
                    }

                    val maxEdge = 512
                    val sample = AkhmValidators.computeInSampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
                    val decodeOpts = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    val decoded = try {
                        context.contentResolver.openInputStream(uri)?.use { inp ->
                            BitmapFactory.decodeStream(inp, null, decodeOpts)
                        }
                    } catch (oom: OutOfMemoryError) {
                        AkhmLogger.logError("IMAGE", "OOM decoding image ${bounds.outWidth}x${bounds.outHeight}", oom)
                        error("Image too large for available RAM.")
                    } ?: error("Cannot decode selected image.")

                    val w = decoded.width.coerceAtLeast(1)
                    val h = decoded.height.coerceAtLeast(1)
                    val scale = if (maxOf(w, h) > maxEdge) maxEdge.toFloat() / maxOf(w, h).toFloat() else 1f
                    val targetW = ((w * scale).toInt().coerceAtLeast(28) / 2) * 2
                    val targetH = ((h * scale).toInt().coerceAtLeast(28) / 2) * 2
                    val scaled = if (targetW != w || targetH != h) {
                        Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                            if (it !== decoded) decoded.recycle()
                        }
                    } else {
                        decoded
                    }
                    try {
                        FileOutputStream(outFile).use { out ->
                            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)) {
                                error("Failed to encode normalized JPEG.")
                            }
                            out.flush()
                        }
                    } finally {
                        scaled.recycle()
                    }
                    AkhmLogger.logInfo("IMAGE", "Prepared $name -> ${targetW}x${targetH} (${outFile.length() / 1024} KB)")
                    ChatAttachment(name = name, kind = "IMAGE", localPath = outFile.absolutePath)
                }
                "TXT" -> {
                    val text = context.contentResolver.openInputStream(uri)?.use { inp ->
                        BufferedReader(InputStreamReader(inp, Charsets.UTF_8)).use { br ->
                            val sb = StringBuilder()
                            val buf = CharArray(4096)
                            var n: Int
                            while (br.read(buf).also { n = it } != -1 && sb.length < 16_000) {
                                sb.append(buf, 0, n)
                            }
                            sb.toString()
                        }
                    } ?: error("Cannot read text file.")
                    ChatAttachment(name = name, kind = "TXT", extractedText = AkhmValidators.truncateToCharBudget(text, 16_000))
                }
                "DOCX" -> {
                    val xml = context.contentResolver.openInputStream(uri)?.use { inp ->
                        readDocxDocumentXml(inp)
                    } ?: error("Not a valid DOCX archive (missing word/document.xml).")
                    val text = AkhmValidators.extractDocxXmlText(xml, 16_000)
                    ChatAttachment(name = name, kind = "DOCX", extractedText = AkhmValidators.truncateToCharBudget(text, 16_000))
                }
                "PDF" -> {
                    val text = context.contentResolver.openInputStream(uri)?.use { inp ->
                        PDDocument.load(inp).use { doc ->
                            val stripper = PDFTextStripper()
                            val sb = StringBuilder()
                            val pages = doc.numberOfPages.coerceAtMost(25)
                            for (p in 1..pages) {
                                stripper.startPage = p
                                stripper.endPage = p
                                sb.append(stripper.getText(doc)).append('\n')
                                if (sb.length >= 16_000) break
                            }
                            sb.toString()
                        }
                    } ?: error("Cannot read PDF.")
                    ChatAttachment(name = name, kind = "PDF", extractedText = AkhmValidators.truncateToCharBudget(text, 16_000))
                }
                else -> error("Unsupported attachment type: $kind")
            }
        }.onFailure {
            AkhmLogger.logError("ATTACH", "Attachment prepare failed ($kind)", it)
        }
    }

    private fun readDocxDocumentXml(input: InputStream): String? {
        ZipInputStream(input).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (AkhmValidators.isSafeZipPath(e.name) && e.name == "word/document.xml") {
                    return zis.readBytes().toString(Charsets.UTF_8)
                }
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        return null
    }

    // --- Mutual-Exclusion RAM Guard: never co-load LLM & SD ---

    suspend fun loadLlmExclusive(
        model: LocalModel,
        settings: InferenceSettings,
        resolvedMmprojPath: String = model.mmprojPath
    ): Boolean = withContext(nativeDispatcher) {
        if (!AkhmNative.llmAvailable) {
            AkhmLogger.logError("LLM", "libakhm_llm.so unavailable")
            return@withContext false
        }
        if (activeSdPath != null && AkhmNative.sdAvailable) {
            AkhmNative.nativeSdUnload()
            activeSdPath = null
        }
        val health = inspectDeviceHealth()
        val genThreads = if (health.thermalThrottled) 1 else health.bigCoreCount
        val batchThreads = if (health.thermalThrottled) 2 else health.totalCores.coerceIn(genThreads, 8)
        val gpuLayers = if (settings.useVulkan && health.vulkanEligible) 99 else 0
        val effectiveMmproj = if (resolvedMmprojPath == "NONE") "" else resolvedMmprojPath
        val ok = AkhmNative.nativeLlmLoad(
            modelPath = model.path,
            mmprojPath = effectiveMmproj,
            nCtx = settings.nCtx,
            nThreads = genThreads,
            nThreadsBatch = batchThreads,
            useMmap = settings.useMmap,
            kvQ8 = settings.kvQ8,
            nGpuLayers = gpuLayers
        )
        activeLlmPath = if (ok) model.path else null
        activeHasVision = if (ok) AkhmNative.nativeLlmHasVision() else false
        if (ok) {
            AkhmLogger.logInfo("LLM", "Loaded ${model.name} (vision=$activeHasVision, genT=$genThreads, batchT=$batchThreads, ctx=${settings.nCtx})")
            val warn = lastNativeError()
            if (warn.isNotBlank()) {
                AkhmLogger.logError("LLM", "Post-load warning: $warn")
            }
        } else {
            AkhmLogger.logError("LLM", "Failed to load ${model.name}: ${lastNativeError()}")
        }
        ok
    }

    suspend fun generateLlm(
        genId: Long,
        history: List<ChatMessage>,
        settings: InferenceSettings,
        imagePaths: List<String>,
        onToken: (ByteArray) -> Unit
    ): Float = withContext(nativeDispatcher) {
        if (!AkhmNative.llmAvailable || activeLlmPath == null) return@withContext -1f
        val validImages = imagePaths.filter { it.isNotBlank() && File(it).exists() }
        val roles = mutableListOf<String>()
        val contents = mutableListOf<String>()

        val sys = settings.systemPrompt.trim()
        if (sys.isNotBlank()) {
            roles.add("system")
            contents.add(sys)
        }

        val lastUserIdx = history.indexOfLast { it.role == "user" }
        history.forEachIndexed { idx, m ->
            roles.add(m.role)
            val baseText = if (m.role == "user" && m.llmPrompt.isNotBlank()) m.llmPrompt else m.content
            val cleanText = AkhmValidators.sanitizeMediaMarkers(baseText)
            if (idx == lastUserIdx && validImages.isNotEmpty() && activeHasVision) {
                val markers = buildString {
                    repeat(validImages.size) { append("<__media__>\n") }
                }
                contents.add(markers + cleanText)
            } else {
                contents.add(cleanText)
            }
        }

        var prompt = AkhmNative.nativeLlmFormatChat(roles.toTypedArray(), contents.toTypedArray(), true)
        val templateOpensThink = prompt.trimEnd().endsWith("<think>")
        if (!settings.enableThinking && templateOpensThink) {
            prompt += "\n</think>\n"
            lastTemplateOpenedThink = false
        } else {
            lastTemplateOpenedThink = templateOpensThink
        }

        val tps = AkhmNative.nativeLlmGenerate(
            genId = genId,
            prompt = prompt,
            imagePaths = if (activeHasVision) validImages.toTypedArray() else emptyArray(),
            maxTokens = settings.maxTokens,
            temp = settings.temp,
            topP = settings.topP,
            topK = settings.topK,
            repeatPenalty = settings.repeatPenalty,
            callback = TokenCallback { bytes -> onToken(bytes) }
        )
        if (tps < 0f) {
            AkhmLogger.logError("LLM_GEN", "Generation failed (images=${validImages.size}, vision=$activeHasVision): ${lastNativeError()}")
        }
        tps
    }

    fun stopLlm(genId: Long) {
        if (AkhmNative.llmAvailable) AkhmNative.nativeLlmStop(genId)
    }

    suspend fun generateSdImageExclusive(
        checkpointPath: String,
        vaePath: String,
        taesdPath: String,
        loraPath: String,
        loraStrength: Float,
        prompt: String,
        negativePrompt: String,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        seed: Long,
        samplerMethod: String,
        onProgress: (Int, Int) -> Unit
    ): Result<SdGalleryItem> = withContext(nativeDispatcher) {
        runCatching {
            if (!AkhmNative.sdAvailable) error("Stable Diffusion native library not included in this build.")
            if (activeLlmPath != null && AkhmNative.llmAvailable) {
                AkhmNative.nativeLlmUnload()
                activeLlmPath = null
                activeHasVision = false
            }
            val health = inspectDeviceHealth()
            val threads = if (health.thermalThrottled) 1 else health.bigCoreCount
            val safeW = (width.coerceIn(256, 768) / 8) * 8
            val safeH = (height.coerceIn(256, 768) / 8) * 8
            val ckptSizeMb = File(checkpointPath).length() / (1024 * 1024)
            val minHeadroomMb = if (taesdPath.isNotBlank()) 650L else 900L
            AkhmLogger.logInfo("SD_GEN", "Starting SD load (mmap+lowRAM): ${File(checkpointPath).name} (${ckptSizeMb} MB), ${safeW}x${safeH}, freeRam=${health.availRamMb} MB")
            if (health.availRamMb < minHeadroomMb) {
                error("Low RAM (${health.availRamMb} MB free, need >= $minHeadroomMb MB). Close background apps or use a smaller quantized SD 1.5 GGUF.")
            }
            try {
                val loaded = AkhmNative.nativeSdLoad(
                    modelPath = checkpointPath,
                    vaePath = vaePath,
                    taesdPath = taesdPath,
                    nThreads = threads,
                    runOnce = true
                )
                if (!loaded) {
                    val err = runCatching { AkhmNative.nativeSdLastError() }.getOrDefault("")
                    error("Failed to initialize Stable Diffusion context. $err".trim())
                }
                activeSdPath = checkpointPath

                val rgb = AkhmNative.nativeSdGenerate(
                    prompt = prompt,
                    negativePrompt = negativePrompt,
                    width = safeW,
                    height = safeH,
                    steps = steps,
                    cfgScale = cfgScale,
                    seed = seed,
                    samplerMethod = samplerMethod,
                    loraPath = loraPath,
                    loraStrength = loraStrength,
                    vaeTiling = true,
                    callback = SdProgressCallback { s, t -> onProgress(s, t) }
                ) ?: error("Image generation failed or was cancelled. ${runCatching { AkhmNative.nativeSdLastError() }.getOrDefault("")}".trim())

                val expectedBytes = safeW * safeH * 3
                if (rgb.size < expectedBytes) {
                    error("Unexpected RGB output (${rgb.size} bytes for ${safeW}x${safeH}).")
                }

                val pixels = IntArray(safeW * safeH)
                for (i in pixels.indices) {
                    val base = i * 3
                    val r = rgb[base].toInt() and 0xFF
                    val g = rgb[base + 1].toInt() and 0xFF
                    val b = rgb[base + 2].toInt() and 0xFF
                    pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
                val bmp = Bitmap.createBitmap(pixels, safeW, safeH, Bitmap.Config.ARGB_8888)
                val galDir = File(context.filesDir, "gallery").apply { mkdirs() }
                val outFile = File(galDir, "sd_${System.currentTimeMillis()}.png")
                FileOutputStream(outFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bmp.recycle()

                val item = SdGalleryItem(
                    path = outFile.absolutePath,
                    prompt = prompt,
                    width = safeW,
                    height = safeH,
                    steps = steps,
                    seed = seed
                )
                db.insertGalleryItem(item)
                item
            } finally {
                AkhmNative.nativeSdUnload()
                activeSdPath = null
            }
        }.onFailure {
            AkhmLogger.logError("SD_GEN", "Stable Diffusion error", it)
        }
    }

    fun cancelSd() {
        if (AkhmNative.sdAvailable) AkhmNative.nativeSdCancel()
    }

    fun shutdownAsync() {
        if (AkhmNative.llmAvailable) AkhmNative.nativeLlmStop(Long.MAX_VALUE)
        if (AkhmNative.sdAvailable) AkhmNative.nativeSdCancel()
        nativeDispatcher.executor.execute {
            if (AkhmNative.llmAvailable) AkhmNative.nativeLlmUnload()
            if (AkhmNative.sdAvailable) AkhmNative.nativeSdUnload()
        }
    }
}
