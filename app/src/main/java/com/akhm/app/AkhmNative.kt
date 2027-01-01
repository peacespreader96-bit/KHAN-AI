package com.akhm.app

import java.nio.ByteBuffer

fun interface TokenCallback {
    fun onTokenUtf8(bytes: ByteArray)
}

object AkhmNative {
    const val KV_F16 = 0
    const val KV_Q8_0 = 1
    const val KV_Q4_0 = 2

    @Volatile
    private var loadState: Int = 0 // 0 = unloaded, 1 = loaded, -1 = failed

    val isLoaded: Boolean
        get() = loadState == 1

    /** Non-blocking status check safe to read from the UI thread (never triggers System.loadLibrary). */
    val llmAvailable: Boolean
        get() = loadState == 1

    /**
     * Loads libakhm_llm.so lazily on first inference call (expected to run on a background thread).
     */
    fun ensureLoaded(): Boolean {
        val state = loadState
        if (state != 0) return state == 1
        return synchronized(this) {
            if (loadState != 0) {
                loadState == 1
            } else {
                try {
                    System.loadLibrary("akhm_llm")
                    loadState = 1
                    true
                } catch (_: UnsatisfiedLinkError) {
                    loadState = -1
                    false
                }
            }
        }
    }

    external fun nativeLlmLoad(
        modelPath: String,
        mmprojPath: String,
        nCtx: Int,
        nThreads: Int,
        nThreadsBatch: Int,
        useMmap: Boolean,
        kvMode: Int,
        flashAttn: Boolean,
        pinBigCores: Boolean,
        visionMaxTokens: Int,
        expPoll: Int,
        expUbatch: Int
    ): Boolean

    external fun nativeLlmCpuTopology(): IntArray
    external fun nativeLlmUnload()
    external fun nativeLlmTrimCache()
    external fun nativeLlmStop(genId: Long)
    external fun nativeLlmHasVision(): Boolean
    external fun nativeLlmSupportsThinking(): Boolean
    external fun nativeLlmThinkingStyleUtf8(): ByteArray
    external fun nativeLlmLastPromptOpenedThink(): Boolean
    external fun nativeLlmLastMetrics(): FloatArray
    external fun nativeLlmLastErrorUtf8(): ByteArray
    external fun nativeLlmCountTokensUtf8(textUtf8: ByteArray): Int

    external fun nativeLlmFormatChatUtf8(
        roles: Array<ByteArray>,
        contents: Array<ByteArray>,
        addAssistant: Boolean,
        enableThinking: Boolean
    ): ByteArray

    external fun nativeLlmGenerateUtf8(
        genId: Long,
        promptUtf8: ByteArray,
        imagePaths: Array<String>,
        imageRgbs: Array<ByteBuffer?>,
        imageWidths: IntArray,
        imageHeights: IntArray,
        enableThinking: Boolean,
        reasoningBudget: Int,
        maxTokens: Int,
        temp: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
        callback: TokenCallback
    ): Float
}
