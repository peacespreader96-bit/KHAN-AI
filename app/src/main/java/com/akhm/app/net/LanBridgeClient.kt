package com.akhm.app.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.util.Locale

data class LanBridgeConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val modelId: String = ""
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank()
}

data class LanStreamStats(
    val tokPerSec: Float,
    val latencySec: Float,
    val tokenCount: Int,
    val isEstimated: Boolean
)

/**
 * Free OpenAI-compatible LAN Server Bridge (Ollama, LM Studio, llama-server, ComfyUI proxy).
 * Enforces strict host validation:
 * - Non-LAN hosts MUST use HTTPS.
 * - HTTP is permitted ONLY for verified loopback / RFC1918 / .local LAN hosts.
 * - Redirects are disabled to prevent LAN-to-public downgrade leaks.
 * - Tokens and prompt contents are never logged.
 */
object LanBridgeClient {
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val IMAGE_READ_TIMEOUT_MS = 120_000

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    fun cancelActive() {
        val conn = activeConnection
        activeConnection = null
        if (conn != null) {
            Thread {
                try { conn.disconnect() } catch (_: Throwable) {}
            }.start()
        }
    }

    fun maskToken(token: String): String {
        val t = token.trim()
        if (t.isEmpty()) return ""
        return if (t.length <= 4) "••••" else "••••${t.takeLast(4)}"
    }

