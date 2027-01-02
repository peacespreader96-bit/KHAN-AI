#include "llm_engine.h"

#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <string>
#include <vector>

using namespace akhm;

#define CHECK(cond, msg) do { \
    if (!(cond)) { \
        std::cerr << "CHECK FAILED at line " << __LINE__ << ": " << (msg) << "\n"; \
        std::exit(1); \
    } \
} while (0)

static std::string run_greedy(LlmEngine& engine,
                              int64_t gen_id,
                              const std::string& prompt,
                              int max_tokens,
                              bool spec_ngram) {
    LlmGenConfig gcfg;
    gcfg.gen_id = gen_id;
    gcfg.prompt_utf8 = prompt;
    gcfg.max_tokens = max_tokens;
    gcfg.temp = 0.0f; // strictly greedy for deterministic comparison
    gcfg.top_k = 1;
    gcfg.top_p = 1.0f;
    gcfg.repeat_penalty = 1.0f;
    gcfg.enable_speculative_ngram = spec_ngram;

    std::string out;
    engine.generate(gcfg, [&](const uint8_t* data, size_t len) {
        out.append(reinterpret_cast<const char*>(data), len);
        return true;
    });
    return out;
}

int main(int argc, char** argv) {
    if (argc < 3) {
        std::cerr << "Usage: test_llm_engine <valid.gguf> <tmp_dir>\n";
        return 2;
    }
    const std::string valid_gguf = argv[1];
    const std::string tmp_dir = argv[2];

    // ------------------------------------------------------------------
    // TEST 1: Truncated, empty, and missing model files return error, never crash
    // ------------------------------------------------------------------
    {
        std::cout << "[TEST 1] Corrupt / truncated / missing GGUF...\n";
        LlmEngine engine;
        LlmLoadConfig cfg;
        cfg.model_path = tmp_dir + "/does_not_exist.gguf";
        CHECK(!engine.load(cfg), "missing model should fail");
        CHECK(!engine.get_last_error().empty(), "missing model should set last_error");

        const std::string empty_path = tmp_dir + "/empty.gguf";
        { std::ofstream f(empty_path, std::ios::binary); }
        cfg.model_path = empty_path;
        CHECK(!engine.load(cfg), "empty model should fail");
        CHECK(!engine.get_last_error().empty(), "empty model should set last_error");

        const std::string trunc_path = tmp_dir + "/truncated.gguf";
        {
            std::ifstream in(valid_gguf, std::ios::binary);
            std::vector<char> buf(256);
            in.read(buf.data(), static_cast<std::streamsize>(buf.size()));
            std::ofstream out(trunc_path, std::ios::binary);
            out.write(buf.data(), in.gcount());
        }
        cfg.model_path = trunc_path;
        CHECK(!engine.load(cfg), "truncated model should fail");
        CHECK(!engine.get_last_error().empty(), "truncated model should set last_error");
        std::cout << "  PASS (last_error=" << engine.get_last_error() << ")\n";
    }

    // ------------------------------------------------------------------
    // TEST 2: Turn 2 reads only new tokens (KV prefix reuse)
    // ------------------------------------------------------------------
    std::string turn1_prompt;
    std::string turn2_prompt;
    std::string baseline_turn2_out;
    const std::string state_path = tmp_dir + "/chat_state.bin";
    const std::string fingerprint = "test_fp_abc123";

    {
        std::cout << "[TEST 2] Turn 2 KV prefix reuse (never read a token twice)...\n";
        LlmEngine engine;
        LlmLoadConfig cfg;
        cfg.model_path = valid_gguf;
        cfg.n_ctx = 256;
        cfg.n_threads = 2;
        cfg.n_threads_batch = 2;
        cfg.n_batch = 64;
        cfg.n_ubatch = 32;
        if (!engine.load(cfg)) {
            std::cerr << "load failed: " << engine.get_last_error() << "\n";
            return 1;
        }

        LlmModelInfo info = engine.get_model_info();
        CHECK(info.loaded, "model should report loaded");
        CHECK(info.used_chatml_fallback || info.has_chat_template, "template or ChatML fallback expected");

        std::string sys_prompt = engine.format_chat({"system"}, {"You are helpful."}, false, false);
        CHECK(engine.predecode_system_prompt(sys_prompt), "predecode_system_prompt failed");

        turn1_prompt = engine.format_chat(
            {"system", "user"},
            {"You are helpful.", "Hello world"},
            true,
            false
        );
        std::string out1 = run_greedy(engine, 1, turn1_prompt, 8, false);
        LlmMetrics m1 = engine.get_last_metrics();
        std::cout << "  Turn 1: reused=" << m1.reused_tokens
                  << " prompt=" << m1.prompt_tokens
                  << " gen=" << m1.gen_tokens
                  << " out_len=" << out1.size() << "\n";
        CHECK(m1.gen_tokens > 0, "Turn 1 should generate >0 tokens");
        CHECK(m1.reused_tokens > 0, "Turn 1 should reuse pre-decoded system prompt tokens");

        turn2_prompt = engine.format_chat(
            {"system", "user", "assistant", "user"},
            {"You are helpful.", "Hello world", out1, "Tell me more"},
            true,
            false
        );
        baseline_turn2_out = run_greedy(engine, 2, turn2_prompt, 8, false);
        LlmMetrics m2 = engine.get_last_metrics();
        std::cout << "  Turn 2: reused=" << m2.reused_tokens
                  << " prompt=" << m2.prompt_tokens
                  << " gen=" << m2.gen_tokens
                  << " out_len=" << baseline_turn2_out.size() << "\n";
        CHECK(m2.reused_tokens > m1.reused_tokens, "Turn 2 should reuse more tokens than Turn 1");
        CHECK(m2.prompt_tokens > 0, "Turn 2 should decode new turn tokens");
        CHECK(m2.gen_tokens > 0, "Turn 2 should generate >0 tokens");

        // Save chat state for Test 3
        CHECK(engine.save_chat_state(state_path, fingerprint), "save_chat_state failed");
        engine.unload();
        std::cout << "  PASS\n";
    }

    // ------------------------------------------------------------------
    // TEST 3: Chat state save/load survives full engine restart
    // ------------------------------------------------------------------
    {
        std::cout << "[TEST 3] Chat state save/load across engine restart...\n";
        LlmEngine engine2;
        LlmLoadConfig cfg;
        cfg.model_path = valid_gguf;
        cfg.n_ctx = 256;
        cfg.n_threads = 2;
        cfg.n_threads_batch = 2;
        cfg.n_batch = 64;
        cfg.n_ubatch = 32;
        CHECK(engine2.load(cfg), "engine2 load failed");

        // Wrong fingerprint must be rejected
        CHECK(!engine2.load_chat_state(state_path, "wrong_fingerprint"), "wrong fingerprint should fail");
        // Matching fingerprint must succeed
        CHECK(engine2.load_chat_state(state_path, fingerprint), "matching fingerprint should load");

        std::string cont_out = run_greedy(engine2, 3, turn2_prompt + baseline_turn2_out + " Next?", 6, false);
        LlmMetrics m3 = engine2.get_last_metrics();
        std::cout << "  After restart: reused=" << m3.reused_tokens
                  << " prompt=" << m3.prompt_tokens
                  << " gen=" << m3.gen_tokens << "\n";
        CHECK(m3.reused_tokens > 0, "restarted engine should reuse saved KV state");
        CHECK(m3.gen_tokens > 0, "restarted engine should generate tokens");
        engine2.unload();
        std::cout << "  PASS\n";
    }

    // ------------------------------------------------------------------
    // TEST 4: Every speed switch toggles cleanly with identical greedy output
    // ------------------------------------------------------------------
    {
        std::cout << "[TEST 4] Speed switches toggle with identical greedy output...\n";
        auto run_with_config = [&](int threads, int batch_threads, int n_batch, int n_ubatch, int poll, bool spec) {
            LlmEngine eng;
            LlmLoadConfig cfg;
            cfg.model_path = valid_gguf;
            cfg.n_ctx = 256;
            cfg.n_threads = threads;
            cfg.n_threads_batch = batch_threads;
            cfg.n_batch = n_batch;
            cfg.n_ubatch = n_ubatch;
            cfg.poll_level = poll;
            cfg.enable_speculative_ngram = spec;
            CHECK(eng.load(cfg), "speed switch load failed");
            CHECK(eng.update_runtime_tuning(threads, batch_threads, poll, false, false, true), "update_runtime_tuning failed");
            std::string res = run_greedy(eng, 10, turn1_prompt, 12, spec);
            eng.unload();
            return res;
        };

        std::string ref = run_with_config(1, 1, 64, 32, 0, false);
        std::string s_threads = run_with_config(2, 2, 64, 32, 0, false);
        std::string s_batch = run_with_config(1, 1, 128, 64, 0, false);
        std::string s_poll = run_with_config(1, 1, 64, 32, 50, false);
        std::string s_spec = run_with_config(1, 1, 64, 32, 0, true);

        CHECK(!ref.empty(), "greedy output should be non-empty");
        CHECK(ref == s_threads, "threads switch changed greedy output");
        CHECK(ref == s_batch, "batch switch changed greedy output");
        CHECK(ref == s_poll, "poll switch changed greedy output");
        CHECK(ref == s_spec, "speculative ngram switch changed greedy output");
        std::cout << "  PASS (all 5 configs produced identical greedy output, len=" << ref.size() << ")\n";
    }

    std::cout << "ALL 4 HOST NATIVE LLM ENGINE TESTS PASSED!\n";
    return 0;
}
