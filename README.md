# KHAN-AI

Private, air-gapped Android AI app: on-device chat, vision, and image generation. Bring your own local model — the app ships with none and prefers none.

## Architecture
- **No Default Model**: Zero bundled weights, zero model names or download links in app code or UI. Single **Import** button detects language GGUF, vision `mmproj`, diffusion `.gguf`/`.safetensors`, or diffusion `.zip` bundles from file contents.
- **Dual Isolated Static Native Engines (`arm64-v8a`, CPU-only, 16 KB page-aligned)**:
  - `libakhm_llm.so`: pinned `llama.cpp` (`e805ea6e42950253a1e01e3eb66f7fb147d5648b`) + `libmtmd` (text + vision) with Jinja chat template rendering (ChatML fallback with notice).
  - `libakhm_sd.so`: pinned `stable-diffusion.cpp` (`400a53052b71177602590abfb33f8a39829d7d0a`) for on-device image generation.
  - Each library statically links its own `ggml` (`BUILD_SHARED_LIBS=OFF`, `GGML_BACKEND_DL=OFF`) and exports only JNI symbols via hidden visibility and linker version scripts.
- **Unkillable `:engine` Process**: Both engines run inside an isolated `:engine` foreground service behind a typed AIDL interface (`IEngineService`), with automatic restart on crash/OOM, crash-loop guard, pre-load RAM budget checks, and immediate Stop.
- **Air-Gapped Privacy**: Zero `INTERNET`, network, camera, audio, or analytics permissions; `allowBackup="false"` with matching data extraction rules.
