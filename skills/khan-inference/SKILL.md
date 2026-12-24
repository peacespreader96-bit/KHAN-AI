---
name: khan-inference
description: llama.cpp generation path for KHAN-AI - tokenization, prefill, sampling, stop handling, chat templates, Thinking and reasoning budget. Use when changing akhm_native.cpp or optimizing TTFT and tokens per second.
---

# Inference

## State (`nativeLlmGenerate`, `nativeLlmFormatChat`)
Jinja templates via `common_chat_templates`; prefill in 512-token chunks; prefix reuse via `llama_memory_seq_rm`; chain penalties → top-k → min-p 0.05 → top-p → temp → dist; token pieces batched to Kotlin every 4 tokens or 32 ms.

## Tasks
1. D3: replace jstring prompt/content transfer with UTF-8 `ByteArray`. Test: emoji, Kannada, Hindi, CJK, embedded newline.
2. D6: budget by whole messages. Format, count tokens, drop the oldest user+assistant pair, repeat. Never cut system instructions.
3. D8: classify templates at load: render with `enable_thinking` true and false; identical reasoning opening both times = Always On. Test one toggleable, one always-on, one non-thinking model.
4. Check think tags survive `llama_token_to_piece(..., special=false)` per model family; if a tag is a special token it is dropped and reasoning leaks into the answer.
5. Always-reasoning output must stream into the Thinking panel, including when max tokens is hit before the closing tag.
6. Faster Thinking: add a Reasoning Budget setting using `common/reasoning-budget.h` (`common_reasoning_budget_init`). Off by default. It shortens thinking; it does not raise tokens/sec, so report it that way.
7. Stop must be immediate: set `llama_set_abort_callback` so a running prefill or image evaluation aborts.
8. Stop strings: hold back a partial match so fragments are never shown.

## Experiments (benchmark-gated)
- Keep prior-turn rendering stable so the KV prefix still matches after stripping reasoning.
- n-gram speculative decoding (no draft model; see `docs/speculative.md`, `common/speculative.h`). Draft models cost RAM and share 2 big cores: expect no gain unless measured.

## Verify
Same seed/greedy output before and after any pure speed change. Unit-test parsers on the JVM.

## Learn from
- https://github.com/ggml-org/llama.cpp (`common/chat.h`, `common/sampling.cpp`, `examples/llama.android`, `tools/server`)
