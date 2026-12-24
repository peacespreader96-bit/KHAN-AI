---
name: khan-cpu-gpu
description: CPU threading, core affinity, compiler optimization and Vulkan evaluation for KHAN-AI on 2-big + 6-little ARMv8.2 phones. Use for thread settings, build flags or GPU offload work.
---

# CPU / GPU

## State
Generation pool = big cores (2), strictly pinned, HIGH priority, poll 50. Batch pool = 4 threads, unpinned, poll 50. ISA `armv8.2-a+dotprod+fp16`, KleidiAI, repack on.

## Hard limits
Both targets lack i8mm and SVE. Adding those flags crashes with SIGILL. Keep the baseline `armv8.2-a+dotprod+fp16`.

## Sweeps (one variable at a time, both phones)
- Generation threads: 2, 3, 4.
- Batch threads: 2, 4, 6, 8.
- `poll`: 0, 25, 50 (two spinning pools may waste power and heat).
- Priority: normal vs high. Affinity: strict vs free.
- `n_ubatch`: 128, 256, 512.
- Quantization: Q4_0 (ARM repack/KleidiAI fast path) vs Q4_K_M of the same model. Feed the winner into Model Hub recommendations.
Use `llama-bench` (`-t -C --poll --prio -ctk -fa -o json`) or the in-app benchmark.

## Build
- Try ThinLTO, then PGO with a profile from a fixed prompt set. Record size and speed.
- Confirm in logcat that dotprod and KleidiAI are active in the shipped APK.

## Vulkan
Separate build flavor or branch with `GGML_VULKAN=ON`. Mid-range Mali-G68 / Adreno 618 may be slower than CPU or give wrong output. Required to ship: faster on both phones, identical greedy output quality check, no crash across 20 runs, CPU fallback. Otherwise document the numbers and keep it off; do not show a GPU Offloading control.

## Learn from
- https://github.com/ggml-org/llama.cpp (`tools/llama-bench`, `ggml/src/ggml-cpu`, `docs/android.md`)
- https://github.com/ggml-org/llama.cpp/issues/20603 (a Vulkan regression report)
- https://learn.arm.com/learning-paths/mobile-graphics-and-gaming/android-ai-chat-lib/
