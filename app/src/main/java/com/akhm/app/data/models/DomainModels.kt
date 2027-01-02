package com.akhm.app.data.models

import org.json.JSONObject

enum class ThinkingCapability {
    UNSUPPORTED,
    TOGGLEABLE,
    ALWAYS_ON
}

enum class DiffusionMode(val label: String, val defaultSteps: Int, val defaultCfg: Float, val defaultSampler: String) {
    NORMAL("Normal", 20, 7.0f, "euler_a"),
    LCM("LCM", 6, 1.5f, "lcm"),
    TURBO("Turbo", 4, 1.0f, "euler_a");

    companion object {
        fun fromName(name: String): DiffusionMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: NORMAL
    }
}

data class DiffusionProfile(
    val width: Int = 512,
    val height: Int = 512,
    val steps: Int = 20,
    val sampler: String = "euler_a",
    val cfgScale: Float = 7.0f,
    val mode: DiffusionMode = DiffusionMode.NORMAL,
    val architecture: String = ""
) {
    fun toJson(): String = JSONObject().apply {
        put("width", width)
        put("height", height)
        put("steps", steps)
        put("sampler", sampler)
        put("cfgScale", cfgScale.toDouble())
        put("mode", mode.name)
        put("architecture", architecture)
    }.toString()

    companion object {
        fun fromJson(raw: String): DiffusionProfile {
            if (raw.isBlank()) return DiffusionProfile()
            return runCatching {
                val j = JSONObject(raw)
                val mode = DiffusionMode.fromName(j.optString("mode", "NORMAL"))
                DiffusionProfile(
                    width = j.optInt("width", 512).coerceIn(256, 1024),
                    height = j.optInt("height", 512).coerceIn(256, 1024),
                    steps = j.optInt("steps", mode.defaultSteps).coerceIn(1, 50),
                    sampler = j.optString("sampler", mode.defaultSampler).ifBlank { mode.defaultSampler },
                    cfgScale = j.optDouble("cfgScale", mode.defaultCfg.toDouble()).toFloat().coerceIn(0.5f, 20f),
                    mode = mode,
                    architecture = j.optString("architecture", "")
                )
            }.getOrDefault(DiffusionProfile())
        }
    }
}

data class InferenceSettings(
    val systemPrompt: String = "",
    val enableThinking: Boolean = false,
    val temp: Float = 0.6f,
    val topP: Float = 0.90f,
    val topK: Int = 40,
    val repeatPenalty: Float = 1.0f,
    val maxTokens: Int = 1024
)

data class LocalModel(
    val id: Long = 0,
    val name: String,
    val path: String,
    val type: String, // "GGUF", "MMPROJ", "DIFFUSION"
    val sizeBytes: Long,
    val mmprojPath: String = "",
    val fingerprint: String = "",
    val architecture: String = "",
    val contextLimit: Int = 4096,
    val diffusionProfileJson: String = "",
    val bundleDir: String = "",
    val vaePath: String = "",
    val taesdPath: String = "",
    val clipLPath: String = "",
    val clipGPath: String = "",
    val t5xxlPath: String = ""
) {
    fun diffusionProfile(): DiffusionProfile = DiffusionProfile.fromJson(diffusionProfileJson)
}

