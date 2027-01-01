package com.akhm.app.inference

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.OpenableColumns
import com.akhm.app.AkhmNative
import com.akhm.app.TokenCallback
import com.akhm.app.data.db.AkhmDb
import com.akhm.app.data.models.ChatAttachment
import com.akhm.app.data.models.ChatMessage
import com.akhm.app.data.models.DeviceHealth
import com.akhm.app.data.models.InferenceMetrics
import com.akhm.app.data.models.InferenceSettings
import com.akhm.app.data.models.LocalModel
import com.akhm.app.data.models.ThinkingCapability
import com.akhm.app.util.AkhmLogger
import com.akhm.app.util.AkhmValidators
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

private data class CachedRgbImage(
    val buffer: ByteBuffer,
    val width: Int,
    val height: Int,
    val byteSize: Int = width * height * 3
)

data class LoadedModelConfig(
    val modelPath: String,
    val mmprojPath: String,
    val nCtx: Int,
    val kvQ8: Boolean,
    val useMmap: Boolean,
    val visionMaxTokens: Int,
    val genThreads: Int,
    val batchThreads: Int,
    val expPoll: Int,
    val expUbatch: Int,
    val kvMode: Int = 1,
    val flashAttn: Boolean = true,
    val pinBigCores: Boolean = true
)

