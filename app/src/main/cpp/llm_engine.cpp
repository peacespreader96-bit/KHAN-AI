#include "llm_engine.h"

#include <fcntl.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <mutex>
#include <string>
#include <type_traits>
#include <utility>
#include <vector>

#ifdef __ANDROID__
#include <android/log.h>
#define AKHM_LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "KHAN_LLM", __VA_ARGS__)
#define AKHM_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "KHAN_LLM", __VA_ARGS__)
#else
#define AKHM_LOGI(...) do { std::fprintf(stderr, "[KHAN_LLM I] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define AKHM_LOGE(...) do { std::fprintf(stderr, "[KHAN_LLM E] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

#include "llama.h"
#include "ggml-cpu.h"
#include "chat.h"
#include "reasoning-budget.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#ifndef AKHM_LLAMA_COMMIT
#define AKHM_LLAMA_COMMIT "e805ea6e4295"
#endif

namespace akhm {

namespace {

constexpr size_t MAX_CHECKPOINT_TOTAL_BYTES = 64ULL * 1024ULL * 1024ULL;
constexpr size_t MAX_CHECKPOINT_COUNT = 4;
constexpr uint32_t KV_FILE_MAGIC = 0x564B4B41u; // "AKKV"

struct KvCheckpoint {
    std::vector<llama_token> tokens;
    std::vector<uint8_t> data;
    llama_state_seq_flags flags = 0;
};

template <typename T>
std::string extract_prompt_str(const T& p) {
    if constexpr (std::is_convertible_v<T, std::string>) {
        return std::string(p);
    } else {
        return p.str();
    }
}

std::string trim_right_ws(const std::string& s) {
    size_t end = s.size();
    while (end > 0 && std::isspace(static_cast<unsigned char>(s[end - 1]))) {
        --end;
    }
    return s.substr(0, end);
}

bool ends_with_str(const std::string& s, const std::string& suffix) {
    return !suffix.empty() && suffix.size() <= s.size() &&
           s.compare(s.size() - suffix.size(), suffix.size(), suffix) == 0;
}

size_t count_substring(const std::string& haystack, const std::string& needle) {
    if (needle.empty()) return 0;
    size_t count = 0;
    size_t pos = 0;
    while ((pos = haystack.find(needle, pos)) != std::string::npos) {
        ++count;
        pos += needle.size();
    }
    return count;
}

std::string erase_all_substring(std::string s, const std::string& needle) {
    if (needle.empty()) return s;
    size_t pos = 0;
    while ((pos = s.find(needle, pos)) != std::string::npos) {
        s.erase(pos, needle.size());
    }
    return s;
}

std::string fallback_chatml(const std::vector<std::string>& roles,
                            const std::vector<std::string>& contents,
                            bool add_ass) {
    std::string out;
    out.reserve(1024);
    for (size_t i = 0; i < roles.size(); ++i) {
        out += "<|im_start|>" + roles[i] + "\n" + contents[i] + "<|im_end|>\n";
    }
    if (add_ass) out += "<|im_start|>assistant\n";
    return out;
}

// Reads cpuinfo_max_freq for all CPUs and returns non-slowest cluster core indices
// sorted descending by frequency.
std::vector<int> detect_fast_core_indices(int* out_total_cores = nullptr) {
    std::vector<std::pair<int, long long>> freqs;
    freqs.reserve(16);
    long long min_freq = -1;
    long long max_freq = 0;
    for (int cpu = 0; cpu < 16; ++cpu) {
        std::string path = "/sys/devices/system/cpu/cpu" + std::to_string(cpu) + "/cpufreq/cpuinfo_max_freq";
        std::ifstream f(path);
        long long khz = 0;
        if (f >> khz && khz > 0) {
            freqs.emplace_back(cpu, khz);
            if (khz > max_freq) max_freq = khz;
            if (min_freq < 0 || khz < min_freq) min_freq = khz;
        }
    }
    if (out_total_cores) {
        *out_total_cores = static_cast<int>(freqs.size());
    }
    std::vector<int> fast;
    if (freqs.empty() || max_freq <= 0) return fast;

    // Exclude slowest cluster when multiple clusters exist (e.g. 2 big + 6 little or 1+3+4)
    const bool heterogeneous = (min_freq > 0 && max_freq > (min_freq * 105LL) / 100LL);
    std::sort(freqs.begin(), freqs.end(), [](const auto& a, const auto& b) {
        return a.second > b.second;
    });
    for (const auto& kv : freqs) {
        if (kv.first >= GGML_MAX_N_THREADS) continue;
        if (!heterogeneous || kv.second > (min_freq * 105LL) / 100LL) {
            fast.push_back(kv.first);
        }
    }
    return fast;
}

void advise_gguf_readahead(const std::string& path) {
    int fd = ::open(path.c_str(), O_RDONLY);
    if (fd >= 0) {
        ::posix_fadvise(fd, 0, 0, POSIX_FADV_WILLNEED);
        ::close(fd);
    }
}

bool is_known_think_tag(const std::string& piece,
                        const std::string& start_tag,
                        const std::vector<std::string>& end_tags) {
    if (piece.empty()) return false;
    if (!start_tag.empty() && piece.find(start_tag) != std::string::npos) return true;
    for (const auto& et : end_tags) {
        if (!et.empty() && piece.find(et) != std::string::npos) return true;
    }
    static const char* kTags[] = {
        "<think>", "</think>", "[THINK]", "[/THINK]",
        "<|channel>thought", "<channel|>",
        "<thought>", "</thought>",
        "<|begin_of_thought|>", "<|end_of_thought|>"
    };
    for (const char* t : kTags) {
        if (piece.find(t) != std::string::npos) return true;
    }
    return false;
}

int32_t decode_tokens_seq0(llama_context* ctx, llama_token* tokens, int32_t n_tokens) {
#if defined(__clang__)
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
#endif
    llama_batch batch = llama_batch_get_one(tokens, n_tokens);
    int32_t rc = llama_decode(ctx, batch);
#if defined(__clang__)
#pragma clang diagnostic pop
#endif
    return rc;
}

// Prompt n-gram drafter (no draft model): searches history for the last 3 tokens
// and proposes up to max_draft continuation tokens.
std::vector<llama_token> draft_prompt_ngram(const std::vector<llama_token>& history,
                                            llama_token last_tok,
                                            int max_draft = 4) {
    std::vector<llama_token> draft;
    if (history.size() < 4 || max_draft <= 0) return draft;
    const size_t n = history.size();
    const llama_token k0 = history[n - 2];
    const llama_token k1 = history[n - 1];
    const llama_token k2 = last_tok;

    // Search backward from n - 3 down to 2 for a 3-gram match
    for (size_t i = n - 3; i >= 2; --i) {
        if (history[i - 2] == k0 && history[i - 1] == k1 && history[i] == k2) {
            for (int d = 1; d <= max_draft && (i + static_cast<size_t>(d)) < n; ++d) {
                draft.push_back(history[i + static_cast<size_t>(d)]);
            }
            if (!draft.empty()) return draft;
        }
        if (i == 2) break;
    }
    return draft;
}

std::once_flag g_llama_backend_once;

} // namespace

struct LlmEngine::Impl {
    mutable std::mutex mtx;
    mutable std::mutex meta_mtx;

    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    common_chat_templates_ptr chat_templates;
    mtmd_context* mtmd = nullptr;
    ggml_threadpool_t tp_gen = nullptr;
    ggml_threadpool_t tp_batch = nullptr;
    std::vector<ggml_threadpool_t> retired_threadpools;

    LlmModelInfo info;
    LlmMetrics last_metrics;
    std::string last_error;
    bool last_prompt_opened_think = false;

    std::string last_thinking_start_tag;
    std::vector<std::string> last_thinking_end_tags;
    std::vector<std::string> last_additional_stops;

    int n_ctx = 4096;
    int n_batch = 512;
    int n_ubatch = 256;
    int n_threads = 2;
    int n_threads_batch = 4;
    int poll_level = 50;
    bool pin_gen_cluster = true;
    bool pin_batch_cluster = false;
    bool batch_allow_little_cores = true;

    std::vector<llama_token> cached_tokens;
    std::vector<KvCheckpoint> checkpoints;
    std::vector<llama_token> system_prefix_tokens;