data class LlmTuningConfig(
    val fingerprint: String = "",
    val genThreads: Int = 2,
    val batchThreads: Int = 4,
    val pinGenCluster: Boolean = true,
    val pinBatchCluster: Boolean = false,
    val batchAllowLittle: Boolean = true,
    val nBatch: Int = 512,
    val nUbatch: Int = 256,
    val pollLevel: Int = 50,
    val enableSpecNgram: Boolean = false,
    val useAdpf: Boolean = false,
    val bestDecodeTps: Float = 0f,
    val bestPrefillTps: Float = 0f,
    val tunedStep: Int = 0
) {
    fun toJson(): String = JSONObject().apply {
        put("fingerprint", fingerprint)
        put("genThreads", genThreads)
        put("batchThreads", batchThreads)
        put("pinGenCluster", pinGenCluster)
        put("pinBatchCluster", pinBatchCluster)
        put("batchAllowLittle", batchAllowLittle)
        put("nBatch", nBatch)
        put("nUbatch", nUbatch)
        put("pollLevel", pollLevel)
        put("enableSpecNgram", enableSpecNgram)
        put("useAdpf", useAdpf)
        put("bestDecodeTps", bestDecodeTps.toDouble())
        put("bestPrefillTps", bestPrefillTps.toDouble())
        put("tunedStep", tunedStep)
    }.toString()

    companion object {
        fun fromJson(raw: String, defaultGenThreads: Int = 2, defaultBatchThreads: Int = 4): LlmTuningConfig {
            if (raw.isBlank()) return LlmTuningConfig(genThreads = defaultGenThreads, batchThreads = defaultBatchThreads)
            return runCatching {
                val j = JSONObject(raw)
                LlmTuningConfig(
                    fingerprint = j.optString("fingerprint", ""),
                    genThreads = j.optInt("genThreads", defaultGenThreads).coerceIn(1, 8),
                    batchThreads = j.optInt("batchThreads", defaultBatchThreads).coerceIn(1, 8),
                    pinGenCluster = j.optBoolean("pinGenCluster", true),
                    pinBatchCluster = j.optBoolean("pinBatchCluster", false),
                    batchAllowLittle = j.optBoolean("batchAllowLittle", true),
                    nBatch = j.optInt("nBatch", 512).coerceIn(128, 2048),
                    nUbatch = j.optInt("nUbatch", 256).coerceIn(64, 1024),
                    pollLevel = j.optInt("pollLevel", 50).coerceIn(0, 100),
                    enableSpecNgram = j.optBoolean("enableSpecNgram", false),
                    useAdpf = j.optBoolean("useAdpf", false),
                    bestDecodeTps = j.optDouble("bestDecodeTps", 0.0).toFloat(),
                    bestPrefillTps = j.optDouble("bestPrefillTps", 0.0).toFloat(),
                    tunedStep = j.optInt("tunedStep", 0)
                )
            }.getOrDefault(LlmTuningConfig(genThreads = defaultGenThreads, batchThreads = defaultBatchThreads))
        }
    }
}

data class SdTuningConfig(
    val fingerprint: String = "",
    val convDirect: Boolean = true,
    val flashAttn: Boolean = true,
    val threads: Int = 4,
    val bestSecPerStep: Double = 0.0,
    val trialIndex: Int = 0
) {
    fun toJson(): String = JSONObject().apply {
        put("fingerprint", fingerprint)
        put("convDirect", convDirect)
        put("flashAttn", flashAttn)
        put("threads", threads)
        put("bestSecPerStep", bestSecPerStep)
        put("trialIndex", trialIndex)
    }.toString()

    companion object {
        fun fromJson(raw: String, defaultThreads: Int = 4): SdTuningConfig {
            if (raw.isBlank()) return SdTuningConfig(threads = defaultThreads)
            return runCatching {
                val j = JSONObject(raw)
                SdTuningConfig(
                    fingerprint = j.optString("fingerprint", ""),
                    convDirect = j.optBoolean("convDirect", true),
                    flashAttn = j.optBoolean("flashAttn", true),
                    threads = j.optInt("threads", defaultThreads).coerceIn(1, 8),
                    bestSecPerStep = j.optDouble("bestSecPerStep", 0.0),
                    trialIndex = j.optInt("trialIndex", 0)
                )
            }.getOrDefault(SdTuningConfig(threads = defaultThreads))
        }
    }
}

data class ChatAttachment(
    val name: String,
    val kind: String, // "IMAGE", "PDF", "TXT"
    val localPath: String = "",
    val extractedText: String = "",
    val isScreenshotOrPdf: Boolean = false
)

