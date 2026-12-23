package com.akhm.app

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import javax.xml.parsers.SAXParserFactory
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.StringReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream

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
    val systemPrompt: String = "You are AKHM, a fast, accurate offline AI assistant. Be concise and direct."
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
    val promptContext: String = "",
    val imagePaths: String = "",
    val timestamp: Long = System.currentTimeMillis()
) {
    fun imagePathList(): List<String> =
        imagePaths.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
}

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
    private val STRAY_THINK_TAGS = Regex("</?(?:think|no_think)>", RegexOption.IGNORE_CASE)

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

    /**
     * Extracts reasoning vs. final answer cleanly for both:
     * 1) Explicit `<think>...</think>` blocks emitted by the model.
     * 2) Template-opened `...</think>` blocks where the GGUF chat template already appended `<think>` in the prompt.
     * 3) Streaming inside an unclosed thinking block (`assumeOpenThink = true`).
     * Strips stray `<think>`, `</think>`, `<no_think>`, `</no_think>` tags from displayed text.
     */
    fun splitThinkingBlocks(raw: String, assumeOpenThink: Boolean = false): ThinkSplit {
        val cleaned = raw
            .replace("<no_think>", "", ignoreCase = true)
            .replace("</no_think>", "", ignoreCase = true)

        val openIdx = cleaned.indexOf("<think>", ignoreCase = true)
        val closeIdx = cleaned.indexOf("</think>", ignoreCase = true)

        if (openIdx != -1) {
            val endAfterOpen = cleaned.indexOf("</think>", openIdx + 7, ignoreCase = true)
            return if (endAfterOpen != -1) {
                val thought = cleaned.substring(openIdx + 7, endAfterOpen).replace(STRAY_THINK_TAGS, "").trim()
                val answer = (cleaned.substring(0, openIdx) + cleaned.substring(endAfterOpen + 8))
                    .replace(STRAY_THINK_TAGS, "").trim()
                ThinkSplit(thought, answer)
            } else {
                val thought = cleaned.substring(openIdx + 7).replace(STRAY_THINK_TAGS, "").trim()
                val answer = cleaned.substring(0, openIdx).replace(STRAY_THINK_TAGS, "").trim()
                ThinkSplit(thought, answer)
            }
        }

        if (closeIdx != -1) {
            val thought = cleaned.substring(0, closeIdx).replace(STRAY_THINK_TAGS, "").trim()
            val answer = cleaned.substring(closeIdx + 8).replace(STRAY_THINK_TAGS, "").trim()
            return ThinkSplit(thought, answer)
        }

        if (assumeOpenThink) {
            return ThinkSplit(cleaned.replace(STRAY_THINK_TAGS, "").trim(), "")
        }

        return ThinkSplit("", cleaned.replace(STRAY_THINK_TAGS, "").trim())
    }

    /**
     * Resolves the best Vision `mmproj` path for a GGUF model:
     * 1) Explicitly paired `gguf.mmprojPath` if set.
     * 2) Auto-pair if there is exactly 1 imported MMPROJ model.
     * 3) Auto-pair by filename token overlap (e.g. "lfm3", "vl", "qwen2") if multiple MMPROJ models exist.
     */
    fun resolveMmprojForModel(gguf: LocalModel, allModels: List<LocalModel>): String {
        if (gguf.mmprojPath.isNotBlank()) return gguf.mmprojPath
        val mmprojs = allModels.filter { it.type == "MMPROJ" }
        if (mmprojs.isEmpty()) return ""
        if (mmprojs.size == 1) return mmprojs.first().path

        val ggufTokens = gguf.name.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 && it !in setOf("gguf", "q4", "q5", "q6", "q8", "f16", "bf16", "km", "ks", "model") }
            .toSet()

        val best = mmprojs.maxByOrNull { mp ->
            val mpTokens = mp.name.lowercase().split(Regex("[^a-z0-9]+")).toSet()
            ggufTokens.intersect(mpTokens).size
        }
        val bestScore = best?.let { mp ->
            ggufTokens.intersect(mp.name.lowercase().split(Regex("[^a-z0-9]+")).toSet()).size
        } ?: 0
        return if (best != null && bestScore > 0) best.path else ""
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