    // Vision encoded image cache for follow-up turns
    std::vector<std::string> cached_vision_paths;
    std::string cached_vision_prompt_prefix;
    llama_pos cached_vision_n_past = 0;

    std::atomic<int64_t> active_gen_id{0};
    std::atomic<int64_t> cancelled_gen_id{0};
    std::atomic<bool> load_cancelled{false};
    std::atomic<bool> unload_requested{false};

    void set_error(const std::string& e) {
        std::lock_guard<std::mutex> lk(meta_mtx);
        last_error = e;
    }

    bool is_stopped(int64_t gen_id) const {
        return unload_requested.load(std::memory_order_acquire) ||
               cancelled_gen_id.load(std::memory_order_acquire) >= gen_id;
    }

    static bool abort_cb(void* data) {
        auto* self = static_cast<Impl*>(data);
        if (!self) return false;
        if (self->unload_requested.load(std::memory_order_acquire)) return true;
        const int64_t active = self->active_gen_id.load(std::memory_order_acquire);
        if (active <= 0) return false;
        return self->cancelled_gen_id.load(std::memory_order_acquire) >= active;
    }

    static bool progress_cb(float /*progress*/, void* data) {
        auto* self = static_cast<Impl*>(data);
        if (!self) return true;
        if (self->load_cancelled.load(std::memory_order_acquire) ||
            self->unload_requested.load(std::memory_order_acquire)) {
            return false; // Immediately abort model load
        }
        return true;
    }

    void clear_vision_cache_locked() {
        cached_vision_paths.clear();
        cached_vision_prompt_prefix.clear();
        cached_vision_n_past = 0;
    }

    void attach_threadpools_locked(int gen_t, int batch_t, int poll,
                                   bool pin_gen, bool pin_batch, bool allow_little_batch) {
        if (!ctx) return;
        llama_synchronize(ctx);
        llama_detach_threadpool(ctx);
        // Retire old threadpools instead of freeing while ctx is alive:
        // ggml_backend_cpu_set_threadpool() pauses the previously bound pool pointer
        // on the next graph_compute before overwriting it.
        if (tp_gen) {
            ggml_threadpool_pause(tp_gen);
            retired_threadpools.push_back(tp_gen);
            tp_gen = nullptr;
        }
        if (tp_batch) {
            ggml_threadpool_pause(tp_batch);
            retired_threadpools.push_back(tp_batch);
            tp_batch = nullptr;
        }

        int total_cores = 0;
        const auto fast_cores = detect_fast_core_indices(&total_cores);
        const int safe_gen = std::clamp(gen_t, 1, 8);
        const int safe_batch = std::clamp(batch_t, 1, 8);
        const int safe_poll = std::clamp(poll, 0, 100);

        ggml_threadpool_params tpp_gen = ggml_threadpool_params_default(safe_gen);
        tpp_gen.prio = GGML_SCHED_PRIO_HIGH;
        tpp_gen.poll = safe_poll;
        if (pin_gen && !fast_cores.empty()) {
            std::memset(tpp_gen.cpumask, 0, sizeof(tpp_gen.cpumask));
            const size_t cnt = std::min<size_t>(static_cast<size_t>(safe_gen), fast_cores.size());
            for (size_t i = 0; i < cnt; ++i) {
                tpp_gen.cpumask[fast_cores[i]] = true;
            }
            tpp_gen.strict_cpu = (static_cast<size_t>(safe_gen) <= fast_cores.size());
        } else {
            tpp_gen.strict_cpu = false;
        }

        ggml_threadpool_params tpp_batch = ggml_threadpool_params_default(safe_batch);
        tpp_batch.prio = GGML_SCHED_PRIO_HIGH;
        tpp_batch.poll = safe_poll;
        if (pin_batch && !allow_little_batch && !fast_cores.empty()) {
            std::memset(tpp_batch.cpumask, 0, sizeof(tpp_batch.cpumask));
            const size_t cnt = std::min<size_t>(static_cast<size_t>(safe_batch), fast_cores.size());
            for (size_t i = 0; i < cnt; ++i) {
                tpp_batch.cpumask[fast_cores[i]] = true;
            }
            tpp_batch.strict_cpu = (static_cast<size_t>(safe_batch) <= fast_cores.size());
        } else {
            tpp_batch.strict_cpu = false;
        }

        tp_gen = ggml_threadpool_new(&tpp_gen);
        tp_batch = ggml_threadpool_new(&tpp_batch);
        llama_set_n_threads(ctx, safe_gen, safe_batch);
        if (tp_gen && tp_batch) {
            llama_attach_threadpool(ctx, tp_gen, tp_batch);
        } else {
            if (tp_gen) { ggml_threadpool_free(tp_gen); tp_gen = nullptr; }
            if (tp_batch) { ggml_threadpool_free(tp_batch); tp_batch = nullptr; }
        }
        n_threads = safe_gen;
        n_threads_batch = safe_batch;
        poll_level = safe_poll;
        pin_gen_cluster = pin_gen;
        pin_batch_cluster = pin_batch;
        batch_allow_little_cores = allow_little_batch;
    }

    void save_checkpoint_locked(const std::vector<llama_token>& tokens) {
        if (!ctx || tokens.empty()) return;
        llama_state_seq_flags flags = LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY;
        size_t sz = llama_state_seq_get_size_ext(ctx, 0, flags);
        if (sz == 0) {
            flags = 0;
            sz = llama_state_seq_get_size_ext(ctx, 0, flags);
        }
        if (sz == 0 || sz > MAX_CHECKPOINT_TOTAL_BYTES) return;

        std::vector<uint8_t> buf(sz);
        size_t written = llama_state_seq_get_data_ext(ctx, buf.data(), buf.size(), 0, flags);
        if (written == 0) return;
        buf.resize(written);

        // Replace existing checkpoint with identical token length if present
        for (auto& cp : checkpoints) {
            if (cp.tokens == tokens) {
                cp.data = std::move(buf);
                cp.flags = flags;
                return;
            }
        }

        size_t total = written;
        for (const auto& cp : checkpoints) total += cp.data.size();
        while (!checkpoints.empty() &&
               (total > MAX_CHECKPOINT_TOTAL_BYTES || checkpoints.size() >= MAX_CHECKPOINT_COUNT)) {
            // Preserve index 0 if it is the system prompt checkpoint when we have >1 checkpoints
            size_t evict_idx = (checkpoints.size() > 1 && !system_prefix_tokens.empty() &&
                                checkpoints[0].tokens == system_prefix_tokens) ? 1 : 0;
            total -= checkpoints[evict_idx].data.size();
            checkpoints.erase(checkpoints.begin() + static_cast<ptrdiff_t>(evict_idx));
        }
        checkpoints.push_back(KvCheckpoint{tokens, std::move(buf), flags});
    }

    size_t try_restore_checkpoint_locked(const std::vector<llama_token>& prompt_tokens) {
        if (!ctx || checkpoints.empty() || prompt_tokens.empty()) return 0;
        const KvCheckpoint* best = nullptr;
        size_t best_len = 0;
        for (const auto& cp : checkpoints) {
            if (cp.tokens.size() >= prompt_tokens.size()) continue;
            if (cp.tokens.size() <= best_len) continue;
            if (std::equal(cp.tokens.begin(), cp.tokens.end(), prompt_tokens.begin())) {
                best = &cp;
                best_len = cp.tokens.size();
            }
        }
        if (!best) return 0;
        llama_memory_clear(llama_get_memory(ctx), false);
        size_t restored = llama_state_seq_set_data_ext(ctx, best->data.data(), best->data.size(), 0, best->flags);
        if (restored == 0) {
            llama_memory_clear(llama_get_memory(ctx), false);
            return 0;
        }
        AKHM_LOGI("Restored KV checkpoint: %zu tokens (%zu KB, flags=%u)", best_len, best->data.size() / 1024, best->flags);
        return best_len;
    }

