package com.akhm.app.data.models

enum class ThinkingCapability {
    UNSUPPORTED,
    TOGGLEABLE,
    ALWAYS_ON
}

data class InferenceSettings(
    val temp: Float = 0.6f,
    val topP: Float = 0.90f,
    val topK: Int = 40,
    val repeatPenalty: Float = 1.0f,
    val nCtx: Int = 4096,
    val maxTokens: Int = 1024,
    val kvQ8: Boolean = false,
    val useMmap: Boolean = true,
    val enableThinking: Boolean = false,
    val visionMaxTokens: Int = 256,
    val systemPrompt: String = "",
    val reasoningBudget: Int = 0, // 0 = off by default
    val expGenThreads: Int = 0, // 0 = adaptive governor
    val expBatchThreads: Int = 0, // 0 = adaptive governor
    val expPoll: Int = 50,
    val expUbatch: Int = 0, // 0 = auto
    val kvMode: Int = 1, // 0 = F16, 1 = Q8_0, 2 = Q4_0
    val flashAttn: Boolean = true,
    val pinBigCores: Boolean = true,
    val useLanBridge: Boolean = false
)

data class LocalModel(
    val id: Long = 0,
    val name: String,
    val path: String,
    val type: String, // "GGUF" or "MMPROJ"
    val sizeBytes: Long,
    val mmprojPath: String = "",
    val repoId: String = "",
    val sha256: String = ""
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
    val useKvQ8: Boolean,
    val notice: String = ""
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

enum class RamFitLabel(val display: String) {
    FITS("Fits (estimate)"),
    TIGHT("Tight (estimate)"),
    TOO_LARGE("Too large (estimate)")
}

data class RamFitEstimate(
    val totalEstimatedMb: Long,
    val availableHeadroomMb: Long,
    val label: RamFitLabel
)
