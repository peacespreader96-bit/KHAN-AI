package com.akhm.app

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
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
import java.nio.ByteBuffer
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

object AkhmNative {
    val llmAvailable: Boolean = try {
        System.loadLibrary("akhm_llm")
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
        visionMaxTokens: Int
    ): Boolean

    external fun nativeLlmUnload()
    external fun nativeLlmTrimCache()
    external fun nativeLlmStop(genId: Long)
    external fun nativeLlmHasVision(): Boolean
    external fun nativeLlmSupportsThinking(): Boolean
    external fun nativeLlmThinkingStyle(): String
    external fun nativeLlmLastPromptOpenedThink(): Boolean
    external fun nativeLlmLastMetrics(): FloatArray
    external fun nativeLlmLastError(): String
    external fun nativeLlmFormatChat(
        roles: Array<String>,
        contents: Array<String>,
        addAssistant: Boolean,
        enableThinking: Boolean
    ): String

    external fun nativeLlmGenerate(
        genId: Long,
        prompt: String,
        imagePaths: Array<String>,
        imageRgbs: Array<ByteBuffer?>,
        imageWidths: IntArray,
        imageHeights: IntArray,
        enableThinking: Boolean,
        maxTokens: Int,
        temp: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
        callback: TokenCallback
    ): Float
}

// --- Lightweight In-Memory Ring Buffer + Private Disk Crash Logger ---

