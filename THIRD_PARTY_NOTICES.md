# Third-Party Notices

KHAN-AI incorporates the following open-source software components:

## 1. llama.cpp & ggml
- **Project**: https://github.com/ggml-org/llama.cpp
- **Pinned Commit**: `cc69a1f76b9990880a6cd7e06e0390260d1f74ab`
- **License**: MIT License
- **Usage**: Native GGUF language and multimodal (`mtmd`) inference engine compiled into `libakhm_llm.so`.

## 2. Arm KleidiAI
- **Project**: https://gitlab.arm.com/kleidi/kleidiai
- **License**: Apache License 2.0
- **Usage**: ARM NEON dot-product micro-kernels fetched and linked by `llama.cpp` during native CMake build.

## 3. PdfBox-Android
- **Artifact**: `com.tom-roush:pdfbox-android:2.0.27.0`
- **License**: Apache License 2.0
- **Usage**: Offline text extraction for attached PDF documents.

## 4. AndroidX, Jetpack Compose & Material 3
- **Artifacts**: `androidx.compose:compose-bom:2026.02.00`, `androidx.core:core-ktx:1.15.0`, `androidx.activity:activity-compose:1.12.4`, `androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7`, `androidx.compose.material:material-icons-extended:1.7.8`
- **License**: Apache License 2.0
- **Usage**: UI framework, lifecycle/ViewModel state management, and Material 3 components.

## 5. Kotlin Standard Library & Coroutines
- **Artifacts**: Kotlin 2.3.10, `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0`
- **License**: Apache License 2.0

## 6. Test Dependencies (Not Shipped in Release APK)
- **JUnit 4** (`junit:junit:4.13.2`) — Eclipse Public License 1.0
- **JSON-java** (`org.json:json:20240303`) — Public Domain / JSON License (unit test runtime only)

## Note on Project License
A root `LICENSE` file for KHAN-AI itself is pending the repository owner's license choice (e.g., MIT or Apache-2.0).
