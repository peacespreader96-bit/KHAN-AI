---
name: khan-security-reliability
description: Security audit, input validation, crash prevention, secrets and release signing for KHAN-AI. Use when reviewing network code, file parsing, JNI code, permissions or CI.
---

# Security and reliability

## New attack surface
Model Hub adds network and untrusted files to an app that had neither.

## Check
- HTTPS only (`usesCleartextTraffic=false`); no disabled certificate checks.
- Repository file names are untrusted: no path traversal, no absolute paths, fixed target directory.
- GGUF files are parsed by native code: verify hash and magic; after a native crash during load, mark that model and do not auto-reload it.
- Attachments: DOCX reads the entry with no size cap (`zis.readBytes()`) → add a limit against zip bombs. PDF parsing needs size and time limits.
- JNI: check nulls, exceptions, array lengths; no `NewStringUTF` on model or user bytes (D3).
- Concurrency: load/unload/generate/stop/trim races; `g_llm.mtx` is held for a whole generation, so no UI-thread call may wait on it (`HasVision`, `LastMetrics` take the lock).
- Model deletion or overwrite while active.
- Logs: no tokens, prompts or document text.
- Exported components: only the launcher activity (plus a protected JobService).
- D10: stable signing from `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. The owner creates and keeps the key; never generate it into the repo. Pin third-party GitHub Actions to commit SHAs.

## Output
Findings ranked by severity with a repro. Block merge on: token exposure, path traversal, data loss, reproducible crash.