data class ChatMessage(
    val id: Long = 0,
    val conversationId: Long,
    val role: String, // "user" or "assistant"
    val content: String,
    val thinking: String = "",
    val tps: Float = 0f,
    val modelLabel: String = "",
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

data class ModelRuntimeInfo(
    val loaded: Boolean = false,
    val architecture: String = "",
    val modelCtxLimit: Int = 4096,
    val activeCtx: Int = 4096,
    val hasChatTemplate: Boolean = false,
    val usedChatmlFallback: Boolean = false,
    val supportsThinking: Boolean = false,
    val thinkingStyle: String = "NONE",
    val memoryType: String = "PLAIN",
    val canPartialRm: Boolean = true,
    val canShift: Boolean = true,
    val hasVision: Boolean = false,
    val visionMaxImageEdge: Int = 512,
    val loadTimeMs: Double = 0.0,
    val libraryVersion: String = ""
) {
    val thinkingCapability: ThinkingCapability
        get() = when {
            !loaded || !supportsThinking -> ThinkingCapability.UNSUPPORTED
            thinkingStyle.startsWith("ALWAYS_ON") -> ThinkingCapability.ALWAYS_ON
            else -> ThinkingCapability.TOGGLEABLE
        }

    companion object {
        fun fromJson(raw: String): ModelRuntimeInfo {
            if (raw.isBlank()) return ModelRuntimeInfo()
            return runCatching {
                val j = JSONObject(raw)
                ModelRuntimeInfo(
                    loaded = j.optBoolean("loaded", false),
                    architecture = j.optString("architecture", ""),
                    modelCtxLimit = j.optInt("modelCtxLimit", 4096),
                    activeCtx = j.optInt("activeCtx", 4096),
                    hasChatTemplate = j.optBoolean("hasChatTemplate", false),
                    usedChatmlFallback = j.optBoolean("usedChatmlFallback", false),
                    supportsThinking = j.optBoolean("supportsThinking", false),
                    thinkingStyle = j.optString("thinkingStyle", "NONE"),
                    memoryType = j.optString("memoryType", "PLAIN"),
                    canPartialRm = j.optBoolean("canPartialRm", true),
                    canShift = j.optBoolean("canShift", true),
                    hasVision = j.optBoolean("hasVision", false),
                    visionMaxImageEdge = j.optInt("visionMaxImageEdge", 512),
                    loadTimeMs = j.optDouble("loadTimeMs", 0.0),
                    libraryVersion = j.optString("libraryVersion", "")
                )
            }.getOrDefault(ModelRuntimeInfo())
        }
    }
}

data class InferenceMetrics(
    val ttftMs: Float = 0f,
    val prefillTps: Float = 0f,
    val decodeTps: Float = 0f,
    val reusedTokens: Int = 0,
    val promptTokens: Int = 0,
    val genTokens: Int = 0,
    val specDrafted: Int = 0,
    val specAccepted: Int = 0,
    val loadTimeMs: Float = 0f,
    val secondsPerStep: Double = 0.0
)

data class SpeedReport(
    val modelName: String,
    val loadTimeMs: Double,
    val ttftMs: Float,
    val prefillTps: Float,
    val decodeTps: Float,
    val secondsPerStep: Double,
    val peakRamMb: Long,
    val configSummary: String
) {
    fun formatLocalReport(): String = buildString {
        appendLine("KHAN-AI Speed Report (local only)")
        appendLine("Model: $modelName")
        appendLine("Load: ${"%.0f".format(loadTimeMs)} ms")
        if (ttftMs > 0f) appendLine("TTFT: ${"%.0f".format(ttftMs)} ms")
        if (prefillTps > 0f) appendLine("Prompt: ${"%.1f".format(prefillTps)} tok/s")
        if (decodeTps > 0f) appendLine("Decode: ${"%.1f".format(decodeTps)} tok/s")
        if (secondsPerStep > 0.0) appendLine("Image: ${"%.2f".format(secondsPerStep)} s/step")
        if (peakRamMb > 0L) appendLine("Peak RAM: $peakRamMb MB")
        appendLine("Config: $configSummary")
    }.trim()
}

data class ThinkSplit(val thinking: String, val answer: String)

enum class RamFitLabel(val display: String) {
    FITS("Fits"),
    TIGHT("Tight"),
    TOO_LARGE("Too large")
}

data class RamFitEstimate(
    val totalEstimatedMb: Long,
    val availableHeadroomMb: Long,
    val label: RamFitLabel,
    val recommendedCtx: Int = 4096,
    val notice: String = ""
)
