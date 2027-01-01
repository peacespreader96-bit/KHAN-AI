package com.akhm.app.util

import com.akhm.app.data.models.AdaptiveBudget
import com.akhm.app.data.models.RamFitEstimate
import com.akhm.app.data.models.RamFitLabel
import com.akhm.app.data.models.ThinkSplit
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory

/**
 * O(1)-amortized incremental UTF-8 stream decoder that cleanly handles multi-byte codepoints
 * (emoji, Kannada, Hindi, CJK) split across arbitrary chunk boundaries without O(N^2) re-decoding.
 */
class IncrementalUtf8Decoder(initialCapacity: Int = 256) {
    private val decoder: CharsetDecoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pendingBytes = ByteArray(0)
    private val out = StringBuilder(initialCapacity)
    private var charBuf = CharBuffer.allocate(256)

    fun append(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        val combined = if (pendingBytes.isEmpty()) {
            chunk
        } else {
            ByteArray(pendingBytes.size + chunk.size).also {
                System.arraycopy(pendingBytes, 0, it, 0, pendingBytes.size)
                System.arraycopy(chunk, 0, it, pendingBytes.size, chunk.size)
            }
        }
        val inBuf = ByteBuffer.wrap(combined)
        if (charBuf.capacity() < combined.size + 4) {
            charBuf = CharBuffer.allocate((combined.size + 4).coerceAtLeast(256))
        }
        while (inBuf.hasRemaining()) {
            charBuf.clear()
            val res = decoder.decode(inBuf, charBuf, false)
            charBuf.flip()
            if (charBuf.hasRemaining()) {
                out.append(charBuf)
            }
            if (res.isUnderflow) break
        }
        pendingBytes = if (inBuf.hasRemaining()) {
            ByteArray(inBuf.remaining()).also { inBuf.get(it) }
        } else {
            ByteArray(0)
        }
    }

    fun finish(): String {
        val inBuf = ByteBuffer.wrap(pendingBytes)
        charBuf.clear()
        decoder.decode(inBuf, charBuf, true)
        charBuf.flip()
        if (charBuf.hasRemaining()) out.append(charBuf)
        charBuf.clear()
        decoder.flush(charBuf)
        charBuf.flip()
        if (charBuf.hasRemaining()) out.append(charBuf)
        pendingBytes = ByteArray(0)
        return out.toString()
    }

    fun currentText(): String = out.toString()

    val charLength: Int get() = out.length
}

