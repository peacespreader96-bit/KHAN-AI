package com.akhm.app.data

import com.akhm.app.data.models.DiffusionMode
import com.akhm.app.data.models.DiffusionProfile
import com.akhm.app.util.AkhmValidators
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipInputStream

enum class DetectedFileType {
    LLM_GGUF,
    MMPROJ_GGUF,
    DIFFUSION_GGUF,
    DIFFUSION_SAFETENSORS,
    ZIP_BUNDLE,
    UNKNOWN
}

data class FileInspectionResult(
    val type: DetectedFileType,
    val architecture: String = "",
    val contextLimit: Int = 4096,
    val hasChatTemplate: Boolean = false,
    val error: String = ""
)

data class ExtractedZipBundle(
    val bundleDir: File,
    val primaryModelPath: String,
    val vaePath: String = "",
    val taesdPath: String = "",
    val clipLPath: String = "",
    val clipGPath: String = "",
    val t5xxlPath: String = "",
    val prefillProfile: DiffusionProfile? = null,
    val totalSizeBytes: Long = 0L
)

/**
 * Pure JVM content-based model inspector & safe zip extractor.
 * Detects language GGUF, mmproj, diffusion (.gguf / .safetensors), or .zip purely from file contents.
 */
object ModelInspector {
    const val MAX_ZIP_ENTRIES = 64
    const val MAX_ZIP_TOTAL_BYTES = 12L * 1024L * 1024L * 1024L // 12 GB safety cap
    private const val MAX_SAFETENSORS_HEADER_BYTES = 32 * 1024 * 1024L // 32 MB JSON header cap

    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    fun computeFingerprint(file: File): String {
        if (!file.exists() || !file.isFile) return ""
        val md = MessageDigest.getInstance("SHA-256")
        val len = file.length()
        val lenBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(len).array()
        md.update(lenBytes)
        val chunkSize = 64 * 1024
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(chunkSize)
            fun hashAt(offset: Long) {
                raf.seek(offset.coerceIn(0L, (len - 1L).coerceAtLeast(0L)))
                val n = raf.read(buf)
                if (n > 0) md.update(buf, 0, n)
            }
            hashAt(0L)
            if (len > chunkSize * 2L) hashAt(len / 2L)
            if (len > chunkSize.toLong()) hashAt((len - chunkSize).coerceAtLeast(0L))
        }
        return md.digest().joinToString("") { "%02x".format(it) }.take(32)
    }

    fun inspectFile(file: File): FileInspectionResult {
        if (!file.exists() || !file.isFile || file.length() < 8L) {
            return FileInspectionResult(DetectedFileType.UNKNOWN, error = "File is empty or truncated.")
        }
        val head = ByteArray(16)
        FileInputStream(file).use { inp ->
            if (inp.read(head) < 8) {
                return FileInspectionResult(DetectedFileType.UNKNOWN, error = "File header is truncated.")
            }
        }
        if (AkhmValidators.validateGgufMagic(head)) {
            return inspectGguf(file)
        }
        if (head.size >= 4 && head[0] == ZIP_MAGIC[0] && head[1] == ZIP_MAGIC[1] &&
            head[2] == ZIP_MAGIC[2] && head[3] == ZIP_MAGIC[3]
        ) {
            return FileInspectionResult(DetectedFileType.ZIP_BUNDLE)
        }
        // Check safetensors: 8-byte little-endian header length followed by JSON object '{'
        val stResult = inspectSafetensors(file, head)
        if (stResult.type != DetectedFileType.UNKNOWN) return stResult
        return FileInspectionResult(
            DetectedFileType.UNKNOWN,
            error = "Unsupported file format. Select a GGUF model, mmproj, diffusion .safetensors/.gguf, or .zip bundle."
        )
    }

    fun inspectGguf(file: File): FileInspectionResult {
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024)).use { dis ->
                val magic = ByteArray(4)
                dis.readFully(magic)
                if (!AkhmValidators.validateGgufMagic(magic)) {
                    return FileInspectionResult(DetectedFileType.UNKNOWN, error = "Invalid GGUF header.")
                }
                val version = readU32LE(dis)
                if (version < 2u || version > 4u) {
                    return FileInspectionResult(DetectedFileType.UNKNOWN, error = "Unsupported GGUF version: $version.")
                }
                val tensorCount = readU64LE(dis)
                val kvCount = readU64LE(dis)
                if (kvCount > 100_000UL || tensorCount > 1_000_000UL) {
                    return FileInspectionResult(DetectedFileType.UNKNOWN, error = "Corrupt GGUF metadata counts.")
                }

                var arch = ""
                var generalType = ""
                var hasVisionEncoder = false
                var hasProjectorType = false
                var hasChatTemplate = false
                var ctxLimit = 4096
                var isDiffusionHint = false

                val maxKv = kvCount.toLong().coerceAtMost(4096L)
                for (i in 0L until maxKv) {
                    val key = readGgufString(dis)
                    val vtype = readU32LE(dis).toInt()
                    when (key) {
                        "general.architecture" -> if (vtype == 8) arch = readGgufString(dis) else skipGgufValue(dis, vtype)
                        "general.type" -> if (vtype == 8) generalType = readGgufString(dis) else skipGgufValue(dis, vtype)
                        "clip.has_vision_encoder" -> if (vtype == 7) hasVisionEncoder = dis.readUnsignedByte() != 0 else skipGgufValue(dis, vtype)
                        "clip.projector_type" -> {
                            hasProjectorType = true
                            skipGgufValue(dis, vtype)
                        }
                        "tokenizer.chat_template" -> {
                            hasChatTemplate = true
                            skipGgufValue(dis, vtype)
                        }
                        else -> {
                            if (key.endsWith(".context_length") && (vtype == 4 || vtype == 5 || vtype == 10)) {
                                val v = when (vtype) {
                                    4 -> readU32LE(dis).toLong()
                                    5 -> readU32LE(dis).toInt().toLong()
                                    else -> readU64LE(dis).toLong()
                                }
                                if (v in 256L..1_048_576L) ctxLimit = v.toInt()
                            } else {
                                skipGgufValue(dis, vtype)
                            }
                        }
                    }
                    if (key.startsWith("diffusion.") || key.startsWith("unet.")) {
                        isDiffusionHint = true
                    }
                }

                val archLower = arch.lowercase()
                val typeLower = generalType.lowercase()
                val detected = when {
                    archLower == "clip" || typeLower == "mmproj" || hasVisionEncoder || hasProjectorType -> DetectedFileType.MMPROJ_GGUF
                    isDiffusionHint || archLower in setOf("flux", "sd", "sd1", "sd2", "sdxl", "sd3", "dit", "unet", "chroma", "z_image", "wan") ->
                        DetectedFileType.DIFFUSION_GGUF
                    else -> DetectedFileType.LLM_GGUF
                }
                FileInspectionResult(
                    type = detected,
                    architecture = arch.ifBlank { "unknown" },
                    contextLimit = ctxLimit,
                    hasChatTemplate = hasChatTemplate
                )
            }
        }.getOrElse {
            FileInspectionResult(DetectedFileType.UNKNOWN, error = "Truncated or unreadable GGUF file: ${it.message}")
        }
    }

    private fun inspectSafetensors(file: File, head: ByteArray): FileInspectionResult {
        val headerLen = ByteBuffer.wrap(head, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long
        if (headerLen <= 2L || headerLen > MAX_SAFETENSORS_HEADER_BYTES || headerLen + 8L > file.length()) {
            return FileInspectionResult(DetectedFileType.UNKNOWN)
        }
        return runCatching {
            val jsonBytes = ByteArray(headerLen.toInt())
            FileInputStream(file).use { inp ->
                if (inp.skip(8L) != 8L) return FileInspectionResult(DetectedFileType.UNKNOWN)
                var off = 0
                while (off < jsonBytes.size) {
                    val r = inp.read(jsonBytes, off, jsonBytes.size - off)
                    if (r <= 0) return FileInspectionResult(DetectedFileType.UNKNOWN, error = "Truncated safetensors header.")
                    off += r
                }
            }
            val text = String(jsonBytes, Charsets.UTF_8).trim()
            if (!text.startsWith("{") || !text.endsWith("}")) {
                return FileInspectionResult(DetectedFileType.UNKNOWN)
            }
            val json = JSONObject(text)
            val keys = json.keys().asSequence().take(200).toList()
            val joined = keys.joinToString(" ").lowercase()
            val arch = when {
                joined.contains("double_blocks") || joined.contains("img_in") -> "flux"
                joined.contains("joint_blocks") -> "sd3"
                joined.contains("conditioner.embedders.1") -> "sdxl"
                joined.contains("model.diffusion_model") || joined.contains("down_blocks") || joined.contains("input_blocks") -> "sd"
                else -> "diffusion"
            }
            FileInspectionResult(
                type = DetectedFileType.DIFFUSION_SAFETENSORS,
                architecture = arch
            )
        }.getOrElse {
            FileInspectionResult(DetectedFileType.UNKNOWN, error = "Invalid safetensors header: ${it.message}")
        }
    }

    /**
     * Safely validates and extracts a local diffusion .zip bundle.
     * Blocks path traversal, enforces entry & total size caps, checks free space,
     * and prefills DiffusionProfile from any config.json / profile.json inside the zip.
     */
    fun extractDiffusionZipSafe(
        zipStream: InputStream,
        destDir: File,
        availableFreeBytes: Long,
        maxTotalBytes: Long = MAX_ZIP_TOTAL_BYTES
    ): Result<ExtractedZipBundle> = runCatching {
        destDir.mkdirs()
        val destCanonical = destDir.canonicalPath
        var entryCount = 0
        var totalBytes = 0L
        val extractedFiles = mutableListOf<File>()
        var prefillProfile: DiffusionProfile? = null

        ZipInputStream(BufferedInputStream(zipStream)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    error("ZIP archive has too many files (max $MAX_ZIP_ENTRIES).")
                }
                val name = entry.name
                if (!AkhmValidators.isSafeZipPath(name)) {
                    error("Blocked unsafe path in ZIP archive: $name")
                }
                val outFile = File(destDir, name)
                val outCanonical = outFile.canonicalPath
                if (!outCanonical.startsWith(destCanonical + File.separator)) {
                    error("Blocked path traversal in ZIP archive: $name")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        val buf = ByteArray(128 * 1024)
                        var n: Int
                        while (zis.read(buf).also { n = it } != -1) {
                            totalBytes += n
                            if (totalBytes > maxTotalBytes) {
                                error("ZIP archive exceeds size limit (${maxTotalBytes / (1024 * 1024)} MB).")
                            }
                            if (availableFreeBytes > 0L && totalBytes + (256L * 1024 * 1024) > availableFreeBytes) {
                                error("Not enough free storage space to extract ZIP bundle.")
                            }
                            fos.write(buf, 0, n)
                        }
                        fos.flush()
                    }
                    extractedFiles.add(outFile)
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        // Parse optional config.json / profile.json for profile prefill
        val cfgFile = extractedFiles.firstOrNull {
            it.name.equals("config.json", ignoreCase = true) || it.name.equals("profile.json", ignoreCase = true)
        }
        if (cfgFile != null && cfgFile.length() <= 1024 * 1024L) {
            prefillProfile = parseZipConfigProfile(cfgFile.readText(Charsets.UTF_8))
        }

        var primaryModel: File? = null
        var vaePath = ""
        var taesdPath = ""
        var clipLPath = ""
        var clipGPath = ""
        var t5xxlPath = ""

        val weightFiles = extractedFiles.filter {
            val ext = it.extension.lowercase()
            ext == "gguf" || ext == "safetensors" || ext == "ckpt" || ext == "pt"
        }.sortedByDescending { it.length() }

        for (f in weightFiles) {
            val lower = f.name.lowercase()
            when {
                lower.contains("taesd") || lower.contains("taef") -> if (taesdPath.isEmpty()) taesdPath = f.absolutePath
                lower.contains("vae") -> if (vaePath.isEmpty()) vaePath = f.absolutePath
                lower.contains("clip_l") || lower.contains("clip-l") -> if (clipLPath.isEmpty()) clipLPath = f.absolutePath
                lower.contains("clip_g") || lower.contains("clip-g") -> if (clipGPath.isEmpty()) clipGPath = f.absolutePath
                lower.contains("t5") -> if (t5xxlPath.isEmpty()) t5xxlPath = f.absolutePath
                else -> if (primaryModel == null) primaryModel = f
            }
        }
        if (primaryModel == null) {
            error("ZIP archive does not contain a supported diffusion model (.gguf or .safetensors).")
        }

        ExtractedZipBundle(
            bundleDir = destDir,
            primaryModelPath = primaryModel.absolutePath,
            vaePath = vaePath,
            taesdPath = taesdPath,
            clipLPath = clipLPath,
            clipGPath = clipGPath,
            t5xxlPath = t5xxlPath,
            prefillProfile = prefillProfile,
            totalSizeBytes = totalBytes
        )
    }.onFailure {
        runCatching { destDir.deleteRecursively() }
    }

    fun parseZipConfigProfile(jsonText: String): DiffusionProfile? {
        return runCatching {
            val j = JSONObject(jsonText)
            val modeStr = j.optString("mode", j.optString("type", "NORMAL"))
            val mode = DiffusionMode.fromName(modeStr)
            DiffusionProfile(
                width = j.optInt("width", j.optInt("size", 512)).coerceIn(256, 1024),
                height = j.optInt("height", j.optInt("size", 512)).coerceIn(256, 1024),
                steps = j.optInt("steps", mode.defaultSteps).coerceIn(1, 50),
                sampler = j.optString("sampler", mode.defaultSampler).ifBlank { mode.defaultSampler },
                cfgScale = j.optDouble("cfg", j.optDouble("cfg_scale", mode.defaultCfg.toDouble())).toFloat().coerceIn(0.5f, 20f),
                mode = mode,
                architecture = j.optString("architecture", "")
            )
        }.getOrNull()
    }

    // --- Minimal GGUF LE readers ---
    private fun readU32LE(dis: DataInputStream): UInt {
        val b = ByteArray(4)
        dis.readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int.toUInt()
    }

    private fun readU64LE(dis: DataInputStream): ULong {
        val b = ByteArray(8)
        dis.readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).long.toULong()
    }

    private fun readGgufString(dis: DataInputStream): String {
        val len = readU64LE(dis)
        if (len > 4_194_304UL) error("GGUF string too large: $len")
        val bytes = ByteArray(len.toInt())
        dis.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun skipExact(dis: DataInputStream, count: Long) {
        var rem = count
        while (rem > 0L) {
            val s = dis.skip(rem)
            if (s <= 0L) {
                if (dis.read() == -1) error("Unexpected EOF in GGUF")
                rem -= 1L
            } else {
                rem -= s
            }
        }
    }

    private fun skipGgufValue(dis: DataInputStream, vtype: Int) {
        when (vtype) {
            0, 1, 7 -> skipExact(dis, 1) // UINT8, INT8, BOOL
            2, 3 -> skipExact(dis, 2)    // UINT16, INT16
            4, 5, 6 -> skipExact(dis, 4) // UINT32, INT32, FLOAT32
            8 -> {
                val len = readU64LE(dis)
                if (len > 16_777_216UL) error("GGUF string too large")
                skipExact(dis, len.toLong())
            }
            9 -> { // ARRAY
                val elemType = readU32LE(dis).toInt()
                val arrLen = readU64LE(dis)
                if (arrLen > 10_000_000UL) error("GGUF array too large")
                for (i in 0L until arrLen.toLong()) {
                    skipGgufValue(dis, elemType)
                }
            }
            10, 11, 12 -> skipExact(dis, 8) // UINT64, INT64, FLOAT64
            else -> error("Unknown GGUF value type: $vtype")
        }
    }
}
