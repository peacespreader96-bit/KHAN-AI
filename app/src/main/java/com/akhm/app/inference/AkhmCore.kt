package com.akhm.app.inference

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import com.akhm.app.data.DetectedFileType
import com.akhm.app.data.ModelInspector
import com.akhm.app.data.PdfProcessor
import com.akhm.app.data.db.AkhmDb
import com.akhm.app.data.models.ChatAttachment
import com.akhm.app.data.models.ChatMessage
import com.akhm.app.data.models.DiffusionMode
import com.akhm.app.data.models.DiffusionProfile
import com.akhm.app.data.models.InferenceMetrics
import com.akhm.app.data.models.InferenceSettings
import com.akhm.app.data.models.LlmTuningConfig
import com.akhm.app.data.models.LocalModel
import com.akhm.app.data.models.ModelRuntimeInfo
import com.akhm.app.data.models.RamFitLabel
import com.akhm.app.data.models.SdTuningConfig
import com.akhm.app.data.models.SpeedReport
import com.akhm.app.engine.AdpfHelper
import com.akhm.app.engine.EngineClient
import com.akhm.app.engine.IEngineCallback
import com.akhm.app.engine.KvStateStore
import com.akhm.app.engine.RamGuard
import com.akhm.app.engine.SdTuner
import com.akhm.app.engine.SpeedTuner
import com.akhm.app.engine.ThermalGovernor
import com.akhm.app.util.AkhmLogger
import com.akhm.app.util.AkhmValidators
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream

/**
 * Orchestrates all local model management, isolated :engine IPC, single-model-in-RAM swapping,
 * KV state persistence, idle one-setting-at-a-time speed tuning, thermal scaling, and PDF/vision intake.
 *
 * Strictly zero default/bundled/recommended models, zero model names, zero network access.
 */