    void free_locked() {
        if (mtmd) { mtmd_free(mtmd); mtmd = nullptr; }
        if (ctx) {
            llama_detach_threadpool(ctx);
            llama_free(ctx);
            ctx = nullptr;
        }
        if (tp_gen) { ggml_threadpool_free(tp_gen); tp_gen = nullptr; }
        if (tp_batch) { ggml_threadpool_free(tp_batch); tp_batch = nullptr; }
        for (ggml_threadpool_t rtp : retired_threadpools) {
            if (rtp) ggml_threadpool_free(rtp);
        }
        retired_threadpools.clear();
        chat_templates.reset();
        if (model) { llama_model_free(model); model = nullptr; }
        vocab = nullptr;
        last_thinking_start_tag.clear();
        last_thinking_end_tags.clear();
        last_additional_stops.clear();
        cached_tokens.clear();
        checkpoints.clear();
        system_prefix_tokens.clear();
        clear_vision_cache_locked();
        active_gen_id.store(0, std::memory_order_release);
        cancelled_gen_id.store(0, std::memory_order_release);
        load_cancelled.store(false, std::memory_order_release);
        unload_requested.store(false, std::memory_order_release);

        std::lock_guard<std::mutex> mlk(meta_mtx);
        info = LlmModelInfo{};
        last_metrics = LlmMetrics{};
        last_prompt_opened_think = false;
    }
};

LlmEngine::LlmEngine() : impl_(new Impl()) {}
LlmEngine::~LlmEngine() {
    unload();
    delete impl_;
}

std::string LlmEngine::library_version_tag() {
    return std::string("llama-") + AKHM_LLAMA_COMMIT;
}

bool LlmEngine::load(const LlmLoadConfig& cfg) {
    std::call_once(g_llama_backend_once, []() { llama_backend_init(); });

    std::lock_guard<std::mutex> lock(impl_->mtx);
    impl_->free_locked();
    impl_->set_error("");
    impl_->load_cancelled.store(false, std::memory_order_release);

    if (cfg.model_path.empty()) {
        impl_->set_error("Empty model path.");
        return false;
    }

    const auto t_load_start = std::chrono::steady_clock::now();
    if (cfg.use_mmap) {
        advise_gguf_readahead(cfg.model_path);
    }

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    // mmap on, mlock off (LLAMA_LOAD_MODE_MMAP does not mlock)
    mparams.load_mode = cfg.use_mmap ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;
    mparams.progress_callback = Impl::progress_cb;
    mparams.progress_callback_user_data = impl_;

    llama_model* model = llama_model_load_from_file(cfg.model_path.c_str(), mparams);
    if (!model) {
        if (impl_->load_cancelled.load(std::memory_order_acquire) ||
            impl_->unload_requested.load(std::memory_order_acquire)) {
            impl_->set_error("Model loading stopped.");
        } else {
            impl_->set_error("Failed to load model (file may be truncated, unsupported architecture, or too large for RAM).");
        }
        return false;
    }

    // Read architecture and native context limit from GGUF metadata
    char arch_buf[128] = {0};
    std::string arch = "unknown";
    if (llama_model_meta_val_str(model, "general.architecture", arch_buf, sizeof(arch_buf)) > 0) {
        arch = arch_buf;
    }
    const int32_t model_ctx_train = llama_model_n_ctx_train(model);
    const int model_ctx_limit = model_ctx_train > 0 ? static_cast<int>(model_ctx_train) : 4096;
    const int requested_ctx = cfg.n_ctx > 0 ? cfg.n_ctx : 4096;
    const int safe_ctx = std::clamp(std::min(requested_ctx, model_ctx_limit), 512, 4096);

    const bool has_mmproj = !cfg.mmproj_path.empty();
    const int chosen_ubatch = std::clamp(cfg.n_ubatch > 0 ? cfg.n_ubatch : (has_mmproj ? 512 : 256), 64, 1024);
    const int chosen_batch = std::clamp(cfg.n_batch > 0 ? cfg.n_batch : std::max(512, chosen_ubatch), chosen_ubatch, 2048);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(safe_ctx);
    cparams.n_batch = static_cast<uint32_t>(chosen_batch);
    cparams.n_ubatch = static_cast<uint32_t>(chosen_ubatch);
    cparams.n_threads = std::clamp(cfg.n_threads, 1, 8);
    cparams.n_threads_batch = std::clamp(cfg.n_threads_batch, 1, 8);
    cparams.offload_kqv = false;
    cparams.op_offload = false;
    cparams.no_perf = true;
    // Spec: F16 KV cache, flash attention auto
    cparams.type_k = GGML_TYPE_F16;
    cparams.type_v = GGML_TYPE_F16;
    cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;

    llama_context* ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        impl_->set_error("Failed to allocate model context (insufficient RAM for context size " + std::to_string(safe_ctx) + ").");
        llama_model_free(model);
        return false;
    }

    llama_set_abort_callback(ctx, Impl::abort_cb, impl_);

    impl_->model = model;
    impl_->ctx = ctx;
    impl_->vocab = llama_model_get_vocab(model);
    impl_->n_ctx = safe_ctx;
    impl_->n_batch = chosen_batch;
    impl_->n_ubatch = chosen_ubatch;

    impl_->attach_threadpools_locked(
        cfg.n_threads, cfg.n_threads_batch, cfg.poll_level,
        cfg.pin_gen_cluster, cfg.pin_batch_cluster, cfg.batch_allow_little_cores
    );

    // Warm up & live-probe memory capabilities (can_partial_rm, can_shift, memory_type)
    const bool is_recurrent = llama_model_is_recurrent(model);
    const bool is_hybrid = llama_model_is_hybrid(model);
    char swa_buf[64] = {0};
    const std::string swa_key = arch + ".attention.sliding_window";
    const bool has_swa = llama_model_meta_val_str(model, swa_key.c_str(), swa_buf, sizeof(swa_buf)) > 0;

    llama_memory_t mem = llama_get_memory(ctx);
    const bool can_shift = llama_memory_can_shift(mem);
    bool can_partial_rm = !(is_recurrent || is_hybrid);

    // Perform 2-token warm-up + partial-removal probe
    {
        llama_token bos = llama_vocab_bos(impl_->vocab);
        if (bos == LLAMA_TOKEN_NULL) bos = 1;
        llama_token warmup_toks[2] = {bos, bos};
        if (decode_tokens_seq0(ctx, warmup_toks, 2) == 0) {
            can_partial_rm = llama_memory_seq_rm(mem, 0, 1, -1);
        }
        llama_memory_clear(mem, true);
    }

    std::string memory_type = "PLAIN";
    if (is_hybrid) memory_type = "HYBRID";
    else if (is_recurrent) memory_type = "RECURRENT";
    else if (has_swa) memory_type = "SLIDING_WINDOW";

    // Vision mmproj pairing
    mtmd_context* mctx = nullptr;
    int vision_max_edge = 512;
    if (has_mmproj) {
        mtmd_context_params mp = mtmd_context_params_default();
        mp.use_gpu = false;
        mp.n_threads = std::clamp(cfg.n_threads_batch, 1, 6);
        mp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
        mp.print_timings = false;
        mp.warmup = false;
        const int actual_ubatch = static_cast<int>(llama_n_ubatch(ctx));
        mp.image_max_tokens = std::clamp(cfg.vision_max_tokens > 0 ? cfg.vision_max_tokens : 256, 128, actual_ubatch);
        mctx = mtmd_init_from_file(cfg.mmproj_path.c_str(), model, mp);
        if (!mctx) {
            impl_->set_error("Vision projector (mmproj) does not match this model or failed to initialize. Running text-only.");
            AKHM_LOGE("mtmd_init_from_file failed for %s", cfg.mmproj_path.c_str());
        } else if (!mtmd_support_vision(mctx)) {
            mtmd_free(mctx);
            mctx = nullptr;
            impl_->set_error("Attached projector does not support vision inputs. Running text-only.");
        } else {
            vision_max_edge = 768;
        }
    }
    impl_->mtmd = mctx;

    // Jinja chat template + thinking capability probe
    bool has_tmpl = false;
    bool used_chatml_fb = false;
    bool supports_think = false;
    std::string think_style = "NONE";
    const char* raw_tmpl = llama_model_chat_template(model, nullptr);
    has_tmpl = (raw_tmpl != nullptr && raw_tmpl[0] != '\0');