class AkhmCore(private val context: Context) {
    val db: AkhmDb = AkhmDb.getInstance(context)
    private val prefs = context.getSharedPreferences("akhm_prefs_v2", Context.MODE_PRIVATE)
    private val nativeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            r.run()
        }, "akhm-native")
    }
    private val nativeDispatcher = nativeExecutor.asCoroutineDispatcher()

    private val genCounter = AtomicLong(0L)
    @Volatile var activeLlmPath: String? = null
        private set
    @Volatile var activeHasVision: Boolean = false
        private set
    @Volatile var activeSupportsThinking: Boolean = false
        private set
    @Volatile var activeThinkingCapability: ThinkingCapability = ThinkingCapability.UNSUPPORTED
        private set
    @Volatile var activeThinkingStyle: String = "NONE"
        private set
    @Volatile var lastTemplateOpenedThink: Boolean = false
        private set
    @Volatile var lastMetrics: InferenceMetrics? = null
        private set
    @Volatile var lastGovernorNotice: String = ""
        private set
    @Volatile var lastVisionWarning: String = ""
        private set
    @Volatile var loadedConfig: LoadedModelConfig? = null
        private set
    @Volatile private var pdfBoxInitialized: Boolean = false

    @Volatile private var lastHeadroomMs: Long = 0L
    @Volatile private var cachedHeadroom: Float = Float.NaN

    private val rgbCacheLock = Any()
    private var rgbCacheBytes: Long = 0L
    private val rgbCache = LinkedHashMap<String, CachedRgbImage>(6, 0.75f, true)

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

    private fun putRgbCache(path: String, img: CachedRgbImage) {
        synchronized(rgbCacheLock) {
            rgbCache.remove(path)?.let { rgbCacheBytes -= it.byteSize }
            rgbCache[path] = img
            rgbCacheBytes += img.byteSize
            val iter = rgbCache.entries.iterator()
            while (iter.hasNext() && (rgbCache.size > MAX_RGB_CACHE_ENTRIES || rgbCacheBytes > MAX_RGB_CACHE_BYTES)) {
                val eldest = iter.next()
                rgbCacheBytes -= eldest.value.byteSize
                iter.remove()
            }
        }
    }

    private fun clearRgbCache() {
        synchronized(rgbCacheLock) {
            rgbCache.clear()
            rgbCacheBytes = 0L
        }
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

    fun isOnboardingDone(): Boolean = prefs.getBoolean("onboarding_done", false)

    fun markOnboardingDone() {
        prefs.edit().putBoolean("onboarding_done", true).apply()
    }

    fun isModelCrashMarked(modelPath: String): Boolean {
        val failed = prefs.getStringSet("crash_marked_models", emptySet()).orEmpty()
        return modelPath in failed
    }

    fun clearModelCrashMark(modelPath: String) {
        val cur = prefs.getStringSet("crash_marked_models", emptySet()).orEmpty().toMutableSet()
        if (cur.remove(modelPath)) {
            prefs.edit().putStringSet("crash_marked_models", cur).apply()
        }
    }

    private fun setLoadingSentinel(modelPath: String?) {
        val ed = prefs.edit()
        if (modelPath == null) {
            ed.remove("loading_sentinel_path")
        } else {
            ed.putString("loading_sentinel_path", modelPath)
        }
        ed.commit()
    }

    fun checkAndRecordPreviousLoadCrash(): String? {
        val crashedPath = prefs.getString("loading_sentinel_path", null)
        if (!crashedPath.isNullOrBlank()) {
            val cur = prefs.getStringSet("crash_marked_models", emptySet()).orEmpty().toMutableSet()
            cur.add(crashedPath)
            prefs.edit()
                .remove("loading_sentinel_path")
                .putStringSet("crash_marked_models", cur)
                .apply()
            AkhmLogger.logError("CRASH_GUARD", "Previous native load crashed for model: ${File(crashedPath).name}")
            return crashedPath
        }
        return null
    }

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
            },
            reasoningBudget = prefs.getInt("reasoning_budget", 0),
            expGenThreads = prefs.getInt("exp_gen_threads", 0),
            expBatchThreads = prefs.getInt("exp_batch_threads", 0),
            expPoll = prefs.getInt("exp_poll", 50),
            expUbatch = prefs.getInt("exp_ubatch", 0),
            kvMode = prefs.getInt("kv_mode_v35", if (prefs.getBoolean("kv_q8_v31", false)) 1 else 1),
            flashAttn = prefs.getBoolean("flash_attn_v35", true),
            pinBigCores = prefs.getBoolean("pin_big_cores_v35", true),
            useLanBridge = prefs.getBoolean("use_lan_bridge_v35", false)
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
            .putInt("reasoning_budget", s.reasoningBudget)
            .putInt("exp_gen_threads", s.expGenThreads)
            .putInt("exp_batch_threads", s.expBatchThreads)
            .putInt("exp_poll", s.expPoll)
            .putInt("exp_ubatch", s.expUbatch)
            .putInt("kv_mode_v35", s.kvMode)
            .putBoolean("flash_attn_v35", s.flashAttn)
            .putBoolean("pin_big_cores_v35", s.pinBigCores)
            .putBoolean("use_lan_bridge_v35", s.useLanBridge)
            .apply()
    }

    fun needsReloadForSettings(s: InferenceSettings): Boolean {
        val cfg = loadedConfig ?: return false
        return cfg.nCtx != s.nCtx ||
            cfg.kvQ8 != s.kvQ8 ||
            cfg.useMmap != s.useMmap ||
            cfg.visionMaxTokens != s.visionMaxTokens ||
            cfg.expPoll != s.expPoll ||
            cfg.expUbatch != s.expUbatch ||
            cfg.kvMode != s.kvMode ||
            cfg.flashAttn != s.flashAttn ||
            cfg.pinBigCores != s.pinBigCores ||
            (s.expGenThreads > 0 && cfg.genThreads != s.expGenThreads) ||
            (s.expBatchThreads > 0 && cfg.batchThreads != s.expBatchThreads)
    }

    fun lastNativeError(): String {
        return if (AkhmNative.isLoaded) {
            runCatching { AkhmNative.nativeLlmLastErrorUtf8().toString(Charsets.UTF_8) }.getOrDefault("")
        } else ""
    }

    /**
     * D2: Strict mmproj resolution.
     * Only pairs when:
     * 1) Explicitly paired by the user (model.mmprojPath exists), OR
     * 2) Both GGUF and MMPROJ were downloaded from the exact same Hugging Face repository (non-blank repoId match).
     */
    fun resolveMmprojPath(model: LocalModel, allModels: List<LocalModel>): String {
        if (model.mmprojPath == "NONE") return ""
        if (model.mmprojPath.isNotBlank() && File(model.mmprojPath).exists()) return model.mmprojPath
        if (model.repoId.isNotBlank()) {
            val sameRepo = allModels.firstOrNull { m ->
                m.type == "MMPROJ" && m.repoId == model.repoId && File(m.path).exists()
            }
            if (sameRepo != null) return sameRepo.path
        }
        return ""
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

    /**
     * D4: Runs on Dispatchers.IO (never nativeDispatcher) with progress callback and cooperative cancellation.
     * Prevents overwriting an actively loaded model file and enforces canonical directory confinement.
     */
    suspend fun importModelAtomic(
        uri: Uri,
        expectedType: String,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<LocalModel> = withContext(Dispatchers.IO) {
        val rawName = queryDisplayName(uri)
        val safeName = AkhmValidators.sanitizeModelFileName(rawName)
        val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
        val modelsDirCanonical = modelsDir.canonicalPath
        val dest = File(modelsDir, safeName)
        val tmp = File(modelsDir, "$safeName.${System.currentTimeMillis()}.tmp")

        try {
            if (!dest.canonicalPath.startsWith(modelsDirCanonical + File.separator)) {
                error("Invalid destination model filename.")
            }
            if (activeLlmPath != null && File(activeLlmPath!!).canonicalPath == dest.canonicalPath) {
                error("Cannot overwrite the currently loaded model. Unload or switch models first.")
            }

            val fileSize: Long = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getLong(0) else -1L
                }
            }.getOrNull() ?: -1L

            if (fileSize > 0L && modelsDir.usableSpace < fileSize + (256L * 1024 * 1024)) {
                error("Insufficient free storage (${modelsDir.usableSpace / (1024 * 1024)} MB free; need ${(fileSize / (1024 * 1024)) + 256} MB).")
            }

            context.contentResolver.openInputStream(uri)?.use { input ->
                val header = ByteArray(4)
                val readHead = input.read(header)
                if (readHead < 4 || !AkhmValidators.validateGgufMagic(header)) {
                    error("Invalid GGUF file: missing 'GGUF' magic header.")
                }
                var copied = readHead.toLong()
                onProgress(copied, fileSize)
                FileOutputStream(tmp).use { out ->
                    out.write(header, 0, readHead)
                    val buf = ByteArray(2 * 1024 * 1024)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        coroutineContext.ensureActive()
                        out.write(buf, 0, n)
                        copied += n
                        onProgress(copied, fileSize)
                    }
                    out.flush()
                }
            } ?: error("Unable to open selected file stream.")

            // Re-check active model right before atomic rename to eliminate TOCTOU window
            if (activeLlmPath != null && File(activeLlmPath!!).canonicalPath == dest.canonicalPath) {
                tmp.delete()
                error("Cannot overwrite the currently loaded model. Unload or switch models first.")
            }

            var renamed = tmp.renameTo(dest)
            if (!renamed) {
                if (dest.exists()) dest.delete()
                renamed = tmp.renameTo(dest)
            }
            if (!renamed) {
                tmp.delete()
                error("Atomic rename failed while saving $safeName.")
            }

            val model = LocalModel(name = rawName, path = dest.absolutePath, type = expectedType, sizeBytes = dest.length())
            db.upsertModel(model)
            AkhmLogger.logInfo("IMPORT", "Imported $expectedType: $rawName (${dest.length() / (1024 * 1024)} MB)")
            Result.success(model)
        } catch (ce: CancellationException) {
            tmp.delete()
            AkhmLogger.logInfo("IMPORT", "Import cancelled: $rawName")
            throw ce
        } catch (t: Throwable) {
            tmp.delete()
            AkhmLogger.logError("IMPORT", "Model import failed ($expectedType)", t)
            Result.failure(t)
        }
    }

    /** Packs ARGB pixels into a flat ByteArray first, then performs a single bulk ByteBuffer.put. */
    private fun packBitmapToDirectRgb(bmp: Bitmap): CachedRgbImage {
        val w = bmp.width
        val h = bmp.height
        val count = w * h
        val pixels = IntArray(count)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val rgb = ByteArray(count * 3)
        var j = 0
        for (i in 0 until count) {
            val px = pixels[i]
            rgb[j++] = ((px ushr 16) and 0xFF).toByte()
            rgb[j++] = ((px ushr 8) and 0xFF).toByte()
            rgb[j++] = (px and 0xFF).toByte()
        }
        val buf = ByteBuffer.allocateDirect(rgb.size)
        buf.put(rgb)
        buf.rewind()
        return CachedRgbImage(buf, w, h, rgb.size)
    }

    private fun readExifRotationDegrees(uri: Uri): Int {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { inp ->
                when (ExifInterface(inp).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        }.getOrDefault(0)
    }

    private fun applyRotation(bmp: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bmp
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true).also {
            if (it !== bmp) bmp.recycle()
        }
    }

    private fun loadOrDecodeCachedRgb(path: String): CachedRgbImage? {
        synchronized(rgbCacheLock) {
            rgbCache[path]?.let { return it }
        }
        val f = File(path)
        if (!f.exists()) return null
        return runCatching {
            val bmp = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }) ?: return null
            try {
                val packed = packBitmapToDirectRgb(bmp)
                putRgbCache(path, packed)
                packed
            } finally {
                bmp.recycle()
            }
        }.getOrNull()
    }

    suspend fun prepareAttachment(uri: Uri, kind: String, visionMaxTokens: Int = 256): Result<ChatAttachment> = withContext(Dispatchers.IO) {
        runCatching {
            val name = queryDisplayName(uri)
            when (kind) {
                "IMAGE" -> {
                    val attDir = File(context.filesDir, "attachments").apply { mkdirs() }
                    val outFile = File(attDir, "img_${UUID.randomUUID()}.jpg")

                    val rotationDeg = readExifRotationDegrees(uri)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    val boundsStream = context.contentResolver.openInputStream(uri)
                        ?: error("Cannot open selected image stream.")
                    boundsStream.use { inp ->
                        BitmapFactory.decodeStream(inp, null, bounds)
                    }

                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                        error("Selected file is not a supported image format.")
                    }

                    val maxEdge = if (visionMaxTokens <= 256) 448 else 512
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

                    val oriented = applyRotation(decoded, rotationDeg)
                    val w = oriented.width.coerceAtLeast(1)
                    val h = oriented.height.coerceAtLeast(1)
                    val scale = if (maxOf(w, h) > maxEdge) maxEdge.toFloat() / maxOf(w, h).toFloat() else 1f
                    val targetW = ((w * scale).toInt().coerceAtLeast(28) / 2) * 2
                    val targetH = ((h * scale).toInt().coerceAtLeast(28) / 2) * 2
                    val scaled = if (targetW != w || targetH != h) {
                        Bitmap.createScaledBitmap(oriented, targetW, targetH, true).also {
                            if (it !== oriented) oriented.recycle()
                        }
                    } else {
                        oriented
                    }
                    try {
                        val cachedRgb = packBitmapToDirectRgb(scaled)
                        try {
                            FileOutputStream(outFile).use { out ->
                                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)) {
                                    error("Failed to encode normalized JPEG.")
                                }
                                out.flush()
                            }
                            putRgbCache(outFile.absolutePath, cachedRgb)
                        } catch (t: Throwable) {
                            runCatching { outFile.delete() }
                            throw t
                        }
                    } finally {
                        scaled.recycle()
                    }
                    AkhmLogger.logInfo("IMAGE", "Prepared $name -> ${targetW}x${targetH} (rot=${rotationDeg}deg, ${outFile.length() / 1024} KB JPEG)")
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
                    val fileSize = runCatching {
                        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getLong(0) else -1L
                        }
                    }.getOrNull() ?: -1L
                    if (fileSize > MAX_PDF_BYTES) {
                        error("PDF is too large (${fileSize / (1024 * 1024)} MB; max ${MAX_PDF_BYTES / (1024 * 1024)} MB).")
                    }
                    val deadlineMs = System.currentTimeMillis() + MAX_PDF_PARSE_MS
                    val text = context.contentResolver.openInputStream(uri)?.use { inp ->
                        PDDocument.load(inp, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                            if (doc.isEncrypted) {
                                error("Encrypted PDFs are not supported.")
                            }
                            val stripper = PDFTextStripper()
                            val sb = StringBuilder()
                            val pages = doc.numberOfPages.coerceAtMost(25)
                            for (p in 1..pages) {
                                coroutineContext.ensureActive()
                                if (System.currentTimeMillis() > deadlineMs) {
                                    sb.append("\n...[PDF parsing time limit reached]")
                                    break
                                }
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

    /**
     * A1: Bounded DOCX XML reader (max 4 MB decompressed, max 1,000 ZIP entries) to protect against zip bombs.
     */
    internal fun readDocxDocumentXml(
        input: InputStream,
        maxBytes: Int = MAX_DOCX_XML_BYTES,
        maxEntries: Int = MAX_DOCX_ENTRIES
    ): String? {
        ZipInputStream(input).use { zis ->
            var entryCount = 0
            var e = zis.nextEntry
            while (e != null) {
                entryCount++
                if (entryCount > maxEntries) {
                    error("DOCX archive exceeds $maxEntries entry safety limit.")
                }
                if (AkhmValidators.isSafeZipPath(e.name) && e.name == "word/document.xml") {
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0
                    var n: Int
                    while (zis.read(buf).also { n = it } != -1) {
                        total += n
                        if (total > maxBytes) {
                            error("DOCX document.xml exceeds ${maxBytes / (1024 * 1024)} MB safety limit.")
                        }
                        out.write(buf, 0, n)
                    }
                    return out.toString(Charsets.UTF_8.name())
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
        if (!AkhmNative.ensureLoaded()) {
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
        val genT = if (settings.expGenThreads > 0) settings.expGenThreads.coerceIn(1, 8) else budget.genThreads
        val batchT = if (settings.expBatchThreads > 0) settings.expBatchThreads.coerceIn(genT, 8) else budget.batchThreads
        val effectiveMmproj = if (resolvedMmprojPath == "NONE") "" else resolvedMmprojPath

        setLoadingSentinel(model.path)
        val ok = try {
            val effectiveKvMode = when {
                settings.kvMode == AkhmNative.KV_Q4_0 -> AkhmNative.KV_Q4_0
                budget.useKvQ8 || settings.kvMode == AkhmNative.KV_Q8_0 -> AkhmNative.KV_Q8_0
                else -> AkhmNative.KV_F16
            }
            AkhmNative.nativeLlmLoad(
                modelPath = model.path,
                mmprojPath = effectiveMmproj,
                nCtx = budget.safeCtx,
                nThreads = genT,
                nThreadsBatch = batchT,
                useMmap = settings.useMmap,
                kvMode = effectiveKvMode,
                flashAttn = settings.flashAttn,
                pinBigCores = settings.pinBigCores,
                visionMaxTokens = settings.visionMaxTokens,
                expPoll = settings.expPoll,
                expUbatch = settings.expUbatch
            )
        } finally {
            setLoadingSentinel(null)
        }

        activeLlmPath = if (ok) model.path else null
        activeHasVision = if (ok) AkhmNative.nativeLlmHasVision() else false
        activeSupportsThinking = if (ok) AkhmNative.nativeLlmSupportsThinking() else false
        activeThinkingStyle = if (ok) AkhmNative.nativeLlmThinkingStyleUtf8().toString(Charsets.UTF_8) else "NONE"
        activeThinkingCapability = when {
            !ok || !activeSupportsThinking -> ThinkingCapability.UNSUPPORTED
            activeThinkingStyle.startsWith("ALWAYS_ON") -> ThinkingCapability.ALWAYS_ON
            else -> ThinkingCapability.TOGGLEABLE
        }
        lastTemplateOpenedThink = false
        lastMetrics = null
        lastGovernorNotice = if (ok) budget.notice else ""
        lastVisionWarning = ""
        loadedConfig = if (ok) {
            LoadedModelConfig(
                modelPath = model.path,
                mmprojPath = effectiveMmproj,
                nCtx = settings.nCtx,
                kvQ8 = settings.kvQ8,
                useMmap = settings.useMmap,
                visionMaxTokens = settings.visionMaxTokens,
                genThreads = genT,
                batchThreads = batchT,
                expPoll = settings.expPoll,
                expUbatch = settings.expUbatch
            )
        } else null

        if (ok) {
            clearModelCrashMark(model.path)
            AkhmLogger.logInfo(
                "LLM",
                "Loaded ${model.name} (vision=$activeHasVision, think=$activeThinkingCapability/$activeThinkingStyle, " +
                    "genT=$genT, batchT=$batchT, ctx=${budget.safeCtx}, kv=${if (budget.useKvQ8) "Q8_0" else "F16"})"
            )
            val warn = lastNativeError()
            if (warn.isNotBlank()) {
                lastVisionWarning = warn
                AkhmLogger.logError("LLM", "Post-load warning: $warn")
            }
        } else {
            AkhmLogger.logError("LLM", "Failed to load ${model.name}: ${lastNativeError()}")
        }
        ok
    }

    suspend fun unloadLlmSync() = withContext(nativeDispatcher) {
        if (AkhmNative.isLoaded) {
            AkhmNative.nativeLlmStop(0L)
            AkhmNative.nativeLlmUnload()
        }
        activeLlmPath = null
        activeHasVision = false
        activeSupportsThinking = false
        activeThinkingCapability = ThinkingCapability.UNSUPPORTED
        activeThinkingStyle = "NONE"
        lastTemplateOpenedThink = false
        loadedConfig = null
    }

    /**
     * D1: Builds multi-turn history with `<__media__>` markers placed in each original user turn
     * that had attached images, and returns the flat ordered list of existing image paths.
     * Deleted image files are noted cleanly in the prompt text so the model & user know.
     */
    fun buildHistoryPayload(
        history: List<ChatMessage>,
        systemPrompt: String,
        visionEnabled: Boolean
    ): Triple<List<String>, List<String>, List<String>> {
        val roles = mutableListOf<String>()
        val contents = mutableListOf<String>()
        val orderedImages = mutableListOf<String>()

        val sys = systemPrompt.trim()
        if (sys.isNotBlank()) {
            roles.add("system")
            contents.add(sys)
        }

        for (m in history) {
            roles.add(m.role)
            val baseText = if (m.role == "user" && m.llmPrompt.isNotBlank()) m.llmPrompt else m.content
            val cleanText = AkhmValidators.sanitizeMediaMarkers(baseText)
            if (m.role == "user" && m.imagePaths.isNotEmpty() && visionEnabled) {
                val existing = mutableListOf<String>()
                var missingCount = 0
                for (p in m.imagePaths) {
                    if (p.isNotBlank() && File(p).exists()) {
                        existing.add(p)
                    } else {
                        missingCount++
                    }
                }
                val prefix = buildString {
                    repeat(existing.size) { append("${AkhmValidators.MEDIA_MARKER}\n") }
                    if (missingCount > 0) {
                        append("[Note: $missingCount previously attached image file(s) are no longer on disk.]\n")
                    }
                }
                orderedImages.addAll(existing)
                contents.add(prefix + cleanText)
            } else {
                contents.add(cleanText)
            }
        }
        return Triple(roles, contents, orderedImages)
    }

    suspend fun generateLlm(
        genId: Long,
        history: List<ChatMessage>,
        settings: InferenceSettings,
        @Suppress("UNUSED_PARAMETER") imagePaths: List<String> = emptyList(),
        onToken: (ByteArray) -> Unit
    ): Float = withContext(nativeDispatcher) {
        if (!AkhmNative.isLoaded || activeLlmPath == null) return@withContext -1f

        // D5: Re-check thermals between generations and record any notice
        val health = inspectDeviceHealth()
        if (health.thermalThrottled) {
            lastGovernorNotice = "Thermal status: ${health.thermalLabel}. Reload model to apply reduced thread budget."
        }

        val effectiveThink = when (activeThinkingCapability) {
            ThinkingCapability.UNSUPPORTED -> false
            ThinkingCapability.ALWAYS_ON -> true
            ThinkingCapability.TOGGLEABLE -> settings.enableThinking
        }

        // D6 + A3-2: Whole-turn context budgeting with vision image token accounting and cached formatted prompt reuse
        val maxPromptTokens = (loadedConfig?.nCtx ?: settings.nCtx).coerceAtLeast(512) - 128
        val perImageTokens = loadedConfig?.visionMaxTokens ?: settings.visionMaxTokens
        var cachedPromptUtf8: ByteArray? = null
        var cachedImages: List<String> = emptyList()
        var cachedCandidateSize = -1

        val budgetedHistory = AkhmValidators.budgetTurnsToTokenLimit(history, maxPromptTokens) { candidate ->
            val (r, c, imgs) = buildHistoryPayload(candidate, settings.systemPrompt, activeHasVision)
            val rendered = AkhmNative.nativeLlmFormatChatUtf8(
                roles = r.map { it.toByteArray(Charsets.UTF_8) }.toTypedArray(),
                contents = c.map { it.toByteArray(Charsets.UTF_8) }.toTypedArray(),
                addAssistant = true,
                enableThinking = effectiveThink
            )
            cachedPromptUtf8 = rendered
            cachedImages = imgs
            cachedCandidateSize = candidate.size
            val textTokens = AkhmNative.nativeLlmCountTokensUtf8(rendered)
            val imageTokens = if (activeHasVision) imgs.size * perImageTokens else 0
            textTokens + imageTokens
        }

        val promptUtf8: ByteArray
        val allValidImages: List<String>
        if (cachedPromptUtf8 != null && cachedCandidateSize == budgetedHistory.size) {
            promptUtf8 = cachedPromptUtf8
            allValidImages = cachedImages
        } else {
            val (roles, contents, imgs) = buildHistoryPayload(
                history = budgetedHistory,
                systemPrompt = settings.systemPrompt,
                visionEnabled = activeHasVision
            )
            promptUtf8 = AkhmNative.nativeLlmFormatChatUtf8(
                roles = roles.map { it.toByteArray(Charsets.UTF_8) }.toTypedArray(),
                contents = contents.map { it.toByteArray(Charsets.UTF_8) }.toTypedArray(),
                addAssistant = true,
                enableThinking = effectiveThink
            )
            allValidImages = imgs
        }
        lastTemplateOpenedThink = effectiveThink && AkhmNative.nativeLlmLastPromptOpenedThink()

        val activeImgPaths = if (activeHasVision) allValidImages else emptyList()
        val rgbBufs = arrayOfNulls<ByteBuffer>(activeImgPaths.size)
        val rgbWidths = IntArray(activeImgPaths.size)
        val rgbHeights = IntArray(activeImgPaths.size)
        if (activeImgPaths.isNotEmpty()) {
            activeImgPaths.forEachIndexed { i, p ->
                val cached = loadOrDecodeCachedRgb(p)
                if (cached != null) {
                    rgbBufs[i] = cached.buffer
                    rgbWidths[i] = cached.width
                    rgbHeights[i] = cached.height
                }
            }
        }

        val tps = AkhmNative.nativeLlmGenerateUtf8(
            genId = genId,
            promptUtf8 = promptUtf8,
            imagePaths = activeImgPaths.toTypedArray(),
            imageRgbs = rgbBufs,
            imageWidths = rgbWidths,
            imageHeights = rgbHeights,
            enableThinking = effectiveThink,
            reasoningBudget = settings.reasoningBudget,
            maxTokens = settings.maxTokens,
            temp = settings.temp,
            topP = settings.topP,
            topK = settings.topK,
            repeatPenalty = settings.repeatPenalty,
            callback = TokenCallback { bytes -> onToken(bytes) }
        )
        if (tps < 0f) {
            AkhmLogger.logError("LLM_GEN", "Generation failed (images=${activeImgPaths.size}, vision=$activeHasVision): ${lastNativeError()}")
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
        if (AkhmNative.isLoaded) AkhmNative.nativeLlmStop(genId)
    }

    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            clearRgbCache()
        }
        // Preserve KV & Vision cache on TRIM_MEMORY_UI_HIDDEN (20) so screen-off / quick app switches stay instant
        val shouldTrimKv = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
        if (shouldTrimKv && AkhmNative.isLoaded && activeLlmPath != null) {
            AkhmLogger.logInfo("MEM", "Trimming native KV cache (level=$level)")
            AkhmNative.nativeLlmTrimCache()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE && activeLlmPath != null) {
            AkhmLogger.logInfo("MEM", "Critical background memory trim (level=$level); unloading model to avoid LMKD kill")
            shutdownAsync(releaseExecutor = false)
        }
    }

    fun shutdownAsync(releaseExecutor: Boolean = false) {
        if (AkhmNative.isLoaded) AkhmNative.nativeLlmStop(0L)
        activeLlmPath = null
        activeHasVision = false
        activeSupportsThinking = false
        activeThinkingCapability = ThinkingCapability.UNSUPPORTED
        activeThinkingStyle = "NONE"
        lastTemplateOpenedThink = false
        loadedConfig = null
        clearRgbCache()
        runCatching {
            nativeExecutor.execute {
                if (AkhmNative.isLoaded) AkhmNative.nativeLlmUnload()
            }
            if (releaseExecutor) {
                nativeExecutor.shutdown()
            }
        }
    }

    companion object {
        const val MAX_DOCX_XML_BYTES = 4 * 1024 * 1024 // 4 MB zip-bomb cap
        const val MAX_DOCX_ENTRIES = 1_000             // 1,000 ZIP entry cap
        const val MAX_PDF_BYTES = 25L * 1024 * 1024    // 25 MB PDF size cap
        const val MAX_PDF_PARSE_MS = 10_000L           // 10 s PDF parse time cap
        private const val MAX_RGB_CACHE_ENTRIES = 4
        private const val MAX_RGB_CACHE_BYTES = 8L * 1024 * 1024 // 8 MB RGB cache budget
    }

    fun loadLanConfig(): com.akhm.app.net.LanBridgeConfig = com.akhm.app.net.LanBridgeConfig(
        baseUrl = prefs.getString("lan_base_url_v35", "") ?: "",
        apiKey = prefs.getString("lan_api_key_v35", "") ?: "",
        modelId = prefs.getString("lan_model_id_v35", "") ?: ""
    )

    fun saveLanConfig(cfg: com.akhm.app.net.LanBridgeConfig) {
        prefs.edit()
            .putString("lan_base_url_v35", cfg.baseUrl.trim())
            .putString("lan_api_key_v35", cfg.apiKey.trim())
            .putString("lan_model_id_v35", cfg.modelId.trim())
            .apply()
    }

    fun loadToolConfig(): com.akhm.app.tools.KhanToolConfig = com.akhm.app.tools.KhanToolConfig(
        calculator = prefs.getBoolean("tool_calc_v35", true),
        dateTime = prefs.getBoolean("tool_datetime_v35", true),
        deviceInfo = prefs.getBoolean("tool_device_v35", false),
        knowledgeBase = prefs.getBoolean("tool_kb_v35", true),
        webSearch = prefs.getBoolean("tool_web_v35", false),
        readWebPage = prefs.getBoolean("tool_readpage_v35", false)
    )

    fun saveToolConfig(cfg: com.akhm.app.tools.KhanToolConfig) {
        prefs.edit()
            .putBoolean("tool_calc_v35", cfg.calculator)
            .putBoolean("tool_datetime_v35", cfg.dateTime)
            .putBoolean("tool_device_v35", cfg.deviceInfo)
            .putBoolean("tool_kb_v35", cfg.knowledgeBase)
            .putBoolean("tool_web_v35", cfg.webSearch)
            .putBoolean("tool_readpage_v35", cfg.readWebPage)
            .apply()
    }
}
