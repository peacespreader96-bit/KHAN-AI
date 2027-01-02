package com.akhm.app.engine

import com.akhm.app.data.models.LlmTuningConfig
import com.akhm.app.data.models.ModelRuntimeInfo
import java.io.File

/**
 * Reads ARM big.LITTLE CPU cluster topology via sysfs cpuinfo_max_freq and implements
 * one-setting-at-a-time coordinate-descent tuning for each LLM model.
 *
 * Every switch stays on ONLY if it is measurably faster AND produces identical greedy output.
 */
object SpeedTuner {

    data class CpuTopology(
        val totalCores: Int,
        val bigCoreCount: Int,
        val slowestClusterFreqKhz: Long
    )

    fun detectTopology(): CpuTopology {
        val freqs = mutableListOf<Long>()
        for (cpu in 0 until 16) {
            val f = File("/sys/devices/system/cpu/cpu$cpu/cpufreq/cpuinfo_max_freq")
            if (!f.exists()) continue
            val khz = runCatching { f.readText().trim().toLong() }.getOrNull() ?: continue
            if (khz > 0L) freqs.add(khz)
        }
        return analyzeFrequencies(freqs, Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
    }

    fun analyzeFrequencies(freqsKhz: List<Long>, fallbackCores: Int): CpuTopology {
        if (freqsKhz.isEmpty()) {
            val big = (fallbackCores / 2).coerceIn(2, 4)
            return CpuTopology(fallbackCores, big, 0L)
        }
        val minFreq = freqsKhz.min()
        val maxFreq = freqsKhz.max()
        if (minFreq == maxFreq) {
            val big = freqsKhz.size.coerceIn(2, 4)
            return CpuTopology(freqsKhz.size, big, minFreq)
        }
        // Exclude slowest cluster by default (cpuinfo_max_freq > minFreq)
        val nonLittle = freqsKhz.count { it > minFreq }.coerceAtLeast(1)
        return CpuTopology(
            totalCores = freqsKhz.size,
            bigCoreCount = nonLittle,
            slowestClusterFreqKhz = minFreq
        )
    }

    /**
     * Safe starting config usable immediately upon model import/load without waiting for benchmarks.
     * - Snapdragon 870 (1+3+4 = 4 big): gen=4, batch=4, pinGen=true
     * - Dimensity 900 / Snapdragon 732G (2+6 = 2 big): gen=2, batch=4, pinGen=true, batchAllowLittle=true
     */
    fun safeStartingConfig(fingerprint: String, topo: CpuTopology = detectTopology()): LlmTuningConfig {
        val genThreads = topo.bigCoreCount.coerceIn(2, 4)
        val batchThreads = if (topo.bigCoreCount <= 2) {
            (topo.bigCoreCount + 2).coerceAtMost(topo.totalCores)
        } else {
            topo.bigCoreCount.coerceIn(2, 6)
        }
        return LlmTuningConfig(
            fingerprint = fingerprint,
            genThreads = genThreads,
            batchThreads = batchThreads,
            pinGenCluster = true,
            pinBatchCluster = topo.bigCoreCount > 2,
            batchAllowLittle = topo.bigCoreCount <= 2,
            nBatch = 512,
            nUbatch = 256,
            pollLevel = 50,
            enableSpecNgram = false,
            useAdpf = false,
            tunedStep = 0
        )
    }

    enum class TuneAxis {
        GEN_THREADS,
        BATCH_THREADS,
        PINNING,
        BATCH_UBATCH,
        POLL_LEVEL,
        SPEC_NGRAM,
        ADPF
    }

    data class TuneCandidate(
        val axis: TuneAxis,
        val label: String,
        val config: LlmTuningConfig,
        val requiresReload: Boolean = false
    )

    /**
     * Generates the single-axis candidate list for step [stepIndex].
     * Never runs a full Cartesian grid; tunes one setting at a time.
     */
    fun candidatesForStep(
        stepIndex: Int,
        base: LlmTuningConfig,
        topo: CpuTopology,
        runtimeInfo: ModelRuntimeInfo,
        adpfSupported: Boolean
    ): List<TuneCandidate> = when (stepIndex) {
        0 -> {
            val threadChoices = linkedSetOf(2, topo.bigCoreCount.coerceIn(1, 6), 4)
                .filter { it in 1..topo.totalCores && it != base.genThreads }
            threadChoices.map { t ->
                TuneCandidate(TuneAxis.GEN_THREADS, "genThreads=$t", base.copy(genThreads = t))
            }
        }
        1 -> {
            val choices = linkedSetOf(
                topo.bigCoreCount.coerceIn(2, 6),
                (topo.bigCoreCount + 2).coerceAtMost(topo.totalCores),
                topo.totalCores.coerceAtMost(6)
            ).filter { it in 1..topo.totalCores && it != base.batchThreads }
            choices.map { t ->
                TuneCandidate(TuneAxis.BATCH_THREADS, "batchThreads=$t", base.copy(batchThreads = t))
            }
        }
        2 -> buildList {
            // Test pinned vs unpinned; on 2-big-core phones, also test little cores for prompt reading only
            add(
                TuneCandidate(
                    TuneAxis.PINNING,
                    "pinGen=${!base.pinGenCluster}",
                    base.copy(pinGenCluster = !base.pinGenCluster)
                )
            )
            if (topo.bigCoreCount <= 2) {
                add(
                    TuneCandidate(
                        TuneAxis.PINNING,
                        "batchAllowLittle=${!base.batchAllowLittle}",
                        base.copy(
                            pinBatchCluster = base.batchAllowLittle,
                            batchAllowLittle = !base.batchAllowLittle
                        )
                    )
                )
            }
        }
        3 -> listOf(
            TuneCandidate(TuneAxis.BATCH_UBATCH, "batch=256/128", base.copy(nBatch = 256, nUbatch = 128), requiresReload = true),
            TuneCandidate(TuneAxis.BATCH_UBATCH, "batch=1024/512", base.copy(nBatch = 1024, nUbatch = 512), requiresReload = true)
        ).filter { it.config.nBatch != base.nBatch }
        4 -> listOf(0, 25, 100)
            .filter { it != base.pollLevel }
            .map { p -> TuneCandidate(TuneAxis.POLL_LEVEL, "poll=$p", base.copy(pollLevel = p)) }
        5 -> if (runtimeInfo.canPartialRm) {
            listOf(
                TuneCandidate(
                    TuneAxis.SPEC_NGRAM,
                    "specNgram=${!base.enableSpecNgram}",
                    base.copy(enableSpecNgram = !base.enableSpecNgram)
                )
            )
        } else {
            emptyList()
        }
        6 -> if (adpfSupported) {
            listOf(
                TuneCandidate(
                    TuneAxis.ADPF,
                    "adpf=${!base.useAdpf}",
                    base.copy(useAdpf = !base.useAdpf)
                )
            )
        } else {
            emptyList()
        }
        else -> emptyList()
    }

    const val TOTAL_STEPS = 7

    /**
     * Decides whether a candidate beats the baseline.
     * Requires exact greedy output match AND >= 3% speedup on the target metric.
     */
    fun shouldAdopt(
        axis: TuneAxis,
        baselineOutput: String,
        candidateOutput: String,
        baseDecodeTps: Float,
        candDecodeTps: Float,
        basePrefillTps: Float,
        candPrefillTps: Float
    ): Boolean {
        if (baselineOutput.isBlank() || candidateOutput != baselineOutput) return false
        return when (axis) {
            TuneAxis.BATCH_THREADS, TuneAxis.BATCH_UBATCH ->
                candPrefillTps > basePrefillTps * 1.03f && candDecodeTps >= baseDecodeTps * 0.97f
            else ->
                candDecodeTps > baseDecodeTps * 1.03f
        }
    }
}
