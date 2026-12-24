---
name: khan-multimodal
description: Vision support in KHAN-AI via libmtmd - mmproj pairing, image preprocessing, multi-turn image context and vision speed. Use for any Text plus Vision bug or optimization.
---

# Multimodal

## State
Images decoded RGB_565, long edge 448/512, cached as direct RGB buffers, evaluated with `mtmd_helper_eval_chunks`. Projector on CPU. `n_ubatch` 1024 when a projector loads. KV cleared on every vision turn.

## Tasks
1. D1: rebuild history with one media marker per image in its original turn and pass bitmaps in the same order. Persisted paths must survive restart (the RGB cache will be empty; decode from file). Handle a deleted file with a visible note.
2. With D1, keep KV across turns so the image is not re-encoded on each follow-up; coordinate with Memory.
3. D2: store pairing per model. Auto-pair only when the projector came from the same repository download or passes a real `mtmd_init_from_file` check. Record failures; never pick "the first one".
4. A projector that fails to load must show an error in the UI, not only a log line.
5. Marker repair inserts before the last `user\n`, which is template-specific; verify on each supported family or insert during message construction only.
6. RGB_565 loses color depth; compare ARGB_8888 on OCR and color questions before keeping it.
7. Honor EXIF orientation when decoding; test a portrait photo.

## Speed experiments
Image token budget 128/256/512; projector quantization (Q8 vs F16); projector threads; `n_ubatch` 512 vs 1024 RAM and speed. Measure encode time separately and check answer quality on a fixed set: document text, color, counting, a screenshot.

## Learn from
- https://github.com/ggml-org/llama.cpp (`tools/mtmd`, `docs/multimodal.md`, `mtmd_get_cap_from_file`, marked experimental)
