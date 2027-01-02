#pragma once

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

namespace akhm {

struct LlmLoadConfig {
    std::string model_path;
    std::string mmproj_path;
    int n_ctx = 4096;
    int n_threads = 2;
    int n_threads_batch = 4;
    bool use_mmap = true;
    int n_batch = 512;
    int n_ubatch = 256;
    int poll_level = 50;
    bool pin_gen_cluster = true;
    bool pin_batch_cluster = false;
    bool batch_allow_little_cores = true;
    bool enable_speculative_ngram = false;
    int vision_max_tokens = 256;
};

struct LlmModelInfo {
    bool loaded = false;
    std::string architecture;
    int model_ctx_limit = 4096;
    int active_ctx = 4096;
    bool has_chat_template = false;
    bool used_chatml_fallback = false;
    bool supports_thinking = false;
    std::string thinking_style = "NONE"; // NONE | TOGGLEABLE:<tag> | ALWAYS_ON:<tag>
    std::string memory_type = "PLAIN";   // PLAIN | SLIDING_WINDOW | RECURRENT | HYBRID
    bool can_partial_rm = true;
    bool can_shift = true;
    bool has_vision = false;
    int vision_max_image_edge = 512;
    double load_time_ms = 0.0;
};

struct LlmGenConfig {
    int64_t gen_id = 1;
    std::string prompt_utf8;
    std::vector<std::string> image_paths;
    std::vector<const uint8_t*> image_rgb_ptrs;
    std::vector<int> image_widths;
    std::vector<int> image_heights;
    bool enable_thinking = false;
    int reasoning_budget = 0;
    int max_tokens = 1024;
    float temp = 0.6f;
    float top_p = 0.9f;
    int top_k = 40;
    float repeat_penalty = 1.0f;
    bool enable_speculative_ngram = false;
    int system_keep_tokens = 0;
};

struct LlmMetrics {
    float ttft_ms = 0.0f;
    float prefill_tps = 0.0f;
    float decode_tps = 0.0f;
    int reused_tokens = 0;
    int prompt_tokens = 0;
    int gen_tokens = 0;
    int spec_drafted = 0;
    int spec_accepted = 0;
    float load_time_ms = 0.0f;
};

using TokenCallbackFn = std::function<bool(const uint8_t* data, size_t len)>;

class LlmEngine {
public:
    LlmEngine();
    ~LlmEngine();

    bool load(const LlmLoadConfig& cfg);
    void unload();
    void trim_cache();
    void request_stop(int64_t gen_id);
    void request_load_cancel();

    // Runtime thread & pinning update without reloading model (for thermal & tuning)
    bool update_runtime_tuning(int n_threads,
                               int n_threads_batch,
                               int poll_level,
                               bool pin_gen_cluster,
                               bool pin_batch_cluster,
                               bool batch_allow_little_cores);

    // Pre-decode system prompt so Turn 1 starts from cached prefix / checkpoint
    bool predecode_system_prompt(const std::string& system_prompt_formatted);

    // Save/load per-chat KV state tied to model fingerprint + library version
    bool save_chat_state(const std::string& file_path, const std::string& model_fingerprint);
    bool load_chat_state(const std::string& file_path, const std::string& model_fingerprint);

    int count_tokens(const std::string& text_utf8);
    std::string format_chat(const std::vector<std::string>& roles,
                            const std::vector<std::string>& contents,
                            bool add_assistant,
                            bool enable_thinking);

    float generate(const LlmGenConfig& cfg, const TokenCallbackFn& on_token);

    LlmModelInfo get_model_info() const;
    LlmMetrics get_last_metrics() const;
    std::string get_last_error() const;
    bool last_prompt_opened_think() const;

    static std::string library_version_tag();

private:
    struct Impl;
    Impl* impl_;
};

} // namespace akhm
