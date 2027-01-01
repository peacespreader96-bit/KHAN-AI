package com.akhm.app.hub

enum class HubModality(val label: String) {
    TEXT("Text"),
    VISION("Vision"),
    IMAGE("Image"),
    VOICE("Voice"),
    VIDEO("Video")
}

enum class HubTier(val label: String) {
    FAST("FAST"),
    BALANCED("BALANCED"),
    BEST("BEST")
}

enum class ComputeBackendTag(val label: String) {
    ALL("All"),
    CPU("CPU"),
    GPU("GPU"),
    NPU("NPU"),
    ONE_STEP("1-Step"),
    LAN("LAN")
}

data class CuratedHubEntry(
    val id: String,
    val title: String,
    val modality: HubModality,
    val tier: HubTier,
    val repoId: String,
    val fileName: String,
    val mmprojFileName: String? = null,
    val sizeLabel: String,
    val sizeMb: Int,
    val minRamGb: Int,
    val quantLabel: String,
    val backendTag: ComputeBackendTag,
    val supportsTools: Boolean = false,
    val supportsThinking: Boolean = false,
    val subtitle: String = ""
)

object HubCatalog {
    val entries: List<CuratedHubEntry> = listOf(
        // ---- TEXT (GGUF) ----
        CuratedHubEntry(
            id = "text_qwen35_08b",
            title = "Qwen 3.5 0.8B",
            modality = HubModality.TEXT,
            tier = HubTier.FAST,
            repoId = "unsloth/Qwen3.5-0.8B-GGUF",
            fileName = "Qwen3.5-0.8B-Q4_K_M.gguf",
            sizeLabel = "533 MB",
            sizeMb = 533,
            minRamGb = 4,
            quantLabel = "Q4_K_M",
            backendTag = ComputeBackendTag.CPU,
            supportsTools = true,
            supportsThinking = true,
            subtitle = "Ultra-fast for 4 GB phones"
        ),
        CuratedHubEntry(
            id = "text_qwen35_2b",
            title = "Qwen 3.5 2B",
            modality = HubModality.TEXT,
            tier = HubTier.BALANCED,
            repoId = "unsloth/Qwen3.5-2B-GGUF",
            fileName = "Qwen3.5-2B-Q4_K_M.gguf",
            sizeLabel = "1.28 GB",
            sizeMb = 1280,
            minRamGb = 6,
            quantLabel = "Q4_K_M",
            backendTag = ComputeBackendTag.CPU,
            supportsTools = true,
            supportsThinking = true,
            subtitle = "Best daily driver (Tools + Think)"
        ),
        CuratedHubEntry(
            id = "text_qwen3_4b",
            title = "Qwen 3 4B",
            modality = HubModality.TEXT,
            tier = HubTier.BEST,
            repoId = "Qwen/Qwen3-4B-GGUF",
            fileName = "Qwen3-4B-Q4_K_M.gguf",
            sizeLabel = "2.50 GB",
            sizeMb = 2500,
            minRamGb = 8,
            quantLabel = "Q4_K_M",
            backendTag = ComputeBackendTag.CPU,
            supportsTools = true,
            supportsThinking = true,
            subtitle = "Strong reasoning & coding"
        ),
        CuratedHubEntry(
            id = "text_llama32_1b",
            title = "Llama 3.2 1B",
            modality = HubModality.TEXT,
            tier = HubTier.FAST,
            repoId = "bartowski/Llama-3.2-1B-Instruct-GGUF",
            fileName = "Llama-3.2-1B-Instruct-IQ4_XS.gguf",
            sizeLabel = "743 MB",
            sizeMb = 743,
            minRamGb = 4,
            quantLabel = "IQ4_XS",
            backendTag = ComputeBackendTag.CPU,
            supportsTools = true,
            supportsThinking = false,
            subtitle = "Lightweight Meta instruct"
        ),
        CuratedHubEntry(
            id = "text_gemma3_1b",
            title = "Gemma 3 1B QAT",
            modality = HubModality.TEXT,
            tier = HubTier.FAST,
            repoId = "bartowski/google_gemma-3-1b-it-qat-GGUF",
            fileName = "google_gemma-3-1b-it-qat-Q4_0.gguf",
            sizeLabel = "722 MB",
            sizeMb = 722,
            minRamGb = 4,
            quantLabel = "Q4_0",
            backendTag = ComputeBackendTag.CPU,
            supportsTools = false,
            supportsThinking = false,
            subtitle = "Fast ARM Q4_0 repack"
        ),
        CuratedHubEntry(
            id = "text_llama32_3b",
            title = "Llama 3.2 3B",
            modality = HubModality.TEXT,
            tier = HubTier.BALANCED,
            repoId = "bartowski/Llama-3.2-3B-Instruct-GGUF",
            fileName = "Llama-3.2-3B-Instruct-Q4_K_M.gguf",
            sizeLabel = "2.02 GB",
            sizeMb = 2020,
            minRamGb = 6,
            quantLabel = "Q4_K_M",
            backendTag = ComputeBackendTag.CPU,
            supportsTools = true,
            supportsThinking = false,
            subtitle = "Crisp writing & tool use"
        ),
        CuratedHubEntry(
            id = "text_qwen3_8b",
            title = "Qwen 3 8B",
            modality = HubModality.TEXT,
            tier = HubTier.BEST,
            repoId = "Qwen/Qwen3-8B-GGUF",
            fileName = "Qwen3-8B-Q4_K_M.gguf",
            sizeLabel = "5.03 GB",
            sizeMb = 5030,
            minRamGb = 12,
            quantLabel = "Q4_K_M",
            backendTag = ComputeBackendTag.CPU,
            supportsTools = true,
            supportsThinking = true,
            subtitle = "Flagship 12 GB+ powerhouse"
        ),

        // ---- VISION (GGUF + mmproj) ----
        CuratedHubEntry(
            id = "vision_smolvlm_500m",
            title = "SmolVLM 500M",
            modality = HubModality.VISION,
            tier = HubTier.FAST,
            repoId = "ggml-org/SmolVLM-500M-Instruct-GGUF",
            fileName = "SmolVLM-500M-Instruct-Q8_0.gguf",
            mmprojFileName = "mmproj-SmolVLM-500M-Instruct-Q8_0.gguf",
            sizeLabel = "546 MB",
            sizeMb = 546,
            minRamGb = 4,
            quantLabel = "Q8_0",
            backendTag = ComputeBackendTag.CPU,
            subtitle = "Fastest camera/receipt OCR"
        ),
        CuratedHubEntry(
            id = "vision_qwen3vl_2b",
            title = "Qwen 3 VL 2B",
            modality = HubModality.VISION,
            tier = HubTier.BALANCED,
            repoId = "Qwen/Qwen3-VL-2B-Instruct-GGUF",
            fileName = "Qwen3VL-2B-Instruct-Q4_K_M.gguf",
            mmprojFileName = "mmproj-Qwen3VL-2B-Instruct-Q8_0.gguf",
            sizeLabel = "1.55 GB",
            sizeMb = 1550,
            minRamGb = 6,
            quantLabel = "Q4_K_M",
            backendTag = ComputeBackendTag.CPU,
            subtitle = "Sharp vision + document QA"
        ),
        CuratedHubEntry(
            id = "vision_qwen3vl_4b",
            title = "Qwen 3 VL 4B",
            modality = HubModality.VISION,
            tier = HubTier.BEST,
            repoId = "Qwen/Qwen3-VL-4B-Instruct-GGUF",
            fileName = "Qwen3VL-4B-Instruct-Q4_K_M.gguf",
            mmprojFileName = "mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf",
            sizeLabel = "2.95 GB",
            sizeMb = 2950,
            minRamGb = 8,
            quantLabel = "Q4_K_M",
            backendTag = ComputeBackendTag.CPU,
            subtitle = "High-detail visual analysis"
        ),

        // ---- IMAGE (MNN / QNN) ----
        CuratedHubEntry(
            id = "img_sdxs_512",
            title = "SDXS-512 DreamShaper",
            modality = HubModality.IMAGE,
            tier = HubTier.FAST,
            repoId = "wasi-master/sdxs-512-dreamshaper-mnn",
            fileName = "sdxs-ds-unet.mnn",
            sizeLabel = "882 MB",
            sizeMb = 882,
            minRamGb = 4,
            quantLabel = "1-Step MNN",
            backendTag = ComputeBackendTag.ONE_STEP,
            subtitle = "1-step fast CPU gen for old Androids"
        ),
        CuratedHubEntry(
            id = "img_abs_reality",
            title = "Absolute Reality (MNN)",
            modality = HubModality.IMAGE,
            tier = HubTier.BALANCED,
            repoId = "xororz/sd-mnn",
            fileName = "AbsoluteReality.zip",
            sizeLabel = "1.19 GB",
            sizeMb = 1190,
            minRamGb = 6,
            quantLabel = "INT8 MNN",
            backendTag = ComputeBackendTag.GPU,
            subtitle = "Photorealistic SD 1.5 bundle"
        ),
        CuratedHubEntry(
            id = "img_anything_v5",
            title = "Anything V5 (MNN)",
            modality = HubModality.IMAGE,
            tier = HubTier.BEST,
            repoId = "Mouserat/Anything-V5-mnn",
            fileName = "Anything-V5-mnn-int8-block32.zip",
            sizeLabel = "1.18 GB",
            sizeMb = 1180,
            minRamGb = 6,
            quantLabel = "INT8 MNN",
            backendTag = ComputeBackendTag.GPU,
            subtitle = "Anime & illustration SD 1.5"
        ),
        CuratedHubEntry(
            id = "img_chillout_mix",
            title = "Chillout Mix (MNN)",
            modality = HubModality.IMAGE,
            tier = HubTier.BALANCED,
            repoId = "xororz/sd-mnn",
            fileName = "ChilloutMix.zip",
            sizeLabel = "1.20 GB",
            sizeMb = 1200,
            minRamGb = 6,
            quantLabel = "INT8 MNN",
            backendTag = ComputeBackendTag.GPU,
            subtitle = "Portraits & studio lighting"
        ),
        CuratedHubEntry(
            id = "img_cute_yuki",
            title = "Cute Yuki Mix (MNN)",
            modality = HubModality.IMAGE,
            tier = HubTier.FAST,
            repoId = "xororz/sd-mnn",
            fileName = "CuteYukiMix.zip",
            sizeLabel = "1.19 GB",
            sizeMb = 1190,
            minRamGb = 6,
            quantLabel = "INT8 MNN",
            backendTag = ComputeBackendTag.GPU,
            subtitle = "Stylized artwork SD 1.5"
        ),
        CuratedHubEntry(
            id = "img_sd15_qnn",
            title = "SD 1.5 Hexagon NPU",
            modality = HubModality.IMAGE,
            tier = HubTier.BEST,
            repoId = "xororz/sd-qnn",
            fileName = "AbsoluteReality_qnn2.28_8gen2.zip",
            sizeLabel = "1.05 GB",
            sizeMb = 1050,
            minRamGb = 8,
            quantLabel = "QNN 2.28",
            backendTag = ComputeBackendTag.NPU,
            subtitle = "Snapdragon 8 Gen 2+ NPU"
        ),

        // ---- VOICE (Whisper STT & Kokoro/Piper TTS) ----
        CuratedHubEntry(
            id = "voice_whisper_tiny",
            title = "Whisper Tiny (STT)",
            modality = HubModality.VOICE,
            tier = HubTier.FAST,
            repoId = "ggerganov/whisper.cpp",
            fileName = "ggml-tiny.bin",
            sizeLabel = "78 MB",
            sizeMb = 78,
            minRamGb = 4,
            quantLabel = "GGML",
            backendTag = ComputeBackendTag.CPU,
            subtitle = "Offline speech-to-text (4 GB safe)"
        ),
        CuratedHubEntry(
            id = "voice_whisper_base",
            title = "Whisper Base (STT)",
            modality = HubModality.VOICE,
            tier = HubTier.BALANCED,
            repoId = "ggerganov/whisper.cpp",
            fileName = "ggml-base.bin",
            sizeLabel = "148 MB",
            sizeMb = 148,
            minRamGb = 6,
            quantLabel = "GGML",
            backendTag = ComputeBackendTag.CPU,
            subtitle = "Higher accuracy multilingual STT"
        ),
        CuratedHubEntry(
            id = "voice_kokoro_tts",
            title = "Kokoro 82M (TTS)",
            modality = HubModality.VOICE,
            tier = HubTier.BEST,
            repoId = "onnx-community/Kokoro-82M-v1.0-ONNX",
            fileName = "onnx/model_q8f16.onnx",
            sizeLabel = "86 MB",
            sizeMb = 86,
            minRamGb = 6,
            quantLabel = "Q8F16 ONNX",
            backendTag = ComputeBackendTag.CPU,
            subtitle = "Natural neural hands-free voice"
        ),

        // ---- VIDEO (Offline Storyboard + LAN Bridge) ----
        CuratedHubEntry(
            id = "video_storyboard",
            title = "Offline Storyboard MP4",
            modality = HubModality.VIDEO,
            tier = HubTier.FAST,
            repoId = "local/storyboard-mp4",
            fileName = "builtin_mediacodec",
            sizeLabel = "Built-in",
            sizeMb = 0,
            minRamGb = 4,
            quantLabel = "H.264 HW",
            backendTag = ComputeBackendTag.CPU,
            subtitle = "Ken Burns MP4 clips offline on any phone"
        ),
        CuratedHubEntry(
            id = "video_lan_bridge",
            title = "LAN Neural Video Bridge",
            modality = HubModality.VIDEO,
            tier = HubTier.BEST,
            repoId = "local/lan-bridge",
            fileName = "lan_openai_proxy",
            sizeLabel = "0 MB",
            sizeMb = 0,
            minRamGb = 4,
            quantLabel = "Wi-Fi LAN",
            backendTag = ComputeBackendTag.LAN,
            subtitle = "Stream Wan2.1 / ComfyUI from your PC"
        )
    )

