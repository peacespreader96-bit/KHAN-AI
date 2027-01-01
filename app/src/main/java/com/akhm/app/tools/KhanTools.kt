package com.akhm.app.tools

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import com.akhm.app.util.AkhmValidators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class KhanToolConfig(
    val calculator: Boolean = true,
    val dateTime: Boolean = true,
    val deviceInfo: Boolean = false,
    val knowledgeBase: Boolean = true,
    val webSearch: Boolean = false,      // OFF by default (online, Wi-Fi badge)
    val readWebPage: Boolean = false     // OFF by default (online, Wi-Fi badge)
) {
    fun enabledCount(): Int {
        var c = 0
        if (calculator) c++
        if (dateTime) c++
        if (deviceInfo) c++
        if (knowledgeBase) c++
        if (webSearch) c++
        if (readWebPage) c++
        return c
    }

    fun anyEnabled(): Boolean = enabledCount() > 0
}

data class ParsedToolCall(
    val name: String,
    val arguments: Map<String, String>
)

data class ToolExecutionResult(
    val toolName: String,
    val output: String,
    val isUntrustedExternal: Boolean = false
)

object KhanTools {
    const val MAX_TOOL_ROUNDS = 3
    const val MAX_CALLS_PER_ROUND = 3
    private const val MAX_EXPR_LEN = 256
    private const val MAX_EXPR_DEPTH = 32
    private const val MAX_EXPONENT_ABS = 1000.0
    private const val MAX_REDIRECTS = 3
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val MAX_SEARCH_HTML_BYTES = 128 * 1024
    private const val MAX_PAGE_RAW_BYTES = 64 * 1024
    private const val MAX_PAGE_TEXT_CHARS = 16_384

    // Compact system prompt addition (<180 tokens) so local 1B-7B models stay fast
    fun buildToolsSystemPrompt(cfg: KhanToolConfig): String {
        if (!cfg.anyEnabled()) return ""
        val sb = StringBuilder()
        sb.append("You have optional tools. Call a tool ONLY when needed by outputting:\n")
        sb.append("<tool_call>{\"name\":\"tool_name\",\"arguments\":{...}}</tool_call>\n")
        sb.append("Available tools:\n")
        if (cfg.calculator) sb.append("- calculator(expression: string): exact math (+-*/%^() sqrt sin cos log ln abs)\n")
        if (cfg.dateTime) sb.append("- datetime(): local date, time, day, timezone\n")
        if (cfg.deviceInfo) sb.append("- device_info(): phone RAM, CPU cores, storage\n")
        if (cfg.knowledgeBase) sb.append("- local_kb_search(query: string): search attached documents\n")
        if (cfg.webSearch) sb.append("- web_search(query: string): live web search\n")
        if (cfg.readWebPage) sb.append("- read_webpage(url: string): read text from an https URL\n")
        return sb.toString().trim()
    }

    // ---- Multi-Format Tolerant Tool Call Parser ----

    private val THINK_BLOCK_RE = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
    private val TOOL_CALL_JSON_RE = Regex("<tool_call>\\s*(?:```(?:json)?\\s*)?(\\{[\\s\\S]*?\\})(?:\\s*```)?\\s*</tool_call>", RegexOption.IGNORE_CASE)
    private val TOOL_CALL_XML_RE = Regex("<tool_call>\\s*<function=([a-zA-Z0-9_]+)>([\\s\\S]*?)</function>\\s*</tool_call>", RegexOption.IGNORE_CASE)
    private val XML_PARAM_RE = Regex("<parameter=([a-zA-Z0-9_]+)>([\\s\\S]*?)</parameter>", RegexOption.IGNORE_CASE)
    private val LLAMA_PY_RE = Regex("<\\|python_tag\\|>\\s*(\\{[\\s\\S]*?\\})")

    private val KNOWN_TOOLS = setOf(
        "calculator", "datetime", "device_info", "local_kb_search", "web_search", "read_webpage"
    )

