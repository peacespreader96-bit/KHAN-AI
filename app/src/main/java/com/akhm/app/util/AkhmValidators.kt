package com.akhm.app.util

import com.akhm.app.data.models.AdaptiveBudget
import com.akhm.app.data.models.RamFitEstimate
import com.akhm.app.data.models.RamFitLabel
import com.akhm.app.data.models.ThinkSplit
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

object AkhmValidators {
    private val GGUF_MAGIC = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())
    const val MEDIA_MARKER = "<__media__>"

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

    private fun stripStrayThinkTags(s: String): String {
        var out = s
            .replace("<no_think>", "")
            .replace("</no_think>", "")
            .replace("/no_think", "")
            .replace("/think", "")
        for ((open, close) in THINK_TAG_PAIRS) {
            out = out.replace(open, "").replace(close, "")
        }
        return out.trim()
    }

    fun splitThinkingBlocks(raw: String, expectOpenThink: Boolean = false): ThinkSplit {
        val cleaned = raw.replace("<no_think>", "").replace("</no_think>", "")

        for ((open, close) in THINK_TAG_PAIRS) {
            val start = cleaned.indexOf(open)
            if (start != -1) {
                val end = cleaned.indexOf(close, start + open.length)
                return if (end != -1) {
                    val thought = stripStrayThinkTags(cleaned.substring(start + open.length, end))
                    val answer = stripStrayThinkTags(cleaned.substring(0, start) + cleaned.substring(end + close.length))
                    ThinkSplit(thought, answer)
                } else {
                    val thought = stripStrayThinkTags(cleaned.substring(start + open.length))
                    val answer = stripStrayThinkTags(cleaned.substring(0, start))
                    ThinkSplit(thought, answer)
                }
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
        val sb = StringBuilder()
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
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
