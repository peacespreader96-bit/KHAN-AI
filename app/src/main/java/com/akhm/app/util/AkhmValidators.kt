package com.akhm.app.util

import com.akhm.app.data.models.ThinkSplit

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

    fun appendRingLog(ring: ArrayDeque<String>, entry: String, maxEntries: Int = 250) {
        while (ring.size >= maxEntries) {
            ring.removeFirst()
        }
        ring.addLast(entry)
    }

    fun truncateToCharBudget(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        return text.take(maxChars) + "\n...[truncated to fit context budget]"
    }

    /**
     * Drops whole oldest turns when the formatted prompt exceeds maxPromptTokens,
     * always preserving the newest user turn.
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
            val dropCount = if (current.size > 2) 2 else 1
            current = current.drop(dropCount)
        }
        return current
    }
}