    try {
        impl_->chat_templates = common_chat_templates_init(model, "");
        if (impl_->chat_templates && has_tmpl) {
            common_chat_templates_inputs probe_on;
            probe_on.use_jinja = true;
            probe_on.add_generation_prompt = true;
            probe_on.enable_thinking = true;
            probe_on.reasoning_format = COMMON_REASONING_FORMAT_DEEPSEEK;
            common_chat_msg um;
            um.role = "user";
            um.content = "hi";
            probe_on.messages.push_back(std::move(um));

            common_chat_templates_inputs probe_off = probe_on;
            probe_off.enable_thinking = false;

            const common_chat_params pp_on = common_chat_templates_apply(impl_->chat_templates.get(), probe_on);
            const common_chat_params pp_off = common_chat_templates_apply(impl_->chat_templates.get(), probe_off);
            const std::string p_on = extract_prompt_str(pp_on.prompt);
            const std::string p_off = extract_prompt_str(pp_off.prompt);

            const bool jinja_flag = common_chat_templates_support_enable_thinking(impl_->chat_templates.get());
            const bool prompts_differ = (p_on != p_off);
            const std::string tag_suffix = pp_on.thinking_start_tag.empty() ? "JINJA" : pp_on.thinking_start_tag;

            if ((jinja_flag || pp_on.supports_thinking) && prompts_differ) {
                supports_think = true;
                think_style = "TOGGLEABLE:" + tag_suffix;
            } else if (pp_on.supports_thinking) {
                supports_think = true;
                think_style = "ALWAYS_ON:" + tag_suffix;
            } else if (jinja_flag) {
                supports_think = true;
                think_style = "TOGGLEABLE:" + tag_suffix;
            }
        } else {
            used_chatml_fb = true;
        }
    } catch (const std::exception& e) {
        AKHM_LOGE("Jinja template init error: %s (using ChatML fallback)", e.what());
        impl_->chat_templates.reset();
        used_chatml_fb = true;
    }

    const double load_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t_load_start).count();

    {
        std::lock_guard<std::mutex> mlk(impl_->meta_mtx);
        impl_->info.loaded = true;
        impl_->info.architecture = arch;
        impl_->info.model_ctx_limit = model_ctx_limit;
        impl_->info.active_ctx = safe_ctx;
        impl_->info.has_chat_template = has_tmpl;
        impl_->info.used_chatml_fallback = used_chatml_fb;
        impl_->info.supports_thinking = supports_think;
        impl_->info.thinking_style = think_style;
        impl_->info.memory_type = memory_type;
        impl_->info.can_partial_rm = can_partial_rm;
        impl_->info.can_shift = can_shift;
        impl_->info.has_vision = (mctx != nullptr);
        impl_->info.vision_max_image_edge = vision_max_edge;
        impl_->info.load_time_ms = load_ms;
        impl_->last_metrics = LlmMetrics{};
        impl_->last_metrics.load_time_ms = static_cast<float>(load_ms);
    }

    AKHM_LOGI("Loaded arch=%s ctx=%d/%d mem=%s partial_rm=%d shift=%d jinja=%d think=%s vision=%d load=%.0fms",
              arch.c_str(), safe_ctx, model_ctx_limit, memory_type.c_str(),
              can_partial_rm ? 1 : 0, can_shift ? 1 : 0, has_tmpl ? 1 : 0,
              think_style.c_str(), mctx ? 1 : 0, load_ms);
    return true;
}

void LlmEngine::unload() {
    impl_->unload_requested.store(true, std::memory_order_release);
    impl_->load_cancelled.store(true, std::memory_order_release);
    std::lock_guard<std::mutex> lock(impl_->mtx);
    impl_->free_locked();
}

void LlmEngine::trim_cache() {
    if (!impl_->mtx.try_lock()) return;
    std::lock_guard<std::mutex> lock(impl_->mtx, std::adopt_lock);
    if (impl_->ctx) {
        llama_memory_clear(llama_get_memory(impl_->ctx), false);
    }
    impl_->cached_tokens.clear();
    impl_->checkpoints.clear();
    impl_->clear_vision_cache_locked();
}

void LlmEngine::request_stop(int64_t gen_id) {
    impl_->load_cancelled.store(true, std::memory_order_release);
    int64_t target = gen_id > 0 ? gen_id : impl_->active_gen_id.load(std::memory_order_acquire);
    int64_t prev = impl_->cancelled_gen_id.load(std::memory_order_acquire);
    while (target > prev &&
           !impl_->cancelled_gen_id.compare_exchange_weak(prev, target, std::memory_order_acq_rel)) {
    }
}

void LlmEngine::request_load_cancel() {
    impl_->load_cancelled.store(true, std::memory_order_release);
}

bool LlmEngine::update_runtime_tuning(int n_threads,
                                      int n_threads_batch,
                                      int poll_level,
                                      bool pin_gen_cluster,
                                      bool pin_batch_cluster,
                                      bool batch_allow_little_cores) {
    std::lock_guard<std::mutex> lock(impl_->mtx);
    if (!impl_->ctx) return false;
    impl_->attach_threadpools_locked(
        n_threads, n_threads_batch, poll_level,
        pin_gen_cluster, pin_batch_cluster, batch_allow_little_cores
    );
    return true;
}

bool LlmEngine::predecode_system_prompt(const std::string& system_prompt_formatted) {
    std::lock_guard<std::mutex> lock(impl_->mtx);
    if (!impl_->ctx || !impl_->vocab || system_prompt_formatted.empty()) return false;

    const int n_est = -llama_tokenize(impl_->vocab, system_prompt_formatted.c_str(),
                                      static_cast<int32_t>(system_prompt_formatted.size()), nullptr, 0, false, true);
    if (n_est <= 0 || n_est >= impl_->n_ctx - 64) return false;

    std::vector<llama_token> toks(static_cast<size_t>(n_est));
    const int n_tok = llama_tokenize(impl_->vocab, system_prompt_formatted.c_str(),
                                     static_cast<int32_t>(system_prompt_formatted.size()),
                                     toks.data(), static_cast<int32_t>(toks.size()), false, true);
    if (n_tok <= 0) return false;
    toks.resize(static_cast<size_t>(n_tok));
    if (llama_vocab_get_add_bos(impl_->vocab)) {
        llama_token bos = llama_vocab_bos(impl_->vocab);
        if (bos != LLAMA_TOKEN_NULL && !toks.empty() && toks[0] != bos) {
            toks.insert(toks.begin(), bos);
        }
    }

    if (impl_->cached_tokens == toks) return true;

    llama_memory_clear(llama_get_memory(impl_->ctx), false);
    impl_->cached_tokens.clear();
    for (size_t i = 0; i < toks.size(); i += static_cast<size_t>(impl_->n_batch)) {
        int chunk = static_cast<int>(std::min<size_t>(static_cast<size_t>(impl_->n_batch), toks.size() - i));
        if (decode_tokens_seq0(impl_->ctx, toks.data() + i, chunk) != 0) {
            llama_memory_clear(llama_get_memory(impl_->ctx), false);
            return false;
        }
    }
    impl_->cached_tokens = toks;
    impl_->system_prefix_tokens = toks;
    bool need_cp = false;
    {
        std::lock_guard<std::mutex> mlk(impl_->meta_mtx);
        need_cp = !impl_->info.can_partial_rm;
    }
    if (need_cp) {
        impl_->save_checkpoint_locked(toks);
    }
    return true;
}

bool LlmEngine::save_chat_state(const std::string& file_path, const std::string& model_fingerprint) {
    std::lock_guard<std::mutex> lock(impl_->mtx);
    if (!impl_->ctx || impl_->cached_tokens.empty() || file_path.empty() || model_fingerprint.empty()) {
        return false;
    }
    const size_t state_sz = llama_state_seq_get_size_ext(impl_->ctx, 0, 0);
    if (state_sz == 0) return false;
    std::vector<uint8_t> state_buf(state_sz);
    const size_t written = llama_state_seq_get_data_ext(impl_->ctx, state_buf.data(), state_buf.size(), 0, 0);
    if (written == 0) return false;
    state_buf.resize(written);

    const std::string lib_ver = library_version_tag();
    const std::string tmp_path = file_path + ".tmp";
    std::ofstream out(tmp_path, std::ios::binary | std::ios::trunc);
    if (!out) return false;

    const uint32_t magic = KV_FILE_MAGIC;
    const uint32_t ver_len = static_cast<uint32_t>(lib_ver.size());
    const uint32_t fp_len = static_cast<uint32_t>(model_fingerprint.size());
    const uint32_t tok_cnt = static_cast<uint32_t>(impl_->cached_tokens.size());
    const uint64_t data_len = static_cast<uint64_t>(state_buf.size());

    out.write(reinterpret_cast<const char*>(&magic), sizeof(magic));
    out.write(reinterpret_cast<const char*>(&ver_len), sizeof(ver_len));
    out.write(lib_ver.data(), ver_len);
    out.write(reinterpret_cast<const char*>(&fp_len), sizeof(fp_len));
    out.write(model_fingerprint.data(), fp_len);
    out.write(reinterpret_cast<const char*>(&tok_cnt), sizeof(tok_cnt));
    out.write(reinterpret_cast<const char*>(impl_->cached_tokens.data()),
              static_cast<std::streamsize>(tok_cnt * sizeof(llama_token)));
    out.write(reinterpret_cast<const char*>(&data_len), sizeof(data_len));
    out.write(reinterpret_cast<const char*>(state_buf.data()), static_cast<std::streamsize>(state_buf.size()));
    out.flush();
    const bool ok = out.good();
    out.close();
    if (!ok) {
        std::remove(tmp_path.c_str());
        return false;
    }
    if (std::rename(tmp_path.c_str(), file_path.c_str()) != 0) {
        std::remove(tmp_path.c_str());
        return false;
    }
    return true;
}

