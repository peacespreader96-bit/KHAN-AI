package com.akhm.app.engine

import com.akhm.app.data.models.SdTuningConfig

/**
 * Tunes diffusion conv-direct, flash attention, and thread count across the user's real
 * image generations, changing ONE setting at a time and applying the next trial on the next load.
 */
object SdTuner {

    fun safeStartingConfig(fingerprint: String, topo: SpeedTuner.CpuTopology = SpeedTuner.detectTopology()): SdTuningConfig {
        val defaultThreads = topo.bigCoreCount.coerceIn(2, 4)
        return SdTuningConfig(
            fingerprint = fingerprint,
            convDirect = true,
            flashAttn = true,
            threads = defaultThreads,
            bestSecPerStep = 0.0,
            trialIndex = 0
        )
    }

    /**
     * Records a completed real generation's seconds/step and returns the updated config
     * to be applied on the next diffusion model load.
     *
     * Trial sequence (one setting at a time):
     * 0: baseline (convDirect=true, flashAttn=true, threads=default)
     * 1: toggle convDirect
     * 2: toggle flashAttn
     * 3: try threads + 2 (capped at totalCores)
     * 4: done (keep best)
     */
    fun recordAndAdvance(
        current: SdTuningConfig,
        measuredSecPerStep: Double,
        topo: SpeedTuner.CpuTopology = SpeedTuner.detectTopology()
    ): SdTuningConfig {
        if (measuredSecPerStep <= 0.0) return current
        val isBaseline = current.bestSecPerStep <= 0.0
        val improved = isBaseline || measuredSecPerStep < current.bestSecPerStep * 0.97

        // If this was a trial and it was NOT faster, revert the single changed knob
        val kept = when (current.trialIndex) {
            0 -> current.copy(bestSecPerStep = measuredSecPerStep)
            1 -> if (improved) current.copy(bestSecPerStep = measuredSecPerStep)
                 else current.copy(convDirect = !current.convDirect)
            2 -> if (improved) current.copy(bestSecPerStep = measuredSecPerStep)
                 else current.copy(flashAttn = !current.flashAttn)
            3 -> if (improved) current.copy(bestSecPerStep = measuredSecPerStep)
                 else current.copy(threads = topo.bigCoreCount.coerceIn(2, 4))
            else -> if (improved) current.copy(bestSecPerStep = measuredSecPerStep) else current
        }

        // Propose next single-knob trial for the NEXT model load
        return when (current.trialIndex) {
            0 -> kept.copy(convDirect = !kept.convDirect, trialIndex = 1)
            1 -> kept.copy(flashAttn = !kept.flashAttn, trialIndex = 2)
            2 -> {
                val altThreads = (kept.threads + 2).coerceAtMost(topo.totalCores.coerceAtMost(6))
                if (altThreads != kept.threads) {
                    kept.copy(threads = altThreads, trialIndex = 3)
                } else {
                    kept.copy(trialIndex = 4)
                }
            }
            3 -> kept.copy(trialIndex = 4)
            else -> kept
        }
    }
}