class AkhmCore(private val context: Context) {
    private val appContext = context.applicationContext
    val db = AkhmDb(appContext)
    val kvStore = KvStateStore(File(appContext.filesDir, "kv_cache"))
    private val prefs = appContext.getSharedPreferences("akhm_prefs", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val genIdCounter = AtomicLong(1L)
    @Volatile private var activeGenId = 0L
    @Volatile private var isGenerating = false
    @Volatile private var isSdGenerating = false
    private val idleTuneCancelled = AtomicBoolean(false)
    private var idleTuneJob: Job? = null

    @Volatile var loadedLlm: LocalModel? = null
        private set
    @Volatile var loadedLlmInfo: ModelRuntimeInfo = ModelRuntimeInfo()
        private set
    @Volatile var loadedSd: LocalModel? = null
        private set
    @Volatile var lastLlmTuning: LlmTuningConfig = SpeedTuner.safeStartingConfig("")
        private set
    @Volatile var lastSdTuning: SdTuningConfig = SdTuner.safeStartingConfig("")
        private set
    @Volatile var lastSpeedReport: SpeedReport? = null
        private set
    @Volatile var activeConversationId: Long = -1L

    private val adpfHelper = AdpfHelper(appContext)
    private val cpuTopo = SpeedTuner.detectTopology()

    @Volatile var onEngineNotice: ((String) -> Unit)? = null
    @Volatile var onEngineCrash: ((String) -> Unit)? = null

    val engineClient = EngineClient(appContext) { culpritFingerprint ->
        loadedLlm = null
        loadedLlmInfo = ModelRuntimeInfo()
        loadedSd = null
        isGenerating = false
        isSdGenerating = false
        val msg = if (!culpritFingerprint.isNullOrBlank()) {
            "The model stopped the engine while loading (likely out of memory or unsupported format). Auto-reload paused for this model."
        } else {
            "The engine restarted after an unexpected stop. Your chat is safe."
        }
        AkhmLogger.logError("ENGINE", msg)
        onEngineCrash?.invoke(msg)
    }

    private val thermalGovernor = ThermalGovernor(appContext) { scale, label ->
        val llm = loadedLlm ?: return@ThermalGovernor
        if (isGenerating || isSdGenerating) return@ThermalGovernor
        scope.launch {
            val base = loadLlmTuning(llm.fingerprint)
            val effGen = ThermalGovernor.applyScale(base.genThreads, scale)
            val effBatch = ThermalGovernor.applyScale(base.batchThreads, scale)
            engineClient.withService { svc ->
                svc.llmUpdateTuning(
                    effGen, effBatch, base.pollLevel,
                    base.pinGenCluster, base.pinBatchCluster, base.batchAllowLittle
                )
            }
            if (scale < 1.0f) {
                AkhmLogger.logInfo("THERMAL", "Thermal $label: threads scaled to $effGen/$effBatch")
            }
        }
    }

    init {
        thermalGovernor.start()
    }

    fun shutdown() {
        cancelIdleTuning()
        thermalGovernor.stop()
        adpfHelper.stopSession()
        engineClient.unbind()
    }

    // ---- Preferences ----

    fun loadSettings(): InferenceSettings = InferenceSettings(
        systemPrompt = prefs.getString("system_prompt", "") ?: "",
        enableThinking = prefs.getBoolean("enable_thinking", false)
    )

    fun saveSettings(s: InferenceSettings) {
        prefs.edit()
            .putString("system_prompt", s.systemPrompt)
            .putBoolean("enable_thinking", s.enableThinking)
            .apply()
    }

    fun getLastPickedLlmPath(): String = prefs.getString("last_llm_path", "") ?: ""
    fun setLastPickedLlmPath(path: String) {
        prefs.edit().putString("last_llm_path", path).apply()
    }

    fun getLastPickedSdPath(): String = prefs.getString("last_sd_path", "") ?: ""
    fun setLastPickedSdPath(path: String) {
        prefs.edit().putString("last_sd_path", path).apply()
    }

    fun loadLlmTuning(fingerprint: String): LlmTuningConfig {
        val def = SpeedTuner.safeStartingConfig(fingerprint, cpuTopo)
        if (fingerprint.isBlank()) return def
        val raw = db.loadTuningJson(fingerprint)
        return LlmTuningConfig.fromJson(raw, def.genThreads, def.batchThreads).copy(fingerprint = fingerprint)
    }

    fun saveLlmTuning(cfg: LlmTuningConfig) {
        if (cfg.fingerprint.isBlank()) return
        db.saveTuningJson(cfg.fingerprint, "LLM", cfg.toJson())
        lastLlmTuning = cfg
    }

    fun loadSdTuning(fingerprint: String): SdTuningConfig {
        val def = SdTuner.safeStartingConfig(fingerprint, cpuTopo)
        if (fingerprint.isBlank()) return def
        val raw = db.loadTuningJson(fingerprint)
        return SdTuningConfig.fromJson(raw, def.threads).copy(fingerprint = fingerprint)
    }

    fun saveSdTuning(cfg: SdTuningConfig) {
        if (cfg.fingerprint.isBlank()) return
        db.saveTuningJson(cfg.fingerprint, "SD", cfg.toJson())
        lastSdTuning = cfg
    }

    // ---- Import (Single Import button, auto-detect from file contents) ----

    sealed class ImportOutcome {
        data class Imported(val model: LocalModel, val needsDiffusionModeChoice: Boolean = false) : ImportOutcome()
        data class Error(val message: String) : ImportOutcome()
    }

    suspend fun importModelFromUri(uri: Uri): ImportOutcome = withContext(Dispatchers.IO) {
        val displayName = resolveDisplayName(uri) ?: "imported_model.bin"
        val fileSize = resolveFileSize(uri)
        val modelsDir = File(appContext.filesDir, "models").apply { mkdirs() }

        // Check free space before copying
        val freeBytes = availableBytes(modelsDir)
        val requiredBytes = if (fileSize > 0L) fileSize + (128L * 1024L * 1024L) else 256L * 1024L * 1024L
        if (freeBytes < requiredBytes) {
            return@withContext ImportOutcome.Error(
                "Not enough storage space to import this file (${freeBytes / (1024 * 1024)} MB free)."
            )
        }

        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "model.bin" }
        val tempFile = File(modelsDir, "importing_${System.currentTimeMillis()}_$safeName")

        try {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                    }
                }
            } ?: return@withContext ImportOutcome.Error("Could not read the selected file.")

            val inspected = ModelInspector.inspectFile(tempFile)
            return@withContext when (inspected.type) {
                DetectedFileType.LLM_GGUF -> {
                    val dest = uniqueFile(modelsDir, safeName)
                    tempFile.renameTo(dest)
                    val model = LocalModel(
                        name = cleanModelDisplayName(displayName),
                        path = dest.absolutePath,
                        type = "GGUF",
                        sizeBytes = dest.length(),
                        fingerprint = ModelInspector.computeFingerprint(dest),
                        architecture = inspected.architecture,
                        contextLimit = inspected.contextLimit
                    )
                    val id = db.upsertModel(model)
                    ImportOutcome.Imported(model.copy(id = id))
                }

                DetectedFileType.MMPROJ_GGUF -> {
                    val dest = uniqueFile(modelsDir, safeName)
                    tempFile.renameTo(dest)
                    val model = LocalModel(
                        name = cleanModelDisplayName(displayName),
                        path = dest.absolutePath,
                        type = "MMPROJ",
                        sizeBytes = dest.length(),
                        fingerprint = ModelInspector.computeFingerprint(dest),
                        architecture = inspected.architecture
                    )
                    val id = db.upsertModel(model)
                    ImportOutcome.Imported(model.copy(id = id))
                }

                DetectedFileType.DIFFUSION_GGUF,
                DetectedFileType.DIFFUSION_SAFETENSORS -> {
                    val dest = uniqueFile(modelsDir, safeName)
                    tempFile.renameTo(dest)
                    val profile = DiffusionProfile(architecture = inspected.architecture)
                    val model = LocalModel(
                        name = cleanModelDisplayName(displayName),
                        path = dest.absolutePath,
                        type = "DIFFUSION",
                        sizeBytes = dest.length(),
                        fingerprint = ModelInspector.computeFingerprint(dest),
                        architecture = inspected.architecture,
                        diffusionProfileJson = profile.toJson()
                    )
                    val id = db.upsertModel(model)
                    ImportOutcome.Imported(model.copy(id = id), needsDiffusionModeChoice = true)
                }

                DetectedFileType.ZIP_BUNDLE -> {
                    val outcome = extractDiffusionZip(tempFile, displayName, modelsDir)
                    tempFile.delete()
                    outcome
                }

                DetectedFileType.UNKNOWN -> {
                    tempFile.delete()
                    ImportOutcome.Error(inspected.error.ifBlank {
                        "Unsupported or corrupted model file. Import a GGUF, mmproj, safetensors, or diffusion .zip bundle."
                    })
                }
            }
        } catch (e: Exception) {
            tempFile.delete()
            AkhmLogger.logError("IMPORT", "Import failed", e)
            return@withContext ImportOutcome.Error("Import failed: ${e.message ?: "unreadable file"}")
        }
    }

    private fun extractDiffusionZip(zipFile: File, displayName: String, modelsDir: File): ImportOutcome {
        val maxZipUncompressedBytes = 8L * 1024L * 1024L * 1024L // 8 GB cap
        val freeBytes = availableBytes(modelsDir)
        val bundleDir = File(modelsDir, "bundle_${System.currentTimeMillis()}").apply { mkdirs() }
        val bundleCanonical = bundleDir.canonicalPath + File.separator

        var totalExtracted = 0L
        var entryCount = 0
        val extractedFiles = mutableListOf<File>()

        try {
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > 64) {
                        throw IllegalArgumentException("Zip archive contains too many files.")
                    }
                    if (!AkhmValidators.isSafeZipPath(entry.name)) {
                        throw SecurityException("Blocked unsafe path in zip archive: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        zis.closeEntry()
                        continue
                    }
                    val target = File(bundleDir, entry.name)
                    if (!target.canonicalPath.startsWith(bundleCanonical)) {
                        throw SecurityException("Blocked path traversal in zip archive.")
                    }
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { out ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            totalExtracted += n
                            if (totalExtracted > maxZipUncompressedBytes) {
                                throw IllegalArgumentException("Zip bundle exceeds maximum allowed size.")
                            }
                            if (totalExtracted + (128L * 1024L * 1024L) > freeBytes) {
                                throw IllegalArgumentException("Not enough free storage space to unpack zip bundle.")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                    extractedFiles.add(target)
                    zis.closeEntry()
                }
            }
        } catch (e: Exception) {
            bundleDir.deleteRecursively()
            return ImportOutcome.Error(e.message ?: "Invalid or unsafe zip archive.")
        }

        // Classify extracted files by content & role
        var mainModel: File? = null
        var vaeFile: File? = null
        var taesdFile: File? = null
        var clipLFile: File? = null
        var clipGFile: File? = null
        var t5xxlFile: File? = null
        var configProfile: DiffusionProfile? = null
        var hasExplicitConfigMode = false

        for (f in extractedFiles) {
            val lower = f.name.lowercase()
            if (lower.endsWith(".json") && f.length() <= 64 * 1024L) {
                parseBundleConfigJson(f)?.let { (prof, hasMode) ->
                    configProfile = prof
                    hasExplicitConfigMode = hasMode
                }
                continue
            }
            if (!(lower.endsWith(".gguf") || lower.endsWith(".safetensors") || lower.endsWith(".ckpt"))) {
                continue
            }
            when {
                lower.contains("taesd") || lower.contains("taef1") -> taesdFile = f
                lower.contains("vae") -> vaeFile = f
                lower.contains("clip_l") || lower.contains("clip-l") -> clipLFile = f
                lower.contains("clip_g") || lower.contains("clip-g") -> clipGFile = f
                lower.contains("t5xxl") || lower.contains("t5") -> t5xxlFile = f
                else -> {
                    if (mainModel == null || f.length() > mainModel.length()) {
                        mainModel = f
                    }
                }
            }
        }

        if (mainModel == null) {
            bundleDir.deleteRecursively()
            return ImportOutcome.Error("Zip archive does not contain a supported diffusion model (.gguf or .safetensors).")
        }

        val inspected = ModelInspector.inspectFile(mainModel)
        val profile = (configProfile ?: DiffusionProfile()).copy(
            architecture = configProfile?.architecture?.ifBlank { inspected.architecture } ?: inspected.architecture
        )
        val model = LocalModel(
            name = cleanModelDisplayName(displayName),
            path = mainModel.absolutePath,
            type = "DIFFUSION",
            sizeBytes = totalExtracted,
            fingerprint = ModelInspector.computeFingerprint(mainModel),
            architecture = inspected.architecture,
            diffusionProfileJson = profile.toJson(),
            bundleDir = bundleDir.absolutePath,
            vaePath = vaeFile?.absolutePath ?: "",
            taesdPath = taesdFile?.absolutePath ?: "",
            clipLPath = clipLFile?.absolutePath ?: "",
            clipGPath = clipGFile?.absolutePath ?: "",
            t5xxlPath = t5xxlFile?.absolutePath ?: ""
        )
        val id = db.upsertModel(model)
        return ImportOutcome.Imported(model.copy(id = id), needsDiffusionModeChoice = !hasExplicitConfigMode)
    }

    private fun parseBundleConfigJson(file: File): Pair<DiffusionProfile, Boolean>? {
        return runCatching {
            val j = JSONObject(file.readText())
            val hasMode = j.has("mode")
            val mode = DiffusionMode.fromName(j.optString("mode", "NORMAL"))
            val prof = DiffusionProfile(
                width = j.optInt("width", 512).coerceIn(256, 1024),
                height = j.optInt("height", 512).coerceIn(256, 1024),
                steps = j.optInt("steps", mode.defaultSteps).coerceIn(1, 50),
                sampler = j.optString("sampler", mode.defaultSampler).ifBlank { mode.defaultSampler },
                cfgScale = j.optDouble("cfgScale", j.optDouble("cfg_scale", mode.defaultCfg.toDouble()))
                    .toFloat().coerceIn(0.5f, 20f),
                mode = mode,
                architecture = j.optString("architecture", "")
            )
            prof to hasMode
        }.getOrNull()
    }

    // ---- LLM Loading, Single-Model-In-RAM Swap, KV Persistence ----

    sealed class LoadResult {
        data class Ready(val info: ModelRuntimeInfo, val notice: String = "") : LoadResult()
        data class Error(val message: String) : LoadResult()
    }

    suspend fun loadLlmModel(
        model: LocalModel,
        overrideUserRetry: Boolean = false
    ): LoadResult = withContext(Dispatchers.IO) {
        cancelIdleTuning()
        if (!File(model.path).exists()) {
            return@withContext LoadResult.Error("Model file no longer exists on disk.")
        }
        if (overrideUserRetry) {
            engineClient.clearCrashLoopBlock(model.fingerprint)
        } else if (engineClient.isCrashLoopBlocked(model.fingerprint)) {
            return@withContext LoadResult.Error(
                "This model previously crashed the engine while loading. Tap it in the Model sheet to try loading again."
            )
        }

        // Single model in RAM: unload diffusion model if loaded
        if (loadedSd != null) {
            engineClient.withService { it.sdUnload() }
            loadedSd = null
        }

        // Save current chat KV state before switching models
        if (loadedLlm != null && loadedLlm?.path != model.path && activeConversationId > 0L) {
            saveActiveChatKvState()
        }

        // Pre-load RAM check
        val mem = RamGuard.readDeviceMemory(appContext)
        val mmprojSize = if (model.mmprojPath.isNotBlank() && File(model.mmprojPath).exists()) {
            File(model.mmprojPath).length()
        } else 0L
        val targetCtx = minOf(4096, model.contextLimit.coerceAtLeast(512))
        val ramFit = RamGuard.estimateLlmLoad(
            modelSizeBytes = model.sizeBytes,
            mmprojSizeBytes = mmprojSize,
            requestedCtx = targetCtx,
            modelCtxLimit = model.contextLimit,
            availRamMb = mem.availMb,
            totalRamMb = mem.totalMb
        )
        if (ramFit.label == RamFitLabel.TOO_LARGE) {
            return@withContext LoadResult.Error(ramFit.notice)
        }

        val tuning = loadLlmTuning(model.fingerprint)
        val effGen = ThermalGovernor.applyScale(tuning.genThreads, thermalGovernor.currentScale)
        val effBatch = ThermalGovernor.applyScale(tuning.batchThreads, thermalGovernor.currentScale)

        val svc = engineClient.ensureConnected()
            ?: return@withContext LoadResult.Error("Could not start the isolated engine process.")

        engineClient.markLoadingStart(model.fingerprint)
        val ok = try {
            svc.llmLoad(
                model.path,
                model.mmprojPath,
                ramFit.recommendedCtx,
                effGen,
                effBatch,
                true, // mmap on, mlock off
                tuning.nBatch,
                tuning.nUbatch,
                tuning.pollLevel,
                tuning.pinGenCluster,
                tuning.pinBatchCluster,
                tuning.batchAllowLittle,
                256
            )
        } catch (e: Exception) {
            false
        } finally {
            engineClient.markLoadingFinished()
        }

        if (!ok) {
            val err = engineClient.withService { it.llmLastErrorUtf8().toString(Charsets.UTF_8) }
                ?.ifBlank { "Model could not be loaded (unsupported architecture or insufficient memory)." }
                ?: "Engine stopped while loading model."
            return@withContext LoadResult.Error(err)
        }

        val infoJson = engineClient.withService { it.llmModelInfoJsonUtf8().toString(Charsets.UTF_8) } ?: ""
        val info = ModelRuntimeInfo.fromJson(infoJson)
        loadedLlm = model
        loadedLlmInfo = info
        lastLlmTuning = tuning
        setLastPickedLlmPath(model.path)

        // Pre-decode system prompt if configured
        val sysPrompt = loadSettings().systemPrompt
        if (sysPrompt.isNotBlank()) {
            predecodeSystemPrompt(sysPrompt, loadSettings().enableThinking && info.supportsThinking)
        }

        // Restore active chat KV state if present for this conversation + model
        if (activeConversationId > 0L) {
            restoreChatKvState(activeConversationId)
        }

        val notices = mutableListOf<String>()
        if (ramFit.notice.isNotBlank()) notices.add(ramFit.notice)
        if (info.usedChatmlFallback) notices.add("No chat template in file — using ChatML.")
        val combinedNotice = notices.joinToString(" ")
        if (combinedNotice.isNotBlank()) onEngineNotice?.invoke(combinedNotice)

        // Schedule idle background tuning if not finished yet
        scheduleIdleTuningIfNeeded(model, info)

        LoadResult.Ready(info, combinedNotice)
    }

    suspend fun predecodeSystemPrompt(systemPrompt: String, enableThinking: Boolean) {
        if (loadedLlm == null || systemPrompt.isBlank()) return
        engineClient.withService { svc ->
            val formatted = svc.llmFormatChatUtf8(
                arrayOf("system"),
                arrayOf(systemPrompt),
                false,
                enableThinking
            )
            if (formatted.isNotEmpty()) {
                svc.llmPredecodeSystemUtf8(formatted)
            }
        }
    }

    suspend fun saveActiveChatKvState() {
        val llm = loadedLlm ?: return
        val convId = activeConversationId
        if (convId <= 0L || llm.fingerprint.isBlank()) return
        val file = kvStore.stateFileFor(convId, llm.fingerprint)
        val ok = engineClient.withService { svc ->
            svc.llmSaveChatState(file.absolutePath, llm.fingerprint)
        } ?: false
        if (ok) {
            kvStore.enforceCap(protectFile = file)
        }
    }

    suspend fun restoreChatKvState(conversationId: Long): Boolean {
        val llm = loadedLlm ?: return false
        if (conversationId <= 0L || llm.fingerprint.isBlank()) return false
        val file = kvStore.stateFileFor(conversationId, llm.fingerprint)
        if (!file.exists()) return false
        return engineClient.withService { svc ->
            svc.llmLoadChatState(file.absolutePath, llm.fingerprint)
        } ?: false
    }

    fun onConversationDeleted(conversationId: Long) {
        kvStore.deleteForConversation(conversationId)
        db.deleteConversation(conversationId)
    }

    fun onModelDeleted(model: LocalModel) {
        if (loadedLlm?.id == model.id) {
            scope.launch { engineClient.withService { it.llmUnload() } }
            loadedLlm = null
            loadedLlmInfo = ModelRuntimeInfo()
        }
        if (loadedSd?.id == model.id) {
            scope.launch { engineClient.withService { it.sdUnload() } }
            loadedSd = null
        }
        if (model.fingerprint.isNotBlank()) {
            kvStore.deleteForModel(model.fingerprint)
        }
        db.deleteModel(model)
    }

    // ---- Chat Generation ----

    data class GenerationResult(
        val fullRawText: String,
        val openedThinkInPrompt: Boolean,
        val metrics: InferenceMetrics,
        val speedReport: SpeedReport?,
        val error: String = ""
    )

    suspend fun generateChatReply(
        history: List<ChatMessage>,
        settings: InferenceSettings,
        attachments: List<ChatAttachment>,
        onTokenChunk: (String) -> Unit
    ): GenerationResult = withContext(Dispatchers.IO) {
        cancelIdleTuning()

        // If SD model is loaded, swap back to the last LLM model automatically
        if (loadedLlm == null) {
            val lastPath = getLastPickedLlmPath()
            val candidate = db.listModels().firstOrNull { it.type == "GGUF" && it.path == lastPath }
                ?: db.listModels().firstOrNull { it.type == "GGUF" }
            if (candidate == null) {
                return@withContext GenerationResult("", false, InferenceMetrics(), null, "No language model imported.")
            }
            val lr = loadLlmModel(candidate)
            if (lr is LoadResult.Error) {
                return@withContext GenerationResult("", false, InferenceMetrics(), null, lr.message)
            }
        }

        val llm = loadedLlm ?: return@withContext GenerationResult("", false, InferenceMetrics(), null, "No model loaded.")
        val info = loadedLlmInfo
        val svc = engineClient.ensureConnected()
            ?: return@withContext GenerationResult("", false, InferenceMetrics(), null, "Engine unavailable.")

        val enableThinking = settings.enableThinking && info.supportsThinking
        val tuning = loadLlmTuning(llm.fingerprint)

        // Collect images (512 px default, 768 px for screenshots/PDF pages, clamped to model vision limit)
        val imagePaths = mutableListOf<String>()
        val imageMaxEdges = mutableListOf<Int>()
        for (att in attachments) {
            if (att.kind == "IMAGE" && att.localPath.isNotBlank() && File(att.localPath).exists()) {
                imagePaths.add(att.localPath)
                val target = if (att.isScreenshotOrPdf) 768 else 512
                imageMaxEdges.add(minOf(target, info.visionMaxImageEdge.coerceAtLeast(256)))
            }
        }
        if (imagePaths.isNotEmpty() && !info.hasVision) {
            return@withContext GenerationResult(
                "", false, InferenceMetrics(), null,
                "This model has no paired vision projector (mmproj). Import and pair a matching mmproj in the Model sheet to send images."
            )
        }

        // Build roles/contents using Jinja chat template in llama.cpp
        val rolesList = mutableListOf<String>()
        val contentsList = mutableListOf<String>()
        var systemKeepTokens = 0

        if (settings.systemPrompt.isNotBlank()) {
            rolesList.add("system")
            contentsList.add(settings.systemPrompt)
            val sysFormatted = svc.llmFormatChatUtf8(arrayOf("system"), arrayOf(settings.systemPrompt), false, enableThinking)
            systemKeepTokens = svc.llmCountTokensUtf8(sysFormatted).coerceAtLeast(0)
        }

        // Budget turns so we never exceed activeCtx - 256
        val maxPromptTokens = (info.activeCtx - 256).coerceAtLeast(256)
        val budgetedHistory = AkhmValidators.budgetTurnsToTokenLimit(history, maxPromptTokens) { slice ->
            val r = (rolesList + slice.map { it.role }).toTypedArray()
            val c = (contentsList + slice.map { it.llmPrompt.ifBlank { it.content } }).toTypedArray()
            val fmt = svc.llmFormatChatUtf8(r, c, true, enableThinking)
            svc.llmCountTokensUtf8(fmt)
        }

        for (m in budgetedHistory) {
            rolesList.add(m.role)
            contentsList.add(m.llmPrompt.ifBlank { m.content })
        }

        val promptBytes = svc.llmFormatChatUtf8(
            rolesList.toTypedArray(),
            contentsList.toTypedArray(),
            true,
            enableThinking
        )
        if (promptBytes.isEmpty()) {
            return@withContext GenerationResult("", false, InferenceMetrics(), null, "Failed to format chat prompt.")
        }

        val genId = genIdCounter.incrementAndGet()
        activeGenId = genId
        isGenerating = true
        val rawSb = StringBuilder()

        if (tuning.useAdpf && adpfHelper.isSupported) {
            adpfHelper.startSession()
        }

        val cb = object : IEngineCallback.Stub() {
            override fun onTokenUtf8(cbGenId: Long, utf8Bytes: ByteArray?) {
                if (cbGenId != genId || utf8Bytes == null || utf8Bytes.isEmpty()) return
                val piece = utf8Bytes.toString(Charsets.UTF_8)
                synchronized(rawSb) { rawSb.append(piece) }
                onTokenChunk(piece)
            }

            override fun onSdProgress(step: Int, totalSteps: Int, stepSeconds: Float) {}
        }

        val tps = try {
            svc.llmGenerateUtf8(
                genId,
                promptBytes,
                imagePaths.toTypedArray(),
                imageMaxEdges.toIntArray(),
                enableThinking,
                if (enableThinking) 512 else 0,
                settings.maxTokens,
                settings.temp,
                settings.topP,
                settings.topK,
                settings.repeatPenalty,
                tuning.enableSpecNgram && info.canPartialRm,
                systemKeepTokens,
                cb
            )
        } catch (e: Exception) {
            -1f
        } finally {
            isGenerating = false
            adpfHelper.stopSession()
        }

        val openedThink = runCatching { svc.llmLastPromptOpenedThink() }.getOrDefault(false)
        val rawMetrics = runCatching { svc.llmLastMetrics() }.getOrDefault(FloatArray(9))
        val metrics = InferenceMetrics(
            ttftMs = rawMetrics.getOrElse(0) { 0f },
            prefillTps = rawMetrics.getOrElse(1) { 0f },
            decodeTps = rawMetrics.getOrElse(2) { if (tps > 0f) tps else 0f },
            reusedTokens = rawMetrics.getOrElse(3) { 0f }.toInt(),
            promptTokens = rawMetrics.getOrElse(4) { 0f }.toInt(),
            genTokens = rawMetrics.getOrElse(5) { 0f }.toInt(),
            specDrafted = rawMetrics.getOrElse(6) { 0f }.toInt(),
            specAccepted = rawMetrics.getOrElse(7) { 0f }.toInt(),
            loadTimeMs = rawMetrics.getOrElse(8) { info.loadTimeMs.toFloat() }
        )

        if (tps < 0f && rawSb.isEmpty()) {
            val err = runCatching { svc.llmLastErrorUtf8().toString(Charsets.UTF_8) }.getOrDefault("Generation failed.")
            return@withContext GenerationResult("", openedThink, metrics, null, err.ifBlank { "Generation failed." })
        }

        val rssMb = runCatching { svc.getEngineRssMb() }.getOrDefault(0L)
        val cfgSummary = "t=${tuning.genThreads}/${tuning.batchThreads} pin=${tuning.pinGenCluster} " +
            "batch=${tuning.nBatch}/${tuning.nUbatch} poll=${tuning.pollLevel} " +
            "spec=${tuning.enableSpecNgram} adpf=${tuning.useAdpf} ctx=${info.activeCtx} mem=${info.memoryType}"

        val report = SpeedReport(
            modelName = llm.name,
            loadTimeMs = info.loadTimeMs,
            ttftMs = metrics.ttftMs,
            prefillTps = metrics.prefillTps,
            decodeTps = metrics.decodeTps,
            secondsPerStep = 0.0,
            peakRamMb = rssMb,
            configSummary = cfgSummary
        )
        lastSpeedReport = report

        // Persist updated KV state for this conversation
        saveActiveChatKvState()

        GenerationResult(
            fullRawText = rawSb.toString(),
            openedThinkInPrompt = openedThink,
            metrics = metrics,
            speedReport = report
        )
    }

    fun stopActiveOperation() {
        cancelIdleTuning()
        val svc = engineClient.currentServiceOrNull() ?: return
        runCatching { svc.llmCancelLoad() }
        if (isGenerating && activeGenId > 0L) {
            runCatching { svc.llmStop(activeGenId) }
        }
        if (isSdGenerating) {
            runCatching { svc.sdCancel() }
        }
    }

    // ---- Image Generation (Single-model-in-RAM swap + Across-generation tuning) ----

    data class ImageGenResult(
        val imagePath: String = "",
        val secPerStep: Double = 0.0,
        val totalSec: Double = 0.0,
        val speedReport: SpeedReport? = null,
        val error: String = ""
    )

    suspend fun generateImage(
        prompt: String,
        onProgress: (step: Int, totalSteps: Int, stepSeconds: Float) -> Unit
    ): ImageGenResult = withContext(Dispatchers.IO) {
        cancelIdleTuning()

        val sdModel = loadedSd
            ?: db.listModels().firstOrNull { it.type == "DIFFUSION" && it.path == getLastPickedSdPath() }
            ?: db.listModels().firstOrNull { it.type == "DIFFUSION" }
            ?: return@withContext ImageGenResult(
                error = "No image model imported. Open Model in [+] to import a diffusion model (.gguf, .safetensors, or .zip)."
            )

        val svc = engineClient.ensureConnected()
            ?: return@withContext ImageGenResult(error = "Engine process unavailable.")

        val tuning = loadSdTuning(sdModel.fingerprint)
        val profile = sdModel.diffusionProfile()

        // Load SD model if not already loaded (saves LLM chat state, unloads LLM first)
        if (loadedSd?.id != sdModel.id) {
            if (loadedLlm != null) {
                saveActiveChatKvState()
                runCatching { svc.llmUnload() }
                loadedLlm = null
                loadedLlmInfo = ModelRuntimeInfo()
            }

            val mem = RamGuard.readDeviceMemory(appContext)
            val ramFit = RamGuard.estimateDiffusionLoad(sdModel, mem.availMb, mem.totalMb)
            if (ramFit.label == RamFitLabel.TOO_LARGE) {
                return@withContext ImageGenResult(error = ramFit.notice)
            }

            val effThreads = ThermalGovernor.applyScale(tuning.threads, thermalGovernor.currentScale)
            val isSplitDiffusion = sdModel.clipLPath.isNotBlank() || sdModel.t5xxlPath.isNotBlank()
            engineClient.markLoadingStart(sdModel.fingerprint)
            val ok = try {
                svc.sdLoad(
                    if (isSplitDiffusion) "" else sdModel.path,
                    if (isSplitDiffusion) sdModel.path else "",
                    sdModel.vaePath,
                    sdModel.taesdPath,
                    sdModel.clipLPath,
                    sdModel.clipGPath,
                    sdModel.t5xxlPath,
                    "",
                    effThreads,
                    tuning.convDirect,
                    tuning.flashAttn,
                    true,
                    ramFit.availableHeadroomMb.toInt()
                )
            } catch (e: Exception) {
                false
            } finally {
                engineClient.markLoadingFinished()
            }

            if (!ok) {
                val err = runCatching { svc.sdLastErrorUtf8().toString(Charsets.UTF_8) }
                    .getOrDefault("Failed to load image model.")
                return@withContext ImageGenResult(error = err.ifBlank { "Failed to load image model." })
            }
            loadedSd = sdModel
            lastSdTuning = tuning
            setLastPickedSdPath(sdModel.path)
        }

        val outDir = File(appContext.filesDir, "generated").apply { mkdirs() }
        val outFile = File(outDir, "img_${System.currentTimeMillis()}.png")

        isSdGenerating = true
        val cb = object : IEngineCallback.Stub() {
            override fun onTokenUtf8(genId: Long, utf8Bytes: ByteArray?) {}
            override fun onSdProgress(step: Int, totalSteps: Int, stepSeconds: Float) {
                onProgress(step, totalSteps, stepSeconds)
            }
        }

        val rawJson = try {
            svc.sdGenerateToFile(
                prompt,
                "",
                profile.width,
                profile.height,
                profile.steps,
                profile.cfgScale,
                profile.sampler,
                -1L,
                outFile.absolutePath,
                cb
            )
        } catch (e: Exception) {
            """{"ok":false,"error":"Engine stopped during image generation."}"""
        } finally {
            isSdGenerating = false
        }

        val j = runCatching { JSONObject(rawJson) }.getOrNull()
        if (j == null || !j.optBoolean("ok", false)) {
            return@withContext ImageGenResult(error = j?.optString("error", "Image generation failed.") ?: "Image generation failed.")
        }

        val secPerStep = j.optDouble("secPerStep", 0.0)
        val totalSec = j.optDouble("totalSec", 0.0)
        val loadMs = runCatching { svc.sdLoadTimeMs() }.getOrDefault(0.0)
        val rssMb = runCatching { svc.getEngineRssMb() }.getOrDefault(0L)

        // Advance one-knob-at-a-time diffusion tuning for next load
        if (secPerStep > 0.0) {
            val nextTuning = SdTuner.recordAndAdvance(tuning, secPerStep, cpuTopo)
            saveSdTuning(nextTuning)
        }

        val report = SpeedReport(
            modelName = sdModel.name,
            loadTimeMs = loadMs,
            ttftMs = 0f,
            prefillTps = 0f,
            decodeTps = 0f,
            secondsPerStep = secPerStep,
            peakRamMb = rssMb,
            configSummary = "sd ${profile.width}x${profile.height} steps=${profile.steps} ${profile.sampler} " +
                "cfg=${profile.cfgScale} t=${tuning.threads} convDirect=${tuning.convDirect} fa=${tuning.flashAttn}"
        )
        lastSpeedReport = report

        ImageGenResult(
            imagePath = outFile.absolutePath,
            secPerStep = secPerStep,
            totalSec = totalSec,
            speedReport = report
        )
    }

    // ---- Idle One-Setting-At-A-Time LLM Auto-Tuner ----

    fun cancelIdleTuning() {
        idleTuneCancelled.set(true)
        idleTuneJob?.cancel()
        idleTuneJob = null
    }

    private fun scheduleIdleTuningIfNeeded(model: LocalModel, info: ModelRuntimeInfo) {
        val current = loadLlmTuning(model.fingerprint)
        if (current.tunedStep >= SpeedTuner.TOTAL_STEPS) return
        cancelIdleTuning()
        idleTuneCancelled.set(false)

        idleTuneJob = scope.launch {
            try {
                // Wait briefly so the user can interact immediately; any message cancels tuning
                delay(4000L)
                if (idleTuneCancelled.get() || isGenerating || isSdGenerating || loadedLlm?.id != model.id) return@launch

                var best = loadLlmTuning(model.fingerprint)
                val probePrompt = "Count from 1 to 12 in digits separated by commas:".toByteArray(Charsets.UTF_8)

                // Run deterministic greedy baseline probe (temp=0, 16 tokens)
                val (baseOut, baseDecode, basePrefill) = runGreedyBenchProbe(probePrompt, best, info)
                    ?: return@launch
                if (baseOut.isBlank()) return@launch
                var bestDecode = baseDecode
                var bestPrefill = basePrefill

                for (step in best.tunedStep until SpeedTuner.TOTAL_STEPS) {
                    if (idleTuneCancelled.get() || isGenerating || isSdGenerating || loadedLlm?.id != model.id) return@launch
                    val candidates = SpeedTuner.candidatesForStep(step, best, cpuTopo, info, adpfHelper.isSupported)
                    for (cand in candidates) {
                        if (idleTuneCancelled.get() || isGenerating || isSdGenerating || loadedLlm?.id != model.id) return@launch
                        if (cand.requiresReload) {
                            // Batch/ubatch reload trial only if safe
                            continue
                        }
                        val (candOut, candDecode, candPrefill) = runGreedyBenchProbe(probePrompt, cand.config, info)
                            ?: return@launch
                        if (SpeedTuner.shouldAdopt(
                                cand.axis, baseOut, candOut,
                                bestDecode, candDecode, bestPrefill, candPrefill
                            )
                        ) {
                            best = cand.config.copy(bestDecodeTps = candDecode, bestPrefillTps = candPrefill)
                            bestDecode = candDecode
                            bestPrefill = candPrefill
                        }
                    }
                    best = best.copy(tunedStep = step + 1)
                    saveLlmTuning(best)
                    // Apply winning config immediately
                    engineClient.withService { svc ->
                        svc.llmUpdateTuning(
                            ThermalGovernor.applyScale(best.genThreads, thermalGovernor.currentScale),
                            ThermalGovernor.applyScale(best.batchThreads, thermalGovernor.currentScale),
                            best.pollLevel,
                            best.pinGenCluster,
                            best.pinBatchCluster,
                            best.batchAllowLittle
                        )
                    }
                }
            } catch (_: CancellationException) {
                // Cancelled cleanly by new user message
            } catch (e: Exception) {
                AkhmLogger.logError("TUNER", "Idle tuner stopped", e)
            }
        }
    }

    private suspend fun runGreedyBenchProbe(
        promptUtf8: ByteArray,
        cfg: LlmTuningConfig,
        info: ModelRuntimeInfo
    ): Triple<String, Float, Float>? {
        val svc = engineClient.currentServiceOrNull() ?: return null
        if (idleTuneCancelled.get() || isGenerating) return null
        svc.llmUpdateTuning(
            ThermalGovernor.applyScale(cfg.genThreads, thermalGovernor.currentScale),
            ThermalGovernor.applyScale(cfg.batchThreads, thermalGovernor.currentScale),
            cfg.pollLevel,
            cfg.pinGenCluster,
            cfg.pinBatchCluster,
            cfg.batchAllowLittle
        )
        svc.llmTrimCache()
        val sb = StringBuilder()
        val probeId = genIdCounter.incrementAndGet()
        val cb = object : IEngineCallback.Stub() {
            override fun onTokenUtf8(genId: Long, utf8Bytes: ByteArray?) {
                if (genId == probeId && utf8Bytes != null) {
                    synchronized(sb) { sb.append(utf8Bytes.toString(Charsets.UTF_8)) }
                }
            }
            override fun onSdProgress(step: Int, totalSteps: Int, stepSeconds: Float) {}
        }
        val okTps = runCatching {
            svc.llmGenerateUtf8(
                probeId, promptUtf8, emptyArray(), IntArray(0),
                false, 0, 16, 0f, 1.0f, 1, 1.0f,
                cfg.enableSpecNgram && info.canPartialRm, 0, cb
            )
        }.getOrDefault(-1f)
        if (okTps < 0f || idleTuneCancelled.get()) return null
        val m = runCatching { svc.llmLastMetrics() }.getOrDefault(FloatArray(9))
        return Triple(sb.toString(), m.getOrElse(2) { okTps }, m.getOrElse(1) { 0f })
    }

    // ---- Attachments (Photo, PDF via built-in PdfRenderer, TXT) ----

    suspend fun importPhotoAttachment(uri: Uri): ChatAttachment? = withContext(Dispatchers.IO) {
        val name = resolveDisplayName(uri) ?: "photo_${System.currentTimeMillis()}.jpg"
        val dir = File(appContext.filesDir, "attachments").apply { mkdirs() }
        val dest = uniqueFile(dir, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
        val copied = runCatching {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dest).use { output -> input.copyTo(output) }
            } != null
        }.getOrDefault(false)
        if (!copied) return@withContext null
        val isScreenshot = name.lowercase().contains("screenshot") || name.lowercase().contains("screen_")
        ChatAttachment(
            name = name,
            kind = "IMAGE",
            localPath = dest.absolutePath,
            isScreenshotOrPdf = isScreenshot
        )
    }

    suspend fun importFileAttachment(uri: Uri): Pair<List<ChatAttachment>, String> = withContext(Dispatchers.IO) {
        val name = resolveDisplayName(uri) ?: "file"
        val mime = appContext.contentResolver.getType(uri)?.lowercase() ?: ""
        val lower = name.lowercase()

        if (lower.endsWith(".pdf") || mime.contains("pdf")) {
            val hasVision = loadedLlmInfo.hasVision
            val maxEdge = loadedLlmInfo.visionMaxImageEdge.coerceAtLeast(256)
            val result = PdfProcessor.processPdf(appContext, uri, hasVision = hasVision, maxEdgeLimit = maxEdge)
            return@withContext result.fold(
                onSuccess = { res ->
                    if (res.extractedText.isNotBlank()) {
                        listOf(ChatAttachment(name = name, kind = "PDF", extractedText = res.extractedText)) to
                            "Extracted text from ${res.pageCount} PDF page(s)."
                    } else {
                        val list = res.renderedPageImagePaths.mapIndexed { idx, imgPath ->
                            ChatAttachment(
                                name = "$name (p.${idx + 1})",
                                kind = "IMAGE",
                                localPath = imgPath,
                                isScreenshotOrPdf = true
                            )
                        }
                        val note = if (res.capped) {
                            "Rendered first ${res.renderedPageImagePaths.size} of ${res.pageCount} PDF pages for vision."
                        } else {
                            "Rendered ${res.renderedPageImagePaths.size} PDF page(s) for vision."
                        }
                        list to note
                    }
                },
                onFailure = { err ->
                    emptyList<ChatAttachment>() to (err.message ?: "Could not process PDF.")
                }
            )
        }

        // Plain text / code / markdown file
        val text = runCatching {
            appContext.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull() ?: return@withContext emptyList<ChatAttachment>() to "Could not read text file."

        val truncated = AkhmValidators.truncateToCharBudget(text, 16_000)
        listOf(ChatAttachment(name = name, kind = "TXT", extractedText = truncated)) to ""
    }

    // ---- Utilities ----

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun resolveFileSize(uri: Uri): Long {
        return runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getLong(0) else -1L
            }
        }.getOrNull() ?: -1L
    }

    private fun availableBytes(dir: File): Long {
        return runCatching {
            val sf = StatFs(dir.absolutePath)
            sf.availableBytes
        }.getOrDefault(Long.MAX_VALUE)
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var idx = 1
        while (f.exists()) {
            f = File(dir, if (ext.isNotEmpty()) "${base}_$idx.$ext" else "${base}_$idx")
            idx++
        }
        return f
    }

    private fun cleanModelDisplayName(filename: String): String {
        return filename
            .removeSuffix(".gguf")
            .removeSuffix(".safetensors")
            .removeSuffix(".zip")
            .replace('_', ' ')
            .trim()
            .ifBlank { "Local Model" }
    }
}