// --- SQLite Offline Store (zero Room/KSP build bloat) ---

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
                prompt_context TEXT NOT NULL DEFAULT '',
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
            runCatching { db.execSQL("ALTER TABLE messages ADD COLUMN prompt_context TEXT NOT NULL DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE messages ADD COLUMN image_paths TEXT NOT NULL DEFAULT ''") }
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

    fun deleteConversation(id: Long) {
        writableDatabase.delete("messages", "conversation_id=?", arrayOf(id.toString()))
        writableDatabase.delete("conversations", "id=?", arrayOf(id.toString()))
    }

    fun listMessages(conversationId: Long): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT id, conversation_id, role, content, thinking, tps, attachments_summary, prompt_context, image_paths, timestamp FROM messages WHERE conversation_id=? ORDER BY id ASC",
            arrayOf(conversationId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ChatMessage(
                        id = c.getLong(0),
                        conversationId = c.getLong(1),
                        role = c.getString(2),
                        content = c.getString(3),
                        thinking = c.getString(4),
                        tps = c.getFloat(5),
                        attachmentsSummary = c.getString(6),
                        promptContext = c.getString(7),
                        imagePaths = c.getString(8),
                        timestamp = c.getLong(9)
                    )
                )
            }
        }
        return out
    }

    fun insertMessage(msg: ChatMessage): Long {
        val cv = ContentValues().apply {
            put("conversation_id", msg.conversationId)
            put("role", msg.role)
            put("content", msg.content)
            put("thinking", msg.thinking)
            put("tps", msg.tps)
            put("attachments_summary", msg.attachmentsSummary)
            put("prompt_context", msg.promptContext)
            put("image_paths", msg.imagePaths)
            put("timestamp", msg.timestamp)
        }
        val id = writableDatabase.insert("messages", null, cv)
        val upd = ContentValues().apply { put("updated_at", System.currentTimeMillis()) }
        if (msg.role == "user") {
            upd.put("title", msg.content.take(42).ifBlank { "Attachment Chat" })
        }
        writableDatabase.update("conversations", upd, "id=?", arrayOf(msg.conversationId.toString()))
        return id
    }

    fun deleteMessagesFrom(conversationId: Long, fromIdInclusive: Long) {
        writableDatabase.delete(
            "messages",
            "conversation_id=? AND id>=?",
            arrayOf(conversationId.toString(), fromIdInclusive.toString())
        )
    }

    fun upsertModel(model: LocalModel) {
        val cv = ContentValues().apply {
            put("name", model.name)
            put("path", model.path)
            put("type", model.type)
            put("size_bytes", model.sizeBytes)
            put("mmproj_path", model.mmprojPath)
        }
        writableDatabase.insertWithOnConflict("models", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun updateModelMmproj(modelId: Long, mmprojPath: String) {
        val cv = ContentValues().apply { put("mmproj_path", mmprojPath) }
        writableDatabase.update("models", cv, "id=?", arrayOf(modelId.toString()))
    }

    fun listModels(): List<LocalModel> {
        val out = mutableListOf<LocalModel>()
        readableDatabase.rawQuery("SELECT id, name, path, type, size_bytes, mmproj_path FROM models ORDER BY id DESC", null).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(2)
                if (File(p).exists()) {
                    val mp = c.getString(5)
                    val validMp = if (mp.isNotBlank() && File(mp).exists()) mp else ""
                    out.add(LocalModel(c.getLong(0), c.getString(1), p, c.getString(3), c.getLong(4), validMp))
                }
            }
        }
        return out
    }

    fun deleteModel(id: Long, path: String) {
        File(path).delete()
        writableDatabase.delete("models", "id=?", arrayOf(id.toString()))
    }

    fun insertGalleryItem(item: SdGalleryItem) {
        val cv = ContentValues().apply {
            put("path", item.path)
            put("prompt", item.prompt)
            put("width", item.width)
            put("height", item.height)
            put("steps", item.steps)
            put("seed", item.seed)
            put("created_at", item.createdAt)
        }
        writableDatabase.insert("sd_gallery", null, cv)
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
    private val prefs = context.getSharedPreferences("akhm_prefs", Context.MODE_PRIVATE)
    private val nativeDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "akhm-native").apply { priority = Thread.NORM_PRIORITY + 1 }
    }.asCoroutineDispatcher()

    private val genCounter = AtomicLong(0L)
    @Volatile var activeLlmPath: String? = null
        private set
    @Volatile var activeSdPath: String? = null
        private set

    init {
        runCatching { PDFBoxResourceLoader.init(context.applicationContext) }
    }

    fun nextGenId(): Long = genCounter.incrementAndGet()

    fun isVisionLoaded(): Boolean = AkhmNative.llmAvailable && AkhmNative.nativeLlmHasVision()
    fun lastLlmError(): String = if (AkhmNative.llmAvailable) AkhmNative.nativeLlmLastError() else "Native LLM unavailable."

    fun loadSettings(): InferenceSettings {
        val def = InferenceSettings()
        return InferenceSettings(
            temp = prefs.getFloat("temp", def.temp),
            topP = prefs.getFloat("top_p", def.topP),
            topK = prefs.getInt("top_k", def.topK),
            repeatPenalty = prefs.getFloat("repeat_penalty", def.repeatPenalty),
            nCtx = prefs.getInt("n_ctx", def.nCtx),
            maxTokens = prefs.getInt("max_tokens", def.maxTokens),
            kvQ8 = prefs.getBoolean("kv_q8", def.kvQ8),
            useMmap = prefs.getBoolean("use_mmap", def.useMmap),
            enableThinking = prefs.getBoolean("enable_thinking", def.enableThinking),
            useVulkan = prefs.getBoolean("use_vulkan", def.useVulkan),
            systemPrompt = prefs.getString("system_prompt", def.systemPrompt) ?: def.systemPrompt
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

            if (fileSize > 0 && modelsDir.usableSpace < fileSize + (256L * 1024 * 1024)) {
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
            model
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
                        val kind = wanted[e.name]
                        if (kind != null && AkhmValidators.isSafeZipPath(e.name)) {
                            val base = File(e.name).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                            val outFile = File(sdDir, base)
                            val tmp = File(sdDir, "$base.tmp")
                            FileOutputStream(tmp).use { fos -> zis.copyTo(fos, 1024 * 1024) }
                            if (outFile.exists()) outFile.delete()
                            tmp.renameTo(outFile)
                            val m = LocalModel(name = base, path = outFile.absolutePath, type = kind, sizeBytes = outFile.length())
                            db.upsertModel(m)
                            imported.add(m)
                        }
                        zis.closeEntry()
                        e = zis.nextEntry
                    }
                }
            }
            imported
        }
    }

    suspend fun extractAttachment(uri: Uri, kind: String): Result<ChatAttachment> = withContext(nativeDispatcher) {
        runCatching {
            val name = queryDisplayName(uri)
            when (kind) {
                "IMAGE" -> {
                    val dir = File(context.filesDir, "vision").apply { mkdirs() }
                    val outFile = File(dir, "img_${System.currentTimeMillis()}.jpg")
                    val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("Cannot read image.")
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
                    val maxDim = 1024
                    var sample = 1
                    while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
                        sample *= 2
                    }
                    val decoded = BitmapFactory.decodeByteArray(
                        rawBytes, 0, rawBytes.size,
                        BitmapFactory.Options().apply { inSampleSize = sample }
                    ) ?: error("Unsupported or corrupt image file.")
                    val finalBmp = if (decoded.width > maxDim || decoded.height > maxDim) {
                        val scale = maxDim.toFloat() / maxOf(decoded.width, decoded.height)
                        val w = (decoded.width * scale).toInt().coerceAtLeast(1)
                        val h = (decoded.height * scale).toInt().coerceAtLeast(1)
                        Bitmap.createScaledBitmap(decoded, w, h, true).also {
                            if (it != decoded) decoded.recycle()
                        }
                    } else {
                        decoded
                    }
                    FileOutputStream(outFile).use { fos ->
                        finalBmp.compress(Bitmap.CompressFormat.JPEG, 92, fos)
                    }
                    finalBmp.recycle()
                    ChatAttachment(name = name, kind = "IMAGE", localPath = outFile.absolutePath)
                }
                "TXT" -> {
                    val text = context.contentResolver.openInputStream(uri)?.use { inp ->
                        BufferedReader(InputStreamReader(inp, Charsets.UTF_8)).use { br ->
                            val sb = StringBuilder()
                            var line: String?
                            while (br.readLine().also { line = it } != null && sb.length < 24_000) {
                                sb.append(line).append('\n')
                            }
                            sb.toString()
                        }
                    } ?: error("Cannot read text file.")
                    ChatAttachment(name = name, kind = "TXT", extractedText = AkhmValidators.truncateToCharBudget(text, 16_000))
                }
                "DOCX" -> {
                    val xml = context.contentResolver.openInputStream(uri)?.use { inp ->
                        readDocxDocumentXml(inp)
                    } ?: error("word/document.xml not found in DOCX.")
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

    suspend fun loadLlmExclusive(model: LocalModel, settings: InferenceSettings): Boolean = withContext(nativeDispatcher) {
        if (!AkhmNative.llmAvailable) return@withContext false
        if (activeSdPath != null && AkhmNative.sdAvailable) {
            AkhmNative.nativeSdUnload()
            activeSdPath = null
        }
        val resolvedMmproj = AkhmValidators.resolveMmprojForModel(model, db.listModels())
            .takeIf { it.isNotBlank() && File(it).exists() }
            .orEmpty()
        val health = inspectDeviceHealth()
        val threads = if (health.thermalThrottled) 1 else health.bigCoreCount
        val gpuLayers = if (settings.useVulkan && health.vulkanEligible) 99 else 0
        val ok = AkhmNative.nativeLlmLoad(
            modelPath = model.path,
            mmprojPath = resolvedMmproj,
            nCtx = settings.nCtx,
            nThreads = threads,
            useMmap = settings.useMmap,
            kvQ8 = settings.kvQ8,
            nGpuLayers = gpuLayers
        )
        activeLlmPath = if (ok) model.path else null
        ok
    }

    suspend fun generateLlm(
        genId: Long,
        history: List<ChatMessage>,
        settings: InferenceSettings,
        onPromptPrepared: (startsInsideThink: Boolean) -> Unit,
        onToken: (ByteArray) -> Unit
    ): Float = withContext(nativeDispatcher) {
        if (!AkhmNative.llmAvailable || activeLlmPath == null) return@withContext -1f
        val hasVision = AkhmNative.nativeLlmHasVision()
        val roles = mutableListOf<String>()
        val contents = mutableListOf<String>()
        val collectedImages = mutableListOf<String>()

        val sys = settings.systemPrompt.trim()
        if (sys.isNotBlank()) {
            roles.add("system")
            contents.add(sys)
        }

        for (m in history) {
            roles.add(m.role)
            if (m.role == "user") {
                val msgImages = if (hasVision) {
                    m.imagePathList().filter { File(it).exists() }
                } else {
                    emptyList()
                }
                val body = buildString {
                    if (m.promptContext.isNotBlank()) {
                        append(m.promptContext).append("\n\n")
                    }
                    repeat(msgImages.size) {
                        append("<__media__>\n")
                    }
                    append(m.content)
                }
                collectedImages.addAll(msgImages)
                contents.add(body)
            } else {
                contents.add(m.content)
            }
        }

        var prompt = AkhmNative.nativeLlmFormatChat(roles.toTypedArray(), contents.toTypedArray(), true)
        val templateOpenedThink = prompt.trimEnd().endsWith("<think>", ignoreCase = true)
        val startsInsideThink = if (!settings.enableThinking && templateOpenedThink) {
            // Cleanly close template-opened thinking block so the model answers directly without /no_think leakage
            prompt += "\n</think>\n"
            false
        } else {
            templateOpenedThink
        }
        onPromptPrepared(startsInsideThink)

        AkhmNative.nativeLlmGenerate(
            genId = genId,
            prompt = prompt,
            imagePaths = collectedImages.toTypedArray(),
            maxTokens = settings.maxTokens,
            temp = settings.temp,
            topP = settings.topP,
            topK = settings.topK,
            repeatPenalty = settings.repeatPenalty,
            callback = TokenCallback { bytes -> onToken(bytes) }
        )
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
            // Unload LLM first so 8 GB LMKD never kills the process
            if (activeLlmPath != null && AkhmNative.llmAvailable) {
                AkhmNative.nativeLlmUnload()
                activeLlmPath = null
            }
            val health = inspectDeviceHealth()
            val threads = if (health.thermalThrottled) 1 else health.bigCoreCount
            val loaded = AkhmNative.nativeSdLoad(
                modelPath = checkpointPath,
                vaePath = vaePath,
                taesdPath = taesdPath,
                nThreads = threads,
                runOnce = true
            )
            if (!loaded) error("Failed to initialize Stable Diffusion context.")
            activeSdPath = checkpointPath

            val rgb = AkhmNative.nativeSdGenerate(
                prompt = prompt,
                negativePrompt = negativePrompt,
                width = width,
                height = height,
                steps = steps,
                cfgScale = cfgScale,
                seed = seed,
                samplerMethod = samplerMethod,
                loraPath = loraPath,
                loraStrength = loraStrength,
                vaeTiling = true,
                callback = SdProgressCallback { s, t -> onProgress(s, t) }
            ) ?: error("Image generation failed or was cancelled.")

            val pixels = IntArray(width * height)
            for (i in pixels.indices) {
                val base = i * 3
                if (base + 2 < rgb.size) {
                    val r = rgb[base].toInt() and 0xFF
                    val g = rgb[base + 1].toInt() and 0xFF
                    val b = rgb[base + 2].toInt() and 0xFF
                    pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            val bmp = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            val galDir = File(context.filesDir, "gallery").apply { mkdirs() }
            val outFile = File(galDir, "sd_${System.currentTimeMillis()}.png")
            FileOutputStream(outFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()

            val item = SdGalleryItem(
                path = outFile.absolutePath,
                prompt = prompt,
                width = width,
                height = height,
                steps = steps,
                seed = seed
            )
            db.insertGalleryItem(item)
            AkhmNative.nativeSdUnload()
            activeSdPath = null
            item
        }
    }

    fun cancelSd() {
        if (AkhmNative.sdAvailable) AkhmNative.nativeSdCancel()
    }

    fun shutdownAsync() {
        if (AkhmNative.llmAvailable) AkhmNative.nativeLlmStop(Long.MAX_VALUE)
        if (AkhmNative.sdAvailable) AkhmNative.nativeSdCancel()
        // Non-blocking off-thread unload (fixes Critical F-01 ANR deadlock)
        nativeDispatcher.executor.execute {
            if (AkhmNative.llmAvailable) AkhmNative.nativeLlmUnload()
            if (AkhmNative.sdAvailable) AkhmNative.nativeSdUnload()
        }
    }
}
