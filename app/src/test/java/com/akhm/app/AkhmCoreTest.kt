package com.akhm.app

import android.os.PowerManager
import com.akhm.app.data.DetectedFileType
import com.akhm.app.data.ModelInspector
import com.akhm.app.data.models.DiffusionMode
import com.akhm.app.data.models.DiffusionProfile
import com.akhm.app.data.models.LlmTuningConfig
import com.akhm.app.data.models.LocalModel
import com.akhm.app.data.models.ModelRuntimeInfo
import com.akhm.app.data.models.RamFitLabel
import com.akhm.app.data.models.SdTuningConfig
import com.akhm.app.data.models.SpeedReport
import com.akhm.app.engine.KvStateStore
import com.akhm.app.engine.RamGuard
import com.akhm.app.engine.SdTuner
import com.akhm.app.engine.SpeedTuner
import com.akhm.app.engine.ThermalGovernor
import com.akhm.app.util.AkhmValidators
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AkhmCoreTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    // ---- AkhmValidators ----

    @Test
    fun ggufMagicValidation() {
        assertTrue(AkhmValidators.validateGgufMagic("GGUF\u0003\u0000\u0000\u0000".toByteArray()))
        assertFalse(AkhmValidators.validateGgufMagic("PK\u0003\u0004".toByteArray()))
        assertFalse(AkhmValidators.validateGgufMagic(byteArrayOf(1, 2)))
    }

    @Test
    fun zipPathTraversalBlocked() {
        assertTrue(AkhmValidators.isSafeZipPath("model.gguf"))
        assertTrue(AkhmValidators.isSafeZipPath("weights/vae.safetensors"))
        assertFalse(AkhmValidators.isSafeZipPath("../evil.gguf"))
        assertFalse(AkhmValidators.isSafeZipPath("sub/../../evil.gguf"))
        assertFalse(AkhmValidators.isSafeZipPath("/etc/passwd"))
        assertFalse(AkhmValidators.isSafeZipPath("\\windows\\system32"))
        assertFalse(AkhmValidators.isSafeZipPath(""))
    }

    @Test
    fun thinkingTagSplitHandlesAllStyles() {
        val standard = AkhmValidators.splitThinkingBlocks("<think>step 1</think>Final answer")
        assertEquals("step 1", standard.thinking)
        assertEquals("Final answer", standard.answer)

        val promptOpened = AkhmValidators.splitThinkingBlocks("reasoning...</think>42", expectOpenThink = true)
        assertEquals("reasoning...", promptOpened.thinking)
        assertEquals("42", promptOpened.answer)

        val plain = AkhmValidators.splitThinkingBlocks("Just text")
        assertEquals("", plain.thinking)
        assertEquals("Just text", plain.answer)
    }

    @Test
    fun turnBudgetDropsOldestPreservesNewest() {
        val turns = listOf("u1", "a1", "u2", "a2", "u3")
        val kept = AkhmValidators.budgetTurnsToTokenLimit(turns, maxPromptTokens = 3) { it.size }
        assertEquals(listOf("u2", "a2", "u3"), kept)
    }

    // ---- ModelInspector (content-based detection, zero filename assumptions) ----

    private fun writeSyntheticGguf(file: File, kvPairs: Map<String, String>) {
        val buf = ByteArrayOutputStream()
        fun putU32(v: Int) {
            buf.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        }
        fun putU64(v: Long) {
            buf.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array())
        }
        fun putStr(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            putU64(b.size.toLong())
            buf.write(b)
        }
        buf.write("GGUF".toByteArray(Charsets.US_ASCII))
        putU32(3) // version 3
        putU64(0L) // tensor count
        putU64(kvPairs.size.toLong())
        for ((k, v) in kvPairs) {
            putStr(k)
            putU32(8) // GGUF_TYPE_STRING
            putStr(v)
        }
        file.writeBytes(buf.toByteArray())
    }

    @Test
    fun modelInspectorDetectsLanguageMmprojDiffusionZipAndCorrupt() {
        // Language GGUF with arbitrary filename
        val llmFile = tempDir.newFile("mystery_01.bin")
        writeSyntheticGguf(llmFile, mapOf("general.architecture" to "llama"))
        val llmRes = ModelInspector.inspectFile(llmFile)
        assertEquals(DetectedFileType.LLM_GGUF, llmRes.type)
        assertEquals("llama", llmRes.architecture)
        assertTrue(ModelInspector.computeFingerprint(llmFile).isNotBlank())

        // Vision mmproj GGUF
        val mmprojFile = tempDir.newFile("mystery_02.bin")
        writeSyntheticGguf(mmprojFile, mapOf("general.architecture" to "clip", "clip.projector_type" to "mlp"))
        val mmRes = ModelInspector.inspectFile(mmprojFile)
        assertEquals(DetectedFileType.MMPROJ_GGUF, mmRes.type)

        // Diffusion GGUF
        val diffGguf = tempDir.newFile("mystery_03.bin")
        writeSyntheticGguf(diffGguf, mapOf("general.architecture" to "flux"))
        val diffRes = ModelInspector.inspectFile(diffGguf)
        assertEquals(DetectedFileType.DIFFUSION_GGUF, diffRes.type)

        // Diffusion safetensors
        val stFile = tempDir.newFile("mystery_04.bin")
        val header = """{"model.diffusion_model.input_blocks.0.0.weight":{"dtype":"F16","shape":[1],"data_offsets":[0,2]}}""".toByteArray()
        val stBytes = ByteArrayOutputStream()
        stBytes.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(header.size.toLong()).array())
        stBytes.write(header)
        stBytes.write(byteArrayOf(0, 0))
        stFile.writeBytes(stBytes.toByteArray())
        val stRes = ModelInspector.inspectFile(stFile)
        assertEquals(DetectedFileType.DIFFUSION_SAFETENSORS, stRes.type)

        // Zip bundle
        val zipFile = tempDir.newFile("mystery_05.bin")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("config.json"))
            zos.write("""{"mode":"TURBO"}""".toByteArray())
            zos.closeEntry()
        }
        val zipRes = ModelInspector.inspectFile(zipFile)
        assertEquals(DetectedFileType.ZIP_BUNDLE, zipRes.type)

        // Corrupt/truncated file
        val badFile = tempDir.newFile("corrupt.bin")
        badFile.writeBytes(byteArrayOf(0x00, 0x11, 0x22, 0x33))
        val badRes = ModelInspector.inspectFile(badFile)
        assertEquals(DetectedFileType.UNKNOWN, badRes.type)
        assertTrue(badRes.error.isNotBlank())
    }

    // ---- RamGuard ----

    @Test
    fun ramGuardFitsLowersContextAndRefusesOversized() {
        val fits = RamGuard.estimateLlmLoad(
            modelSizeBytes = 1500L * 1024 * 1024,
            mmprojSizeBytes = 0L,
            requestedCtx = 4096,
            modelCtxLimit = 8192,
            availRamMb = 4500L,
            totalRamMb = 8192L
        )
        assertEquals(RamFitLabel.FITS, fits.label)
        assertEquals(4096, fits.recommendedCtx)

        // Tight device where 4096 won't fit but 1024 or 512 will
        val lowered = RamGuard.estimateLlmLoad(
            modelSizeBytes = 1600L * 1024 * 1024,
            mmprojSizeBytes = 0L,
            requestedCtx = 4096,
            modelCtxLimit = 4096,
            availRamMb = 2950L,
            totalRamMb = 6144L
        )
        assertEquals(RamFitLabel.TIGHT, lowered.label)
        assertTrue(lowered.recommendedCtx in 512 until 4096)
        assertTrue(lowered.notice.contains("lowered"))

        // Huge model refused clearly
        val refused = RamGuard.estimateLlmLoad(
            modelSizeBytes = 9000L * 1024 * 1024,
            mmprojSizeBytes = 500L * 1024 * 1024,
            requestedCtx = 4096,
            modelCtxLimit = 4096,
            availRamMb = 4000L,
            totalRamMb = 6144L
        )
        assertEquals(RamFitLabel.TOO_LARGE, refused.label)
        assertEquals(0, refused.recommendedCtx)
        assertTrue(refused.notice.isNotBlank())
    }

    // ---- KvStateStore ----

    @Test
    fun kvStateStoreEnforcesCapAndDeletesWithConversation() {
        val dir = tempDir.newFolder("kv")
        val store = KvStateStore(dir, maxTotalBytes = 1000L)
        val f1 = store.stateFileFor(1L, "fpA")
        val f2 = store.stateFileFor(2L, "fpA")
        val f3 = store.stateFileFor(3L, "fpA")
        f1.writeBytes(ByteArray(600))
        f1.setLastModified(1000L)
        f2.writeBytes(ByteArray(600))
        f2.setLastModified(2000L)
        store.enforceCap(protectFile = f2)
        assertFalse(f1.exists())
        assertTrue(f2.exists())

        f3.writeBytes(ByteArray(200))
        store.deleteForConversation(2L)
        assertFalse(f2.exists())
        assertTrue(f3.exists())
    }

    // ---- SpeedTuner & SdTuner ----

    @Test
    fun speedTunerTopologyAndOneAxisCandidates() {
        // Snapdragon 870: 1x3.19 + 3x2.42 + 4x1.80 -> 4 big cores
        val sd870 = SpeedTuner.analyzeFrequencies(
            listOf(1804800, 1804800, 1804800, 1804800, 2419200, 2419200, 2419200, 3187200),
            8
        )
        assertEquals(4, sd870.bigCoreCount)

        // Dimensity 900 / SD 732G: 2 big + 6 little -> 2 big cores
        val d900 = SpeedTuner.analyzeFrequencies(
            listOf(1800000, 1800000, 1800000, 1800000, 1800000, 1800000, 2400000, 2400000),
            8
        )
        assertEquals(2, d900.bigCoreCount)
        val start = SpeedTuner.safeStartingConfig("fp1", d900)
        assertEquals(2, start.genThreads)
        assertTrue(start.batchAllowLittle)

        // Speculative decoding only proposed if canPartialRm == true
        val noRollback = ModelRuntimeInfo(loaded = true, canPartialRm = false)
        assertTrue(SpeedTuner.candidatesForStep(5, start, d900, noRollback, true).isEmpty())
        val withRollback = ModelRuntimeInfo(loaded = true, canPartialRm = true)
        assertEquals(1, SpeedTuner.candidatesForStep(5, start, d900, withRollback, true).size)

        // Output correctness gate: faster but different output MUST be rejected
        assertFalse(
            SpeedTuner.shouldAdopt(
                SpeedTuner.TuneAxis.SPEC_NGRAM,
                baselineOutput = "1, 2, 3",
                candidateOutput = "1, 2, 4",
                baseDecodeTps = 10f,
                candDecodeTps = 15f,
                basePrefillTps = 50f,
                candPrefillTps = 50f
            )
        )
        assertTrue(
            SpeedTuner.shouldAdopt(
                SpeedTuner.TuneAxis.SPEC_NGRAM,
                baselineOutput = "1, 2, 3",
                candidateOutput = "1, 2, 3",
                baseDecodeTps = 10f,
                candDecodeTps = 11f,
                basePrefillTps = 50f,
                candPrefillTps = 50f
            )
        )
    }

    @Test
    fun sdTunerAdvancesOneKnobAtATimeAndRevertsSlowerTrial() {
        val topo = SpeedTuner.CpuTopology(8, 4, 1800000)
        val s0 = SdTuner.safeStartingConfig("sdfp", topo)
        assertEquals(0, s0.trialIndex)
        assertTrue(s0.convDirect)

        // Baseline completes at 2.0 s/step -> toggles convDirect for next load
        val s1 = SdTuner.recordAndAdvance(s0, 2.0, topo)
        assertEquals(1, s1.trialIndex)
        assertFalse(s1.convDirect)

        // Trial 1 is slower (2.4 s/step) -> reverts convDirect back to true, toggles flashAttn
        val s2 = SdTuner.recordAndAdvance(s1, 2.4, topo)
        assertEquals(2, s2.trialIndex)
        assertTrue(s2.convDirect)
        assertFalse(s2.flashAttn)
    }

    @Test
    fun thermalGovernorScalesDownAndRestores() {
        val (nomScale, _) = ThermalGovernor.scaleForThermalStatus(PowerManager.THERMAL_STATUS_NONE)
        val (hotScale, _) = ThermalGovernor.scaleForThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        assertEquals(1.0f, nomScale)
        assertEquals(0.5f, hotScale)
        assertEquals(4, ThermalGovernor.applyScale(4, nomScale))
        assertEquals(2, ThermalGovernor.applyScale(4, hotScale))
    }

    @Test
    fun speedReportContainsMetricsAndZeroChatText() {
        val r = SpeedReport(
            modelName = "LocalTest",
            loadTimeMs = 450.0,
            ttftMs = 120f,
            prefillTps = 95.5f,
            decodeTps = 18.4f,
            secondsPerStep = 0.0,
            peakRamMb = 1420L,
            configSummary = "t=4/4 pin=true"
        )
        val text = r.formatLocalReport()
        assertTrue(text.contains("LocalTest"))
        assertTrue(text.contains("18.4 tok/s"))
        assertTrue(text.contains("1420 MB"))
        assertTrue(text.contains("t=4/4 pin=true"))
    }

    @Test
    fun diffusionProfileRoundTrip() {
        val p = DiffusionProfile(width = 512, height = 512, steps = 6, sampler = "lcm", cfgScale = 1.5f, mode = DiffusionMode.LCM)
        val back = DiffusionProfile.fromJson(p.toJson())
        assertEquals(p, back)
        assertNotEquals(DiffusionMode.NORMAL, back.mode)
    }
}
