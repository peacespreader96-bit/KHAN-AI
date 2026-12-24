---
name: khan-architecture
description: Repository audit, module layout, safe refactoring and build configuration for KHAN-AI. Use when splitting large files, adding packages, changing Gradle or CMake, or ranking technical debt.
---

# Architecture

## State
- `MainActivity.kt` holds theme, all app state (in `remember`), navigation and three tabs.
- `AkhmCore.kt` mixes JNI facade, logger, models, validators, SQLite, governor, import and attachments.
- Model Hub added on top of this will cause merge conflicts and regressions.

## Wave 0 refactor (moves only, no behaviour change)
```
com/akhm/app/
  MainActivity.kt
  ui/{chat,models,device,hub,about,onboarding,theme}/
  data/{db,settings,models}/
  inference/{AkhmNative,AkhmCore,Governor}
  hub/{HfApi,DownloadManager,Compatibility}
  util/{Logger,Validators}
```
- `AkhmNative` and `TokenCallback` are referenced by exact name in JNI symbols and `proguard-rules.pro`. Keeping package `com.akhm.app` for them avoids breaking both.
- One commit per move; tests green after each.
- Then introduce a `ViewModel` for app state so activity recreation cannot lose the Active Model while native memory stays loaded.

## Rules
- No DI framework, no multi-module split, no rewrite without a stated measurable benefit.
- A new dependency needs: why the platform API is not enough, APK size delta, license.
- Add README (build steps) and ask the owner which LICENSE to use.

## Audit output
One ranked backlog in the finding format: dead code, duplication (CMake flags are set in both `build.gradle.kts` and `CMakeLists.txt`), debt, missing tests.

## Learn from
- https://github.com/shubham0204/SmolChat-Android (app/native module layering)
- https://github.com/android/skills