object AkhmLogger {
    private const val LOG_FILE_NAME = "akhm_debug_log.txt"
    private const val MAX_RING_ENTRIES = 250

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
        logInfo("INIT", "AKHM Engine v3.3 ready (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT}, ${Build.MODEL})")
    }

    fun logInfo(tag: String, message: String) {
        writeLine("INFO", tag, message, null, syncDisk = false)
    }

    fun logError(tag: String, message: String, throwable: Throwable? = null) {
        writeLine("ERROR", tag, message, throwable, syncDisk = false)
    }

    private fun writeLine(level: String, tag: String, message: String, throwable: Throwable?, syncDisk: Boolean) {
        val ctx = appContext ?: return
        val ts: String
        val entry: String
        synchronized(lock) {
            ts = timeFmt.format(Date())
            entry = buildString {
                append("[$ts] [$level] [$tag] $message\n")
                if (throwable != null) {
                    val sw = StringWriter()
                    throwable.printStackTrace(PrintWriter(sw))
                    append(sw.toString())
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

// --- Domain Data Models ---

data class InferenceSettings(
    val temp: Float = 0.6f,
    val topP: Float = 0.90f,
    val topK: Int = 40,
    val repeatPenalty: Float = 1.0f, // Modern models (Qwen3/DeepSeek-R1/Gemma4/VL) recommend 1.0
    val nCtx: Int = 4096,
    val maxTokens: Int = 1024,
    val kvQ8: Boolean = false, // F16 KV is ~13% faster on ARM CPU at <=4K ctx; auto-switches to Q8_0 on >4K or tight RAM
    val useMmap: Boolean = true,
    val enableThinking: Boolean = false,
    val visionMaxTokens: Int = 256,
    val systemPrompt: String = ""
)

data class LocalModel(
    val id: Long = 0,
    val name: String,
    val path: String,
    val type: String, // "GGUF" or "MMPROJ"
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

data class DeviceHealth(
    val socLabel: String,
    val bigCoreCount: Int,
    val totalCores: Int,
    val availRamMb: Long,
    val lowMemThresholdMb: Long,
    val totalRamMb: Long,
    val thermalStatus: Int,
    val thermalHeadroom: Float,
    val thermalLabel: String,
    val thermalThrottled: Boolean
)

data class AdaptiveBudget(
    val genThreads: Int,
    val batchThreads: Int,
    val safeCtx: Int,
    val useKvQ8: Boolean
)

data class InferenceMetrics(
    val ttftMs: Float,
    val prefillTps: Float,
    val decodeTps: Float,
    val reusedTokens: Int,
    val promptTokens: Int,
    val genTokens: Int
)

data class ThinkSplit(val thinking: String, val answer: String)

private data class CachedRgbImage(
    val buffer: ByteBuffer,
    val width: Int,
    val height: Int
)

// --- Pure, JVM-Testable Engineering Utilities ---

object AkhmValidators {
    private val GGUF_MAGIC = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())
    private const val MEDIA_MARKER = "<__media__>"

    private val THINK_TAG_PAIRS = listOf(
        "<think>" to "</think>",
        "[THINK]" to "[/THINK]",
        "<|channel>thought" to "<channel|>",
        "<thought>" to "</thought>",
        "<|begin_of_thought|>" to "<|end_of_thought|>"
    )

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
        var out = s
            .replace("<no_think>", "")
            .replace("</no_think>", "")
            .replace("/no_think", "")
            .replace("/think", "")
        for ((open, close) in THINK_TAG_PAIRS) {
            out = out.replace(open, "").replace(close, "")
        }
        return out.trim()
    }

    /**
     * Parses genuine reasoning-mode blocks across all major model families:
     * <think>...</think>, [THINK]...[/THINK], <|channel>thought...<channel|>,
     * <thought>...</thought>, and <|begin_of_thought|>...<|end_of_thought|>.
     *
     * When expectOpenThink == false (non-thinking model or Think OFF), ordinary
     * detailed prose without explicit reasoning delimiters is NEVER treated as thinking.
     */
    fun splitThinkingBlocks(raw: String, expectOpenThink: Boolean = false): ThinkSplit {
        val cleaned = raw.replace("<no_think>", "").replace("</no_think>", "")

        for ((open, close) in THINK_TAG_PAIRS) {
            val start = cleaned.indexOf(open)
            if (start != -1) {
                val end = cleaned.indexOf(close, start + open.length)
                return if (end != -1) {
                    val thought = stripStrayThinkTags(cleaned.substring(start + open.length, end))
                    val answer = stripStrayThinkTags(cleaned.substring(0, start) + cleaned.substring(end + close.length))
                    ThinkSplit(thought, answer)
                } else {
                    val thought = stripStrayThinkTags(cleaned.substring(start + open.length))
                    val answer = stripStrayThinkTags(cleaned.substring(0, start))
                    ThinkSplit(thought, answer)
                }
            }
        }

        for ((_, close) in THINK_TAG_PAIRS) {
            val closeOnly = cleaned.indexOf(close)
            if (closeOnly != -1) {
                val thought = stripStrayThinkTags(cleaned.substring(0, closeOnly))
                val answer = stripStrayThinkTags(cleaned.substring(closeOnly + close.length))
                return ThinkSplit(thought, answer)
            }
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

    /**
     * Combines PowerManager.currentThermalStatus with Android 11+ getThermalHeadroom(10s)
     * so OEMs that report THERMAL_STATUS_NONE while throttling still trigger adaptive protection.
     */
    fun effectiveThermalLevel(thermalStatus: Int, thermalHeadroom: Float): Int {
        val headroomLevel = when {
            thermalHeadroom.isNaN() || thermalHeadroom <= 0f -> 0
            thermalHeadroom >= 1.00f -> 3 // Severe imminent
            thermalHeadroom >= 0.95f -> 2 // Moderate imminent
            thermalHeadroom >= 0.85f -> 1 // Light
            else -> 0
        }
        return maxOf(thermalStatus, headroomLevel)
    }

    /**
     * Stepped adaptive resource governor:
     * - Cool / Light thermal: aggressive full big-core decode + full multi-core prefill.
     * - Moderate thermal: trim prefill threads first while keeping big-core decode fast.
     * - Severe / Critical thermal: step down gracefully before OS thermal daemon hard-clamps clocks.
     * - RAM headroom (avail - LMKD threshold): cap context length & auto-enable Q8_0 KV cache when needed.
     */
    fun computeAdaptiveBudget(
        bigCores: Int,
        totalCores: Int,
        thermalStatus: Int,
        availRamMb: Long,
        lowMemThresholdMb: Long,
        requestedCtx: Int,
        requestedKvQ8: Boolean = false,
        thermalHeadroom: Float = Float.NaN
    ): AdaptiveBudget {
        val safeBig = bigCores.coerceIn(1, 4)
        val safeTotal = totalCores.coerceAtLeast(safeBig)
        val effectiveThermal = effectiveThermalLevel(thermalStatus, thermalHeadroom)

        val (genT, batchT) = when {
            effectiveThermal <= 1 -> safeBig to safeTotal.coerceIn(safeBig, 8)
            effectiveThermal == 2 -> (safeBig - 1).coerceAtLeast(2).coerceAtMost(safeBig) to
                (safeTotal / 2).coerceIn(safeBig, 4)
            effectiveThermal == 3 -> 2.coerceAtMost(safeBig) to 2
            else -> 1 to 2
        }

        val headroomMb = (availRamMb - lowMemThresholdMb).coerceAtLeast(0L)
        val maxSafeCtx = when {
            headroomMb < 350L -> 1024
            headroomMb < 750L -> 2048
            else -> requestedCtx
        }
        val finalCtx = requestedCtx.coerceIn(512, maxSafeCtx.coerceAtLeast(512))
        // F16 KV is ~13% faster on ARM CPU at <=4096 ctx when RAM headroom is healthy;
        // automatically activate Q8_0 KV when context > 4096 or RAM headroom < 1000 MB.
        val useKvQ8 = requestedKvQ8 || finalCtx > 4096 || headroomMb < 1000L
        return AdaptiveBudget(genThreads = genT, batchThreads = batchT, safeCtx = finalCtx, useKvQ8 = useKvQ8)
    }

    fun appendRingLog(ring: ArrayDeque<String>, entry: String, maxEntries: Int = 250) {
        while (ring.size >= maxEntries) {
            ring.removeFirst()
        }
        ring.addLast(entry)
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

// --- SQLite Offline Store (WAL enabled for fast non-blocking reads/writes) ---

class AkhmDb(context: Context) : SQLiteOpenHelper(context, "akhm_v2.db", null, 3) {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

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
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_conv ON messages(conversation_id, id)")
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
        if (oldVersion < 3) {
            db.execSQL("DROP TABLE IF EXISTS sd_gallery")
            db.execSQL("DELETE FROM models WHERE type LIKE 'SD_%'")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_conv ON messages(conversation_id, id)")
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
                val imgs = if (rawImgs.isEmpty()) emptyList() else rawImgs.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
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
        readableDatabase.rawQuery(
            "SELECT id, name, path, type, size_bytes, mmproj_path FROM models WHERE type IN ('GGUF', 'MMPROJ') ORDER BY id DESC",
            null
        ).use { c ->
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
}

// --- Main Core Controller: Adaptive Hardware Governor, Thinking Engine, Zero-Copy Vision ---

class AkhmCore(private val context: Context) {
    val db = AkhmDb(context)
    private val prefs = context.getSharedPreferences("akhm_prefs_v2", Context.MODE_PRIVATE)
    private val nativeDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            r.run()
        }, "akhm-native")
    }.asCoroutineDispatcher()

    private val genCounter = AtomicLong(0L)
    @Volatile var activeLlmPath: String? = null
        private set
    @Volatile var activeHasVision: Boolean = false
        private set
    @Volatile var activeSupportsThinking: Boolean = false
        private set
    @Volatile var activeThinkingStyle: String = "NONE"
        private set
    @Volatile var lastTemplateOpenedThink: Boolean = false
        private set
    @Volatile var lastMetrics: InferenceMetrics? = null
        private set
    @Volatile private var pdfBoxInitialized: Boolean = false

    // Rate-limited Android 11+ thermal headroom cache (never poll faster than 12s or API returns NaN)
    @Volatile private var lastHeadroomMs: Long = 0L
    @Volatile private var cachedHeadroom: Float = Float.NaN

    // Small LRU cache of packed direct RGB ByteBuffers (max 4 images ~ 2.4 MB) for zero-copy mtmd_bitmap_init
    private val rgbCacheLock = Any()
    private val rgbCache = object : LinkedHashMap<String, CachedRgbImage>(6, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedRgbImage>?): Boolean = size > 4
    }

    // Cache immutable CPU topology once at startup
    private val cachedTotalCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    private val cachedBigCores: Int by lazy {
        val freqs = (0 until cachedTotalCores).map { idx ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$idx/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            }.getOrDefault(0L)
        }
        AkhmValidators.selectBigCoreCount(freqs)
    }

    init {
        AkhmLogger.init(context)
    }

    private fun ensurePdfBoxInit() {
        if (!pdfBoxInitialized) {
            synchronized(this) {
                if (!pdfBoxInitialized) {
                    runCatching { PDFBoxResourceLoader.init(context.applicationContext) }
                        .onFailure { AkhmLogger.logError("PDFBOX", "PDFBoxResourceLoader init failed", it) }
                    pdfBoxInitialized = true
                }
            }
        }
    }

    fun nextGenId(): Long = genCounter.incrementAndGet()

    fun loadSettings(): InferenceSettings {
        return InferenceSettings(
            temp = prefs.getFloat("temp", 0.6f),
            topP = prefs.getFloat("top_p", 0.90f),
            topK = prefs.getInt("top_k", 40),
            repeatPenalty = prefs.getFloat("repeat_penalty_v33", 1.0f),
            nCtx = prefs.getInt("n_ctx", 4096),
            maxTokens = prefs.getInt("max_tokens", 1024),
            kvQ8 = prefs.getBoolean("kv_q8_v31", false),
            useMmap = prefs.getBoolean("use_mmap", true),
            enableThinking = prefs.getBoolean("enable_thinking", false),
            visionMaxTokens = prefs.getInt("vision_max_tokens", 256),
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
            .putFloat("repeat_penalty_v33", s.repeatPenalty)
            .putInt("n_ctx", s.nCtx)
            .putInt("max_tokens", s.maxTokens)
            .putBoolean("kv_q8_v31", s.kvQ8)
            .putBoolean("use_mmap", s.useMmap)
            .putBoolean("enable_thinking", s.enableThinking)
            .putInt("vision_max_tokens", s.visionMaxTokens)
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
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val availMb = mi.availMem / (1024 * 1024)
        val thresholdMb = mi.threshold / (1024 * 1024)
        val totalMb = mi.totalMem / (1024 * 1024)

        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else 0
        val nowMs = System.currentTimeMillis()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (nowMs - lastHeadroomMs) >= 12_000L) {
            lastHeadroomMs = nowMs
            val hr = runCatching { power.getThermalHeadroom(10) }.getOrDefault(Float.NaN)
            if (!hr.isNaN() && hr > 0f) {
                cachedHeadroom = hr
            }
        }
        val effectiveThermal = AkhmValidators.effectiveThermalLevel(thermal, cachedHeadroom)
        val thermalLabel = when (effectiveThermal) {
            0 -> "Normal (Max Speed)"
            1 -> "Light (Max Speed)"
            2 -> "Moderate (Adaptive)"
            3 -> "Severe (Cooling)"
            else -> "Critical (Safe Mode)"
        }
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.HARDWARE
        return DeviceHealth(
            socLabel = soc.ifBlank { Build.BOARD },
            bigCoreCount = cachedBigCores,
            totalCores = cachedTotalCores,
            availRamMb = availMb,
            lowMemThresholdMb = thresholdMb,
            totalRamMb = totalMb,
            thermalStatus = effectiveThermal,
            thermalHeadroom = cachedHeadroom,
            thermalLabel = thermalLabel,
            thermalThrottled = effectiveThermal >= 2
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
                if (readHead < 4 || !AkhmValidators.validateGgufMagic(header)) {
                    error("Invalid GGUF file: missing 'GGUF' magic header.")
                }
                FileOutputStream(tmp).use { out ->
                    out.write(header, 0, readHead)
                    val buf = ByteArray(2 * 1024 * 1024)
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

    private fun packBitmapToDirectRgb(bmp: Bitmap): CachedRgbImage {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val buf = ByteBuffer.allocateDirect(w * h * 3)
        for (px in pixels) {
            buf.put(((px shr 16) and 0xFF).toByte())
            buf.put(((px shr 8) and 0xFF).toByte())
            buf.put((px and 0xFF).toByte())
        }
        buf.rewind()
        return CachedRgbImage(buf, w, h)
    }

    suspend fun prepareAttachment(uri: Uri, kind: String, visionMaxTokens: Int = 256): Result<ChatAttachment> = withContext(Dispatchers.IO) {
        runCatching {
            val name = queryDisplayName(uri)
            when (kind) {
                "IMAGE" -> {
                    val attDir = File(context.filesDir, "attachments").apply { mkdirs() }
                    val outFile = File(attDir, "img_${System.currentTimeMillis()}.jpg")

                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    val boundsStream = context.contentResolver.openInputStream(uri)
                        ?: error("Cannot open selected image stream.")
                    boundsStream.use { inp ->
                        BitmapFactory.decodeStream(inp, null, bounds)
                    }

                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                        error("Selected file is not a supported image format.")
                    }

                    // Match pre-scale edge to vision token budget; decode RGB_565 to halve peak Bitmap RAM
                    val maxEdge = if (visionMaxTokens <= 256) 448 else 512
                    val sample = AkhmValidators.computeInSampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
                    val decodeOpts = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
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
                        // Cache direct RGB buffer in RAM for zero-copy mtmd_bitmap_init (skips stb_image re-decode)
                        val cachedRgb = packBitmapToDirectRgb(scaled)
                        synchronized(rgbCacheLock) {
                            rgbCache[outFile.absolutePath] = cachedRgb
                        }
                        FileOutputStream(outFile).use { out ->
                            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)) {
                                error("Failed to encode normalized JPEG.")
                            }
                            out.flush()
                        }
                    } finally {
                        scaled.recycle()
                    }
                    AkhmLogger.logInfo("IMAGE", "Prepared $name -> ${targetW}x${targetH} (direct RGB + ${outFile.length() / 1024} KB JPEG)")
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
                    ensurePdfBoxInit()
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

    suspend fun loadLlm(
        model: LocalModel,
        settings: InferenceSettings,
        resolvedMmprojPath: String = model.mmprojPath
    ): Boolean = withContext(nativeDispatcher) {
        if (!AkhmNative.llmAvailable) {
            AkhmLogger.logError("LLM", "libakhm_llm.so unavailable")
            return@withContext false
        }
        val health = inspectDeviceHealth()
        val budget = AkhmValidators.computeAdaptiveBudget(
            bigCores = health.bigCoreCount,
            totalCores = health.totalCores,
            thermalStatus = health.thermalStatus,
            availRamMb = health.availRamMb,
            lowMemThresholdMb = health.lowMemThresholdMb,
            requestedCtx = settings.nCtx,
            requestedKvQ8 = settings.kvQ8,
            thermalHeadroom = health.thermalHeadroom
        )
        val effectiveMmproj = if (resolvedMmprojPath == "NONE") "" else resolvedMmprojPath
        val ok = AkhmNative.nativeLlmLoad(
            modelPath = model.path,
            mmprojPath = effectiveMmproj,
            nCtx = budget.safeCtx,
            nThreads = budget.genThreads,
            nThreadsBatch = budget.batchThreads,
            useMmap = settings.useMmap,
            kvQ8 = budget.useKvQ8,
            visionMaxTokens = settings.visionMaxTokens
        )
        activeLlmPath = if (ok) model.path else null
        activeHasVision = if (ok) AkhmNative.nativeLlmHasVision() else false
        activeSupportsThinking = if (ok) AkhmNative.nativeLlmSupportsThinking() else false
        activeThinkingStyle = if (ok) AkhmNative.nativeLlmThinkingStyle() else "NONE"
        lastTemplateOpenedThink = false
        lastMetrics = null
        if (ok) {
            AkhmLogger.logInfo(
                "LLM",
                "Loaded ${model.name} (vision=$activeHasVision, think=$activeSupportsThinking/$activeThinkingStyle, " +
                    "genT=${budget.genThreads}, batchT=${budget.batchThreads}, ctx=${budget.safeCtx}, kv=${if (budget.useKvQ8) "Q8_0" else "F16"})"
            )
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

        val effectiveThink = activeSupportsThinking && settings.enableThinking
        val prompt = AkhmNative.nativeLlmFormatChat(
            roles = roles.toTypedArray(),
            contents = contents.toTypedArray(),
            addAssistant = true,
            enableThinking = effectiveThink
        )
        lastTemplateOpenedThink = effectiveThink && AkhmNative.nativeLlmLastPromptOpenedThink()

        val activeImgPaths = if (activeHasVision) validImages else emptyList()
        val rgbBufs = arrayOfNulls<ByteBuffer>(activeImgPaths.size)
        val rgbWidths = IntArray(activeImgPaths.size)
        val rgbHeights = IntArray(activeImgPaths.size)
        if (activeImgPaths.isNotEmpty()) {
            synchronized(rgbCacheLock) {
                activeImgPaths.forEachIndexed { i, p ->
                    val cached = rgbCache[p]
                    if (cached != null) {
                        rgbBufs[i] = cached.buffer
                        rgbWidths[i] = cached.width
                        rgbHeights[i] = cached.height
                    }
                }
            }
        }

        val tps = AkhmNative.nativeLlmGenerate(
            genId = genId,
            prompt = prompt,
            imagePaths = activeImgPaths.toTypedArray(),
            imageRgbs = rgbBufs,
            imageWidths = rgbWidths,
            imageHeights = rgbHeights,
            enableThinking = effectiveThink,
            maxTokens = settings.maxTokens,
            temp = settings.temp,
            topP = settings.topP,
            topK = settings.topK,
            repeatPenalty = settings.repeatPenalty,
            callback = TokenCallback { bytes -> onToken(bytes) }
        )
        if (tps < 0f) {
            AkhmLogger.logError("LLM_GEN", "Generation failed (images=${validImages.size}, vision=$activeHasVision): ${lastNativeError()}")
        } else {
            val m = runCatching { AkhmNative.nativeLlmLastMetrics() }.getOrNull()
            if (m != null && m.size >= 6) {
                lastMetrics = InferenceMetrics(
                    ttftMs = m[0],
                    prefillTps = m[1],
                    decodeTps = m[2],
                    reusedTokens = m[3].toInt(),
                    promptTokens = m[4].toInt(),
                    genTokens = m[5].toInt()
                )
            }
        }
        tps
    }

    fun stopLlm(genId: Long) {
        if (AkhmNative.llmAvailable) AkhmNative.nativeLlmStop(genId)
    }

    fun trimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            synchronized(rgbCacheLock) { rgbCache.clear() }
            if (AkhmNative.llmAvailable && activeLlmPath != null) {
                AkhmLogger.logInfo("MEM", "Trimming native KV cache (level=$level)")
                AkhmNative.nativeLlmTrimCache()
            }
        }
    }

    fun shutdownAsync() {
        if (AkhmNative.llmAvailable) AkhmNative.nativeLlmStop(Long.MAX_VALUE)
        activeSupportsThinking = false
        activeThinkingStyle = "NONE"
        lastTemplateOpenedThink = false
        synchronized(rgbCacheLock) { rgbCache.clear() }
        nativeDispatcher.executor.execute {
            if (AkhmNative.llmAvailable) AkhmNative.nativeLlmUnload()
        }
    }
}
