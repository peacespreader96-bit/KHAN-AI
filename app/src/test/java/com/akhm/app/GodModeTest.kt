package com.akhm.app

import com.akhm.app.hub.ComputeBackendTag
import com.akhm.app.hub.HubCatalog
import com.akhm.app.hub.HubModality
import com.akhm.app.net.LanBridgeClient
import com.akhm.app.tools.KhanToolConfig
import com.akhm.app.tools.KhanTools
import com.akhm.app.voice.KhanVoiceManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class GodModeTest {

    // ---------------------------------------------------------
    // 1. KhanTools: Safe Math Parser (precedence, bounds, DoS)
    // ---------------------------------------------------------

    @Test
    fun mathParserHandlesPrecedenceAndFunctions() {
        assertEquals("14", KhanTools.evaluateMath("2 + 3 * 4").getOrThrow())
        assertEquals("20", KhanTools.evaluateMath("(2 + 3) * 4").getOrThrow())
        assertEquals("512", KhanTools.evaluateMath("2 ^ 3 ^ 2").getOrThrow()) // right-associative 2^(3^2)
        assertEquals("4", KhanTools.evaluateMath("sqrt(16)").getOrThrow())
        assertEquals("0", KhanTools.evaluateMath("-0.0").getOrThrow())
        assertEquals("5", KhanTools.evaluateMath("abs(-5)").getOrThrow())
    }

    @Test
    fun mathParserBlocksDivisionByZeroOverflowAndDeepNesting() {
        assertTrue(KhanTools.evaluateMath("1 / 0").isFailure)
        assertTrue(KhanTools.evaluateMath("9 ^ 9 ^ 9").isFailure)
        val deep = "(".repeat(40) + "1" + ")".repeat(40)
        assertTrue(KhanTools.evaluateMath(deep).isFailure)
        assertTrue(KhanTools.evaluateMath("").isFailure)
        assertTrue(KhanTools.evaluateMath("1 + foo()").isFailure)
    }

    // ---------------------------------------------------------
    // 2. KhanTools: Multi-Format Tool Call Parser & <think> Strip
    // ---------------------------------------------------------

    @Test
    fun toolCallParserExtractsJsonXmlAndLlamaFormatsAndIgnoresThink() {
        val raw = """
            <think>Let me call calculator {"name":"calculator","arguments":{"expression":"1+1"}}</think>
            <tool_call>{"name": "calculator", "arguments": {"expression": "12 * 12"}}</tool_call>
        """.trimIndent()
        val calls = KhanTools.parseToolCalls(raw)
        assertEquals(1, calls.size)
        assertEquals("calculator", calls[0].name)
        assertEquals("12 * 12", calls[0].arguments["expression"])

        val xmlRaw = """<tool_call><function=datetime><parameter=tz>UTC</parameter></function></tool_call>"""
        val xmlCalls = KhanTools.parseToolCalls(xmlRaw)
        assertEquals(1, xmlCalls.size)
        assertEquals("datetime", xmlCalls[0].name)
        assertEquals("UTC", xmlCalls[0].arguments["tz"])
    }

    @Test
    fun toolConfigCountsEnabledTools() {
        val cfg = KhanToolConfig(
            webSearch = false,
            calculator = true,
            dateTime = true,
            deviceInfo = false,
            knowledgeBase = true,
            readWebPage = false
        )
        assertEquals(3, cfg.enabledCount())
        assertTrue(cfg.anyEnabled())
        assertTrue(KhanTools.buildToolsSystemPrompt(cfg).contains("calculator"))
        assertFalse(KhanTools.buildToolsSystemPrompt(cfg).contains("web_search"))
    }

    // ---------------------------------------------------------
    // 3. KhanTools: Local BM25 Knowledge Base Search
    // ---------------------------------------------------------

    @Test
    fun knowledgeBaseBm25RanksRelevantChunkFirst() {
        val docs = listOf(
            "notes.txt" to "The solar system has eight planets. Mercury is closest to the sun.",
            "architecture.md" to "KHAN-AI uses llama.cpp with KleidiAI kernels and Q4_0 KV cache quantization for fast ARM64 inference."
        )
        val result = KhanTools.searchKnowledgeBase("KleidiAI Q4_0 KV cache", docs)
        assertTrue(result.contains("architecture.md"))
        assertTrue(result.contains("KleidiAI"))
    }

    // ---------------------------------------------------------
    // 4. KhanTools: SSRF & HTML Sanitization
    // ---------------------------------------------------------

    @Test
    fun ssrfValidatorBlocksCleartextPrivateLoopbackMetadataAndIpv6() {
        val dummyResolver: (String) -> Array<InetAddress> = { host ->
            when (host) {
                "public.example" -> arrayOf(InetAddress.getByName("93.184.216.34"))
                "rebind.example" -> arrayOf(InetAddress.getByName("169.254.169.254"))
                "v6local.example" -> arrayOf(InetAddress.getByName("::1"))
                "v4mapped.example" -> arrayOf(InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 127, 0, 0, 1)))
                else -> arrayOf(InetAddress.getByName("10.0.0.1"))
            }
        }
        assertTrue(KhanTools.validatePublicHttpsUrl("https://public.example/page", dummyResolver).isSuccess)
        assertTrue(KhanTools.validatePublicHttpsUrl("http://public.example/page", dummyResolver).isFailure)
        assertTrue(KhanTools.validatePublicHttpsUrl("https://user:pass@public.example/page", dummyResolver).isFailure)
        assertTrue(KhanTools.validatePublicHttpsUrl("https://rebind.example/latest/meta-data", dummyResolver).isFailure)
        assertTrue(KhanTools.validatePublicHttpsUrl("https://v6local.example/", dummyResolver).isFailure)
        assertTrue(KhanTools.validatePublicHttpsUrl("https://v4mapped.example/", dummyResolver).isFailure)
        assertTrue(KhanTools.validatePublicHttpsUrl("https://127.0.0.1/", dummyResolver).isFailure)
    }

    @Test
    fun htmlStripperRemovesScriptsAndStyles() {
        val html = "<html><head><style>body{color:red}</style><script>alert(1)</script></head><body><h1>Hello</h1><p>World &amp; Friends</p></body></html>"
        val clean = KhanTools.stripHtmlToPlainText(html)
        assertFalse(clean.contains("alert"))
        assertFalse(clean.contains("color:red"))
        assertTrue(clean.contains("Hello"))
        assertTrue(clean.contains("World & Friends"))
    }

    // ---------------------------------------------------------
    // 5. LanBridgeClient: URL Policy, Token Masking & SSE Parser
    // ---------------------------------------------------------

    @Test
    fun lanBridgeEnforcesHttpsForPublicAndAllowsLoopbackOrLan() {
        val resolver: (String) -> Array<InetAddress> = { host ->
            when (host) {
                "127.0.0.1", "localhost" -> arrayOf(InetAddress.getByName("127.0.0.1"))
                "192.168.1.50" -> arrayOf(InetAddress.getByName("192.168.1.50"))
                "public.api.com" -> arrayOf(InetAddress.getByName("93.184.216.34"))
                else -> emptyArray()
            }
        }
        assertTrue(LanBridgeClient.validateAndNormalizeBaseUrl("http://127.0.0.1:11434", resolver).isSuccess)
        assertTrue(LanBridgeClient.validateAndNormalizeBaseUrl("https://192.168.1.50:11434/", resolver).isSuccess)
        assertTrue(LanBridgeClient.validateAndNormalizeBaseUrl("https://public.api.com/v1", resolver).isSuccess)
        // Public cleartext HTTP must be rejected!
        assertTrue(LanBridgeClient.validateAndNormalizeBaseUrl("http://public.api.com/v1", resolver).isFailure)
        // Token masking
        assertEquals("••••7890", LanBridgeClient.maskToken("sk-1234567890"))
        assertEquals("••••", LanBridgeClient.maskToken("abc"))
    }

    @Test
    fun lanBridgeSseParserHandlesContentReasoningTimingsAndDone() {
        val done = LanBridgeClient.parseSseLine("data: [DONE]")
        assertNotNull(done)
        assertTrue(done!!.isDone)

        val delta = LanBridgeClient.parseSseLine(
            """data: {"choices":[{"delta":{"content":"Hi","reasoning_content":"Step 1"}}],"timings":{"predicted_per_second":42.5}}"""
        )
        assertNotNull(delta)
        assertEquals("Step 1Hi", delta!!.deltaText)
        assertEquals(42.5f, delta.predictedPerSec ?: 0f, 0.01f)

        assertNull(LanBridgeClient.parseSseLine(": keep-alive comment"))
    }

    // ---------------------------------------------------------
    // 6. HubCatalog: 5 Modalities, RAM Tiering & Backend Filters
    // ---------------------------------------------------------

    @Test
    fun hubCatalogCoversAllFiveModalitiesAndAdaptsToRam() {
        for (mod in HubModality.entries) {
            val entries = HubCatalog.filterEntries(mod, ComputeBackendTag.ALL, "")
            assertTrue("Modality $mod should have curated entries", entries.isNotEmpty())
        }
        val picks4gb = HubCatalog.heroPicksForDevice(HubModality.TEXT, 4)
        val picks12gb = HubCatalog.heroPicksForDevice(HubModality.TEXT, 12)
        assertTrue(picks4gb.isNotEmpty())
        assertTrue(picks12gb.isNotEmpty())
        assertTrue(picks4gb.all { it.minRamGb <= 4 })

        assertEquals(AkhmNative.KV_Q4_0, HubCatalog.recommendedKvModeForRam(4))
        assertEquals(AkhmNative.KV_Q8_0, HubCatalog.recommendedKvModeForRam(8))
        assertEquals(2048, HubCatalog.recommendedContextForRam(4))
    }

    // ---------------------------------------------------------
    // 7. KhanVoiceManager: Speech Sanitization & Sentence Chunker
    // ---------------------------------------------------------

    @Test
    fun voiceManagerSanitizesMarkdownAndChunksSentences() {
        val raw = "<think>secret</think>Here is **bold** `code` and a ```kotlin\nval x = 1\n``` block!"
        val clean = KhanVoiceManager.sanitizeForSpeech(raw)
        assertFalse(clean.contains("secret"))
        assertFalse(clean.contains("**"))
        assertFalse(clean.contains("val x = 1"))
        assertTrue(clean.contains("bold"))

        val buf = StringBuilder("Hello world from KHAN-AI offline voice. How are you doing?")
        val chunk = KhanVoiceManager.extractReadyChunk(buf)
        assertEquals("Hello world from KHAN-AI offline voice.", chunk)
        assertEquals(" How are you doing?", buf.toString())
    }
}
