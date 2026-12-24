---
name: khan-hf-hub
description: Hugging Face Model Hub for KHAN-AI - search, repository browsing, GGUF and mmproj compatibility, resumable verified downloads, gated repo tokens and Model Library. Use for any model discovery or download work.
---

# Model Hub

## API (confirm against https://huggingface.co/.well-known/openapi.md first)
- Search: `GET /api/models?search=<q>&filter=gguf&sort=downloads&limit=30` (paginate with the `Link` header)
- Details: `GET /api/models/{org}/{repo}`
- Files: `GET /api/models/{org}/{repo}/tree/{sha}?recursive=true` → path, size, `lfs.oid` (SHA-256)
- Download: `GET /{org}/{repo}/resolve/{sha}/{path}`
- Auth: `Authorization: Bearer <token>`; handle 401, 403, 404, 429 (back off).

## Download engine
- Resolve `main` to a commit SHA once; use it for listing, download and resume.
- Write to `.part`; resume with `Range: bytes=<n>-`. Append only on `206` with matching `Content-Range`; on `200` restart.
- Redirects go to a CDN host: never forward the token there.
- Verify size, SHA-256 and GGUF magic, then atomic rename, then register in DB.
- Persist job state in SQLite (URL, SHA, bytes, status) so kill or reboot resumes.
- Android 14+: user-initiated data transfer job (`RUN_USER_INITIATED_JOBS`). Android 9–13: WorkManager foreground work. A `dataSync` foreground service is limited to 6 h per 24 h on Android 15+.
- Require free space ≥ remaining size + 256 MB. Warn on metered networks.
- Prefer `HttpURLConnection` + `org.json`; justify anything added.

## Compatibility
1. File is GGUF; skip imatrix and LoRA files.
2. Read `general.architecture` from the header and check it against the pinned llama.cpp.
3. Group `-0000N-of-0000M` shards as one model; all required.
4. mmproj: offer only projectors from the same repository by default; confirm by loading.
5. Show RAM fit from the Memory agent's estimate. States: Verified (loaded here), Likely, Unsupported.

## Gated repos
The user accepts terms in a browser; the app cannot. Show a link to the model page, then accept a read token. Encrypt it with an Android Keystore key. Never log it, include it in Copy Logs or back it up.

## Tests
JSON parsing with saved fixtures; a local fake server for range, 200-instead-of-206, truncated file, hash mismatch, 401/429, redirect header stripping.

## Learn from
- https://huggingface.co/docs/hub/api and https://huggingface.co/docs/hub/models-gated
- https://developer.android.com/develop/background-work/background-tasks/uidt
- https://github.com/shubham0204/SmolChat-Android (`hf-model-hub-api`)
- https://github.com/a-ghorbani/pocketpal-ai