bool LlmEngine::load_chat_state(const std::string& file_path, const std::string& model_fingerprint) {
    std::lock_guard<std::mutex> lock(impl_->mtx);
    if (!impl_->ctx || file_path.empty() || model_fingerprint.empty()) return false;

    std::ifstream in(file_path, std::ios::binary);
    if (!in) return false;

    uint32_t magic = 0, ver_len = 0, fp_len = 0, tok_cnt = 0;
    in.read(reinterpret_cast<char*>(&magic), sizeof(magic));
    if (!in || magic != KV_FILE_MAGIC) return false;

    in.read(reinterpret_cast<char*>(&ver_len), sizeof(ver_len));
    if (!in || ver_len == 0 || ver_len > 256) return false;
    std::string lib_ver(ver_len, '\0');
    in.read(lib_ver.data(), ver_len);
    if (!in || lib_ver != library_version_tag()) return false; // Never reuse across library versions

    in.read(reinterpret_cast<char*>(&fp_len), sizeof(fp_len));
    if (!in || fp_len == 0 || fp_len > 256) return false;
    std::string fp(fp_len, '\0');
    in.read(fp.data(), fp_len);
    if (!in || fp != model_fingerprint) return false; // Never reuse across models

    in.read(reinterpret_cast<char*>(&tok_cnt), sizeof(tok_cnt));
    if (!in || tok_cnt == 0 || tok_cnt > static_cast<uint32_t>(impl_->n_ctx)) return false;
    std::vector<llama_token> toks(tok_cnt);
    in.read(reinterpret_cast<char*>(toks.data()), static_cast<std::streamsize>(tok_cnt * sizeof(llama_token)));
    if (!in) return false;

    uint64_t data_len = 0;
    in.read(reinterpret_cast<char*>(&data_len), sizeof(data_len));
    if (!in || data_len == 0 || data_len > 256ULL * 1024ULL * 1024ULL) return false;
    std::vector<uint8_t> state_buf(static_cast<size_t>(data_len));
    in.read(reinterpret_cast<char*>(state_buf.data()), static_cast<std::streamsize>(data_len));
    if (!in) return false;

    llama_memory_clear(llama_get_memory(impl_->ctx), false);
    const size_t restored = llama_state_seq_set_data_ext(impl_->ctx, state_buf.data(), state_buf.size(), 0, 0);
    if (restored == 0) {
        llama_memory_clear(llama_get_memory(impl_->ctx), false);
        impl_->cached_tokens.clear();
        return false;
    }
    impl_->cached_tokens = std::move(toks);
    impl_->clear_vision_cache_locked();
    bool need_cp = false;
    {
        std::lock_guard<std::mutex> mlk(impl_->meta_mtx);
        need_cp = !impl_->info.can_partial_rm;
    }
    if (need_cp) {
        impl_->save_checkpoint_locked(impl_->cached_tokens);
    }
    return true;
}

int LlmEngine::count_tokens(const std::string& text_utf8) {
    std::lock_guard<std::mutex> lock(impl_->mtx);
    if (!impl_->vocab || text_utf8.empty()) return 0;
    const int n = -llama_tokenize(impl_->vocab, text_utf8.c_str(), static_cast<int32_t>(text_utf8.size()),
                                  nullptr, 0, false, true);
    return n > 0 ? n : -1;
}

std::string LlmEngine::format_chat(const std::vector<std::string>& roles,
                                   const std::vector<std::string>& contents,
                                   bool add_assistant,
                                   bool enable_thinking) {
    std::lock_guard<std::mutex> lock(impl_->mtx);
    impl_->last_thinking_start_tag.clear();
    impl_->last_thinking_end_tags.clear();
    impl_->last_additional_stops.clear();
    {
        std::lock_guard<std::mutex> mlk(impl_->meta_mtx);
        impl_->last_prompt_opened_think = false;
    }

    const size_t n = std::min(roles.size(), contents.size());
    bool has_tmpl = false;
    bool supports_think = false;
    {
        std::lock_guard<std::mutex> mlk(impl_->meta_mtx);
        has_tmpl = impl_->info.has_chat_template;
        supports_think = impl_->info.supports_thinking;
    }

    // Always use llama.cpp's Jinja engine when the model has a template
    if (impl_->chat_templates && has_tmpl && n > 0) {
        try {
            common_chat_templates_inputs inputs;
            inputs.use_jinja = true;
            inputs.add_generation_prompt = add_assistant;
            inputs.enable_thinking = (supports_think && enable_thinking);
            inputs.reasoning_format = COMMON_REASONING_FORMAT_DEEPSEEK;
            inputs.messages.reserve(n);
            for (size_t i = 0; i < n; ++i) {
                common_chat_msg msg;
                msg.role = roles[i];
                msg.content = contents[i];
                inputs.messages.push_back(std::move(msg));
            }
            const common_chat_params params = common_chat_templates_apply(impl_->chat_templates.get(), inputs);
            impl_->last_additional_stops = params.additional_stops;
            impl_->last_thinking_start_tag = params.thinking_start_tag;
            impl_->last_thinking_end_tags = params.thinking_end_tags;

            const std::string rendered = extract_prompt_str(params.prompt);
            if (add_assistant && supports_think && enable_thinking && !params.thinking_start_tag.empty()) {
                const std::string t = trim_right_ws(rendered);
                if (ends_with_str(t, params.thinking_start_tag)) {
                    std::lock_guard<std::mutex> mlk(impl_->meta_mtx);
                    impl_->last_prompt_opened_think = true;
                }
            }
            return rendered;
        } catch (const std::exception& e) {
            AKHM_LOGE("Jinja format failed: %s (falling back to ChatML)", e.what());
        }
    }

    {
        std::lock_guard<std::mutex> mlk(impl_->meta_mtx);
        impl_->info.used_chatml_fallback = true;
    }
    return fallback_chatml(roles, contents, add_assistant);
}

