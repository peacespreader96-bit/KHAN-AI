package com.akhm.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AkhmCoreTest {

    @Test
    fun ggufMagicValidation_acceptsValidAndRejectsCorrupt() {
        assertTrue(AkhmValidators.validateGgufMagic("GGUF\u0003\u0000".toByteArray()))
        assertFalse(AkhmValidators.validateGgufMagic("PK\u0003\u0004".toByteArray()))
        assertFalse(AkhmValidators.validateGgufMagic("GGU".toByteArray()))
    }

    @Test
    fun zipSlipGuard_blocksTraversalAndAbsolutePaths() {
        assertTrue(AkhmValidators.isSafeZipPath("models/absolute_reality_v1.8.1.safetensors"))
        assertFalse(AkhmValidators.isSafeZipPath("../../etc/passwd"))
        assertFalse(AkhmValidators.isSafeZipPath("/abs/path.safetensors"))
        assertFalse(AkhmValidators.isSafeZipPath("dir\\..\\evil.ckpt"))
    }

    @Test
    fun sdArchiveClassification_distinguishesValidCheckpointFromDiffusersOrOnnx() {
        val valid = AkhmValidators.classifySdArchiveEntries(
            listOf("absoluteReality_v181.safetensors", "vae/vae-ft-mse.safetensors", "taesd/taesd_decoder.pth")
        )
        assertTrue(valid.supported)
        assertEquals("absoluteReality_v181.safetensors", valid.checkpointEntry)
        assertEquals("vae/vae-ft-mse.safetensors", valid.vaeEntry)
        assertEquals("taesd/taesd_decoder.pth", valid.taesdEntry)

        val diffusers = AkhmValidators.classifySdArchiveEntries(
            listOf("model_index.json", "unet/diffusion_pytorch_model.bin")
        )
        assertFalse(diffusers.supported)
        assertTrue(diffusers.reason.contains("Diffusers"))

        val onnx = AkhmValidators.classifySdArchiveEntries(
            listOf("unet/model.onnx", "vae_decoder/model.onnx")
        )
        assertFalse(onnx.supported)
        assertTrue(onnx.reason.contains("ONNX"))
    }

    @Test
    fun thinkingBlockParser_extractsClosedImplicitAndStreamingBlocks() {
        val closed = AkhmValidators.splitThinkingBlocks("<think>Step 1: check math</think>\nFinal answer: 42")
        assertEquals("Step 1: check math", closed.thinking)
        assertEquals("Final answer: 42", closed.answer)

        val open = AkhmValidators.splitThinkingBlocks("<think>Still reasoning...")
        assertEquals("Still reasoning...", open.thinking)
        assertEquals("", open.answer)

        // Template-opened thinking (like LFM3-VL): no leading <think>, only closing </think>
        val implicit = AkhmValidators.splitThinkingBlocks("* check image\n* reply concisely</think>This is a screenshot.")
        assertEquals("* check image\n* reply concisely", implicit.thinking)
        assertEquals("This is a screenshot.", implicit.answer)

        // Streaming inside template-opened thinking before </think> arrives
        val streamingImplicit = AkhmValidators.splitThinkingBlocks("* analyzing image...", assumeOpenThink = true)
        assertEquals("* analyzing image...", streamingImplicit.thinking)
        assertEquals("", streamingImplicit.answer)

        // Strips stray <no_think> artifacts
        val stripped = AkhmValidators.splitThinkingBlocks("reasoning<no_think></think>Clean reply.")
        assertEquals("reasoning", stripped.thinking)
        assertEquals("Clean reply.", stripped.answer)
    }

    @Test
    fun mmprojResolver_autoPairsSingleOrMatchingProjector() {
        val gguf = LocalModel(1, "LFM3-VL-2B-Q4_K_M.gguf", "/models/lfm3.gguf", "GGUF", 100L)
        val mp1 = LocalModel(2, "mmproj-LFM3-VL-2B-f16.gguf", "/models/mmproj_lfm3.gguf", "MMPROJ", 50L)
        val mp2 = LocalModel(3, "mmproj-Qwen2-VL-f16.gguf", "/models/mmproj_qwen.gguf", "MMPROJ", 50L)

        assertEquals("/models/mmproj_lfm3.gguf", AkhmValidators.resolveMmprojForModel(gguf, listOf(gguf, mp1)))
        assertEquals("/models/mmproj_lfm3.gguf", AkhmValidators.resolveMmprojForModel(gguf, listOf(gguf, mp1, mp2)))
    }

    @Test
    fun bigCoreSelection_pinsPerformanceClusterOnDimensityAndSnapdragon() {
        // Dimensity 900: 2x 2.4 GHz + 6x 2.0 GHz
        val d900 = listOf(2000000L, 2000000L, 2000000L, 2000000L, 2000000L, 2000000L, 2400000L, 2400000L)
        assertEquals(2, AkhmValidators.selectBigCoreCount(d900))

        // Snapdragon 732G: 2x 2.3 GHz + 6x 1.8 GHz
        val sd732g = listOf(1800000L, 1800000L, 1800000L, 1800000L, 1800000L, 1800000L, 2300000L, 2300000L)
        assertEquals(2, AkhmValidators.selectBigCoreCount(sd732g))
    }

    @Test
    fun docxXmlExtractor_readsParagraphsWithoutExternalPoi() {
        val xml = """
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p><w:r><w:t>Hello Project Khan</w:t></w:r></w:p>
                <w:p><w:r><w:t>Offline DOCX works.</w:t></w:r></w:p>
              </w:body>
            </w:document>
        """.trimIndent()
        val extracted = AkhmValidators.extractDocxXmlText(xml)
        assertTrue(extracted.contains("Hello Project Khan"))
        assertTrue(extracted.contains("Offline DOCX works."))
    }
}