object AkhmValidators {
    private val GGUF_MAGIC = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())
    const val MEDIA_MARKER = "<__media__>"

    private val SAFE_FILENAME_CHARS = Regex("[^a-zA-Z0-9._-]")
    private val STANDALONE_THINK_CMD = Regex("(?<=^|[\\s>])/(?:no_)?think(?=$|[\\s<.,!?:;])")
    private val DOCTYPE_OR_ENTITY = Regex("<!\\s*(?:DOCTYPE|ENTITY)\\b", RegexOption.IGNORE_CASE)

    private val THINK_TAG_PAIRS = listOf(
        "<think>" to "</think>",
        "[THINK]" to "[/THINK]",
        "<|channel>thought" to "<channel|>",
        "<thought>" to "</thought>",
        "<|begin_of_thought|>" to "<|end_of_thought|>"
    )

    fun validateGgufMagic(header: ByteArray): Boolean {
        if (header.size < 4) return false
        for (i in 0..3) {
            if (header[i] != GGUF_MAGIC[i]) return false
        }
        return true
    }

    fun isSafeZipPath(entryName: String): Boolean {
        if (entryName.isBlank()) return false
        if (entryName.startsWith("/") || entryName.startsWith("\\")) return false
        val normalized = entryName.replace('\\', '/')
        return normalized.split('/').none { it == ".." }
    }

    /**
     * Sanitizes an untrusted model filename so it can never escape `filesDir/models` via `.` or `..`
     * or empty/hidden names.
     */
    fun sanitizeModelFileName(rawName: String): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\').trim()
        var safe = base.replace(SAFE_FILENAME_CHARS, "_").trimStart('.')
        while (safe.contains("..")) {
            safe = safe.replace("..", "_")
        }
        if (safe.isBlank() || safe == "." || safe == "..") {
            safe = "model_${System.currentTimeMillis()}.gguf"
        }
        return safe.take(120)
    }

    fun sanitizeMediaMarkers(text: String): String {
        return text.replace(MEDIA_MARKER, "").trim()
    }

    fun computeInSampleSize(srcWidth: Int, srcHeight: Int, reqMaxEdge: Int): Int {
        var inSampleSize = 1
        val maxDim = maxOf(srcWidth, srcHeight)
        if (maxDim > reqMaxEdge && reqMaxEdge > 0) {
            while ((maxDim / (inSampleSize * 2)) >= reqMaxEdge) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
    }

    internal fun stripStrayThinkTags(s: String): String {
        if (s.indexOf('<') == -1 && s.indexOf('[') == -1 && s.indexOf('/') == -1) {
            return s.trim()
        }
        var out = s
            .replace("<no_think>", "")
            .replace("</no_think>", "")
        if (out.indexOf('/') != -1) {
            out = out.replace(STANDALONE_THINK_CMD, "")
        }
        if (out.indexOf('<') != -1 || out.indexOf('[') != -1) {
            for ((open, close) in THINK_TAG_PAIRS) {
                if (out.contains(open)) out = out.replace(open, "")
                if (out.contains(close)) out = out.replace(close, "")
            }
        }
        return out.trim()
    }

    fun splitThinkingBlocks(raw: String, expectOpenThink: Boolean = false): ThinkSplit {
        // Fast path: plain text with no think tag delimiters and not template-opened
        if (!expectOpenThink && raw.indexOf('<') == -1 && raw.indexOf('[') == -1 && raw.indexOf('/') == -1) {
            return ThinkSplit("", raw.trim())
        }

        val cleaned = if (raw.contains("<no_think>") || raw.contains("</no_think>")) {
            raw.replace("<no_think>", "").replace("</no_think>", "")
        } else {
            raw
        }

        for ((open, close) in THINK_TAG_PAIRS) {
            val firstStart = cleaned.indexOf(open)
            if (firstStart != -1) {
                val thoughts = StringBuilder()
                val answers = StringBuilder()
                var cursor = 0
                var start = firstStart
                while (start != -1) {
                    if (start > cursor) {
                        answers.append(cleaned, cursor, start)
                    }
                    val end = cleaned.indexOf(close, start + open.length)
                    if (end != -1) {
                        if (thoughts.isNotEmpty()) thoughts.append("\n\n")
                        thoughts.append(cleaned, start + open.length, end)
                        cursor = end + close.length
                        start = cleaned.indexOf(open, cursor)
                    } else {
                        if (thoughts.isNotEmpty()) thoughts.append("\n\n")
                        thoughts.append(cleaned, start + open.length, cleaned.length)
                        cursor = cleaned.length
                        break
                    }
                }
                if (cursor < cleaned.length) {
                    answers.append(cleaned, cursor, cleaned.length)
                }
                return ThinkSplit(
                    thinking = stripStrayThinkTags(thoughts.toString()),
                    answer = stripStrayThinkTags(answers.toString())
                )
            }
        }

        for ((_, close) in THINK_TAG_PAIRS) {
            val closeOnly = cleaned.indexOf(close)
            if (closeOnly != -1) {
                val thought = stripStrayThinkTags(cleaned.substring(0, closeOnly))
                val answer = stripStrayThinkTags(cleaned.substring(closeOnly + close.length))
                return ThinkSplit(thought, answer)
            }
        }

        if (expectOpenThink && cleaned.isNotBlank()) {
            return ThinkSplit(stripStrayThinkTags(cleaned), "")
        }

        return ThinkSplit("", stripStrayThinkTags(cleaned))
    }

    fun selectBigCoreCount(cpuMaxFreqsKhz: List<Long>): Int {
        val valid = cpuMaxFreqsKhz.filter { it > 0L }
        if (valid.isEmpty()) return 2
        val maxFreq = valid.max()
        val threshold = (maxFreq * 85L) / 100L
        return valid.count { it >= threshold }.coerceIn(1, 4)
    }

    fun effectiveThermalLevel(thermalStatus: Int, thermalHeadroom: Float): Int {
        val headroomLevel = when {
            thermalHeadroom.isNaN() || thermalHeadroom <= 0f -> 0
            thermalHeadroom >= 1.00f -> 3
            thermalHeadroom >= 0.95f -> 2
            thermalHeadroom >= 0.85f -> 1
            else -> 0
        }
        return maxOf(thermalStatus, headroomLevel)
    }

    fun computeAdaptiveBudget(
        bigCores: Int,
        totalCores: Int,
        thermalStatus: Int,
        availRamMb: Long,
        lowMemThresholdMb: Long,
        requestedCtx: Int,
        requestedKvQ8: Boolean = false,
        thermalHeadroom: Float = Float.NaN
    ): AdaptiveBudget {
        val safeBig = bigCores.coerceIn(1, 4)
        val safeTotal = totalCores.coerceAtLeast(safeBig)
        val effectiveThermal = effectiveThermalLevel(thermalStatus, thermalHeadroom)

        val (genT, batchT) = when {
            effectiveThermal <= 1 -> safeBig to safeTotal.coerceIn(safeBig, 8)
            effectiveThermal == 2 -> (safeBig - 1).coerceAtLeast(2).coerceAtMost(safeBig) to
                (safeTotal / 2).coerceIn(safeBig, 4)
            effectiveThermal == 3 -> 2.coerceAtMost(safeBig) to 2
            else -> 1 to 2
        }

        val headroomMb = (availRamMb - lowMemThresholdMb).coerceAtLeast(0L)
        val maxSafeCtx = when {
            headroomMb < 350L -> 1024
            headroomMb < 750L -> 2048
            else -> requestedCtx
        }
        val finalCtx = requestedCtx.coerceIn(512, maxSafeCtx.coerceAtLeast(512))
        val useKvQ8 = requestedKvQ8 || finalCtx > 4096 || headroomMb < 1000L

        val reasons = mutableListOf<String>()
        if (finalCtx < requestedCtx) {
            reasons.add("Context Length reduced from $requestedCtx to $finalCtx (low memory headroom: ${headroomMb} MB)")
        }
        if (useKvQ8 && !requestedKvQ8) {
            reasons.add("KV Cache set to Q8_0 (${if (finalCtx > 4096) "context > 4096" else "memory headroom < 1000 MB"})")
        }
        if (effectiveThermal >= 2) {
            reasons.add("CPU threads stepped down for thermal protection")
        }
        return AdaptiveBudget(
            genThreads = genT,
            batchThreads = batchT,
            safeCtx = finalCtx,
            useKvQ8 = useKvQ8,
            notice = reasons.joinToString(" • ")
        )
    }

    /**
     * Estimates total RAM required for weights + optional mmproj + KV cache + compute buffers.
     * Labeled as an estimate; calibrate against measured PSS on target phones.
     */
    fun estimateRamFit(
        modelSizeBytes: Long,
        mmprojSizeBytes: Long = 0L,
        nCtx: Int = 4096,
        kvQ8: Boolean = false,
        availRamMb: Long,
        lowMemThresholdMb: Long
    ): RamFitEstimate {
        val weightsMb = (modelSizeBytes / (1024L * 1024L)).coerceAtLeast(1L)
        val mmprojMb = (mmprojSizeBytes / (1024L * 1024L)).coerceAtLeast(0L)
        // Heuristic KV + compute overhead: ~0.06 MB/tok for F16 KV, ~0.032 MB/tok for Q8_0 KV, + 220 MB compute/runtime
        val kvMb = ((nCtx.toLong() * (if (kvQ8) 32L else 60L)) / 1000L).coerceAtLeast(32L)
        val computeMb = 220L + if (mmprojMb > 0L) 160L else 0L
        val totalEst = weightsMb + mmprojMb + kvMb + computeMb
        val headroom = (availRamMb - lowMemThresholdMb).coerceAtLeast(0L)
        val label = when {
            headroom <= 0L -> RamFitLabel.TOO_LARGE
            totalEst <= (headroom * 75L) / 100L -> RamFitLabel.FITS
            totalEst <= headroom -> RamFitLabel.TIGHT
            else -> RamFitLabel.TOO_LARGE
        }
        return RamFitEstimate(totalEstimatedMb = totalEst, availableHeadroomMb = headroom, label = label)
    }

    fun appendRingLog(ring: ArrayDeque<String>, entry: String, maxEntries: Int = 250) {
        while (ring.size >= maxEntries) {
            ring.removeFirst()
        }
        ring.addLast(entry)
    }

    fun extractDocxXmlText(xmlContent: String, maxChars: Int = 24_000): String {
        if (DOCTYPE_OR_ENTITY.containsMatchIn(xmlContent)) {
            throw SecurityException("Blocked unsafe XML containing DOCTYPE or ENTITY declaration.")
        }
        val sb = StringBuilder()
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val handler = object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = if (!localName.isNullOrEmpty()) localName else qName?.substringAfter(':') ?: ""
                if (tag == "p" && sb.isNotEmpty() && sb.last() != '\n') {
                    sb.append('\n')
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (sb.length < maxChars) {
                    val remaining = maxChars - sb.length
                    sb.append(ch, start, length.coerceAtMost(remaining))
                }
            }
        }
        factory.newSAXParser().parse(InputSource(StringReader(xmlContent)), handler)
        return sb.toString().trim().take(maxChars)
    }

    fun truncateToCharBudget(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        return text.take(maxChars) + "\n...[truncated to fit context budget]"
    }

    /**
     * D6: Drops whole oldest user+assistant message pairs when the formatted prompt exceeds maxTokens,
     * always preserving system instructions and the newest user turn.
     */
    fun <T> budgetTurnsToTokenLimit(
        turns: List<T>,
        maxPromptTokens: Int,
        measureTokens: (List<T>) -> Int
    ): List<T> {
        if (turns.size <= 1) return turns
        var current = turns
        while (current.size > 1) {
            val tokCount = measureTokens(current)
            if (tokCount <= 0 || tokCount <= maxPromptTokens) break
            val dropCount = if (current.size >= 3) 2 else 1
            current = current.drop(dropCount)
        }
        return current
    }
}