    fun validateAndNormalizeBaseUrl(
        rawUrl: String,
        resolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }
    ): Result<String> {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("Server URL is empty"))
        val uri = try {
            URI(trimmed)
        } catch (_: Throwable) {
            return Result.failure(IllegalArgumentException("Malformed server URL"))
        }
        val scheme = uri.scheme?.lowercase(Locale.US)
            ?: return Result.failure(IllegalArgumentException("Missing http:// or https://"))
        if (scheme != "http" && scheme != "https") {
            return Result.failure(SecurityException("Unsupported URL scheme: $scheme"))
        }
        if (!uri.userInfo.isNullOrEmpty()) {
            return Result.failure(SecurityException("Embedded credentials in URL are not allowed"))
        }
        if (!uri.query.isNullOrEmpty()) {
            return Result.failure(SecurityException("Query strings are not allowed in base server URL"))
        }
        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.')
            ?: return Result.failure(IllegalArgumentException("Missing server host"))

        if (scheme == "http") {
            if (!isLanHost(host, resolver)) {
                return Result.failure(SecurityException("HTTPS is required for non-LAN hosts ($host)."))
            }
        }
        val normalized = if (trimmed.endsWith("/v1")) trimmed.dropLast(3) else trimmed
        return Result.success(normalized)
    }

    fun isLanHost(
        host: String,
        resolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }
    ): Boolean {
        val h = host.lowercase(Locale.US).trimEnd('.')
        if (h == "localhost" || h == "127.0.0.1" || h == "::1" || h == "[::1]") return true
        if (h.endsWith(".local")) {
            return try {
                val addrs = resolver(h)
                addrs.isNotEmpty() && addrs.all { isPrivateLanAddress(it) }
            } catch (_: Throwable) {
                false
            }
        }
        // Check literal IPv4 / IPv6
        val ipLiteral = h.removePrefix("[").removeSuffix("]")
        val isLiteralIp = ipLiteral.matches(Regex("^[0-9.]+$")) || ipLiteral.contains(':')
        if (!isLiteralIp) return false
        return try {
            val addr = InetAddress.getByName(ipLiteral)
            isPrivateLanAddress(addr)
        } catch (_: Throwable) {
            false
        }
    }

    private fun isPrivateLanAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress) return true
        val bytes = addr.address
        if (addr is Inet4Address && bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 10 || b0 == 127) return true
            if (b0 == 172 && b1 in 16..31) return true
            if (b0 == 192 && b1 == 168) return true
        }
        if (addr is Inet6Address && bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return true // ULA fc00::/7
        }
        return false
    }

    suspend fun fetchModels(config: LanBridgeConfig): Result<List<String>> = withContext(Dispatchers.IO) {
        val baseRes = validateAndNormalizeBaseUrl(config.baseUrl)
        if (baseRes.isFailure) return@withContext Result.failure(baseRes.exceptionOrNull()!!)
        val endpoint = "${baseRes.getOrThrow()}/v1/models"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = 10_000
            if (config.apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${config.apiKey.trim()}")
            }
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext Result.failure(IllegalStateException(sanitizeHttpError(code)))
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val data = json.optJSONArray("data") ?: JSONArray()
            val models = ArrayList<String>()
            for (i in 0 until data.length()) {
                val id = data.optJSONObject(i)?.optString("id", "").orEmpty()
                if (id.isNotBlank()) models.add(id)
            }
            Result.success(models)
        } catch (t: Throwable) {
            Result.failure(IllegalStateException("LAN connection failed: ${t.javaClass.simpleName}"))
        } finally {
            conn.disconnect()
        }
    }

    suspend fun streamChat(
        config: LanBridgeConfig,
        messages: List<Pair<String, String>>,
        temperature: Float,
        maxTokens: Int,
        onDelta: (String) -> Unit
    ): Result<LanStreamStats> = withContext(Dispatchers.IO) {
        val baseRes = validateAndNormalizeBaseUrl(config.baseUrl)
        if (baseRes.isFailure) return@withContext Result.failure(baseRes.exceptionOrNull()!!)
        val endpoint = "${baseRes.getOrThrow()}/v1/chat/completions"

        val msgArr = JSONArray()
        for ((role, content) in messages) {
            msgArr.put(JSONObject().put("role", role).put("content", content))
        }
        val payload = JSONObject().apply {
            put("model", config.modelId.ifBlank { "default" })
            put("messages", msgArr)
            put("temperature", temperature.toDouble())
            put("max_tokens", maxTokens)
            put("stream", true)
        }

        val startNs = System.nanoTime()
        var firstTokenNs = 0L
        var chunkTokens = 0
        var exactTokens: Int? = null
        var serverTokPerSec: Float? = null

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "text/event-stream")
            if (config.apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${config.apiKey.trim()}")
            }
        }
        activeConnection = conn
        try {
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext Result.failure(IllegalStateException(sanitizeHttpError(code)))
            }
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    val parsed = parseSseLine(line) ?: continue
                    if (parsed.isDone) break
                    if (parsed.deltaText.isNotEmpty()) {
                        if (firstTokenNs == 0L) firstTokenNs = System.nanoTime()
                        chunkTokens++
                        onDelta(parsed.deltaText)
                    }
                    if (parsed.completionTokens != null) exactTokens = parsed.completionTokens
                    if (parsed.predictedPerSec != null) serverTokPerSec = parsed.predictedPerSec
                }
            }
            val endNs = System.nanoTime()
            val totalSec = ((endNs - startNs) / 1e9).toFloat().coerceAtLeast(0.01f)
            val finalTokens = exactTokens ?: chunkTokens.coerceAtLeast(1)
            val genSec = if (firstTokenNs > 0L && endNs > firstTokenNs) {
                ((endNs - firstTokenNs) / 1e9).toFloat()
            } else totalSec
            val tps = serverTokPerSec ?: if (finalTokens > 1 && genSec > 0.01f) {
                (finalTokens - 1) / genSec
            } else {
                finalTokens / totalSec
            }
            Result.success(LanStreamStats(tps, totalSec, finalTokens, isEstimated = exactTokens == null && serverTokPerSec == null))
        } catch (t: Throwable) {
            Result.failure(IllegalStateException("LAN stream interrupted: ${t.javaClass.simpleName}"))
        } finally {
            if (activeConnection === conn) activeConnection = null
            conn.disconnect()
        }
    }

    internal data class SseChunk(
        val deltaText: String = "",
        val isDone: Boolean = false,
        val completionTokens: Int? = null,
        val predictedPerSec: Float? = null
    )

    internal fun parseSseLine(line: String): SseChunk? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith(":")) return null
        if (!trimmed.startsWith("data:")) return null
        val data = trimmed.removePrefix("data:").trim()
        if (data == "[DONE]") return SseChunk(isDone = true)
        return try {
            val obj = JSONObject(data)
            val choices = obj.optJSONArray("choices")
            val sb = StringBuilder()
            if (choices != null && choices.length() > 0) {
                val delta = choices.optJSONObject(0)?.optJSONObject("delta")
                val reasoning = delta?.optString("reasoning_content", "").orEmpty()
                val content = delta?.optString("content", "").orEmpty()
                if (reasoning.isNotEmpty()) sb.append(reasoning)
                if (content.isNotEmpty()) sb.append(content)
            }
            val usage = obj.optJSONObject("usage")
            val compTok = if (usage != null && usage.has("completion_tokens")) usage.optInt("completion_tokens") else null
            val timings = obj.optJSONObject("timings")
            val pps = if (timings != null && timings.has("predicted_per_second")) {
                timings.optDouble("predicted_per_second", 0.0).toFloat().takeIf { it > 0f }
            } else null
            SseChunk(deltaText = sb.toString(), completionTokens = compTok, predictedPerSec = pps)
        } catch (_: Throwable) {
            null
        }
    }

    private fun sanitizeHttpError(code: Int): String = when (code) {
        401, 403 -> "HTTP $code Unauthorized (check LAN API key)"
        404 -> "HTTP 404 Not Found (check server base URL /v1 path)"
        in 500..599 -> "HTTP $code Server Error on LAN host"
        else -> "HTTP $code from LAN server"
    }
}
