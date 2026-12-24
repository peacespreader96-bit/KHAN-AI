---
name: khan-qa-integration
description: Coordination, review, testing, benchmarking, integration and final reporting for KHAN-AI. Use when planning waves, reviewing a pull request, merging or declaring work done.
---

# QA and integration

## Wave 0
1. Build unmodified `main`; save APK size and test output.
2. Add tests for current parser, governor, validator behaviour.
3. Add Benchmark to Device Information: fixed prompts and image, protocol from `khan-ground-rules`, export JSON with device, app version, llama.cpp commit, model SHA-256, settings. Deliver this APK first so the owner can record the baseline.

## Review every PR
- One concern; matches the prompt; no unrelated edits.
- Tests for new logic, shown passing in CI.
- Data migration and rollback considered.
- Speed claims have numbers or say NOT MEASURED.
- Reviewer did not write the code.

## Regression matrix (mark PASS / FAIL / NOT RUN)
Fresh install; upgrade from 3.3.0; chat; stop mid-reply; regenerate; edit; Thinking on/off/always-on; vision two turns; restart then follow-up about an image; emoji and Kannada text; PDF, DOCX, TXT attach; long chat past context limit; import GGUF; hub download pause/kill/resume; corrupt file; low storage; airplane mode; switch models 10×; rotation; 200% font; welcome shows once.

Give the owner the on-device rows as a short checklist.

## Release
Bump `versionCode`, set `versionName`, CI green, APK checksums, changelog, final report in the prompt's section 15 format.