    fun heroPicksForDevice(modality: HubModality, deviceRamGb: Int): List<CuratedHubEntry> {
        val ram = deviceRamGb.coerceAtLeast(4)
        val pool = entries.filter { it.modality == modality }
        val fits = pool.filter { it.minRamGb <= ram }.ifEmpty { pool }
        val fast = fits.firstOrNull { it.tier == HubTier.FAST } ?: fits.firstOrNull()
        val balanced = fits.firstOrNull { it.tier == HubTier.BALANCED } ?: fits.getOrNull(1)
        val best = fits.lastOrNull { it.tier == HubTier.BEST } ?: fits.lastOrNull()
        return listOfNotNull(fast, balanced, best).distinctBy { it.id }
    }

    fun filterEntries(
        modality: HubModality,
        backend: ComputeBackendTag,
        query: String
    ): List<CuratedHubEntry> {
        val q = query.trim().lowercase()
        return entries.filter { e ->
            e.modality == modality &&
                (backend == ComputeBackendTag.ALL || e.backendTag == backend) &&
                (q.isEmpty() || e.title.lowercase().contains(q) ||
                    e.repoId.lowercase().contains(q) || e.subtitle.lowercase().contains(q))
        }
    }

    fun recommendedKvModeForRam(deviceRamGb: Int): Int = when {
        deviceRamGb <= 4 -> 2  // Q4_0 for maximum RAM savings on old 4 GB phones
        deviceRamGb <= 10 -> 1 // Q8_0 sweet spot
        else -> 1              // Q8_0 default (fast & half bandwidth)
    }

    fun recommendedContextForRam(deviceRamGb: Int): Int = when {
        deviceRamGb <= 4 -> 2048
        deviceRamGb <= 6 -> 3072
        deviceRamGb <= 10 -> 4096
        else -> 8192
    }
}
