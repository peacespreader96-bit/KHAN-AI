---
name: khan-android-perf
description: Android runtime performance for KHAN-AI - NDK, JNI, lifecycle, startup, battery, Compose rendering cost and APK size. Use for jank, slow launch, background behaviour or release build size.
---

# Android performance

## Tasks
1. D4: move import and all file copying off `nativeDispatcher`. That dispatcher runs inference only.
2. Generation must survive screen-off and brief backgrounding: decide between a foreground service (correct type, visible notification, stop action) and a documented limitation. OPPO and Xiaomi kill background work aggressively; test on both.
3. Streaming re-renders the reply about every 50 ms. Profile Markdown parsing; cache parsed completed blocks and re-parse only the tail.
4. Startup: add a Baseline Profile; never load a model on launch without user choice.
5. APK size: run R8 analysis; narrow `-keep class com.tom_roush.pdfbox.** { *; }`; check `material-icons-extended` is stripped in release; record APK size per PR.
6. Battery: no thread spinning while idle; verify CPU is near 0% after generation ends.
7. JNI already batches tokens. Do not spend time there without a profile showing it matters.
8. Keep 16 KB page-size linker flags.

## Verify
Perfetto/Macrobenchmark where a device exists; otherwise mark NOT MEASURED.

## Learn from
- https://github.com/android/skills/blob/main/performance/r8-analyzer/SKILL.md
- https://github.com/android/skills/blob/main/jetpack-compose/jetpack-compose-performance/SKILL.md
- https://github.com/skydoves/compose-performance-skills