    fun parseToolCalls(rawAssistantOutput: String): List<ParsedToolCall> {
        // Strip thinking blocks so hypothetical tool mentions inside reasoning never execute
        val cleaned = THINK_BLOCK_RE.replace(rawAssistantOutput, "").trim()
        if (cleaned.isEmpty()) return emptyList()

        val out = ArrayList<ParsedToolCall>()

        // 1. Standard <tool_call>{...}</tool_call>
        for (m in TOOL_CALL_JSON_RE.findAll(cleaned)) {
            parseJsonToolCall(m.groupValues[1])?.let { out.add(it) }
            if (out.size >= MAX_CALLS_PER_ROUND) return out
        }
        if (out.isNotEmpty()) return out

        // 2. Qwen3-Coder / Qwen3.5 XML format
        for (m in TOOL_CALL_XML_RE.findAll(cleaned)) {
            val fn = m.groupValues[1].trim().lowercase(Locale.US)
            if (fn in KNOWN_TOOLS) {
                val args = LinkedHashMap<String, String>()
                for (pm in XML_PARAM_RE.findAll(m.groupValues[2])) {
                    args[pm.groupValues[1].trim()] = pm.groupValues[2].trim()
                }
                out.add(ParsedToolCall(fn, args))
                if (out.size >= MAX_CALLS_PER_ROUND) return out
            }
        }
        if (out.isNotEmpty()) return out

        // 3. Llama 3.2 <|python_tag|>{...}
        for (m in LLAMA_PY_RE.findAll(cleaned)) {
            parseJsonToolCall(m.groupValues[1])?.let { out.add(it) }
            if (out.size >= MAX_CALLS_PER_ROUND) return out
        }
        if (out.isNotEmpty()) return out

        // 4. Bare JSON object when entire output is a single tool call
        if (cleaned.startsWith("{") && cleaned.endsWith("}")) {
            parseJsonToolCall(cleaned)?.let { out.add(it) }
        }
        return out
    }

