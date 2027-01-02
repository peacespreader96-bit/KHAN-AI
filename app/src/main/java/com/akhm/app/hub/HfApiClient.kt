package com.akhm.app.hub

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

enum class CompatibilityTier { VERIFIED, LIKELY, UNSUPPORTED }

data class HfModelSummary(
    val repoId: String,
    val downloads: Long,
    val likes: Long,
    val gated: Boolean,
    val tags: List<String>,
    val lastModified: String = ""
)

data class HfRepoDetail(
    val repoId: String,
    val commitSha: String,
    val gated: Boolean,
    val gatedReason: String,
    val license: String,
    val downloads: Long,
    val likes: Long,
    val tags: List<String>,
    val compatibility: CompatibilityTier
)

data class HfRepoFile(
    val remotePath: String,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val isMmproj: Boolean
)

data class HfDownloadableItem(
    val displayName: String,
    val quantLabel: String,
    val shards: List<HfRepoFile>,
    val totalSizeBytes: Long,
    val isMmproj: Boolean,
    val suggestedMmproj: HfRepoFile? = null
)

class HfApiException(val statusCode: Int, override val message: String) : Exception(message)

/**
 * Pure Kotlin/JVM Hugging Face Hub API client using HttpURLConnection + org.json.
 * Supports configurable baseUrl for deterministic unit testing with a local HttpServer.
 */
class HfApiClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 20_000
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://huggingface.co"

        private val SHARD_REGEX = Regex("^(.*)-(\\d{5})-of-(\\d{5})\\.gguf$", RegexOption.IGNORE_CASE)
        private val QUANT_REGEX = Regex(
            "(IQ[1-4]_[A-Z0-9_]+|Q[2-8]_[0-9A-Z_]+|BF16|F16|F32|MXFP4|TQ[12]_0)",
            RegexOption.IGNORE_CASE
        )

        /**
         * Architectures supported by pinned llama.cpp (cc69a1f76b9990880a6cd7e06e0390260d1f74ab).
         */
        val SUPPORTED_ARCHITECTURES = setOf(
            "llama", "llama4", "gemma", "gemma2", "gemma3", "gemma3n", "gemma4",
            "qwen2", "qwen2moe", "qwen2vl", "qwen3", "qwen3moe", "qwen3next", "qwen3vl",
            "qwen35", "qwen35moe", "phi2", "phi3", "phimoe", "mistral", "mistral3",
            "deepseek", "deepseek2", "smollm", "smollm3", "granite", "granitemoe",
            "internlm2", "command-r", "cohere2", "olmo", "olmo2", "starcoder2",
            "falcon", "mpt", "gpt2", "gptj", "gptneox", "bloom", "baichuan",
            "minicpm", "minicpm3", "glm4", "chatglm", "exaone", "lfm2", "mamba", "mamba2", "rwkv6", "rwkv7"
        )

        fun classifyArchitecture(arch: String?): CompatibilityTier {
            val a = arch?.trim()?.lowercase().orEmpty()
            if (a.isEmpty()) return CompatibilityTier.LIKELY
            return if (a in SUPPORTED_ARCHITECTURES) CompatibilityTier.VERIFIED else CompatibilityTier.UNSUPPORTED
        }

        fun classifyFromTags(tags: List<String>, repoId: String): CompatibilityTier {
            val lower = (tags + repoId).map { it.lowercase() }
            if (lower.any { t -> SUPPORTED_ARCHITECTURES.any { arch -> t == arch || t.contains(arch) } }) {
                return CompatibilityTier.VERIFIED
            }
            return CompatibilityTier.LIKELY
        }

        fun extractQuantLabel(fileName: String): String {
            return QUANT_REGEX.find(fileName)?.value?.uppercase() ?: "GGUF"
        }

        /**
         * Parses GGUF v2/v3 binary header bytes to read `general.architecture` if present.
         * Returns null if header is truncated or not a valid GGUF file.
         */
        fun parseGgufGeneralArchitecture(headerBytes: ByteArray): String? {
            if (headerBytes.size < 24) return null
            if (headerBytes[0] != 'G'.code.toByte() || headerBytes[1] != 'G'.code.toByte() ||
                headerBytes[2] != 'U'.code.toByte() || headerBytes[3] != 'F'.code.toByte()
            ) return null

            val buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.position(4)
            val version = buf.int
            if (version < 2 || version > 3) return null
            buf.long // tensor_count
            val kvCount = buf.long.coerceIn(0L, 1024L).toInt()

            fun readString(): String? {
                if (buf.remaining() < 8) return null
                val len = buf.long
                if (len < 0 || len > buf.remaining() || len > 4096) return null
                val arr = ByteArray(len.toInt())
                buf.get(arr)
                return String(arr, StandardCharsets.UTF_8)
            }

            fun skipValue(type: Int): Boolean {
                return when (type) {
                    0, 1, 7 -> { if (buf.remaining() < 1) false else { buf.position(buf.position() + 1); true } }
                    2, 3 -> { if (buf.remaining() < 2) false else { buf.position(buf.position() + 2); true } }
                    4, 5, 6 -> { if (buf.remaining() < 4) false else { buf.position(buf.position() + 4); true } }
                    10, 11, 12 -> { if (buf.remaining() < 8) false else { buf.position(buf.position() + 8); true } }
                    8 -> readString() != null
                    9 -> {
                        if (buf.remaining() < 12) return false
                        val elemType = buf.int
                        val arrLen = buf.long
                        if (arrLen < 0 || arrLen > 100_000) return false
                        for (i in 0 until arrLen.toInt()) {
                            if (!skipValue(elemType)) return false
                        }
                        true
                    }
                    else -> false
                }
            }

            for (i in 0 until kvCount) {
                val key = readString() ?: return null
                if (buf.remaining() < 4) return null
                val valueType = buf.int
                if (key == "general.architecture" && valueType == 8) {
                    return readString()
                }
                if (!skipValue(valueType)) return null
            }
            return null
        }

        /**
         * Filters raw repo tree JSON into grouped downloadable GGUF items (skipping imatrix/LoRA,
         * grouping multi-part shards, and pairing same-repo mmproj files).
         */
        fun parseTreeFiles(jsonBody: String): List<HfDownloadableItem> {
            val arr = JSONArray(jsonBody)
            val allFiles = mutableListOf<HfRepoFile>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("type") != "file") continue
                val path = obj.optString("path", "")
                if (!path.lowercase().endsWith(".gguf")) continue
                val fileName = path.substringAfterLast('/')
                val lowerName = fileName.lowercase()
                if (lowerName.contains("imatrix") || lowerName.contains("lora") || lowerName.contains("adapter")) {
                    continue
                }
                val lfs = obj.optJSONObject("lfs")
                val size = lfs?.optLong("size", 0L)?.takeIf { it > 0L } ?: obj.optLong("size", 0L)
                val sha256 = lfs?.optString("oid", "")?.ifBlank { lfs.optString("sha256", "") } ?: ""
                val isMmproj = lowerName.contains("mmproj")
                allFiles.add(
                    HfRepoFile(
                        remotePath = path,
                        fileName = fileName,
                        sizeBytes = size,
                        sha256 = sha256,
                        isMmproj = isMmproj
                    )
                )
            }

            val mmprojFiles = allFiles.filter { it.isMmproj }.sortedBy { it.sizeBytes }
            val defaultMmproj = mmprojFiles.firstOrNull { it.fileName.lowercase().contains("f16") }
                ?: mmprojFiles.firstOrNull()

            val modelFiles = allFiles.filterNot { it.isMmproj }
            val groupedShards = linkedMapOf<String, MutableList<Pair<Int, HfRepoFile>>>()
            val singleModels = mutableListOf<HfRepoFile>()

            for (f in modelFiles) {
                val m = SHARD_REGEX.matchEntire(f.fileName)
                if (m != null) {
                    val base = m.groupValues[1]
                    val idx = m.groupValues[2].toIntOrNull() ?: 1
                    groupedShards.getOrPut(base) { mutableListOf() }.add(idx to f)
                } else {
                    singleModels.add(f)
                }
            }

            val out = mutableListOf<HfDownloadableItem>()
            for (f in singleModels.sortedBy { it.sizeBytes }) {
                out.add(
                    HfDownloadableItem(
                        displayName = f.fileName,
                        quantLabel = extractQuantLabel(f.fileName),
                        shards = listOf(f),
                        totalSizeBytes = f.sizeBytes,
                        isMmproj = false,
                        suggestedMmproj = defaultMmproj
                    )
                )
            }
            for ((base, shardPairs) in groupedShards) {
                val ordered = shardPairs.sortedBy { it.first }.map { it.second }
                out.add(
                    HfDownloadableItem(
                        displayName = "$base.gguf (${ordered.size} parts)",
                        quantLabel = extractQuantLabel(base),
                        shards = ordered,
                        totalSizeBytes = ordered.sumOf { it.sizeBytes },
                        isMmproj = false,
                        suggestedMmproj = defaultMmproj
                    )
                )
            }
            for (m in mmprojFiles) {
                out.add(
                    HfDownloadableItem(
                        displayName = m.fileName,
                        quantLabel = "MMPROJ",
                        shards = listOf(m),
                        totalSizeBytes = m.sizeBytes,
                        isMmproj = true,
                        suggestedMmproj = null
                    )
                )
            }
            return out
        }

        fun parseSearchResponse(jsonBody: String): List<HfModelSummary> {
            val arr = JSONArray(jsonBody)
            val list = mutableListOf<HfModelSummary>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").ifBlank { obj.optString("modelId", "") }
                if (id.isBlank()) continue
                val tagsArr = obj.optJSONArray("tags")
                val tags = mutableListOf<String>()
                if (tagsArr != null) {
                    for (t in 0 until tagsArr.length()) {
                        tagsArr.optString(t)?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
                    }
                }
                val gatedVal = obj.opt("gated")
                val gated = when (gatedVal) {
                    is Boolean -> gatedVal
                    is String -> gatedVal.equals("auto", ignoreCase = true) || gatedVal.equals("manual", ignoreCase = true)
                    else -> false
                }
                list.add(
                    HfModelSummary(
                        repoId = id,
                        downloads = obj.optLong("downloads", 0L),
                        likes = obj.optLong("likes", 0L),
                        gated = gated,
                        tags = tags,
                        lastModified = obj.optString("lastModified", "")
                    )
                )
            }
            return list
        }

        fun parseRepoDetail(jsonBody: String): HfRepoDetail {
            val obj = JSONObject(jsonBody)
            val id = obj.optString("id", "").ifBlank { obj.optString("modelId", "") }
            val sha = obj.optString("sha", "main").ifBlank { "main" }
            val gatedVal = obj.opt("gated")
            val gated = when (gatedVal) {
                is Boolean -> gatedVal
                is String -> gatedVal.equals("auto", ignoreCase = true) || gatedVal.equals("manual", ignoreCase = true)
                else -> false
            }
            val gatedReason = if (gatedVal is String && gated) gatedVal else ""
            val tagsArr = obj.optJSONArray("tags")
            val tags = mutableListOf<String>()
            var license = "See model card"
            if (tagsArr != null) {
                for (t in 0 until tagsArr.length()) {
                    val tag = tagsArr.optString(t).orEmpty()
                    if (tag.isNotBlank()) {
                        tags.add(tag)
                        if (tag.startsWith("license:")) {
                            license = tag.removePrefix("license:")
                        }
                    }
                }
            }
            val cardData = obj.optJSONObject("cardData")
            if (cardData != null && cardData.has("license")) {
                val cardLic = cardData.optString("license", "")
                if (cardLic.isNotBlank()) license = cardLic
            }
            return HfRepoDetail(
                repoId = id,
                commitSha = sha,
                gated = gated,
                gatedReason = gatedReason,
                license = license,
                downloads = obj.optLong("downloads", 0L),
                likes = obj.optLong("likes", 0L),
                tags = tags,
                compatibility = classifyFromTags(tags, id)
            )
        }
    }

    fun searchGgufModels(query: String, limit: Int = 30, token: String = ""): List<HfModelSummary> {
        val enc = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        val url = "${baseUrl.trimEnd('/')}/api/models?search=$enc&filter=gguf&sort=downloads&direction=-1&limit=$limit"
        val body = httpGetString(url, token)
        return parseSearchResponse(body)
    }

    fun getRepoDetail(repoId: String, token: String = ""): HfRepoDetail {
        val url = "${baseUrl.trimEnd('/')}/api/models/$repoId"
        val body = httpGetString(url, token)
        return parseRepoDetail(body)
    }

    fun listRepoFiles(repoId: String, commitSha: String, token: String = ""): List<HfDownloadableItem> {
        val rev = commitSha.ifBlank { "main" }
        val url = "${baseUrl.trimEnd('/')}/api/models/$repoId/tree/$rev?recursive=true"
        val body = httpGetString(url, token)
        return parseTreeFiles(body)
    }

    fun buildDownloadUrl(repoId: String, commitSha: String, remotePath: String): String {
        val rev = commitSha.ifBlank { "main" }
        val encodedPath = remotePath.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, StandardCharsets.UTF_8.name()).replace("+", "%20")
        }
        return "${baseUrl.trimEnd('/')}/$repoId/resolve/$rev/$encodedPath"
    }

    private fun httpGetString(urlStr: String, token: String, attempt: Int = 0): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "KHAN-AI/3.4 (Android)")
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${token.trim()}")
            }
        }
        try {
            val code = conn.responseCode
            if (code == 429 && attempt < 2) {
                val retryAfterSec = conn.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(1L, 10L) ?: (attempt + 1L) * 2L
                conn.disconnect()
                Thread.sleep(retryAfterSec * 1000L)
                return httpGetString(urlStr, token, attempt + 1)
            }
            if (code == 401 || code == 403) {
                throw HfApiException(
                    code,
                    "Access denied (HTTP $code). This repository may be gated — accept its license on Hugging Face and add a read token."
                )
            }
            if (code == 404) {
                throw HfApiException(code, "Repository or file not found (HTTP 404).")
            }
            if (code !in 200..299) {
                throw HfApiException(code, "Hugging Face request failed (HTTP $code).")
            }
            return BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
