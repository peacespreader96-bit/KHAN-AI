# KHAN-AI

Private, offline-first local AI chat, thinking, and vision assistant for Android, powered by `llama.cpp` (`arm64-v8a`, `armv8.2-a+dotprod+fp16` + KleidiAI).

- **Application ID**: `com.akhm.app` (preserved for seamless upgrades without losing chats or imported models)
- **Minimum Android**: API 28 (Android 9) • **Target / Compile SDK**: API 36 (Android 16)
- **Developer**: Afroz Khan ([@ans_afroz_khan](https://www.instagram.com/ans_afroz_khan/))

## Highlights

- **100% Offline Chat, Thinking & Vision**: Run GGUF language and multimodal models locally with zero cloud telemetry. `INTERNET` permission is used strictly for user-initiated Hugging Face Model Hub searches and downloads.
- **Built-in Model Hub (Hugging Face)**: Search GGUF models, inspect quantizations, licenses, multi-part shards, and estimated RAM fit (`Fits` / `Tight` / `Too large`), and download with HTTP `Range` resume, SHA-256 + GGUF magic verification, cross-host redirect token stripping, and Android 14+ User-Initiated Data Transfer (`JobService`).
- **3-State Thinking Controls**: Dual-probe Jinja template detection (`Off` / `Auto` / `On`) with collapsible Thinking blocks and optional off-by-default Reasoning Budget.
- **Multi-Turn Vision & Document Attachments**: Replays prior image turns cleanly (with missing-file notices), enforces strict `mmproj` pairing, auto-rotates EXIF photos, and parses PDF (with size/time caps) and DOCX (with zip-slip and zip-bomb guards).
- **Hybrid & Recurrent KV Cache Support**: Detects hybrid/recurrent architectures (Qwen3.5, Mamba, RWKV, etc.) and maintains RAM-capped partial checkpoints (`LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY`) alongside Vision KV prefix reuse.
- **Thermal & RAM Governor + In-App Benchmark**: Dynamically adapts thread counts and context size with transparent notices, plus an in-app Benchmark runner with JSON export under the **Device** tab.

## Project Structure

```
app/src/main/
├── cpp/
│   ├── CMakeLists.txt          # armv8.2-a+dotprod+fp16 + KleidiAI + mtmd
│   └── akhm_native.cpp         # JNI bridge (UTF-8 ByteArray, abort callback, KV checkpoints)
└── java/com/akhm/app/
    ├── AkhmNative.kt           # JNI declarations (package kept for JNI symbol compatibility)
    ├── MainActivity.kt         # Thin Compose host & navigation
    ├── data/                   # DomainModels.kt, AkhmDb.kt (SQLite v4: chats, models, download_jobs)
    ├── inference/              # AkhmCore.kt (engine, thermal governor, attachments, Vision)
    ├── hub/                    # HfApiClient, HfTokenStore (Keystore AES-GCM), DownloadEngine, ModelDownloadManager, UIDT JobService
    ├── ui/                     # KhanViewModel, theme, chat, models, device, onboarding, about, hub
    └── util/                   # AkhmLogger (secret redaction), AkhmValidators
```

## Building Locally (Matches CI)

1. Install **JDK 17**, **Gradle 8.14.3**, and Android SDK packages:
   - `platforms;android-36`
   - `build-tools;36.0.0`
   - `ndk;27.2.12479018`
   - `cmake;3.22.1`
2. Fetch the pinned `llama.cpp` commit into `app/src/main/cpp/llama.cpp` (never commit this directory):
   ```bash
   git init app/src/main/cpp/llama.cpp
   cd app/src/main/cpp/llama.cpp
   git remote add origin https://github.com/ggml-org/llama.cpp.git
   git fetch --depth 1 origin cc69a1f76b9990880a6cd7e06e0390260d1f74ab
   git checkout FETCH_HEAD
   ```
3. Run unit tests and build APKs:
   ```bash
   gradle testDebugUnitTest assembleDebug --no-daemon
   ```

## Release Signing (Stable Upgradeable Keystore)

To produce signed release APKs that upgrade cleanly over prior installs:

1. Generate a keystore once and back it up securely outside the repo:
   ```bash
   keytool -genkeypair -v -keystore khan-ai-release.keystore \
     -alias khan_ai -keyalg RSA -keysize 2048 -validity 10000
   ```
2. Add four GitHub repository secrets:
   - `KEYSTORE_BASE64` (`base64 -w0 khan-ai-release.keystore`)
   - `KEYSTORE_PASSWORD`
   - `KEY_ALIAS`
   - `KEY_PASSWORD`
3. Tag a release (`git tag v3.4.0 && git push origin v3.4.0`) to trigger a signed GitHub Release with `SHA256SUMS.txt`.

## Target Devices & Benchmarking

Primary target hardware:
- **OPPO Reno6 5G** (MediaTek Dimensity 900, 2×A78 + 6×A55, Mali-G68, 8 GB RAM)
- **Redmi Note 10 Pro Max** (Qualcomm Snapdragon 732G, 2×A76 + 6×A55, Adreno 618, 8 GB RAM)

Both SoCs lack `i8mm` and `SVE`, so native builds intentionally target `armv8.2-a+dotprod+fp16`. Use **Device → Run Benchmark** on-device to measure cold load time, prefill tok/s, decode tok/s, TTFT, and thermal state, and export the JSON report.
