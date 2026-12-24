---
name: khan-memory
description: RAM, KV cache, context checkpoints, mmap, model loading and switching for KHAN-AI. Use for memory pressure, long-context speed, follow-up latency, OOM kills or the adaptive governor.
---

# Memory

## State
KV F16, or Q8_0 above 4K context or low headroom. mmap plus `posix_fadvise(WILLNEED)`. `computeAdaptiveBudget` caps context at 1024/2048 when headroom is low. KV cleared on critical trim.

## Tasks
1. D7: detect `llama_model_is_hybrid` / `llama_model_is_recurrent`. Save checkpoints with `llama_state_seq_get_data_ext(..., LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY)` at turn boundaries and restore the newest one matching the prefix. Study `common_prompt_checkpoint` and `common_context_can_seq_rm`. Cap checkpoint RAM.
2. D5: tell the user when the governor reduced context or changed KV type, and why.
3. RAM-fit estimate before load: weights + mmproj + KV (from GGUF layer and head metadata) + compute buffers, against `availMem - threshold`. Label it an estimate; calibrate against measured PSS.
4. Re-check the code comment "F16 KV is ~13% faster": measure on both phones or delete the claim.
5. Switching models: free old model before allocating the new one; assert PSS returns to baseline after 10 switches.
6. Confirm mmap stays effective with repacked weights; repacking can copy tensors into RAM. Measure load time and PSS with repack on and off.
7. `onTrimMemory`: drop caches first; unload the model only as a last resort and reload on demand.

## Verify
`adb shell dumpsys meminfo com.akhm.app` or in-app `Debug.getMemoryInfo`. Report peak, not just idle.

## Learn from
- https://github.com/ggml-org/llama.cpp (`include/llama.h` state and memory API, `tools/server` context checkpoints)
