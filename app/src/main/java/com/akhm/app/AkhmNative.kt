package com.akhm.app

import java.nio.ByteBuffer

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
        visionMaxTokens: Int,
        expPoll: Int,
        expUbatch: Int
    ): Boolean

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