float LlmEngine::generate(const LlmGenConfig& cfg, const TokenCallbackFn& on_token) {
    if (!on_token) return -1.0f;

    std::lock_guard<std::mutex> lock(impl_->mtx);
    impl_->set_error("");

    if (!impl_->model || !impl_->ctx || !impl_->vocab) {
        impl_->set_error("No model is loaded.");
        return -1.0f;
    }

    impl_->active_gen_id.store(cfg.gen_id, std::memory_order_release);
    if (impl_->is_stopped(cfg.gen_id)) return 0.0f;

    const auto t_start = std::chrono::steady_clock::now();
    std::string prompt = cfg.prompt_utf8;

    llama_pos n_past = 0;
    std::vector<llama_token> prompt_tokens;
    size_t reused_tokens = 0;
    size_t evaluated_prompt_tokens = 0;

    bool can_partial_rm = true;
    bool can_shift = true;
    bool supports_think = false;
    double load_ms = 0.0;
    {
        std::lock_guard<std::mutex> mlk(impl_->meta_mtx);
        can_partial_rm = impl_->info.can_partial_rm;
        can_shift = impl_->info.can_shift;
        supports_think = impl_->info.supports_thinking;
        load_ms = impl_->info.load_time_ms;
    }

    const bool used_vision = (!cfg.image_paths.empty() && impl_->mtmd != nullptr);
    if (used_vision) {
        bool vision_kv_reused = false;
        if (!impl_->cached_vision_paths.empty() &&
            impl_->cached_vision_paths == cfg.image_paths &&
            !impl_->cached_vision_prompt_prefix.empty() &&
            prompt.size() > impl_->cached_vision_prompt_prefix.size() &&
            prompt.compare(0, impl_->cached_vision_prompt_prefix.size(), impl_->cached_vision_prompt_prefix) == 0 &&
            impl_->cached_vision_n_past > 0) {
            const std::string delta_text = prompt.substr(impl_->cached_vision_prompt_prefix.size());
            const std::string marker = mtmd_default_marker();
            if (delta_text.find(marker) == std::string::npos) {
                llama_memory_t mem = llama_get_memory(impl_->ctx);
                if (llama_memory_seq_rm(mem, 0, impl_->cached_vision_n_past, -1)) {
                    const int n_est = -llama_tokenize(impl_->vocab, delta_text.c_str(), static_cast<int32_t>(delta_text.size()),
                                                      nullptr, 0, false, true);
                    if (n_est > 0 && (impl_->cached_vision_n_past + n_est) < (impl_->n_ctx - 16)) {
                        std::vector<llama_token> delta_toks(static_cast<size_t>(n_est));
                        const int n_tok = llama_tokenize(impl_->vocab, delta_text.c_str(), static_cast<int32_t>(delta_text.size()),
                                                         delta_toks.data(), static_cast<int32_t>(delta_toks.size()), false, true);
                        if (n_tok > 0) {
                            delta_toks.resize(static_cast<size_t>(n_tok));
                            bool ok_delta = true;
                            for (size_t i = 0; i < delta_toks.size(); i += static_cast<size_t>(impl_->n_batch)) {
                                if (impl_->is_stopped(cfg.gen_id)) return 0.0f;
                                int chunk = static_cast<int>(std::min<size_t>(static_cast<size_t>(impl_->n_batch), delta_toks.size() - i));
                                if (decode_tokens_seq0(impl_->ctx, delta_toks.data() + i, chunk) != 0) {
                                    ok_delta = false;
                                    break;
                                }
                            }
                            if (ok_delta) {
                                reused_tokens = static_cast<size_t>(impl_->cached_vision_n_past);
                                evaluated_prompt_tokens = delta_toks.size();
                                n_past = impl_->cached_vision_n_past + static_cast<llama_pos>(delta_toks.size());
                                impl_->cached_vision_prompt_prefix = prompt;
                                impl_->cached_vision_n_past = n_past;
                                vision_kv_reused = true;
                            }
                        }
                    }
                }
            }
        }

        if (!vision_kv_reused) {
            llama_memory_clear(llama_get_memory(impl_->ctx), true);
            impl_->cached_tokens.clear();
            impl_->checkpoints.clear();
            impl_->clear_vision_cache_locked();

            std::vector<mtmd_bitmap*> bitmaps;
            auto init_opt = mtmd_helper_init_opt_default();
            for (size_t idx = 0; idx < cfg.image_paths.size(); ++idx) {
                mtmd_bitmap* bmp = nullptr;
                if (idx < cfg.image_rgb_ptrs.size() && idx < cfg.image_widths.size() && idx < cfg.image_heights.size() &&
                    cfg.image_rgb_ptrs[idx] != nullptr && cfg.image_widths[idx] > 0 && cfg.image_heights[idx] > 0) {
                    bmp = mtmd_bitmap_init(static_cast<uint32_t>(cfg.image_widths[idx]),
                                           static_cast<uint32_t>(cfg.image_heights[idx]),
                                           cfg.image_rgb_ptrs[idx]);
                }
                if (!bmp) {
                    auto w = mtmd_helper_bitmap_init_from_file(impl_->mtmd, cfg.image_paths[idx].c_str(), false, init_opt);
                    bmp = w.bitmap;
                }
                if (bmp) bitmaps.push_back(bmp);
            }
            if (bitmaps.empty()) {
                impl_->set_error("Failed to decode attached image.");
                return -1.0f;
            }

            const std::string marker = mtmd_default_marker();
            if (count_substring(prompt, marker) != bitmaps.size()) {
                prompt = erase_all_substring(prompt, marker);
                std::string injected;
                for (size_t i = 0; i < bitmaps.size(); ++i) injected += marker + "\n";
                prompt = injected + prompt;
            }

            bool add_bos = false;
            if (llama_vocab_get_add_bos(impl_->vocab)) {
                llama_token bos_tok = llama_vocab_bos(impl_->vocab);
                const char* bos_txt = (bos_tok != LLAMA_TOKEN_NULL) ? llama_vocab_get_text(impl_->vocab, bos_tok) : nullptr;
                add_bos = !(bos_txt && bos_txt[0] != '\0' && prompt.compare(0, std::strlen(bos_txt), bos_txt) == 0);
            }
            mtmd_input_text inp{};
            inp.text = prompt.c_str();
            inp.text_len = prompt.size();
            inp.add_special = add_bos;
            inp.parse_special = true;

            mtmd_input_chunks* chunks = mtmd_input_chunks_init();
            int32_t tok_rc = mtmd_tokenize(impl_->mtmd, chunks, &inp, bitmaps.data(), bitmaps.size());
            int32_t eval_rc = -1;
            if (tok_rc == 0) {
                eval_rc = mtmd_helper_eval_chunks(impl_->mtmd, impl_->ctx, chunks, 0, 0, impl_->n_ubatch, true, &n_past);
            }
            mtmd_input_chunks_free(chunks);
            for (auto* b : bitmaps) mtmd_bitmap_free(b);

            if (impl_->is_stopped(cfg.gen_id)) return 0.0f;
            if (tok_rc != 0 || eval_rc != 0) {
                impl_->set_error("Vision processing failed (rc=" + std::to_string(tok_rc != 0 ? tok_rc : eval_rc) + ").");
                return -1.0f;
            }
            evaluated_prompt_tokens = static_cast<size_t>(std::max<llama_pos>(0, n_past));
            impl_->cached_vision_paths = cfg.image_paths;
            impl_->cached_vision_prompt_prefix = prompt;
            impl_->cached_vision_n_past = n_past;
        }
    } else {
        impl_->clear_vision_cache_locked();
        const std::string marker = mtmd_default_marker();
        if (prompt.find(marker) != std::string::npos) {
            prompt = erase_all_substring(prompt, marker);
        }

        const int n_est = -llama_tokenize(impl_->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                                          nullptr, 0, false, true);
        if (n_est <= 0) {
            impl_->set_error("Prompt tokenization failed.");
            return -1.0f;
        }
        prompt_tokens.resize(static_cast<size_t>(n_est));
        const int n_tok = llama_tokenize(impl_->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                                         prompt_tokens.data(), static_cast<int32_t>(prompt_tokens.size()), false, true);
        if (n_tok <= 0) {
            impl_->set_error("Prompt tokenization returned empty tokens.");
            return -1.0f;
        }
        prompt_tokens.resize(static_cast<size_t>(n_tok));
        if (llama_vocab_get_add_bos(impl_->vocab)) {
            llama_token bos_tok = llama_vocab_bos(impl_->vocab);
            if (bos_tok != LLAMA_TOKEN_NULL && !prompt_tokens.empty() && prompt_tokens[0] != bos_tok) {
                prompt_tokens.insert(prompt_tokens.begin(), bos_tok);
            }
        }

        // Compute longest shared prefix with cached_tokens
        size_t common = 0;
        const size_t lim = std::min(impl_->cached_tokens.size(), prompt_tokens.size());
        while (common < lim && impl_->cached_tokens[common] == prompt_tokens[common]) {
            ++common;
        }
        if (common == prompt_tokens.size() && common > 0) {
            --common;
        }

        llama_memory_t mem = llama_get_memory(impl_->ctx);
        const int max_prompt = std::max(128, impl_->n_ctx - 128);

        // Context full: shift old turns out where supported; otherwise rebuild from system prompt + newest turns
        if (static_cast<int>(prompt_tokens.size()) > max_prompt) {
            const int n_keep = std::clamp(
                cfg.system_keep_tokens > 0 ? cfg.system_keep_tokens : static_cast<int>(impl_->system_prefix_tokens.size()),
                4, max_prompt / 3
            );
            const int excess = static_cast<int>(prompt_tokens.size()) - max_prompt;
            const int n_discard = std::max(excess, (max_prompt - n_keep) / 3);
            if (can_shift && common >= static_cast<size_t>(n_keep + n_discard)) {
                llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(n_keep), static_cast<llama_pos>(n_keep + n_discard));
                llama_memory_seq_add(mem, 0, static_cast<llama_pos>(n_keep + n_discard), -1, static_cast<llama_pos>(-n_discard));
                prompt_tokens.erase(prompt_tokens.begin() + n_keep, prompt_tokens.begin() + n_keep + n_discard);
                common -= static_cast<size_t>(n_discard);
            } else {
                // Rebuild from system prefix + newest tokens
                std::vector<llama_token> rebuilt;
                rebuilt.reserve(static_cast<size_t>(max_prompt));
                const size_t keep_sz = std::min<size_t>(static_cast<size_t>(n_keep), prompt_tokens.size());
                rebuilt.insert(rebuilt.end(), prompt_tokens.begin(), prompt_tokens.begin() + static_cast<ptrdiff_t>(keep_sz));
                const size_t tail_need = static_cast<size_t>(max_prompt) - keep_sz;
                if (tail_need > 0 && prompt_tokens.size() > keep_sz) {
                    const size_t tail_start = prompt_tokens.size() > tail_need ? prompt_tokens.size() - tail_need : keep_sz;
                    rebuilt.insert(rebuilt.end(), prompt_tokens.begin() + static_cast<ptrdiff_t>(std::max(keep_sz, tail_start)), prompt_tokens.end());
                }
                prompt_tokens = std::move(rebuilt);
                common = 0;
            }
        }

        if (common == 0) {
            common = impl_->try_restore_checkpoint_locked(prompt_tokens);
            if (common == 0) {
                llama_memory_clear(mem, false);
            }
        } else if (common < impl_->cached_tokens.size()) {
            // Need to trim suffix from cached_tokens
            if (!can_partial_rm || !llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common), -1)) {
                common = impl_->try_restore_checkpoint_locked(prompt_tokens);
                if (common == 0) {
                    llama_memory_clear(mem, false);
                }
            }
        }
        // Note: when common == impl_->cached_tokens.size(), we simply append new tokens without touching existing state!

        reused_tokens = common;
        evaluated_prompt_tokens = prompt_tokens.size() - common;

        for (size_t i = common; i < prompt_tokens.size(); i += static_cast<size_t>(impl_->n_batch)) {
            if (impl_->is_stopped(cfg.gen_id)) return 0.0f;
            int chunk = static_cast<int>(std::min<size_t>(static_cast<size_t>(impl_->n_batch), prompt_tokens.size() - i));
            if (decode_tokens_seq0(impl_->ctx, prompt_tokens.data() + i, chunk) != 0) {
                if (impl_->is_stopped(cfg.gen_id)) return 0.0f;
                impl_->set_error("Prefill decode failed (context may be full).");
                impl_->cached_tokens.clear();
                return -1.0f;
            }
        }
        impl_->cached_tokens = prompt_tokens;
        n_past = static_cast<llama_pos>(prompt_tokens.size());
    }

    const auto t_prefill_done = std::chrono::steady_clock::now();
    const double prefill_secs = std::chrono::duration<double>(t_prefill_done - t_start).count();

    // Sampler chain
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler* smpl = llama_sampler_chain_init(sparams);

    if (cfg.reasoning_budget > 0 && cfg.enable_thinking && supports_think && !impl_->last_thinking_end_tags.empty()) {
        std::vector<llama_tokens> start_seqs, end_seqs;
        auto tokenize_tag = [&](const std::string& tag) -> llama_tokens {
            llama_tokens toks;
            if (tag.empty()) return toks;
            int n = -llama_tokenize(impl_->vocab, tag.c_str(), static_cast<int32_t>(tag.size()), nullptr, 0, false, true);
            if (n > 0) {
                toks.resize(static_cast<size_t>(n));
                int w = llama_tokenize(impl_->vocab, tag.c_str(), static_cast<int32_t>(tag.size()), toks.data(), n, false, true);
                if (w > 0) toks.resize(static_cast<size_t>(w)); else toks.clear();
            }
            return toks;
        };
        if (!impl_->last_thinking_start_tag.empty()) {
            auto st = tokenize_tag(impl_->last_thinking_start_tag);
            if (!st.empty()) start_seqs.push_back(std::move(st));
        }
        for (const auto& et : impl_->last_thinking_end_tags) {
            auto toks = tokenize_tag(et);
            if (!toks.empty()) end_seqs.push_back(std::move(toks));
        }
        if (!end_seqs.empty()) {
            bool prompt_opened = false;
            {
                std::lock_guard<std::mutex> mlk(impl_->meta_mtx);
                prompt_opened = impl_->last_prompt_opened_think;
            }
            llama_sampler* rb = common_reasoning_budget_init(
                impl_->vocab, start_seqs, end_seqs, end_seqs.front(), cfg.reasoning_budget,
                prompt_opened ? REASONING_BUDGET_COUNTING : REASONING_BUDGET_IDLE
            );
            if (rb) llama_sampler_chain_add(smpl, rb);
        }
    }

    if (cfg.repeat_penalty > 1.001f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(impl_->vocab), 64, cfg.repeat_penalty, 0.0f, 0.0f));
        const size_t start = prompt_tokens.size() > 64 ? prompt_tokens.size() - 64 : 0;
        for (size_t i = start; i < prompt_tokens.size(); ++i) llama_sampler_accept(smpl, prompt_tokens[i]);
    }
    if (cfg.temp > 0.0f) {
        if (cfg.top_k > 0) llama_sampler_chain_add(smpl, llama_sampler_init_top_k(cfg.top_k));
        llama_sampler_chain_add(smpl, llama_sampler_init_min_p(0.05f, 1));
        if (cfg.top_p > 0.0f && cfg.top_p < 1.0f) llama_sampler_chain_add(smpl, llama_sampler_init_top_p(cfg.top_p, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(cfg.temp));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    }

    std::vector<char> piece_buf(256);
    std::vector<uint8_t> out_buf;
    out_buf.reserve(256);
    std::string pending_stop_buf;
    size_t max_stop_len = 0;
    for (const auto& s : impl_->last_additional_stops) max_stop_len = std::max(max_stop_len, s.size());

    int buffered_tokens = 0;
    auto last_flush = std::chrono::steady_clock::now();

    auto flush_out = [&]() -> bool {
        if (out_buf.empty()) return true;
        bool cont = on_token(out_buf.data(), out_buf.size());
        out_buf.clear();
        buffered_tokens = 0;
        last_flush = std::chrono::steady_clock::now();
        return cont;
    };

    auto emit_token_piece = [&](llama_token tok, int generated_so_far, bool& hit_stop) -> bool {
        int32_t n_bytes = llama_token_to_piece(impl_->vocab, tok, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, false);
        if (n_bytes < 0) {
            piece_buf.resize(static_cast<size_t>(-n_bytes) + 1);
            n_bytes = llama_token_to_piece(impl_->vocab, tok, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, false);
        }
        if (n_bytes == 0) {
            int32_t sp_bytes = llama_token_to_piece(impl_->vocab, tok, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, true);
            if (sp_bytes < 0) {
                piece_buf.resize(static_cast<size_t>(-sp_bytes) + 1);
                sp_bytes = llama_token_to_piece(impl_->vocab, tok, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, true);
            }
            if (sp_bytes > 0) {
                std::string sp(piece_buf.data(), static_cast<size_t>(sp_bytes));
                if (is_known_think_tag(sp, impl_->last_thinking_start_tag, impl_->last_thinking_end_tags)) {
                    n_bytes = sp_bytes;
                }
            }
        }
        if (n_bytes <= 0) return true;

        auto push_raw = [&](const char* d, size_t l) -> bool {
            if (l == 0) return true;
            out_buf.insert(out_buf.end(), reinterpret_cast<const uint8_t*>(d), reinterpret_cast<const uint8_t*>(d) + l);
            ++buffered_tokens;
            const auto now = std::chrono::steady_clock::now();
            const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(now - last_flush).count();
            if (generated_so_far == 0 || buffered_tokens >= 4 || elapsed >= 50 || out_buf.size() >= 256) {
                return flush_out();
            }
            return true;
        };

        if (max_stop_len > 0) {
            pending_stop_buf.append(piece_buf.data(), static_cast<size_t>(n_bytes));
            size_t earliest = std::string::npos;
            for (const auto& s : impl_->last_additional_stops) {
                if (s.empty()) continue;
                size_t pos = pending_stop_buf.find(s);
                if (pos != std::string::npos && pos < earliest) earliest = pos;
            }
            if (earliest != std::string::npos) {
                if (earliest > 0) push_raw(pending_stop_buf.data(), earliest);
                pending_stop_buf.clear();
                hit_stop = true;
                return true;
            }
            const size_t hold = max_stop_len - 1;
            if (pending_stop_buf.size() > hold) {
                const size_t safe_len = pending_stop_buf.size() - hold;
                if (!push_raw(pending_stop_buf.data(), safe_len)) return false;
                pending_stop_buf.erase(0, safe_len);
            }
            return true;
        }
        return push_raw(piece_buf.data(), static_cast<size_t>(n_bytes));
    };

    const bool use_spec = (cfg.enable_speculative_ngram && can_partial_rm && !used_vision && cfg.temp <= 0.0f);
    int generated = 0;
    int spec_drafted = 0;
    int spec_accepted = 0;
    double ttft_ms = 0.0;
    const auto t0 = std::chrono::steady_clock::now();
    const int limit = std::clamp(cfg.max_tokens, 1, std::max(1, impl_->n_ctx - static_cast<int>(n_past) - 4));

    llama_batch spec_batch = llama_batch_init(8, 0, 1);

    for (int step = 0; step < limit; ) {
        if (impl_->is_stopped(cfg.gen_id)) break;

        llama_token tok = llama_sampler_sample(smpl, impl_->ctx, -1);
        if (llama_vocab_is_eog(impl_->vocab, tok)) break;

        if (generated == 0) {
            ttft_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t_start).count();
        }

        bool hit_stop = false;
        if (!emit_token_piece(tok, generated, hit_stop)) break;
        ++generated;
        ++step;
        if (hit_stop || step >= limit) {
            if (!used_vision && decode_tokens_seq0(impl_->ctx, &tok, 1) == 0) {
                impl_->cached_tokens.push_back(tok);
                ++n_past;
            }
            break;
        }

        // Optional prompt n-gram speculative decoding (rollback-capable models only)
        std::vector<llama_token> draft;
        if (use_spec && (limit - step) >= 2 && (n_past + 6) < impl_->n_ctx) {
            draft = draft_prompt_ngram(impl_->cached_tokens, tok, std::min(4, limit - step));
        }

        if (!draft.empty()) {
            const llama_pos base_pos = n_past;
            spec_batch.n_tokens = 0;
            auto add_to_batch = [&](llama_token t, llama_pos pos) {
                int idx = spec_batch.n_tokens++;
                spec_batch.token[idx] = t;
                spec_batch.pos[idx] = pos;
                spec_batch.n_seq_id[idx] = 1;
                spec_batch.seq_id[idx][0] = 0;
                spec_batch.logits[idx] = 1;
            };
            add_to_batch(tok, base_pos);
            for (size_t d = 0; d < draft.size(); ++d) {
                add_to_batch(draft[d], base_pos + 1 + static_cast<llama_pos>(d));
            }
            spec_drafted += static_cast<int>(draft.size());

            if (llama_decode(impl_->ctx, spec_batch) != 0) {
                if (impl_->is_stopped(cfg.gen_id)) break;
                impl_->set_error("llama_decode failed during speculative verify.");
                break;
            }
            impl_->cached_tokens.push_back(tok);
            n_past = base_pos + 1;

            int accepted = 0;
            bool stop_now = false;
            for (size_t d = 0; d < draft.size(); ++d) {
                llama_token verified = llama_sampler_sample(smpl, impl_->ctx, static_cast<int32_t>(d));
                if (verified == draft[d]) {
                    if (llama_vocab_is_eog(impl_->vocab, verified)) {
                        stop_now = true;
                        break;
                    }
                    bool hs = false;
                    if (!emit_token_piece(verified, generated, hs)) { stop_now = true; break; }
                    impl_->cached_tokens.push_back(verified);
                    ++n_past;
                    ++generated;
                    ++step;
                    ++accepted;
                    ++spec_accepted;
                    if (hs || step >= limit) { stop_now = true; break; }
                } else {
                    break;
                }
            }
            // Roll back any unaccepted draft tokens from KV memory
            if (static_cast<size_t>(accepted) < draft.size()) {
                llama_memory_seq_rm(llama_get_memory(impl_->ctx), 0, n_past, -1);
                // Re-decode the last accepted token if needed? No! The logits at index `accepted` are STILL valid in ctx!
                // Sample the corrected token at index `accepted`
                if (!stop_now && step < limit) {
                    llama_token corr = llama_sampler_sample(smpl, impl_->ctx, accepted);
                    if (llama_vocab_is_eog(impl_->vocab, corr)) break;
                    bool hs = false;
                    if (!emit_token_piece(corr, generated, hs)) break;
                    ++generated;
                    ++step;
                    if (decode_tokens_seq0(impl_->ctx, &corr, 1) != 0) break;
                    impl_->cached_tokens.push_back(corr);
                    ++n_past;
                    if (hs) break;
                }
            }
            if (stop_now) break;
        } else {
            if (decode_tokens_seq0(impl_->ctx, &tok, 1) != 0) {
                if (impl_->is_stopped(cfg.gen_id)) break;
                impl_->set_error("llama_decode failed at step " + std::to_string(step));
                if (generated == 0) {
                    flush_out();
                    llama_batch_free(spec_batch);
                    llama_sampler_free(smpl);
                    return -1.0f;
                }
                break;
            }
            if (!used_vision) {
                impl_->cached_tokens.push_back(tok);
            }
            ++n_past;
        }
    }

    llama_batch_free(spec_batch);

    if (!pending_stop_buf.empty()) {
        out_buf.insert(out_buf.end(),
                       reinterpret_cast<const uint8_t*>(pending_stop_buf.data()),
                       reinterpret_cast<const uint8_t*>(pending_stop_buf.data()) + pending_stop_buf.size());
        pending_stop_buf.clear();
    }
    flush_out();
    llama_sampler_free(smpl);

    // Save turn-boundary checkpoint for models that cannot do partial seq_rm (recurrent/hybrid)
    if (!used_vision && !can_partial_rm && !impl_->is_stopped(cfg.gen_id) && !impl_->cached_tokens.empty()) {
        impl_->save_checkpoint_locked(impl_->cached_tokens);
    }

    const double decode_secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    const float decode_tps = (generated > 0 && decode_secs > 0.001) ? static_cast<float>(generated / decode_secs) : 0.0f;
    const float prefill_tps = (evaluated_prompt_tokens > 0 && prefill_secs > 0.001)
        ? static_cast<float>(evaluated_prompt_tokens / prefill_secs)
        : 0.0f;

    {
        std::lock_guard<std::mutex> mlk(impl_->meta_mtx);
        impl_->last_metrics = LlmMetrics{
            static_cast<float>(ttft_ms),
            prefill_tps,
            decode_tps,
            static_cast<int>(reused_tokens),
            static_cast<int>(used_vision ? (reused_tokens + evaluated_prompt_tokens) : prompt_tokens.size()),
            generated,
            spec_drafted,
            spec_accepted,
            static_cast<float>(load_ms)
        };
    }

    if (impl_->unload_requested.load(std::memory_order_acquire)) {
        impl_->free_locked();
    }

    return decode_tps;
}

LlmModelInfo LlmEngine::get_model_info() const {
    std::lock_guard<std::mutex> lk(impl_->meta_mtx);
    return impl_->info;
}

LlmMetrics LlmEngine::get_last_metrics() const {
    std::lock_guard<std::mutex> lk(impl_->meta_mtx);
    return impl_->last_metrics;
}

std::string LlmEngine::get_last_error() const {
    std::lock_guard<std::mutex> lk(impl_->meta_mtx);
    return impl_->last_error;
}

bool LlmEngine::last_prompt_opened_think() const {
    std::lock_guard<std::mutex> lk(impl_->meta_mtx);
    return impl_->last_prompt_opened_think;
}

} // namespace akhm
