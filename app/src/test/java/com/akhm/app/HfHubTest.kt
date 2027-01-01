package com.akhm.app

import com.akhm.app.hub.CompatibilityTier
import com.akhm.app.hub.DownloadEngine
import com.akhm.app.hub.DownloadResult
import com.akhm.app.hub.HfApiClient
import com.akhm.app.hub.HfApiException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure java.net.ServerSocket HTTP test server (no external dependencies, works on Android JVM test classpath).
 */
private class MiniHttpServer(
    private val handler: (path: String, headers: Map<String, String>) -> MiniResponse
) : AutoCloseable {
    data class MiniResponse(
        val status: Int,
        val statusText: String = "OK",
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0)
    )

    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = serverSocket.localPort
    private val running = AtomicBoolean(true)
    private val thread = Thread {
        while (running.get()) {
            val sock = try {
                serverSocket.accept()
            } catch (_: Exception) {
                break
            }
            try {
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                    val reqLine = reader.readLine() ?: return@use
                    val path = reqLine.split(" ").getOrNull(1) ?: "/"
                    val headers = linkedMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                        }
                    }
                    val resp = handler(path, headers)
                    val out = s.getOutputStream()
                    val sb = StringBuilder()
                    sb.append("HTTP/1.1 ${resp.status} ${resp.statusText}\r\n")
                    sb.append("Content-Length: ${resp.body.size}\r\n")
                    sb.append("Connection: close\r\n")
                    for ((k, v) in resp.headers) {
                        sb.append("$k: $v\r\n")
                    }
                    sb.append("\r\n")
                    out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
                    if (resp.body.isNotEmpty()) {
                        out.write(resp.body)
                    }
                    out.flush()
                }
            } catch (_: Exception) {
            }
        }
    }.apply { isDaemon = true; start() }

    override fun close() {
        running.set(false)
        runCatching { serverSocket.close() }
        runCatching { thread.join(500) }
    }
}

class HfHubTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun makeFakeGgufBytes(totalLen: Int): ByteArray {
        val out = ByteArray(totalLen)
        out[0] = 'G'.code.toByte()
        out[1] = 'G'.code.toByte()
        out[2] = 'U'.code.toByte()
        out[3] = 'F'.code.toByte()
        for (i in 4 until totalLen) {
            out[i] = ((i * 31) and 0xFF).toByte()
        }
        return out
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun buildGgufHeaderWithArch(arch: String): ByteArray {
        val out = ByteArrayOutputStream()
        fun putInt(v: Int) = out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        fun putLong(v: Long) = out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array())
        fun putStr(s: String) {
            val b = s.toByteArray(StandardCharsets.UTF_8)
            putLong(b.size.toLong())
            out.write(b)
        }
        out.write("GGUF".toByteArray(StandardCharsets.US_ASCII))
        putInt(3)
        putLong(0L)
        putLong(1L)
        putStr("general.architecture")
        putInt(8)
        putStr(arch)
        return out.toByteArray()
    }

    @Test
    fun parseTreeFiles_skipsImatrixAndLora_groupsMultiPartShards_andPairsMmproj() {
        val json = """
            [
              {"type":"file","path":"README.md","size":1200},
              {"type":"file","path":"imatrix.gguf","size":500000},
              {"type":"file","path":"lora-adapter.gguf","size":2000000},
              {"type":"file","path":"Qwen3-4B-Q4_K_M.gguf","size":2500000000,"lfs":{"oid":"abc123","size":2500000000}},
              {"type":"file","path":"BigModel-Q4_K_M-00002-of-00002.gguf","size":1200000000,"lfs":{"oid":"s2","size":1200000000}},
              {"type":"file","path":"BigModel-Q4_K_M-00001-of-00002.gguf","size":1500000000,"lfs":{"oid":"s1","size":1500000000}},
              {"type":"file","path":"mmproj-model-f16.gguf","size":350000000,"lfs":{"oid":"mm1","size":350000000}}
            ]
        """.trimIndent()

        val items = HfApiClient.parseTreeFiles(json)
        assertEquals(3, items.size)

        val qwen = items.first { it.displayName == "Qwen3-4B-Q4_K_M.gguf" }
        assertEquals("Q4_K_M", qwen.quantLabel)
        assertEquals(1, qwen.shards.size)
        assertEquals("mmproj-model-f16.gguf", qwen.suggestedMmproj?.fileName)

        val grouped = items.first { it.displayName.contains("2 parts") }
        assertEquals(2, grouped.shards.size)
        assertEquals("BigModel-Q4_K_M-00001-of-00002.gguf", grouped.shards[0].fileName)
        assertEquals("BigModel-Q4_K_M-00002-of-00002.gguf", grouped.shards[1].fileName)
        assertEquals(2700000000L, grouped.totalSizeBytes)
    }

    @Test
    fun parseGgufArchitecture_readsSupportedAndUnsupportedHeaders() {
        val qwenHeader = buildGgufHeaderWithArch("qwen3")
        assertEquals("qwen3", HfApiClient.parseGgufGeneralArchitecture(qwenHeader))
        assertEquals(CompatibilityTier.VERIFIED, HfApiClient.classifyArchitecture("qwen3"))

        val futureHeader = buildGgufHeaderWithArch("hypernet99")
        assertEquals("hypernet99", HfApiClient.parseGgufGeneralArchitecture(futureHeader))
        assertEquals(CompatibilityTier.UNSUPPORTED, HfApiClient.classifyArchitecture("hypernet99"))

        assertNull(HfApiClient.parseGgufGeneralArchitecture("NOTGGUF".toByteArray()))
    }

    @Test
    fun hfApiClient_validatesRepoIdCommitShaAndSameOrigin() {
        assertEquals("Qwen/Qwen3-4B-GGUF", HfApiClient.validateRepoId("Qwen/Qwen3-4B-GGUF"))
        assertEquals("main", HfApiClient.validateCommitSha("main"))
        assertEquals("cc69a1f76b99", HfApiClient.validateCommitSha("cc69a1f76b99"))

        var badRepoCaught = false
        try {
            HfApiClient.validateRepoId("../evil/repo")
        } catch (_: IllegalArgumentException) {
            badRepoCaught = true
        }
        assertTrue(badRepoCaught)

        var badShaCaught = false
        try {
            HfApiClient.validateCommitSha("main/../../secret")
        } catch (_: IllegalArgumentException) {
            badShaCaught = true
        }
        assertTrue(badShaCaught)

        assertTrue(HfApiClient.isSameOrigin(URL("https://huggingface.co/a"), URL("https://huggingface.co:443/b")))
        assertFalse(HfApiClient.isSameOrigin(URL("https://huggingface.co/a"), URL("https://cdn.huggingface.co/b")))
        assertFalse(HfApiClient.isSameOrigin(URL("https://huggingface.co/a"), URL("http://huggingface.co/b")))
        assertFalse(HfApiClient.isSameOrigin(URL("http://127.0.0.1:8080/a"), URL("http://127.0.0.1:8081/b")))
    }

    @Test
    fun downloadEngine_resumesOn206PartialContent_andVerifiesSha256() {
        val payload = makeFakeGgufBytes(16_384)
        val sha = sha256Hex(payload)
        MiniHttpServer { _, headers ->
            val range = headers["range"]
            if (range != null && range.startsWith("bytes=")) {
                val start = range.removePrefix("bytes=").substringBefore('-').toInt()
                val slice = payload.copyOfRange(start, payload.size)
                MiniHttpServer.MiniResponse(
                    status = 206,
                    statusText = "Partial Content",
                    headers = mapOf("Content-Range" to "bytes $start-${payload.size - 1}/${payload.size}"),
                    body = slice
                )
            } else {
                MiniHttpServer.MiniResponse(200, "OK", body = payload)
            }
        }.use { server ->
            val part = File(tempFolder.root, "model.gguf.part")
            val dest = File(tempFolder.root, "model.gguf")
            part.writeBytes(payload.copyOfRange(0, 4096))

            val res = DownloadEngine.downloadFile(
                url = "http://127.0.0.1:${server.port}/model.gguf",
                partFile = part,
                destFile = dest,
                expectedSize = payload.size.toLong(),
                expectedSha256 = sha,
                checkStorage = false
            )
            assertTrue("Expected Success, got $res", res is DownloadResult.Success)
            assertFalse(part.exists())
            assertTrue(dest.exists())
            assertArrayEquals(payload, dest.readBytes())
        }
    }

    @Test
    fun downloadEngine_restartsCleanlyWhenServerReturns200InsteadOf206() {
        val payload = makeFakeGgufBytes(8_192)
        val sha = sha256Hex(payload)
        MiniHttpServer { _, _ ->
            MiniHttpServer.MiniResponse(200, "OK", body = payload)
        }.use { server ->
            val part = File(tempFolder.root, "norange.gguf.part")
            val dest = File(tempFolder.root, "norange.gguf")
            part.writeBytes(payload.copyOfRange(0, 2048))

            val res = DownloadEngine.downloadFile(
                url = "http://127.0.0.1:${server.port}/norange.gguf",
                partFile = part,
                destFile = dest,
                expectedSize = payload.size.toLong(),
                expectedSha256 = sha,
                checkStorage = false
            )
            assertTrue("Expected Success, got $res", res is DownloadResult.Success)
            assertEquals(payload.size.toLong(), dest.length())
            assertArrayEquals(payload, dest.readBytes())
        }
    }

    @Test
    fun downloadEngine_rejectsTruncatedAndShaMismatchFiles() {
        val payload = makeFakeGgufBytes(4_096)
        MiniHttpServer { path, _ ->
            if (path.contains("trunc")) {
                MiniHttpServer.MiniResponse(200, "OK", body = payload.copyOfRange(0, 2_048))
            } else {
                MiniHttpServer.MiniResponse(200, "OK", body = payload)
            }
        }.use { server ->
            val resTrunc = DownloadEngine.downloadFile(
                url = "http://127.0.0.1:${server.port}/trunc.gguf",
                partFile = File(tempFolder.root, "trunc.gguf.part"),
                destFile = File(tempFolder.root, "trunc.gguf"),
                expectedSize = payload.size.toLong(),
                checkStorage = false
            )
            assertTrue(resTrunc is DownloadResult.Failed)
            assertFalse(File(tempFolder.root, "trunc.gguf").exists())

            val badShaPart = File(tempFolder.root, "badsha.gguf.part")
            val badShaDest = File(tempFolder.root, "badsha.gguf")
            val resSha = DownloadEngine.downloadFile(
                url = "http://127.0.0.1:${server.port}/badsha.gguf",
                partFile = badShaPart,
                destFile = badShaDest,
                expectedSize = payload.size.toLong(),
                expectedSha256 = "0000000000000000000000000000000000000000000000000000000000000000",
                checkStorage = false
            )
            assertTrue(resSha is DownloadResult.Failed)
            assertFalse(badShaDest.exists())
            assertFalse(badShaPart.exists())
        }
    }

    @Test
    fun downloadEngine_stripsAuthorizationHeaderOnCrossOriginOrDifferentPortRedirect() {
        val payload = makeFakeGgufBytes(4_096)
        val originAuthSeen = AtomicReference<String?>()
        val cdnAuthSeen = AtomicReference<String?>()

        MiniHttpServer { _, headers ->
            cdnAuthSeen.set(headers["authorization"])
            MiniHttpServer.MiniResponse(200, "OK", body = payload)
        }.use { cdnServer ->
            MiniHttpServer { _, headers ->
                originAuthSeen.set(headers["authorization"])
                MiniHttpServer.MiniResponse(
                    status = 302,
                    statusText = "Found",
                    headers = mapOf("Location" to "http://127.0.0.1:${cdnServer.port}/cdn/model.gguf")
                )
            }.use { originServer ->
                val dest = File(tempFolder.root, "redir.gguf")
                val res = DownloadEngine.downloadFile(
                    url = "http://127.0.0.1:${originServer.port}/resolve/main/model.gguf",
                    partFile = File(tempFolder.root, "redir.gguf.part"),
                    destFile = dest,
                    expectedSize = payload.size.toLong(),
                    token = "hf_super_secret_token_12345",
                    checkStorage = false
                )
                assertTrue("Expected Success, got $res", res is DownloadResult.Success)
                assertEquals("Bearer hf_super_secret_token_12345", originAuthSeen.get())
                assertNull("Authorization header MUST be stripped on different-port redirect!", cdnAuthSeen.get())
            }
        }
    }

    @Test
    fun hfApiClient_stripsAuthorizationOnCrossOriginRedirect() {
        val originAuth = AtomicReference<String?>()
        val targetAuth = AtomicReference<String?>()
        MiniHttpServer { _, headers ->
            targetAuth.set(headers["authorization"])
            val body = """{"id":"org/demo","sha":"abc123","downloads":10,"gated":false,"tags":["gguf"]}"""
            MiniHttpServer.MiniResponse(200, "OK", body = body.toByteArray(StandardCharsets.UTF_8))
        }.use { target ->
            MiniHttpServer { _, headers ->
                originAuth.set(headers["authorization"])
                MiniHttpServer.MiniResponse(
                    status = 302,
                    statusText = "Found",
                    headers = mapOf("Location" to "http://127.0.0.1:${target.port}/api/models/org/demo")
                )
            }.use { origin ->
                val client = HfApiClient(baseUrl = "http://127.0.0.1:${origin.port}")
                val detail = client.getRepoDetail("org/demo", token = "hf_secret_12345678")
                assertEquals("org/demo", detail.repoId)
                assertEquals("Bearer hf_secret_12345678", originAuth.get())
                assertNull("API redirect to different port/origin MUST strip Authorization!", targetAuth.get())
            }
        }
    }

    @Test
    fun hfApiClient_handles401And429Responses() {
        var searchHits = 0
        MiniHttpServer { path, _ ->
            if (path.contains("gated/repo")) {
                MiniHttpServer.MiniResponse(401, "Unauthorized")
            } else {
                searchHits++
                if (searchHits == 1) {
                    MiniHttpServer.MiniResponse(429, "Too Many Requests", headers = mapOf("Retry-After" to "1"))
                } else {
                    val body = """[{"id":"org/demo-gguf","downloads":1234,"likes":55,"gated":false,"tags":["gguf","qwen3"]}]"""
                    MiniHttpServer.MiniResponse(200, "OK", body = body.toByteArray(StandardCharsets.UTF_8))
                }
            }
        }.use { server ->
            val client = HfApiClient(baseUrl = "http://127.0.0.1:${server.port}")
            var caught401 = false
            try {
                client.getRepoDetail("gated/repo")
            } catch (e: HfApiException) {
                caught401 = (e.statusCode == 401)
            }
            assertTrue("Expected 401 HfApiException", caught401)

            val results = client.searchGgufModels("demo")
            assertEquals(1, results.size)
            assertEquals("org/demo-gguf", results[0].repoId)
            assertEquals(2, searchHits)
        }
    }
}
