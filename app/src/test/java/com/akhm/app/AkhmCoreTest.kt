package com.akhm.app

import com.akhm.app.data.models.RamFitLabel
import com.akhm.app.util.AkhmLogger
import com.akhm.app.util.AkhmValidators
import com.akhm.app.util.IncrementalUtf8Decoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class AkhmCoreTest {

    @Test
    fun ggufMagicValidation_acceptsValidAndRejectsCorrupt() {
        assertTrue(AkhmValidators.validateGgufMagic("GGUF\u0003\u0000".toByteArray()))
        assertFalse(AkhmValidators.validateGgufMagic("PK\u0003\u0004".toByteArray()))
        assertFalse(AkhmValidators.validateGgufMagic("GGU".toByteArray()))
        assertFalse(AkhmValidators.validateGgufMagic(ByteArray(0)))
    }

    @Test
    fun zipSlipGuard_blocksTraversalAndAbsolutePaths() {
        assertTrue(AkhmValidators.isSafeZipPath("word/document.xml"))
        assertFalse(AkhmValidators.isSafeZipPath("../../etc/passwd"))
        assertFalse(AkhmValidators.isSafeZipPath("/abs/path.xml"))
        assertFalse(AkhmValidators.isSafeZipPath("dir\\..\\evil.xml"))
        assertFalse(AkhmValidators.isSafeZipPath("   "))
        assertFalse(AkhmValidators.isSafeZipPath("\\windows\\path"))
    }

    @Test
    fun thinkingBlockParser_extractsClosedStreamingTemplateOpenedAndMultiFamilyBlocks() {
        val closed = AkhmValidators.splitThinkingBlocks("<think>Step 1: check math</think>\nFinal answer: 42")
        assertEquals("Step 1: check math", closed.thinking)
        assertEquals("Final answer: 42", closed.answer)

        val open = AkhmValidators.splitThinkingBlocks("<think>Still reasoning...")
        assertEquals("Still reasoning...", open.thinking)
        assertEquals("", open.answer)

        val templateOpened = AkhmValidators.splitThinkingBlocks("Thinking step 1</think>Clean final answer")
        assertEquals("Thinking step 1", templateOpened.thinking)
        assertEquals("Clean final answer", templateOpened.answer)

        val expectOpen = AkhmValidators.splitThinkingBlocks("Streaming step 1", expectOpenThink = true)
        assertEquals("Streaming step 1", expectOpen.thinking)
        assertEquals("", expectOpen.answer)

        val noThinkLeak = AkhmValidators.splitThinkingBlocks("<no_think></think>Direct response")
        assertEquals("", noThinkLeak.thinking)
        assertEquals("Direct response", noThinkLeak.answer)

        // Multi-family tags: Magistral [THINK], Gemma 4 <|channel>thought, Sky-T1 <|begin_of_thought|>
        val magistral = AkhmValidators.splitThinkingBlocks("[THINK]Verify algebra[/THINK]x = 7")
        assertEquals("Verify algebra", magistral.thinking)
        assertEquals("x = 7", magistral.answer)

        val gemma4 = AkhmValidators.splitThinkingBlocks("<|channel>thought\nCheck capitals<channel|>New Delhi")
        assertEquals("Check capitals", gemma4.thinking)
        assertEquals("New Delhi", gemma4.answer)

        val skyT1 = AkhmValidators.splitThinkingBlocks("<|begin_of_thought|>Plan<|end_of_thought|>Result")
        assertEquals("Plan", skyT1.thinking)
        assertEquals("Result", skyT1.answer)

        val thoughtTag = AkhmValidators.splitThinkingBlocks("<thought>Check units</thought>10 meters")
        assertEquals("Check units", thoughtTag.thinking)
        assertEquals("10 meters", thoughtTag.answer)

        // Non-thinking model detailed prose MUST NOT be misclassified as thinking
        val ordinaryDetailed = AkhmValidators.splitThinkingBlocks(
            "Step 1: First, let us think carefully about the problem.\nStep 2: Here is the detailed answer.",
            expectOpenThink = false
        )
        assertEquals("", ordinaryDetailed.thinking)
        assertTrue(ordinaryDetailed.answer.contains("Step 1:"))
    }

    @Test
    fun thinkingBlockParser_handlesMultipleSequentialBlocksAndPreservesProse() {
        val multi = AkhmValidators.splitThinkingBlocks(
            "<think>First check</think>Part 1.\n<think>Second check</think>Part 2."
        )
        assertTrue(multi.thinking.contains("First check"))
        assertTrue(multi.thinking.contains("Second check"))
        assertTrue(multi.answer.contains("Part 1."))
        assertTrue(multi.answer.contains("Part 2."))
        assertFalse(multi.answer.contains("<think>"))
        assertFalse(multi.answer.contains("</think>"))

        val plain = AkhmValidators.stripStrayThinkTags("I think this works cleanly.")
        assertEquals("I think this works cleanly.", plain)
    }

    @Test
    fun incrementalUtf8Decoder_decodesSplitMultiByteSequencesByteByByte() {
        val samples = listOf(
            "Hello 🚀🔥🎉 world! 👨‍👩‍👧‍👦",
            "ನಮಸ್ಕಾರ ಬೆಂಗಳೂರು",
            "नमस्ते भारत",
            "こんにちは世界 你好世界 안녕하세요"
        )
        for (sample in samples) {
            val bytes = sample.toByteArray(StandardCharsets.UTF_8)
            val decoder = IncrementalUtf8Decoder()
            for (b in bytes) {
                decoder.append(byteArrayOf(b))
            }
            val result = decoder.finish()
            assertEquals(sample, result)
            assertFalse(result.contains('\uFFFD'))
        }
    }

    @Test
    fun incrementalUtf8Decoder_handlesEmptyAndMultiChunkInputs() {
        val decoder = IncrementalUtf8Decoder()
        decoder.append(ByteArray(0))
        assertEquals("", decoder.currentText())
        val emojiBytes = "🚀".toByteArray(StandardCharsets.UTF_8) // 4 bytes
        decoder.append(emojiBytes.copyOfRange(0, 2))
        assertEquals("", decoder.currentText())
        decoder.append(emojiBytes.copyOfRange(2, 4))
        assertEquals("🚀", decoder.finish())
    }

    @Test
    fun sanitizeModelFileName_stripsTraversalAndUnsafeCharacters() {
        assertEquals("Qwen3-4B-Q4_K_M.gguf", AkhmValidators.sanitizeModelFileName("Qwen3-4B-Q4_K_M.gguf"))
        assertEquals("evil.gguf", AkhmValidators.sanitizeModelFileName("../../etc/evil.gguf"))
        assertEquals("model.gguf", AkhmValidators.sanitizeModelFileName("sub/dir/model.gguf"))
        assertEquals("model.gguf", AkhmValidators.sanitizeModelFileName("C:\\Windows\\model.gguf"))
        assertFalse(AkhmValidators.sanitizeModelFileName("..").contains(".."))
        assertTrue(AkhmValidators.sanitizeModelFileName("   ").isNotBlank())
    }

    @Test
    fun imageSubsampling_preventsOomOnLargePhotos() {
        assertEquals(1, AkhmValidators.computeInSampleSize(512, 512, 512))
        assertEquals(2, AkhmValidators.computeInSampleSize(1024, 1024, 512))
        assertEquals(8, AkhmValidators.computeInSampleSize(4096, 3072, 512))
        assertEquals(1, AkhmValidators.computeInSampleSize(100, 100, 0))
    }

    @Test
    fun mediaMarkerSanitizer_removesStaleMarkers() {
        assertEquals("describe", AkhmValidators.sanitizeMediaMarkers("<__media__>\ndescribe"))
        assertEquals("hello world", AkhmValidators.sanitizeMediaMarkers("hello <__media__>world"))
        assertEquals("clean", AkhmValidators.sanitizeMediaMarkers("clean"))
    }

    @Test
    fun bigCoreSelection_pinsPerformanceClusterOnDimensityAndSnapdragon() {
        val d900 = listOf(2000000L, 2000000L, 2000000L, 2000000L, 2000000L, 2000000L, 2400000L, 2400000L)
        assertEquals(2, AkhmValidators.selectBigCoreCount(d900))

        val sd732g = listOf(1800000L, 1800000L, 1800000L, 1800000L, 1800000L, 1800000L, 2300000L, 2300000L)
        assertEquals(2, AkhmValidators.selectBigCoreCount(sd732g))

        assertEquals(2, AkhmValidators.selectBigCoreCount(emptyList()))
    }

    @Test
    fun adaptiveBudget_scalesThreadsByThermalHeadroomAndKvByRam() {
        val cool = AkhmValidators.computeAdaptiveBudget(
            bigCores = 2,
            totalCores = 8,
            thermalStatus = 0,
            availRamMb = 3200L,
            lowMemThresholdMb = 300L,
            requestedCtx = 4096,
            requestedKvQ8 = false,
            thermalHeadroom = 0.50f
        )
        assertEquals(2, cool.genThreads)
        assertEquals(8, cool.batchThreads)
        assertEquals(4096, cool.safeCtx)
        assertFalse(cool.useKvQ8)
        assertEquals("", cool.notice)

        val headroomWarm = AkhmValidators.computeAdaptiveBudget(
            bigCores = 2,
            totalCores = 8,
            thermalStatus = 0,
            availRamMb = 3200L,
            lowMemThresholdMb = 300L,
            requestedCtx = 8192,
            requestedKvQ8 = false,
            thermalHeadroom = 0.96f
        )
        assertEquals(2, headroomWarm.genThreads)
        assertEquals(4, headroomWarm.batchThreads)
        assertTrue(headroomWarm.useKvQ8)
        assertTrue(headroomWarm.notice.isNotBlank())

        val warm = AkhmValidators.computeAdaptiveBudget(
            bigCores = 2,
            totalCores = 8,
            thermalStatus = 2,
            availRamMb = 800L,
            lowMemThresholdMb = 300L,
            requestedCtx = 4096,
            requestedKvQ8 = false
        )
        assertEquals(2, warm.genThreads)
        assertEquals(4, warm.batchThreads)
        assertEquals(2048, warm.safeCtx)
        assertTrue(warm.useKvQ8)
        assertTrue(warm.notice.contains("Context", ignoreCase = true) || warm.notice.contains("Thermal", ignoreCase = true))

        val critical = AkhmValidators.computeAdaptiveBudget(
            bigCores = 2,
            totalCores = 8,
            thermalStatus = 4,
            availRamMb = 500L,
            lowMemThresholdMb = 300L,
            requestedCtx = 4096
        )
        assertEquals(1, critical.genThreads)
        assertEquals(2, critical.batchThreads)
        assertEquals(1024, critical.safeCtx)
        assertTrue(critical.useKvQ8)
        assertTrue(critical.notice.isNotBlank())
    }

    @Test
    fun effectiveThermalLevel_combinesStatusAndHeadroom() {
        assertEquals(0, AkhmValidators.effectiveThermalLevel(0, Float.NaN))
        assertEquals(1, AkhmValidators.effectiveThermalLevel(0, 0.86f))
        assertEquals(2, AkhmValidators.effectiveThermalLevel(0, 0.96f))
        assertEquals(3, AkhmValidators.effectiveThermalLevel(0, 1.05f))
        assertEquals(4, AkhmValidators.effectiveThermalLevel(4, 0.50f))
    }

    @Test
    fun truncateToCharBudget_respectsLimit() {
        assertEquals("short", AkhmValidators.truncateToCharBudget("short", 10))
        val longStr = "a".repeat(20)
        val truncated = AkhmValidators.truncateToCharBudget(longStr, 10)
        assertTrue(truncated.startsWith("a".repeat(10)))
        assertTrue(truncated.contains("truncated"))
    }

    @Test
    fun docxXmlExtractor_readsParagraphsAndRespectsMaxChars() {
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

        val capped = AkhmValidators.extractDocxXmlText(xml, maxChars = 10)
        assertTrue(capped.length <= 10)
    }

    @Test
    fun docxXmlExtractor_blocksXxeDoctypeAndEntityDeclarations() {
        val xxeXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body><w:p><w:r><w:t>&xxe;</w:t></w:r></w:p></w:body>
            </w:document>
        """.trimIndent()
        var blocked = false
        try {
            AkhmValidators.extractDocxXmlText(xxeXml)
        } catch (_: SecurityException) {
            blocked = true
        }
        assertTrue("Expected SecurityException for XXE DOCTYPE/ENTITY", blocked)
    }

    @Test
    fun ringBufferLogs_capsSizeAndClearsCleanly() {
        val ring = ArrayDeque<String>()
        for (i in 1..300) {
            AkhmValidators.appendRingLog(ring, "entry-$i", maxEntries = 200)
        }
        assertEquals(200, ring.size)
        assertEquals("entry-101", ring.first())
        assertEquals("entry-300", ring.last())
        ring.clear()
        assertTrue(ring.isEmpty())
    }

    @Test
    fun d3_utf8ByteArrayRoundTrip_preservesEmojiKannadaHindiAndCjk() {
        val samples = listOf(
            "Hello 🚀🔥🎉 world! 👨‍👩‍👧‍👦",
            "ನಮಸ್ಕಾರ ಬೆಂಗಳೂರು",
            "नमस्ते भारत",
            "こんにちは世界 你好世界 안녕하세요",
            "Emoji at boundary: 😀😃😄😁😆😅😂🤣"
        )
        for (s in samples) {
            val bytes = s.toByteArray(StandardCharsets.UTF_8)
            val decoded = String(bytes, StandardCharsets.UTF_8)
            assertEquals(s, decoded)
            assertFalse(decoded.contains('\uFFFD'))
        }
    }

    @Test
    fun d6_budgetTurnsToTokenLimit_dropsOldestWholePairsAndPreservesNewestTurn() {
        val turns = listOf("u1", "a1", "u2", "a2", "u3", "a3", "u4")
        val budgeted = AkhmValidators.budgetTurnsToTokenLimit(
            turns = turns,
            maxPromptTokens = 350,
            measureTokens = { it.size * 100 }
        )
        assertEquals(listOf("u3", "a3", "u4"), budgeted)

        val tinyBudget = AkhmValidators.budgetTurnsToTokenLimit(
            turns = turns,
            maxPromptTokens = 50,
            measureTokens = { it.size * 100 }
        )
        assertEquals(listOf("u4"), tinyBudget)
    }

    @Test
    fun ramFitEstimator_classifiesFitsTightAndTooLarge() {
        val fits = AkhmValidators.estimateRamFit(
            modelSizeBytes = 1_200L * 1024L * 1024L,
            availRamMb = 4000L,
            lowMemThresholdMb = 300L
        )
        assertEquals(RamFitLabel.FITS, fits.label)

        val tight = AkhmValidators.estimateRamFit(
            modelSizeBytes = 2_800L * 1024L * 1024L,
            availRamMb = 4000L,
            lowMemThresholdMb = 300L
        )
        assertEquals(RamFitLabel.TIGHT, tight.label)

        val tooLarge = AkhmValidators.estimateRamFit(
            modelSizeBytes = 5_000L * 1024L * 1024L,
            availRamMb = 4000L,
            lowMemThresholdMb = 300L
        )
        assertEquals(RamFitLabel.TOO_LARGE, tooLarge.label)
    }

    @Test
    fun loggerRedaction_stripsBearerBasicTokenHfAndCrlf() {
        val raw = "HTTP 401 Authorization: Bearer hf_AbCdEfGhIjKlMnOpQrStUvWxYz123456\r\nNextLine Basic dXNlcjpwYXNz Token secret123456"
        val sanitized = AkhmLogger.sanitizeLogMessage(raw)
        assertFalse(sanitized.contains("hf_AbCdEf"))
        assertFalse(sanitized.contains("dXNlcjpwYXNz"))
        assertFalse(sanitized.contains("secret123456"))
        assertFalse(sanitized.contains("\r"))
        assertFalse(sanitized.contains("\n"))
        assertTrue(sanitized.contains("[REDACTED]"))
    }
}
