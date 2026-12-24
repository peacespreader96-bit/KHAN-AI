---
name: khan-ground-rules
description: Shared build, git, evidence and benchmarking rules for every KHAN-AI agent. Read before any audit, code change, test or report on the KHAN-AI Android repository.
---

# KHAN-AI ground rules

## Build (matches CI)
JDK 17, SDK platform 36, build-tools 36.0.0, NDK 27.2.12479018, CMake 3.22.1, Gradle 8.14.3. There is no `gradlew`; llama.cpp is not in the repo.

```bash
LLAMA_COMMIT=$(grep -oP 'LLAMA_COMMIT:\s*\K\w+' .github/workflows/build-apk.yml)
git init app/src/main/cpp/llama.cpp
git -C app/src/main/cpp/llama.cpp remote add origin https://github.com/ggml-org/llama.cpp.git
git -C app/src/main/cpp/llama.cpp fetch --depth 1 origin "$LLAMA_COMMIT"
git -C app/src/main/cpp/llama.cpp checkout FETCH_HEAD
gradle testDebugUnitTest
gradle assembleDebug
```
Never commit `app/src/main/cpp/llama.cpp`. If your environment cannot build, push a branch, open a PR and use the CI result. Say which one you used.

## llama.cpp
- Read headers at the pinned commit before calling an API. Do not rely on memory; the API changes often.
- Bumping the pin is its own PR: build, tests, benchmark. Never mix it with features.
- Prefer llama.cpp `include/` and `common/` functions over hand-written copies.

## Git
- Branch `agent/<role>/<topic>`, one concern per PR, under ~400 changed lines where practical.
- PR body: problem, change, how verified, what is not verified, rollback.
- Only touch files your role owns. For others, request the change from the owner.
- Never commit keystores, tokens or model files.

## Keep user data
Do not change `applicationId`, `akhm_v2.db`, `akhm_prefs_v2` or stored model paths. Schema changes need a version bump and a tested `onUpgrade`.

## Evidence
Label every statement: VERIFIED (ran it), READ (from code), ASSUMED. Never report a test, build or number you did not produce. A skipped step is reported as skipped.

## Benchmark protocol
- Owner runs it on both phones: airplane mode, unplugged, battery above 50%, 10 minutes idle first, other apps closed.
- Same GGUF (record SHA-256), context, KV type, prompts, sampler (greedy) and max tokens.
- One warm-up, three measured runs, report median and spread. Add one 5-minute sustained run.
- Record: load time, TTFT (cold and follow-up), prompt tok/s, generation tok/s, image encode time, peak PSS, thermal headroom, APK size.
- Change one variable per comparison.

## Finding format
`[ID] severity | file:function | what | evidence | fix | effort | owner`
