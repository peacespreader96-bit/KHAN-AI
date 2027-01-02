package com.akhm.app.engine

import android.app.ActivityManager
import android.content.Context
import com.akhm.app.data.models.LocalModel
import com.akhm.app.data.models.RamFitEstimate
import com.akhm.app.data.models.RamFitLabel
import java.io.File

/**
 * Pre-load RAM check covering weights, repacked copies, KV cache, mmproj, and work buffers.
 * Pure calculation methods are kept static/context-free so JVM unit tests can verify them.
 */
object RamGuard {
    private const val MB = 1024L * 1024L
    private const val MIN_OS_HEADROOM_MB = 650L
    private const val LLM_WORK_BUFFER_MB = 220L
    private const val SD_WORK_BUFFER_MB = 480L

    data class DeviceMemory(
        val totalMb: Long,
        val availMb: Long
    )

    fun readDeviceMemory(context: Context): DeviceMemory {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        if (am != null) {
            am.getMemoryInfo(mi)
            return DeviceMemory(
                totalMb = (mi.totalMem / MB).coerceAtLeast(1024L),
                availMb = (mi.availMem / MB).coerceAtLeast(256L)
            )
        }
        return DeviceMemory(totalMb = 4096L, availMb = 1536L)
    }

    /**
     * Estimates RAM needed to load an LLM with optional mmproj and selects a safe n_ctx.
     * - weights: file size (with mmap, active working set is ~85% + repacked copies ~22% for Q4/Q8)
     * - KV cache (F16): scaled by context length and model size tier
     * - mmproj: full file size + ~120 MB image encode scratch
     * - work buffers: compute graph + scratch (~220 MB)
     */
    fun estimateLlmLoad(
        modelSizeBytes: Long,
        mmprojSizeBytes: Long,
        requestedCtx: Int,
        modelCtxLimit: Int,
        availRamMb: Long,
        totalRamMb: Long
    ): RamFitEstimate {
        val clampedReq = requestedCtx.coerceIn(512, modelCtxLimit.coerceAtLeast(512))
        val weightMb = (modelSizeBytes / MB).coerceAtLeast(1L)
        // Repacked tensor copies (GGML_CPU_REPACK=ON) allocate extra aligned buffers for quant weights
        val repackedMb = (weightMb * 0.22).toLong().coerceAtLeast(32L)
        val mmprojMb = if (mmprojSizeBytes > 0L) (mmprojSizeBytes / MB) + 120L else 0L
        val usableHeadroomMb = (availRamMb - MIN_OS_HEADROOM_MB)
            .coerceAtLeast((totalRamMb * 0.35).toLong() - 256L)
            .coerceAtLeast(256L)

        // Approximate F16 KV cache MB per 1024 tokens scales roughly with sqrt(weight_gb)
        val kvMbPer1k = when {
            weightMb <= 1500L -> 48L
            weightMb <= 3500L -> 96L
            weightMb <= 6500L -> 160L
            else -> 240L
        }

        fun totalForCtx(ctx: Int): Long {
            val kvMb = ((ctx.toLong() * kvMbPer1k) / 1024L).coerceAtLeast(24L)
            return weightMb + repackedMb + kvMb + mmprojMb + LLM_WORK_BUFFER_MB
        }

        val fullNeeded = totalForCtx(clampedReq)
        if (fullNeeded <= usableHeadroomMb) {
            val label = if (fullNeeded <= (usableHeadroomMb * 0.85).toLong()) {
                RamFitLabel.FITS
            } else {
                RamFitLabel.TIGHT
            }
            return RamFitEstimate(
                totalEstimatedMb = fullNeeded,
                availableHeadroomMb = usableHeadroomMb,
                label = label,
                recommendedCtx = clampedReq
            )
        }

        // Try stepping context down to fit safely
        val candidateCtxs = listOf(2048, 1024, 512).filter { it < clampedReq }
        for (ctx in candidateCtxs) {
            val needed = totalForCtx(ctx)
            if (needed <= usableHeadroomMb) {
                return RamFitEstimate(
                    totalEstimatedMb = needed,
                    availableHeadroomMb = usableHeadroomMb,
                    label = RamFitLabel.TIGHT,
                    recommendedCtx = ctx,
                    notice = "Context lowered to $ctx tokens to fit available RAM (${usableHeadroomMb} MB)."
                )
            }
        }

        return RamFitEstimate(
            totalEstimatedMb = fullNeeded,
            availableHeadroomMb = usableHeadroomMb,
            label = RamFitLabel.TOO_LARGE,
            recommendedCtx = 0,
            notice = "Model needs ~${fullNeeded} MB RAM (including repacked weights, KV cache, and buffers), but only ~${usableHeadroomMb} MB is safely available."
        )
    }

    /**
     * Estimates RAM needed to load a diffusion model (weights + VAE/TAESD + text encoders + work buffers).
     */
    fun estimateDiffusionLoad(
        model: LocalModel,
        availRamMb: Long,
        totalRamMb: Long
    ): RamFitEstimate {
        val totalFilesBytes = listOf(
            model.path,
            model.vaePath,
            model.taesdPath,
            model.clipLPath,
            model.clipGPath,
            model.t5xxlPath
        ).filter { it.isNotBlank() }.distinct().sumOf { path ->
            runCatching { File(path).length() }.getOrDefault(0L)
        }.coerceAtLeast(model.sizeBytes)

        val weightsMb = (totalFilesBytes / MB).coerceAtLeast(1L)
        val neededMb = (weightsMb * 1.15).toLong() + SD_WORK_BUFFER_MB
        val usableHeadroomMb = (availRamMb - MIN_OS_HEADROOM_MB)
            .coerceAtLeast((totalRamMb * 0.40).toLong() - 256L)
            .coerceAtLeast(256L)

        return when {
            neededMb <= (usableHeadroomMb * 0.85).toLong() -> RamFitEstimate(
                totalEstimatedMb = neededMb,
                availableHeadroomMb = usableHeadroomMb,
                label = RamFitLabel.FITS
            )
            neededMb <= usableHeadroomMb -> RamFitEstimate(
                totalEstimatedMb = neededMb,
                availableHeadroomMb = usableHeadroomMb,
                label = RamFitLabel.TIGHT
            )
            else -> RamFitEstimate(
                totalEstimatedMb = neededMb,
                availableHeadroomMb = usableHeadroomMb,
                label = RamFitLabel.TOO_LARGE,
                notice = "Image model needs ~${neededMb} MB RAM, but only ~${usableHeadroomMb} MB is safely available."
            )
        }
    }
}