    private fun parseJsonToolCall(jsonStr: String): ParsedToolCall? {
        return try {
            val obj = JSONObject(jsonStr)
            val name = obj.optString("name", "").trim().lowercase(Locale.US)
            if (name !in KNOWN_TOOLS) return null
            val argsMap = LinkedHashMap<String, String>()
            val rawArgs = obj.opt("arguments") ?: obj.opt("parameters")
            val argsObj = when (rawArgs) {
                is JSONObject -> rawArgs
                is String -> if (rawArgs.trim().startsWith("{")) JSONObject(rawArgs) else null
                else -> null
            }
            if (argsObj != null) {
                val it = argsObj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    argsMap[k] = argsObj.opt(k)?.toString() ?: ""
                }
            }
            ParsedToolCall(name, argsMap)
        } catch (_: Throwable) {
            null
        }
    }

    // ---- Safe Recursive-Descent Math Evaluator (Zero eval/ScriptEngine) ----

    fun evaluateMath(expression: String): Result<String> {
        val expr = expression.trim()
        if (expr.isEmpty()) return Result.failure(IllegalArgumentException("Empty expression"))
        if (expr.length > MAX_EXPR_LEN) {
            return Result.failure(IllegalArgumentException("Expression exceeds $MAX_EXPR_LEN characters"))
        }
        return try {
            val parser = MathParser(expr)
            val value = parser.parse()
            if (!value.isFinite()) {
                Result.failure(ArithmeticException("Result is not finite (NaN/Infinity)"))
            } else {
                val normalized = if (value == 0.0) 0.0 else value
                val formatted = if (normalized == normalized.toLong().toDouble() && abs(normalized) < 1e15) {
                    normalized.toLong().toString()
                } else {
                    String.format(Locale.US, "%.10g", normalized).trimEnd('0').trimEnd('.')
                }
                Result.success(formatted)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private class MathParser(private val s: String) {
        private var pos = 0
        private var depth = 0

        fun parse(): Double {
            val v = parseExpr()
            skipWs()
            if (pos < s.length) throw IllegalArgumentException("Unexpected character '${s[pos]}' at $pos")
            return v
        }

        private fun enter() {
            if (++depth > MAX_EXPR_DEPTH) throw IllegalArgumentException("Expression nesting exceeds max depth $MAX_EXPR_DEPTH")
        }

        private fun exit() {
            depth--
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        private fun parseExpr(): Double {
            enter()
            try {
                var v = parseTerm()
                while (true) {
                    skipWs()
                    if (pos >= s.length) break
                    v = when (s[pos]) {
                        '+' -> { pos++; v + parseTerm() }
                        '-' -> { pos++; v - parseTerm() }
                        else -> break
                    }
                    if (!v.isFinite()) throw ArithmeticException("Numeric overflow")
                }
                return v
            } finally {
                exit()
            }
        }

        private fun parseTerm(): Double {
            enter()
            try {
                var v = parseUnary()
                while (true) {
                    skipWs()
                    if (pos >= s.length) break
                    v = when (s[pos]) {
                        '*' -> { pos++; v * parseUnary() }
                        '/' -> {
                            pos++
                            val d = parseUnary()
                            if (abs(d) < 1e-300) throw ArithmeticException("Division by zero")
                            v / d
                        }
                        '%' -> {
                            pos++
                            val d = parseUnary()
                            if (abs(d) < 1e-300) throw ArithmeticException("Modulo by zero")
                            v % d
                        }
                        else -> break
                    }
                    if (!v.isFinite()) throw ArithmeticException("Numeric overflow")
                }
                return v
            } finally {
                exit()
            }
        }

        private fun parseUnary(): Double {
            enter()
            try {
                skipWs()
                if (pos < s.length && s[pos] == '+') { pos++; return parseUnary() }
                if (pos < s.length && s[pos] == '-') { pos++; return -parseUnary() }
                return parsePower()
            } finally {
                exit()
            }
        }

        private fun parsePower(): Double {
            enter()
            try {
                val base = parsePrimary()
                skipWs()
                if (pos < s.length && s[pos] == '^') {
                    pos++
                    val exp = parseUnary()
                    if (!exp.isFinite() || abs(exp) > MAX_EXPONENT_ABS) {
                        throw ArithmeticException("Exponent out of safe bounds (|exp| <= ${MAX_EXPONENT_ABS.toInt()})")
                    }
                    if (abs(base) > 1e6 && exp > 2.0) {
                        throw ArithmeticException("Power result exceeds safe bounds")
                    }
                    val res = base.pow(exp)
                    if (!res.isFinite()) throw ArithmeticException("Power overflow or invalid domain")
                    return res
                }
                return base
            } finally {
                exit()
            }
        }

        private fun parsePrimary(): Double {
            enter()
            try {
                skipWs()
                if (pos >= s.length) throw IllegalArgumentException("Unexpected end of expression")
                if (s[pos] == '(') {
                    pos++
                    val v = parseExpr()
                    skipWs()
                    if (pos >= s.length || s[pos] != ')') throw IllegalArgumentException("Missing closing ')'")
                    pos++
                    return v
                }
                if (s[pos].isLetter()) {
                    val start = pos
                    while (pos < s.length && (s[pos].isLetterOrDigit() || s[pos] == '_')) pos++
                    val ident = s.substring(start, pos).lowercase(Locale.US)
                    if (ident == "pi") return Math.PI
                    if (ident == "e") return Math.E
                    skipWs()
                    if (pos >= s.length || s[pos] != '(') throw IllegalArgumentException("Expected '(' after '$ident'")
                    pos++
                    val arg = parseExpr()
                    skipWs()
                    if (pos >= s.length || s[pos] != ')') throw IllegalArgumentException("Missing ')' for '$ident'")
                    pos++
                    val res = when (ident) {
                        "sqrt" -> {
                            if (arg < 0.0) throw ArithmeticException("sqrt of negative number")
                            sqrt(arg)
                        }
                        "sin" -> sin(arg)
                        "cos" -> cos(arg)
                        "log", "log10" -> {
                            if (arg <= 0.0) throw ArithmeticException("log domain error")
                            log10(arg)
                        }
                        "ln" -> {
                            if (arg <= 0.0) throw ArithmeticException("ln domain error")
                            ln(arg)
                        }
                        "abs" -> abs(arg)
                        else -> throw IllegalArgumentException("Unknown function '$ident'")
                    }
                    if (!res.isFinite()) throw ArithmeticException("Non-finite function result")
                    return res
                }
                val start = pos
                var hasDot = false
                while (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) {
                    if (s[pos] == '.') {
                        if (hasDot) throw IllegalArgumentException("Invalid number format")
                        hasDot = true
                    }
                    pos++
                }
                if (pos == start) throw IllegalArgumentException("Unexpected token '${s[pos]}'")
                return s.substring(start, pos).toDouble()
            } finally {
                exit()
            }
        }
    }

    // ---- Lightweight BM25 Local Knowledge Base Search ----

    private val WORD_SPLIT_RE = Regex("[^\\p{L}\\p{N}]+")

    fun searchKnowledgeBase(query: String, documents: List<Pair<String, String>>, topK: Int = 3): String {
        if (documents.isEmpty()) return "No attached documents in this conversation."
        val qTerms = tokenize(query)
        if (qTerms.isEmpty()) return "Query has no searchable terms."

        data class Chunk(val title: String, val text: String, val tokens: List<String>)
        val chunks = ArrayList<Chunk>()
        for ((title, body) in documents) {
            if (body.isBlank()) continue
            var idx = 0
            while (idx < body.length && chunks.size < 256) {
                val end = (idx + 420).coerceAtMost(body.length)
                val slice = body.substring(idx, end).trim()
                if (slice.isNotEmpty()) {
                    chunks.add(Chunk(title, slice, tokenize(slice)))
                }
                if (end >= body.length) break
                idx = (end - 60).coerceAtLeast(idx + 1)
            }
        }
        if (chunks.isEmpty()) return "Attached documents are empty."

        val n = chunks.size.toDouble()
        val avgDl = chunks.sumOf { it.tokens.size }.toDouble() / n
        val df = HashMap<String, Int>()
        for (qt in qTerms.toSet()) {
            df[qt] = chunks.count { qt in it.tokens }
        }

        val k1 = 1.2
        val b = 0.75
        val scored = chunks.map { ch ->
            val dl = ch.tokens.size.toDouble().coerceAtLeast(1.0)
            var score = 0.0
            for (qt in qTerms.toSet()) {
                val tf = ch.tokens.count { it == qt }.toDouble()
                if (tf > 0.0) {
                    val d = (df[qt] ?: 0).toDouble()
                    val idf = ln(((n - d + 0.5) / (d + 0.5)) + 1.0)
                    score += idf * (tf * (k1 + 1.0)) / (tf + k1 * (1.0 - b + b * dl / avgDl))
                }
            }
            ch to score
        }.filter { it.second > 0.0 }
            .sortedByDescending { it.second }
            .take(topK)

        if (scored.isEmpty()) return "No matching passages found in attached documents."
        return scored.joinToString("\n---\n") { (ch, _) ->
            "[${ch.title}] ${ch.text}"
        }.take(2000)
    }

    private fun tokenize(text: String): List<String> =
        WORD_SPLIT_RE.split(text.lowercase(Locale.US)).filter { it.length >= 2 }

    // ---- SSRF-Safe Public URL Validator (for Read Web Page & Web Search) ----

    fun validatePublicHttpsUrl(
        rawUrl: String,
        resolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }
    ): Result<URI> {
        val trimmed = rawUrl.trim()
        val uri = try {
            URI(trimmed)
        } catch (t: Throwable) {
            return Result.failure(IllegalArgumentException("Malformed URL"))
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return Result.failure(SecurityException("Only HTTPS URLs are permitted"))
        }
        if (!uri.userInfo.isNullOrEmpty()) {
            return Result.failure(SecurityException("URLs with embedded credentials are blocked"))
        }
        val port = uri.port
        if (port != -1 && port != 443) {
            return Result.failure(SecurityException("Only standard HTTPS port 443 is permitted"))
        }
        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.') ?: return Result.failure(IllegalArgumentException("Missing host"))
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") ||
            host == "metadata.google.internal" || host == "metadata.goog"
        ) {
            return Result.failure(SecurityException("Blocked internal hostname: $host"))
        }
        val addrs = try {
            resolver(host)
        } catch (t: Throwable) {
            return Result.failure(IllegalArgumentException("DNS resolution failed for $host"))
        }
        if (addrs.isEmpty()) return Result.failure(IllegalArgumentException("No DNS records for $host"))
        for (addr in addrs) {
            if (isBlockedSsrfAddress(addr)) {
                return Result.failure(SecurityException("Blocked private/internal IP destination"))
            }
        }
        return Result.success(uri)
    }

    fun isBlockedSsrfAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) return true
        val bytes = addr.address
        if (addr is Inet4Address && bytes.size == 4) {
            return isBlockedIpv4Bytes(bytes[0].toInt() and 0xFF, bytes[1].toInt() and 0xFF)
        }
        if (addr is Inet6Address && bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            // IPv6 ULA fc00::/7
            if ((b0 and 0xFE) == 0xFC) return true
            // IPv4-mapped IPv6 ::ffff:a.b.c.d
            val isV4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
            if (isV4Mapped) {
                return isBlockedIpv4Bytes(bytes[12].toInt() and 0xFF, bytes[13].toInt() and 0xFF)
            }
        }
        return false
    }

    private fun isBlockedIpv4Bytes(b0: Int, b1: Int): Boolean {
        if (b0 == 0 || b0 == 10 || b0 == 127) return true
        if (b0 == 100 && b1 in 64..127) return true     // CGNAT 100.64.0.0/10
        if (b0 == 169 && b1 == 254) return true         // Link-local / cloud metadata 169.254.0.0/16
        if (b0 == 172 && b1 in 16..31) return true      // RFC1918 172.16.0.0/12
        if (b0 == 192 && b1 == 168) return true         // RFC1918 192.168.0.0/16
        if (b0 >= 224) return true                      // Multicast / Reserved / Broadcast
        return false
    }

    private val SCRIPT_STYLE_RE = Regex("<(script|style|noscript|svg)[^>]*>[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE)
    private val HTML_COMMENT_RE = Regex("<!--[\\s\\S]*?-->")
    private val HTML_TAG_RE = Regex("<[^>]+>")
    private val WS_COLLAPSE_RE = Regex("\\s+")

    fun stripHtmlToPlainText(html: String, maxChars: Int = MAX_PAGE_TEXT_CHARS): String {
        var s = SCRIPT_STYLE_RE.replace(html, " ")
        s = HTML_COMMENT_RE.replace(s, " ")
        s = HTML_TAG_RE.replace(s, " ")
        s = s.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
        s = WS_COLLAPSE_RE.replace(s, " ").trim()
        return if (s.length > maxChars) s.take(maxChars) + "..." else s
    }

    // ---- Tool Execution Dispatcher ----

    suspend fun execute(
        context: Context,
        call: ParsedToolCall,
        config: KhanToolConfig,
        attachedDocs: List<Pair<String, String>>
    ): ToolExecutionResult = withContext(Dispatchers.IO) {
        when (call.name) {
            "calculator" -> {
                if (!config.calculator) return@withContext ToolExecutionResult("calculator", "Calculator tool is disabled.")
                val expr = call.arguments["expression"] ?: call.arguments.values.firstOrNull().orEmpty()
                val res = evaluateMath(expr)
                ToolExecutionResult("calculator", res.getOrElse { "Error: ${it.message}" })
            }
            "datetime" -> {
                if (!config.dateTime) return@withContext ToolExecutionResult("datetime", "Date/Time tool is disabled.")
                val now = ZonedDateTime.now(ZoneId.systemDefault())
                val out = "Date: ${now.format(DateTimeFormatter.ISO_LOCAL_DATE)}, " +
                    "Time: ${now.format(DateTimeFormatter.ofPattern("HH:mm:ss"))}, " +
                    "Day: ${now.dayOfWeek.name}, Timezone: ${now.zone.id}"
                ToolExecutionResult("datetime", out)
            }
            "device_info" -> {
                if (!config.deviceInfo) return@withContext ToolExecutionResult("device_info", "Device info tool is disabled.")
                ToolExecutionResult("device_info", readDeviceInfoSummary(context))
            }
            "local_kb_search" -> {
                if (!config.knowledgeBase) return@withContext ToolExecutionResult("local_kb_search", "Knowledge base tool is disabled.")
                val q = call.arguments["query"] ?: call.arguments.values.firstOrNull().orEmpty()
                ToolExecutionResult("local_kb_search", searchKnowledgeBase(q, attachedDocs))
            }
            "web_search" -> {
                if (!config.webSearch) return@withContext ToolExecutionResult("web_search", "Web search is disabled in Tools.")
                val q = call.arguments["query"] ?: call.arguments.values.firstOrNull().orEmpty()
                ToolExecutionResult("web_search", performWebSearch(q), isUntrustedExternal = true)
            }
            "read_webpage" -> {
                if (!config.readWebPage) return@withContext ToolExecutionResult("read_webpage", "Read web page is disabled in Tools.")
                val url = call.arguments["url"] ?: call.arguments.values.firstOrNull().orEmpty()
                ToolExecutionResult("read_webpage", readPublicWebPage(url), isUntrustedExternal = true)
            }
            else -> ToolExecutionResult(call.name, "Unknown tool: ${call.name}")
        }
    }

    fun readDeviceInfoSummary(context: Context): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val totalGb = mi.totalMem / (1024.0 * 1024.0 * 1024.0)
        val availGb = mi.availMem / (1024.0 * 1024.0 * 1024.0)
        val cores = Runtime.getRuntime().availableProcessors()
        val maxMhz = readMaxCpuMhz()
        val stat = StatFs(context.filesDir.absolutePath)
        val freeStorageGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE
        return String.format(
            Locale.US,
            "Device: %s (%s), RAM: %.1f GB free / %.1f GB total, CPU: %d cores (peak %d MHz), Free storage: %.1f GB",
            Build.MODEL, soc, availGb, totalGb, cores, maxMhz, freeStorageGb
        )
    }

    private fun readMaxCpuMhz(): Int {
        var maxKhz = 0L
        for (i in 0 until 16) {
            try {
                val f = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                if (f.canRead()) {
                    val v = f.readText().trim().toLongOrNull() ?: 0L
                    if (v > maxKhz) maxKhz = v
                }
            } catch (_: Throwable) {
                // SELinux restricted on some OEMs
            }
        }
        return (maxKhz / 1000L).toInt()
    }

    private val DDG_LINK_RE = Regex(
        "<a[^>]+class=['\"]result-link['\"][^>]+href=['\"]([^'\"]+)['\"][^>]*>([\\s\\S]*?)</a>",
        RegexOption.IGNORE_CASE
    )
    private val DDG_SNIPPET_RE = Regex(
        "<td[^>]+class=['\"]result-snippet['\"][^>]*>([\\s\\S]*?)</td>",
        RegexOption.IGNORE_CASE
    )

    private fun performWebSearch(query: String): String {
        val q = query.trim().take(200)
        if (q.isEmpty()) return "Empty search query."
        val encoded = URLEncoder.encode(q, "UTF-8")
        val target = "https://lite.duckduckgo.com/lite/?q=$encoded"
        val check = validatePublicHttpsUrl(target)
        if (check.isFailure) return "Blocked search URL: ${check.exceptionOrNull()?.message}"

        return try {
            val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", "Mozilla/5.0 (Android; Mobile) KHAN-AI/3.5")
            }
            try {
                val code = conn.responseCode
                if (code == 202 || code == 403 || code == 429) {
                    return "Web search temporarily rate-limited (HTTP $code). Try again shortly."
                }
                if (code !in 200..299) return "Web search failed (HTTP $code)."
                val html = readBoundedUtf8(conn, MAX_SEARCH_HTML_BYTES)
                val links = DDG_LINK_RE.findAll(html).take(5).toList()
                val snippets = DDG_SNIPPET_RE.findAll(html).take(5).toList()
                if (links.isEmpty()) return "No web results found for \"$q\"."
                val sb = StringBuilder()
                for (i in links.indices) {
                    val rawHref = links[i].groupValues[1]
                    val href = unwrapDdgRedirect(rawHref)
                    val title = stripHtmlToPlainText(links[i].groupValues[2], 140)
                    val snip = if (i < snippets.size) stripHtmlToPlainText(snippets[i].groupValues[1], 240) else ""
                    sb.append("${i + 1}. $title\n   URL: $href\n")
                    if (snip.isNotEmpty()) sb.append("   $snip\n")
                }
                sb.toString().trim()
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            "Web search error: ${t.message ?: "network error"}"
        }
    }

    private fun unwrapDdgRedirect(href: String): String {
        val idx = href.indexOf("uddg=")
        if (idx < 0) return href
        val start = idx + 5
        val end = href.indexOf('&', start).let { if (it < 0) href.length else it }
        return try {
            URLDecoder.decode(href.substring(start, end), "UTF-8")
        } catch (_: Throwable) {
            href
        }
    }

    private fun readPublicWebPage(rawUrl: String): String {
        var current = rawUrl.trim()
        for (hop in 0..MAX_REDIRECTS) {
            val validated = validatePublicHttpsUrl(current)
            if (validated.isFailure) return "Blocked URL: ${validated.exceptionOrNull()?.message}"
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", "Mozilla/5.0 (Android; Mobile) KHAN-AI/3.5")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")?.trim()
                        ?: return "Redirect without Location header."
                    current = validated.getOrThrow().resolve(loc).toString()
                    continue
                }
                if (code !in 200..299) return "Page fetch failed (HTTP $code)."
                val ct = (conn.contentType ?: "").lowercase(Locale.US)
                if (ct.isNotEmpty() && !ct.contains("text/") && !ct.contains("json") && !ct.contains("xml")) {
                    return "Unsupported non-text content type: $ct"
                }
                val raw = readBoundedUtf8(conn, MAX_PAGE_RAW_BYTES)
                return stripHtmlToPlainText(raw, MAX_PAGE_TEXT_CHARS)
            } catch (t: Throwable) {
                return "Page fetch error: ${t.message ?: "network error"}"
            } finally {
                conn.disconnect()
            }
        }
        return "Too many redirects (max $MAX_REDIRECTS)."
    }

    private fun readBoundedUtf8(conn: HttpURLConnection, maxBytes: Int): String {
        val stream = conn.inputStream ?: return ""
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        stream.use { input ->
            while (total < maxBytes) {
                val toRead = minOf(buf.size, maxBytes - total)
                val n = input.read(buf, 0, toRead)
                if (n <= 0) break
                baos.write(buf, 0, n)
                total += n
            }
        }
        return baos.toString(Charsets.UTF_8.name())
    }
}
