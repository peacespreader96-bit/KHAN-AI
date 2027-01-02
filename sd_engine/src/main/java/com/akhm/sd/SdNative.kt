package com.akhm.sd

fun interface SdProgressCallback {
    fun onProgress(step: Int, totalSteps: Int, stepSeconds: Float)
}

object SdNative {
    val sdAvailable: Boolean = try {
        System.loadLibrary("akhm_sd")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    external fun nativeSdLoad(
        modelPath: String,
        diffusionModelPath: String,
        vaePath: String,
        taesdPath: String,
        clipLPath: String,
        clipGPath: String,
        t5xxlPath: String,
        llmPath: String,
        nThreads: Int,
        convDirect: Boolean,
        flashAttn: Boolean,
        enableMmap: Boolean,
        maxRamMb: Int
    ): Boolean

    external fun nativeSdUnload()
    external fun nativeSdCancel()
    external fun nativeSdArchUtf8(): ByteArray
    external fun nativeSdLoadTimeMs(): Double
    external fun nativeSdLastErrorUtf8(): ByteArray

    external fun nativeSdGenerateRgb(
        prompt: String,
        negativePrompt: String,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        sampler: String,
        seed: Long,
        outDims: IntArray,
        outTimings: DoubleArray,
        progressCallback: SdProgressCallback?
    ): ByteArray?
}
