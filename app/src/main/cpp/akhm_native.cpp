#include <jni.h>
#include <android/log.h>
#include <fcntl.h>
#include <unistd.h>
#include <sched.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <exception>
#include <fstream>
#include <limits>
#include <mutex>
#include <new>
#include <string>
#include <type_traits>
#include <vector>

#include "llama.h"
#include "ggml-cpu.h"
#include "chat.h"
#include "reasoning-budget.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "KHAN_AI", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "KHAN_AI", __VA_ARGS__)

namespace {

constexpr size_t MAX_CHECKPOINT_TOTAL_BYTES = 64ULL * 1024ULL * 1024ULL; // 64 MB RAM cap
constexpr size_t MAX_CHECKPOINT_COUNT = 3;
constexpr uint32_t MAX_VISION_DIM = 8192U;

struct LastMetrics {
    float ttft_ms = 0.0f;
    float prefill_tps = 0.0f;
    float decode_tps = 0.0f;
    float reused_tokens = 0.0f;
    float prompt_tokens = 0.0f;
    float gen_tokens = 0.0f;
};

struct KvCheckpoint {
    std::vector<llama_token> tokens;
    std::vector<uint8_t> data;
    llama_state_seq_flags flags = 0;
};

static std::string jbytes_to_std(JNIEnv* env, jbyteArray arr) {
    if (!arr) return {};
    const jsize len = env->GetArrayLength(arr);
    if (len <= 0) return {};
    std::string out(static_cast<size_t>(len), '\0');
    env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte*>(out.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return {};
    }
    return out;
}

static jbyteArray std_to_jbytes(JNIEnv* env, const std::string& s) {
    if (s.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        return nullptr;
    }
    const jsize sz = static_cast<jsize>(s.size());
    jbyteArray arr = env->NewByteArray(sz);
    if (!arr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    if (sz > 0) {
        env->SetByteArrayRegion(arr, 0, sz, reinterpret_cast<const jbyte*>(s.data()));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(arr);
            return nullptr;
        }
    }
    return arr;
}

static std::string jstr_to_std_ascii_path(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* p = env->GetStringUTFChars(s, nullptr);
    if (!p) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return {};
    }
    std::string out(p);
    env->ReleaseStringUTFChars(s, p);
    return out;
}

static int32_t safe_tokenize_estimate(const llama_vocab* vocab, const std::string& text) {
    if (!vocab || text.empty()) return 0;
    if (text.size() > static_cast<size_t>(std::numeric_limits<int32_t>::max())) return -1;
    const int32_t rc = llama_tokenize(
        vocab, text.c_str(), static_cast<int32_t>(text.size()), nullptr, 0, false, true
    );
    if (rc == std::numeric_limits<int32_t>::min()) return -1;
    return rc < 0 ? -rc : rc;
}

// Walk back at most 3 bytes so we never split a multi-byte UTF-8 character across flushes.
static size_t utf8_safe_prefix_len(const std::string& s, size_t max_len) {
    size_t len = std::min(max_len, s.size());
    if (len == 0 || len == s.size()) return len;
    int back = 0;
    while (len > 0 && back < 3 && (static_cast<unsigned char>(s[len]) & 0xC0U) == 0x80U) {
        --len;
        ++back;
    }
    return len;
}

template <typename T>
static std::string extract_prompt_str(const T& p) {
    if constexpr (std::is_convertible_v<T, std::string>) {
        return std::string(p);
    } else {
        return p.str();
    }
}

static std::string trim_right_ws(const std::string& s) {
    size_t end = s.size();
    while (end > 0 && std::isspace(static_cast<unsigned char>(s[end - 1]))) {
        --end;
    }
    return s.substr(0, end);
}

static bool ends_with_str(const std::string& s, const std::string& suffix) {
    return !suffix.empty() && suffix.size() <= s.size() &&
           s.compare(s.size() - suffix.size(), suffix.size(), suffix) == 0;
}

static std::vector<int> detect_big_core_indices(long long* out_max_khz = nullptr) {
    std::vector<std::pair<int, long long>> freqs;
    freqs.reserve(16);
    long long max_freq = 0;
    long long min_freq = std::numeric_limits<long long>::max();
    for (int cpu = 0; cpu < 16; ++cpu) {
        std::string path = "/sys/devices/system/cpu/cpu" + std::to_string(cpu) + "/cpufreq/cpuinfo_max_freq";
        std::ifstream f(path);
        long long khz = 0;
        if (f >> khz && khz > 0) {
            freqs.emplace_back(cpu, khz);
            if (khz > max_freq) max_freq = khz;
            if (khz < min_freq) min_freq = khz;
        }
    }
    if (out_max_khz) *out_max_khz = max_freq;
    std::vector<int> big;
    if (max_freq <= 0) return big;
    // Include Prime + Performance cores (>= 78% of peak freq) on tri-cluster SoCs;
    // on homogeneous SoCs (max == min), include all cores.
    const long long threshold = (max_freq > min_freq) ? (max_freq * 78LL) / 100LL : 0LL;
    for (const auto& kv : freqs) {
        if (kv.second >= threshold && kv.first < GGML_MAX_N_THREADS) {
            big.push_back(kv.first);
        }
    }
    return big;
}

static void pin_current_thread_to_cores(const std::vector<int>& cores) {
    if (cores.empty()) return;
    cpu_set_t cpuset;
    CPU_ZERO(&cpuset);
    for (int id : cores) {
        if (id >= 0 && id < CPU_SETSIZE) CPU_SET(id, &cpuset);
    }
    // Best-effort: ignore EPERM/EINVAL from SELinux or thermally offlined cores
    (void)::sched_setaffinity(0, sizeof(cpuset), &cpuset);
}

static void advise_gguf_readahead(const std::string& path) {
    int fd = ::open(path.c_str(), O_RDONLY);
    if (fd >= 0) {
        ::posix_fadvise(fd, 0, 0, POSIX_FADV_WILLNEED);
        ::close(fd);
    }
}

static bool is_known_think_tag(const std::string& piece,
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

struct LlmState {
    std::mutex mtx;       // Held during load/unload/generate/format
    std::mutex meta_mtx;  // A2: Lightweight metadata mutex NEVER held during decode

    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    const char* chat_template = nullptr;
    common_chat_templates_ptr chat_templates;
    mtmd_context* mtmd = nullptr;
    ggml_threadpool_t tp_gen = nullptr;
    ggml_threadpool_t tp_batch = nullptr;
    bool using_gen_for_both = false;

    // Metadata mirrored under meta_mtx so getters never block on generation
    bool meta_has_vision = false;
    bool meta_supports_thinking = false;
    std::string meta_thinking_style = "NONE";
    bool meta_last_prompt_opened_think = false;
    LastMetrics meta_last_metrics;
    std::string meta_last_error;

    // Generation-side state (guarded by mtx)
    bool supports_thinking = false;
    bool is_hybrid_or_recurrent = false;
    std::string last_thinking_start_tag;
    std::vector<std::string> last_thinking_end_tags;
    std::vector<std::string> last_additional_stops;

    int n_ctx = 4096;
    int n_batch = 512;
    int n_ubatch = 256;
    int n_threads = 2;
    int n_threads_batch = 4;

    std::vector<llama_token> cached_tokens;
    std::vector<KvCheckpoint> checkpoints;

    // D7: Vision KV reuse state
    std::vector<std::string> cached_vision_paths;
    std::string cached_vision_prompt_prefix;
    llama_pos cached_vision_n_past = 0;

    std::atomic<int64_t> active_gen_id{0};
    std::atomic<int64_t> cancelled_gen_id{0};
    std::atomic<bool> unload_requested{false};
};

LlmState g_llm;
std::once_flag g_llama_backend_once;

// RAII guard to restore the batch threadpool if we temporarily pinned prefill to tp_gen
struct PrefillPoolGuard {
    bool switched = false;
    ~PrefillPoolGuard() {
        if (switched && g_llm.ctx && g_llm.tp_gen && g_llm.tp_batch) {
            llama_synchronize(g_llm.ctx);
            llama_attach_threadpool(g_llm.ctx, g_llm.tp_gen, g_llm.tp_batch);
            g_llm.using_gen_for_both = false;
        }
    }
};

static int32_t decode_tokens_seq0(llama_context * ctx, llama_token * tokens, int32_t n_tokens) {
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

static void set_last_error(const std::string& err) {
    std::lock_guard<std::mutex> lk(g_llm.meta_mtx);
    g_llm.meta_last_error = err;
}

static bool is_stopped(int64_t gen_id) {
    return g_llm.unload_requested.load(std::memory_order_acquire) ||
           g_llm.cancelled_gen_id.load(std::memory_order_acquire) >= gen_id;
}

// A3: Abort callback invoked inside llama_decode and mtmd_helper_eval_chunks
static bool akhm_abort_callback(void* /*data*/) {
    if (g_llm.unload_requested.load(std::memory_order_acquire)) return true;
    const int64_t active = g_llm.active_gen_id.load(std::memory_order_acquire);
    if (active <= 0) return false;
    return g_llm.cancelled_gen_id.load(std::memory_order_acquire) >= active;
}

static void clear_vision_cache_locked() {
    g_llm.cached_vision_paths.clear();
    g_llm.cached_vision_prompt_prefix.clear();
    g_llm.cached_vision_n_past = 0;
}

static void save_checkpoint_locked(const std::vector<llama_token>& tokens) {
    if (!g_llm.ctx || tokens.empty()) return;
    llama_state_seq_flags flags = LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY;
    size_t sz = llama_state_seq_get_size_ext(g_llm.ctx, 0, flags);
    if (sz == 0) {
        flags = 0;
        sz = llama_state_seq_get_size_ext(g_llm.ctx, 0, flags);
    }
    if (sz == 0 || sz > MAX_CHECKPOINT_TOTAL_BYTES) return;

    std::vector<uint8_t> buf(sz);
    size_t written = llama_state_seq_get_data_ext(g_llm.ctx, buf.data(), buf.size(), 0, flags);
    if (written == 0) return;
    buf.resize(written);

    // Evict oldest checkpoints to stay within RAM & count cap
    size_t total = written;
    for (const auto& cp : g_llm.checkpoints) total += cp.data.size();
    while (!g_llm.checkpoints.empty() &&
           (total > MAX_CHECKPOINT_TOTAL_BYTES || g_llm.checkpoints.size() >= MAX_CHECKPOINT_COUNT)) {
        total -= g_llm.checkpoints.front().data.size();
        g_llm.checkpoints.erase(g_llm.checkpoints.begin());
    }
    g_llm.checkpoints.push_back(KvCheckpoint{tokens, std::move(buf), flags});
}

static size_t try_restore_checkpoint_locked(const std::vector<llama_token>& prompt_tokens) {
    if (!g_llm.ctx || g_llm.checkpoints.empty() || prompt_tokens.empty()) return 0;
    const KvCheckpoint* best = nullptr;
    size_t best_len = 0;
    for (const auto& cp : g_llm.checkpoints) {
        if (cp.tokens.size() >= prompt_tokens.size()) continue;
        if (cp.tokens.size() <= best_len) continue;
        if (std::equal(cp.tokens.begin(), cp.tokens.end(), prompt_tokens.begin())) {
            best = &cp;
            best_len = cp.tokens.size();
        }
    }
    if (!best) return 0;
    llama_memory_clear(llama_get_memory(g_llm.ctx), false);
    size_t restored = llama_state_seq_set_data_ext(g_llm.ctx, best->data.data(), best->data.size(), 0, best->flags);
    if (restored == 0) {
        llama_memory_clear(llama_get_memory(g_llm.ctx), false);
        return 0;
    }
    LOGI("Restored KV checkpoint: %zu tokens (%zu KB, flags=%u)", best_len, best->data.size() / 1024, best->flags);
    return best_len;
}

void llm_free_locked() {
    if (g_llm.mtmd) {
        mtmd_free(g_llm.mtmd);
        g_llm.mtmd = nullptr;
    }
    if (g_llm.ctx) {
        llama_detach_threadpool(g_llm.ctx);
        llama_free(g_llm.ctx);
        g_llm.ctx = nullptr;
    }
    if (g_llm.tp_gen) {
        ggml_threadpool_free(g_llm.tp_gen);
        g_llm.tp_gen = nullptr;
    }
    if (g_llm.tp_batch) {
        ggml_threadpool_free(g_llm.tp_batch);
        g_llm.tp_batch = nullptr;
    }
    g_llm.using_gen_for_both = false;
    g_llm.chat_templates.reset();
    if (g_llm.model) {
        llama_model_free(g_llm.model);
        g_llm.model = nullptr;
    }
    g_llm.vocab = nullptr;
    g_llm.chat_template = nullptr;
    g_llm.supports_thinking = false;
    g_llm.is_hybrid_or_recurrent = false;
    g_llm.last_thinking_start_tag.clear();
    g_llm.last_thinking_end_tags.clear();
    g_llm.last_additional_stops.clear();
    g_llm.cached_tokens.clear();
    g_llm.checkpoints.clear();
    clear_vision_cache_locked();
    g_llm.active_gen_id.store(0, std::memory_order_release);
    g_llm.cancelled_gen_id.store(0, std::memory_order_release);
    g_llm.unload_requested.store(false, std::memory_order_release);

    {
        std::lock_guard<std::mutex> mlk(g_llm.meta_mtx);
        g_llm.meta_has_vision = false;
        g_llm.meta_supports_thinking = false;
        g_llm.meta_thinking_style = "NONE";
        g_llm.meta_last_prompt_opened_think = false;
        g_llm.meta_last_metrics = LastMetrics{};
    }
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

} // namespace

extern "C" {

JNIEXPORT jintArray JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmCpuTopology(JNIEnv* env, jobject /*thiz*/) {
    long long max_khz = 0;
    const auto big = detect_big_core_indices(&max_khz);
    long n_cpus = ::sysconf(_SC_NPROCESSORS_CONF);
    if (n_cpus <= 0) n_cpus = 1;
    jint vals[3] = {
        static_cast<jint>(n_cpus),
        static_cast<jint>(big.size()),
        static_cast<jint>(max_khz / 1000LL)
    };
    jintArray arr = env->NewIntArray(3);
    if (arr) env->SetIntArrayRegion(arr, 0, 3, vals);
    return arr;
}

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLoad(
    JNIEnv* env, jobject /*thiz*/,
    jstring jmodel_path,
    jstring jmmproj_path,
    jint n_ctx,
    jint n_threads,
    jint n_threads_batch,
    jboolean use_mmap,
    jint kv_mode,
    jboolean flash_attn,
    jboolean pin_big_cores,
    jint vision_max_tokens,
    jint exp_poll,
    jint exp_ubatch
) {
    std::call_once(g_llama_backend_once, []() { llama_backend_init(); });

    std::lock_guard<std::mutex> lock(g_llm.mtx);
    llm_free_locked();
    set_last_error("");

    const std::string model_path = jstr_to_std_ascii_path(env, jmodel_path);
    const std::string mmproj_path = jstr_to_std_ascii_path(env, jmmproj_path);
    if (model_path.empty()) {
        set_last_error("Empty model path.");
        return JNI_FALSE;
    }

    if (use_mmap) {
        advise_gguf_readahead(model_path);
    }

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    mparams.load_mode = use_mmap ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;

    LOGI("Loading GGUF: %s (load_mode=%d)", model_path.c_str(), static_cast<int>(mparams.load_mode));

    llama_model* model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (!model) {
        set_last_error("Failed to load GGUF weights (file may be corrupt, unsupported architecture, or too large for RAM).");
        LOGE("llama_model_load_from_file failed");
        return JNI_FALSE;
    }

    llama_context_params cparams = llama_context_default_params();
    const int safe_ctx = std::clamp<int>(n_ctx, 512, 16384);
    const int gen_threads = std::clamp<int>(n_threads, 1, 8);
    const int batch_threads = std::clamp<int>(n_threads_batch, gen_threads, 8);
    const int safe_poll = std::clamp<int>(exp_poll, 0, 100);
    const bool has_mmproj = !mmproj_path.empty();

    cparams.n_ctx = static_cast<uint32_t>(safe_ctx);
    const int default_ubatch = has_mmproj ? 1024 : 256;
    const int chosen_ubatch = (exp_ubatch >= 128 && exp_ubatch <= 1024) ? exp_ubatch : default_ubatch;
    cparams.n_batch = has_mmproj ? std::max(1024, chosen_ubatch) : std::max(512, chosen_ubatch);
    cparams.n_ubatch = static_cast<uint32_t>(chosen_ubatch);
    cparams.n_threads = gen_threads;
    cparams.n_threads_batch = batch_threads;
    cparams.offload_kqv = false;
    cparams.op_offload = false;
    cparams.no_perf = true;
    const ggml_type req_kv = (kv_mode == 2) ? GGML_TYPE_Q4_0
                           : (kv_mode == 1) ? GGML_TYPE_Q8_0
                           : GGML_TYPE_F16;
    const llama_flash_attn_type req_fa = flash_attn
        ? LLAMA_FLASH_ATTN_TYPE_ENABLED
        : LLAMA_FLASH_ATTN_TYPE_DISABLED;

    struct KvAttempt {
        llama_flash_attn_type fa;
        ggml_type tk;
        ggml_type tv;
        const char* label;
    };
    const KvAttempt attempts[] = {
        // Quantized V requires Flash Attention; if FA is disabled, keep K quantized and V=F16
        { req_fa, req_kv, (flash_attn || req_kv == GGML_TYPE_F16) ? req_kv : GGML_TYPE_F16,
          (kv_mode == 2) ? "Q4_0" : (kv_mode == 1) ? "Q8_0" : "F16" },
        { LLAMA_FLASH_ATTN_TYPE_ENABLED,  GGML_TYPE_Q8_0, GGML_TYPE_Q8_0, "Q8_0+FA" },
        { LLAMA_FLASH_ATTN_TYPE_DISABLED, GGML_TYPE_Q8_0, GGML_TYPE_F16,  "K_Q8+V_F16" },
        { LLAMA_FLASH_ATTN_TYPE_AUTO,     GGML_TYPE_F16,  GGML_TYPE_F16,  "F16+AUTO" },
    };

    llama_context* ctx = nullptr;
    const char* active_kv_label = "F16";
    for (const auto& a : attempts) {
        cparams.flash_attn_type = a.fa;
        cparams.type_k = a.tk;
        cparams.type_v = a.tv;
        ctx = llama_init_from_model(model, cparams);
        if (ctx) {
            active_kv_label = a.label;
            break;
        }
        LOGE("llama_init_from_model failed (%s); falling back", a.label);
    }
    if (!ctx) {
        set_last_error("Failed to allocate context (try lowering Context Length).");
        LOGE("llama_init_from_model failed");
        llama_model_free(model);
        return JNI_FALSE;
    }

    // A3: Register abort callback so Stop cancels active prefill and vision eval immediately
    llama_set_abort_callback(ctx, akhm_abort_callback, &g_llm);

    // --- Dedicated big-core pinned decode threadpool + compact batch threadpool ---
    const auto big_cores = detect_big_core_indices();
    ggml_threadpool_params tpp_gen = ggml_threadpool_params_default(gen_threads);
    tpp_gen.prio = GGML_SCHED_PRIO_HIGH;
    tpp_gen.poll = safe_poll;
    if (pin_big_cores && !big_cores.empty() && static_cast<size_t>(gen_threads) <= big_cores.size()) {
        std::memset(tpp_gen.cpumask, 0, sizeof(tpp_gen.cpumask));
        for (int i = 0; i < gen_threads; ++i) {
            tpp_gen.cpumask[big_cores[static_cast<size_t>(i)]] = true;
        }
        tpp_gen.strict_cpu = true;
        pin_current_thread_to_cores(big_cores);
    }

    const int fast_batch_threads = std::min(batch_threads, std::max(gen_threads, 4));
    ggml_threadpool_params tpp_batch = ggml_threadpool_params_default(fast_batch_threads);
    tpp_batch.prio = GGML_SCHED_PRIO_HIGH;
    tpp_batch.poll = safe_poll;
    if (pin_big_cores && !big_cores.empty()) {
        std::memset(tpp_batch.cpumask, 0, sizeof(tpp_batch.cpumask));
        for (int id : big_cores) {
            if (id >= 0 && id < GGML_MAX_N_THREADS) tpp_batch.cpumask[id] = true;
        }
    }
    tpp_batch.strict_cpu = false;

    ggml_threadpool_t tp_gen = ggml_threadpool_new(&tpp_gen);
    ggml_threadpool_t tp_batch = ggml_threadpool_new(&tpp_batch);
    if (tp_gen && tp_batch) {
        llama_attach_threadpool(ctx, tp_gen, tp_batch);
        LOGI("Attached threadpools: gen=%d (strict_big=%d, poll=%d), batch=%d (poll=%d), kv=%s",
             gen_threads, tpp_gen.strict_cpu ? 1 : 0, safe_poll, fast_batch_threads, safe_poll, active_kv_label);
    } else {
        if (tp_gen) { ggml_threadpool_free(tp_gen); tp_gen = nullptr; }
        if (tp_batch) { ggml_threadpool_free(tp_batch); tp_batch = nullptr; }
    }

    // --- Vision multimodal projector (libmtmd) ---
    mtmd_context* mctx = nullptr;
    if (has_mmproj) {
        mtmd_context_params mp = mtmd_context_params_default();
        mp.use_gpu = false;
        mp.n_threads = std::clamp<int>(gen_threads * 2, gen_threads, 4);
        mp.flash_attn_type = cparams.flash_attn_type;
        mp.print_timings = false;
        mp.warmup = false;

        const int actual_ubatch = static_cast<int>(llama_n_ubatch(ctx));
        const int target_img_tokens = std::clamp<int>(vision_max_tokens > 0 ? vision_max_tokens : 256, 128, actual_ubatch);
        mp.image_max_tokens = target_img_tokens;
        {
            auto mem = mtmd_get_memory_usage(mmproj_path.c_str(), mp);
            if (mem.use_non_causal && mem.image_max_tokens > actual_ubatch) {
                mp.image_max_tokens = std::min(target_img_tokens, actual_ubatch);
                if (mp.image_min_tokens > mp.image_max_tokens) {
                    mp.image_min_tokens = mp.image_max_tokens;
                }
            }
        }
        mctx = mtmd_init_from_file(mmproj_path.c_str(), model, mp);
        if (!mctx) {
            set_last_error("Vision Projector failed to initialize (incompatible with this model). Loaded text-only.");
            LOGE("Warning: failed to load mmproj %s; continuing text-only", mmproj_path.c_str());
        } else {
            LOGI("Vision mmproj loaded (threads=%d, max_img_tokens=%d)", mp.n_threads, mp.image_max_tokens);
        }
    }

    // --- D8: 3-state Thinking classification (UNSUPPORTED / TOGGLEABLE / ALWAYS_ON) ---
    common_chat_templates_ptr tmpls;
    bool supports_think = false;
    std::string think_style = "NONE";
    try {
        tmpls = common_chat_templates_init(model, "");
        if (tmpls) {
            common_chat_templates_inputs probe_on;
            probe_on.use_jinja = true;
            probe_on.add_generation_prompt = true;
            probe_on.enable_thinking = true;
            probe_on.reasoning_format = COMMON_REASONING_FORMAT_DEEPSEEK;
            common_chat_msg um1;
            um1.role = "user";
            um1.content = "hi";
            probe_on.messages.push_back(std::move(um1));

            common_chat_templates_inputs probe_off = probe_on;
            probe_off.enable_thinking = false;

            const common_chat_params pp_on = common_chat_templates_apply(tmpls.get(), probe_on);
            const common_chat_params pp_off = common_chat_templates_apply(tmpls.get(), probe_off);
            const std::string prompt_on = extract_prompt_str(pp_on.prompt);
            const std::string prompt_off = extract_prompt_str(pp_off.prompt);

            const bool jinja_flag = common_chat_templates_support_enable_thinking(tmpls.get());
            const bool prompts_differ = (prompt_on != prompt_off);
            const std::string tag_suffix = pp_on.thinking_start_tag.empty() ? "JINJA" : pp_on.thinking_start_tag;

            if ((jinja_flag || pp_on.supports_thinking) && prompts_differ) {
                supports_think = true;
                think_style = "TOGGLEABLE:" + tag_suffix;
            } else if (pp_on.supports_thinking) {
                supports_think = true;
                think_style = "ALWAYS_ON:" + tag_suffix;
            } else if (jinja_flag) {
                // Template declares enable_thinking variable even if short prompt is identical
                supports_think = true;
                think_style = "TOGGLEABLE:" + tag_suffix;
            }
        }
    } catch (const std::exception& e) {
        LOGE("common_chat_templates_init warning: %s (falling back to C chat API)", e.what());
        tmpls.reset();
    }

    const bool is_hybrid_rec = llama_model_is_hybrid(model) || llama_model_is_recurrent(model);
    LOGI("Jinja ready: supports_thinking=%d, style=%s, hybrid_or_recurrent=%d",
         supports_think ? 1 : 0, think_style.c_str(), is_hybrid_rec ? 1 : 0);

    g_llm.model = model;
    g_llm.ctx = ctx;
    g_llm.vocab = llama_model_get_vocab(model);
    g_llm.chat_template = llama_model_chat_template(model, nullptr);
    g_llm.chat_templates = std::move(tmpls);
    g_llm.mtmd = mctx;
    g_llm.tp_gen = tp_gen;
    g_llm.tp_batch = tp_batch;
    g_llm.using_gen_for_both = false;
    g_llm.supports_thinking = supports_think;
    g_llm.is_hybrid_or_recurrent = is_hybrid_rec;
    g_llm.last_thinking_start_tag.clear();
    g_llm.last_thinking_end_tags.clear();
    g_llm.last_additional_stops.clear();
    g_llm.n_ctx = safe_ctx;
    g_llm.n_batch = static_cast<int>(cparams.n_batch);
    g_llm.n_ubatch = static_cast<int>(cparams.n_ubatch);
    g_llm.n_threads = gen_threads;
    g_llm.n_threads_batch = fast_batch_threads;
    g_llm.cached_tokens.clear();
    g_llm.checkpoints.clear();
    clear_vision_cache_locked();
    g_llm.active_gen_id.store(0, std::memory_order_release);
    g_llm.cancelled_gen_id.store(0, std::memory_order_release);
    g_llm.unload_requested.store(false, std::memory_order_release);

    {
        std::lock_guard<std::mutex> mlk(g_llm.meta_mtx);
        g_llm.meta_has_vision = (mctx != nullptr);
        g_llm.meta_supports_thinking = supports_think;
        g_llm.meta_thinking_style = think_style;
        g_llm.meta_last_prompt_opened_think = false;
        g_llm.meta_last_metrics = LastMetrics{};
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmUnload(JNIEnv* /*env*/, jobject /*thiz*/) {
    g_llm.unload_requested.store(true, std::memory_order_release);
    std::lock_guard<std::mutex> lock(g_llm.mtx);
    llm_free_locked();
}

JNIEXPORT void JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmTrimCache(JNIEnv* /*env*/, jobject /*thiz*/) {
    if (!g_llm.mtx.try_lock()) return;
    std::lock_guard<std::mutex> lock(g_llm.mtx, std::adopt_lock);
    if (g_llm.ctx) {
        llama_memory_clear(llama_get_memory(g_llm.ctx), false);
    }
    g_llm.cached_tokens.clear();
    g_llm.checkpoints.clear();
    clear_vision_cache_locked();
    LOGI("Trimmed KV cache and checkpoints under memory pressure");
}

JNIEXPORT void JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmStop(JNIEnv* /*env*/, jobject /*thiz*/, jlong gen_id) {
    int64_t target = gen_id > 0 ? static_cast<int64_t>(gen_id)
                                : g_llm.active_gen_id.load(std::memory_order_acquire);
    int64_t prev = g_llm.cancelled_gen_id.load(std::memory_order_acquire);
    while (target > prev &&
           !g_llm.cancelled_gen_id.compare_exchange_weak(prev, target, std::memory_order_acq_rel)) {
    }
}

// A2: Lock-free / metadata-only getters (never wait on g_llm.mtx during generation)
JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmHasVision(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_llm.meta_mtx);
    return g_llm.meta_has_vision ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmSupportsThinking(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_llm.meta_mtx);
    return g_llm.meta_supports_thinking ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmThinkingStyleUtf8(JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_llm.meta_mtx);
    return std_to_jbytes(env, g_llm.meta_thinking_style);
}

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLastPromptOpenedThink(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_llm.meta_mtx);
    return g_llm.meta_last_prompt_opened_think ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloatArray JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLastMetrics(JNIEnv* env, jobject /*thiz*/) {
    LastMetrics snap;
    {
        std::lock_guard<std::mutex> lock(g_llm.meta_mtx);
        snap = g_llm.meta_last_metrics;
    }
    jfloatArray arr = env->NewFloatArray(6);
    if (!arr) return nullptr;
    const jfloat vals[6] = {
        snap.ttft_ms, snap.prefill_tps, snap.decode_tps,
        snap.reused_tokens, snap.prompt_tokens, snap.gen_tokens
    };
    env->SetFloatArrayRegion(arr, 0, 6, vals);
    return arr;
}

JNIEXPORT jbyteArray JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLastErrorUtf8(JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_llm.meta_mtx);
    return std_to_jbytes(env, g_llm.meta_last_error);
}

// D6: Token counter for whole-turn context budgeting
JNIEXPORT jint JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmCountTokensUtf8(JNIEnv* env, jobject /*thiz*/, jbyteArray jtext) {
    std::lock_guard<std::mutex> lock(g_llm.mtx);
    if (!g_llm.vocab || !jtext) return -1;
    const std::string text = jbytes_to_std(env, jtext);
    if (text.empty()) return 0;
    const int32_t n = safe_tokenize_estimate(g_llm.vocab, text);
    return n > 0 ? n : -1;
}

// D3: Full UTF-8 ByteArray chat formatting (no Modified UTF-8 corruption)
JNIEXPORT jbyteArray JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmFormatChatUtf8(
    JNIEnv* env, jobject /*thiz*/,
    jobjectArray jroles,
    jobjectArray jcontents,
    jboolean add_assistant,
    jboolean enable_thinking
) {
    std::lock_guard<std::mutex> lock(g_llm.mtx);
    const jsize n = (jroles && jcontents) ? std::min(env->GetArrayLength(jroles), env->GetArrayLength(jcontents)) : 0;

    std::vector<std::string> roles;
    std::vector<std::string> contents;
    roles.reserve(static_cast<size_t>(std::max<jsize>(0, n)));
    contents.reserve(static_cast<size_t>(std::max<jsize>(0, n)));
    for (jsize i = 0; i < n; ++i) {
        auto r = static_cast<jbyteArray>(env->GetObjectArrayElement(jroles, i));
        auto c = static_cast<jbyteArray>(env->GetObjectArrayElement(jcontents, i));
        roles.push_back(jbytes_to_std(env, r));
        contents.push_back(jbytes_to_std(env, c));
        if (r) env->DeleteLocalRef(r);
        if (c) env->DeleteLocalRef(c);
    }

    g_llm.last_thinking_start_tag.clear();
    g_llm.last_thinking_end_tags.clear();
    g_llm.last_additional_stops.clear();
    {
        std::lock_guard<std::mutex> mlk(g_llm.meta_mtx);
        g_llm.meta_last_prompt_opened_think = false;
    }

    if (g_llm.chat_templates && !roles.empty()) {
        try {
            common_chat_templates_inputs inputs;
            inputs.use_jinja = true;
            inputs.add_generation_prompt = add_assistant;
            inputs.enable_thinking = (g_llm.supports_thinking && enable_thinking);
            inputs.reasoning_format = COMMON_REASONING_FORMAT_DEEPSEEK;
            inputs.messages.reserve(roles.size());
            for (size_t i = 0; i < roles.size(); ++i) {
                common_chat_msg msg;
                msg.role = roles[i];
                msg.content = contents[i];
                inputs.messages.push_back(std::move(msg));
            }
            const common_chat_params params = common_chat_templates_apply(g_llm.chat_templates.get(), inputs);
            g_llm.last_additional_stops = params.additional_stops;
            g_llm.last_thinking_start_tag = params.thinking_start_tag;
            g_llm.last_thinking_end_tags = params.thinking_end_tags;

            const std::string rendered_prompt = extract_prompt_str(params.prompt);
            if (add_assistant && g_llm.supports_thinking && enable_thinking && !params.thinking_start_tag.empty()) {
                const std::string t = trim_right_ws(rendered_prompt);
                if (ends_with_str(t, params.thinking_start_tag)) {
                    std::lock_guard<std::mutex> mlk(g_llm.meta_mtx);
                    g_llm.meta_last_prompt_opened_think = true;
                }
            }
            return std_to_jbytes(env, rendered_prompt);
        } catch (const std::exception& e) {
            LOGE("common_chat_templates_apply failed: %s (falling back to C chat API)", e.what());
        }
    }

    if (g_llm.model && !roles.empty() && g_llm.chat_template && g_llm.chat_template[0] != '\0') {
        std::vector<llama_chat_message> msgs(roles.size());
        for (size_t i = 0; i < roles.size(); ++i) {
            msgs[i].role = roles[i].c_str();
            msgs[i].content = contents[i].c_str();
        }
        int32_t needed = llama_chat_apply_template(g_llm.chat_template, msgs.data(), msgs.size(), add_assistant, nullptr, 0);
        if (needed > 0) {
            std::string formatted(static_cast<size_t>(needed) + 1, '\0');
            int32_t written = llama_chat_apply_template(
                g_llm.chat_template, msgs.data(), msgs.size(), add_assistant,
                formatted.data(), static_cast<int32_t>(formatted.size())
            );
            if (written > 0) {
                formatted.resize(static_cast<size_t>(written));
                return std_to_jbytes(env, formatted);
            }
        }
    }

    std::string fb = fallback_chatml(roles, contents, add_assistant);
    return std_to_jbytes(env, fb);
}

JNIEXPORT jfloat JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmGenerateUtf8(
    JNIEnv* env, jobject /*thiz*/,
    jlong gen_id,
    jbyteArray jprompt_utf8,
    jobjectArray jimage_paths,
    jobjectArray jimage_rgbs,
    jintArray jimage_widths,
    jintArray jimage_heights,
    jboolean enable_thinking,
    jint reasoning_budget,
    jint max_tokens,
    jfloat temp,
    jfloat top_p,
    jint top_k,
    jfloat repeat_penalty,
    jobject callback
) {
    if (!callback) return -1.0f;

    std::lock_guard<std::mutex> lock(g_llm.mtx);
    set_last_error("");

    auto finish_early = [&](float rc) -> jfloat {
        if (g_llm.unload_requested.load(std::memory_order_acquire)) {
            llm_free_locked();
        }
        return rc;
    };

    if (!g_llm.model || !g_llm.ctx || !g_llm.vocab) {
        set_last_error("No GGUF model is loaded.");
        LOGE("nativeLlmGenerateUtf8 called before model loaded");
        return finish_early(-1.0f);
    }

    g_llm.active_gen_id.store(static_cast<int64_t>(gen_id), std::memory_order_release);
    if (is_stopped(gen_id)) return finish_early(0.0f);

    jclass cb_cls = env->GetObjectClass(callback);
    if (!cb_cls) return finish_early(-1.0f);
    jmethodID on_token = env->GetMethodID(cb_cls, "onTokenUtf8", "([B)V");
    env->DeleteLocalRef(cb_cls);
    if (!on_token) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        set_last_error("Internal JNI callback mismatch.");
        LOGE("Missing callback method onTokenUtf8([B)V");
        return finish_early(-1.0f);
    }

    try {
        const auto t_start = std::chrono::steady_clock::now();
        std::string prompt = jbytes_to_std(env, jprompt_utf8);
        std::vector<std::string> image_paths;
        if (jimage_paths) {
            const jsize img_n = env->GetArrayLength(jimage_paths);
            for (jsize i = 0; i < img_n; ++i) {
                auto s = static_cast<jstring>(env->GetObjectArrayElement(jimage_paths, i));
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    break;
                }
                std::string p = jstr_to_std_ascii_path(env, s);
                if (s) env->DeleteLocalRef(s);
                if (!p.empty()) image_paths.push_back(std::move(p));
            }
        }

        llama_pos n_past = 0;
        std::vector<llama_token> prompt_tokens;
        size_t reused_tokens = 0;
        size_t evaluated_prompt_tokens = 0;
        const int n_batch = std::max(1, g_llm.n_batch);

        const bool used_vision = (!image_paths.empty() && g_llm.mtmd);
        if (used_vision) {
            // D7: Check if we can reuse Vision KV cache for a follow-up turn on the same image(s)
            bool vision_kv_reused = false;
            if (!g_llm.cached_vision_paths.empty() &&
                g_llm.cached_vision_paths == image_paths &&
                !g_llm.cached_vision_prompt_prefix.empty() &&
                prompt.size() > g_llm.cached_vision_prompt_prefix.size() &&
                prompt.compare(0, g_llm.cached_vision_prompt_prefix.size(), g_llm.cached_vision_prompt_prefix) == 0 &&
                g_llm.cached_vision_n_past > 0) {
                const std::string delta_text = prompt.substr(g_llm.cached_vision_prompt_prefix.size());
                const std::string marker = mtmd_default_marker();
                if (delta_text.find(marker) == std::string::npos) {
                    llama_memory_t mem = llama_get_memory(g_llm.ctx);
                    if (llama_memory_seq_rm(mem, 0, g_llm.cached_vision_n_past, -1)) {
                        const int32_t n_est = safe_tokenize_estimate(g_llm.vocab, delta_text);
                        if (n_est > 0 && (g_llm.cached_vision_n_past + n_est) < (g_llm.n_ctx - 16)) {
                            std::vector<llama_token> delta_toks(static_cast<size_t>(n_est));
                            const int n_tok = llama_tokenize(
                                g_llm.vocab, delta_text.c_str(), static_cast<int32_t>(delta_text.size()),
                                delta_toks.data(), static_cast<int32_t>(delta_toks.size()), false, true
                            );
                            if (n_tok > 0) {
                                delta_toks.resize(static_cast<size_t>(n_tok));
                                bool ok_delta = true;
                                for (size_t i = 0; i < delta_toks.size(); i += static_cast<size_t>(n_batch)) {
                                    if (is_stopped(gen_id)) {
                                        clear_vision_cache_locked();
                                        return finish_early(0.0f);
                                    }
                                    const int chunk = static_cast<int>(std::min<size_t>(static_cast<size_t>(n_batch), delta_toks.size() - i));
                                    if (decode_tokens_seq0(g_llm.ctx, delta_toks.data() + i, chunk) != 0) {
                                        ok_delta = false;
                                        break;
                                    }
                                }
                                if (ok_delta) {
                                    reused_tokens = static_cast<size_t>(g_llm.cached_vision_n_past);
                                    evaluated_prompt_tokens = delta_toks.size();
                                    n_past = g_llm.cached_vision_n_past + static_cast<llama_pos>(delta_toks.size());
                                    g_llm.cached_vision_prompt_prefix = prompt;
                                    g_llm.cached_vision_n_past = n_past;
                                    vision_kv_reused = true;
                                    LOGI("Vision KV reused: %zu tokens cached, %zu delta tokens decoded", reused_tokens, evaluated_prompt_tokens);
                                } else if (is_stopped(gen_id)) {
                                    clear_vision_cache_locked();
                                    return finish_early(0.0f);
                                }
                            }
                        }
                    }
                }
            }

            if (!vision_kv_reused) {
                llama_memory_clear(llama_get_memory(g_llm.ctx), true);
                g_llm.cached_tokens.clear();
                g_llm.checkpoints.clear();
                clear_vision_cache_locked();

                std::vector<mtmd_bitmap*> bitmaps;
                auto init_opt = mtmd_helper_init_opt_default();
                uint32_t first_w = 0, first_h = 0;

                const jsize rgb_count = jimage_rgbs ? env->GetArrayLength(jimage_rgbs) : 0;
                std::vector<jint> widths(static_cast<size_t>(std::max<jsize>(0, rgb_count)), 0);
                std::vector<jint> heights(static_cast<size_t>(std::max<jsize>(0, rgb_count)), 0);
                if (rgb_count > 0 && jimage_widths && jimage_heights) {
                    const jsize wn = std::min(rgb_count, env->GetArrayLength(jimage_widths));
                    const jsize hn = std::min(rgb_count, env->GetArrayLength(jimage_heights));
                    if (wn > 0) env->GetIntArrayRegion(jimage_widths, 0, wn, widths.data());
                    if (hn > 0) env->GetIntArrayRegion(jimage_heights, 0, hn, heights.data());
                    if (env->ExceptionCheck()) env->ExceptionClear();
                }

                for (size_t idx = 0; idx < image_paths.size(); ++idx) {
                    mtmd_bitmap* bmp = nullptr;
                    if (static_cast<jsize>(idx) < rgb_count && jimage_rgbs) {
                        jobject buf_obj = env->GetObjectArrayElement(jimage_rgbs, static_cast<jsize>(idx));
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                            buf_obj = nullptr;
                        }
                        if (buf_obj) {
                            const jint raw_w = widths[idx];
                            const jint raw_h = heights[idx];
                            void* ptr = env->GetDirectBufferAddress(buf_obj);
                            const jlong cap = env->GetDirectBufferCapacity(buf_obj);
                            if (ptr && raw_w > 0 && raw_h > 0 && cap > 0) {
                                const uint32_t w = static_cast<uint32_t>(raw_w);
                                const uint32_t h = static_cast<uint32_t>(raw_h);
                                if (w <= MAX_VISION_DIM && h <= MAX_VISION_DIM) {
                                    const uint64_t pixels = static_cast<uint64_t>(w) * static_cast<uint64_t>(h);
                                    if (static_cast<uint64_t>(cap) / 3ULL >= pixels) {
                                        bmp = mtmd_bitmap_init(w, h, static_cast<const unsigned char*>(ptr));
                                    }
                                }
                            }
                            env->DeleteLocalRef(buf_obj);
                        }
                    }
                    if (!bmp) {
                        auto w = mtmd_helper_bitmap_init_from_file(g_llm.mtmd, image_paths[idx].c_str(), false, init_opt);
                        bmp = w.bitmap;
                    }
                    if (bmp) {
                        if (first_w == 0) {
                            first_w = mtmd_bitmap_get_nx(bmp);
                            first_h = mtmd_bitmap_get_ny(bmp);
                        }
                        bitmaps.push_back(bmp);
                    } else {
                        LOGE("Failed to load vision bitmap for %s", image_paths[idx].c_str());
                    }
                }

                if (bitmaps.empty()) {
                    set_last_error("Failed to decode attached image into RGB bitmap.");
                    return finish_early(-1.0f);
                }

                const std::string marker = mtmd_default_marker();
                size_t marker_count = count_substring(prompt, marker);
                if (marker_count != bitmaps.size()) {
                    LOGI("Reconciling vision markers: found %zu, bitmaps %zu", marker_count, bitmaps.size());
                    prompt = erase_all_substring(prompt, marker);
                    std::string injected;
                    for (size_t i = 0; i < bitmaps.size(); ++i) {
                        injected += marker;
                        injected += "\n";
                    }
                    prompt = injected + prompt;
                    marker_count = count_substring(prompt, marker);
                }

                bool vision_add_special = false;
                if (llama_vocab_get_add_bos(g_llm.vocab)) {
                    const llama_token bos_tok = llama_vocab_bos(g_llm.vocab);
                    const char* bos_txt = (bos_tok != LLAMA_TOKEN_NULL) ? llama_vocab_get_text(g_llm.vocab, bos_tok) : nullptr;
                    const bool starts_with_bos = (bos_txt != nullptr && bos_txt[0] != '\0' &&
                                                  prompt.compare(0, std::strlen(bos_txt), bos_txt) == 0);
                    vision_add_special = !starts_with_bos;
                }
                mtmd_input_text inp{};
                inp.text = prompt.c_str();
                inp.text_len = prompt.size();
                inp.add_special = vision_add_special;
                inp.parse_special = true;

                mtmd_input_chunks* chunks = mtmd_input_chunks_init();
                int32_t tok_rc = mtmd_tokenize(g_llm.mtmd, chunks, &inp, bitmaps.data(), bitmaps.size());
                int32_t eval_rc = -1;
                if (tok_rc == 0) {
                    eval_rc = mtmd_helper_eval_chunks(g_llm.mtmd, g_llm.ctx, chunks, 0, 0, g_llm.n_ubatch, true, &n_past);
                }
                mtmd_input_chunks_free(chunks);
                for (auto* b : bitmaps) mtmd_bitmap_free(b);

                if (is_stopped(gen_id)) {
                    clear_vision_cache_locked();
                    return finish_early(0.0f);
                }
                if (tok_rc != 0) {
                    set_last_error("Vision tokenize failed (rc=" + std::to_string(tok_rc) +
                                   ", markers=" + std::to_string(marker_count) +
                                   ", bitmaps=" + std::to_string(bitmaps.size()) +
                                   ", img=" + std::to_string(first_w) + "x" + std::to_string(first_h) + ").");
                    LOGE("Vision tokenize failed rc=%d", tok_rc);
                    return finish_early(-1.0f);
                }
                if (eval_rc != 0) {
                    set_last_error("Vision eval failed (rc=" + std::to_string(eval_rc) +
                                   ", n_ctx=" + std::to_string(g_llm.n_ctx) +
                                   "). Try enabling KV Cache Q8_0 in Models and reloading.");
                    LOGE("Vision eval failed rc=%d", eval_rc);
                    return finish_early(-1.0f);
                }
                evaluated_prompt_tokens = static_cast<size_t>(std::max<llama_pos>(0, n_past));
                g_llm.cached_vision_paths = image_paths;
                g_llm.cached_vision_prompt_prefix = prompt;
                g_llm.cached_vision_n_past = n_past;
            }
        } else {
            // --- Text-only prefill with KV prefix reuse + D7 checkpoint fallback ---
            clear_vision_cache_locked();
            const std::string marker = mtmd_default_marker();
            if (prompt.find(marker) != std::string::npos) {
                prompt = erase_all_substring(prompt, marker);
            }

            const int32_t n_est = safe_tokenize_estimate(g_llm.vocab, prompt);
            if (n_est <= 0) {
                set_last_error("Prompt tokenization failed.");
                return finish_early(-1.0f);
            }

            prompt_tokens.resize(static_cast<size_t>(n_est));
            const int n_tok = llama_tokenize(
                g_llm.vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                prompt_tokens.data(), static_cast<int32_t>(prompt_tokens.size()), false, true
            );
            if (n_tok <= 0) {
                set_last_error("Prompt tokenization returned empty tokens.");
                return finish_early(-1.0f);
            }
            prompt_tokens.resize(static_cast<size_t>(n_tok));
            if (llama_vocab_get_add_bos(g_llm.vocab)) {
                const llama_token bos_tok = llama_vocab_bos(g_llm.vocab);
                if (bos_tok != LLAMA_TOKEN_NULL && !prompt_tokens.empty() && prompt_tokens[0] != bos_tok) {
                    prompt_tokens.insert(prompt_tokens.begin(), bos_tok);
                }
            }

            // D6 safety net: Kotlin already drops whole old turns; only clamp if a single turn exceeds n_ctx
            const int max_prompt = std::max(128, g_llm.n_ctx - 128);
            if (static_cast<int>(prompt_tokens.size()) > max_prompt) {
                prompt_tokens.resize(static_cast<size_t>(max_prompt));
            }

            size_t common = 0;
            const size_t lim = std::min(g_llm.cached_tokens.size(), prompt_tokens.size());
            while (common < lim && g_llm.cached_tokens[common] == prompt_tokens[common]) {
                ++common;
            }
            if (common == prompt_tokens.size() && common > 0) {
                --common;
            }

            llama_memory_t mem = llama_get_memory(g_llm.ctx);
            if (common == 0) {
                common = try_restore_checkpoint_locked(prompt_tokens);
                if (common == 0) {
                    llama_memory_clear(mem, false);
                }
            } else if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common), -1)) {
                LOGI("KV partial seq_rm rejected (hybrid/recurrent); trying checkpoint restore");
                common = try_restore_checkpoint_locked(prompt_tokens);
                if (common == 0) {
                    llama_memory_clear(mem, false);
                }
            }
            reused_tokens = common;
            evaluated_prompt_tokens = prompt_tokens.size() - common;

            // Avoid redundant llama_synchronize/attach_threadpool calls when pool state already matches
            PrefillPoolGuard pool_guard;
            const bool want_gen_for_both = (evaluated_prompt_tokens <= 64 && g_llm.tp_gen != nullptr);
            if (want_gen_for_both && !g_llm.using_gen_for_both) {
                llama_synchronize(g_llm.ctx);
                llama_attach_threadpool(g_llm.ctx, g_llm.tp_gen, g_llm.tp_gen);
                g_llm.using_gen_for_both = true;
                pool_guard.switched = true;
            } else if (!want_gen_for_both && g_llm.using_gen_for_both && g_llm.tp_gen && g_llm.tp_batch) {
                llama_synchronize(g_llm.ctx);
                llama_attach_threadpool(g_llm.ctx, g_llm.tp_gen, g_llm.tp_batch);
                g_llm.using_gen_for_both = false;
            }

            for (size_t i = common; i < prompt_tokens.size(); i += static_cast<size_t>(n_batch)) {
                if (is_stopped(gen_id)) {
                    g_llm.cached_tokens.clear();
                    return finish_early(0.0f);
                }
                const int chunk = static_cast<int>(std::min<size_t>(static_cast<size_t>(n_batch), prompt_tokens.size() - i));
                if (decode_tokens_seq0(g_llm.ctx, prompt_tokens.data() + i, chunk) != 0) {
                    g_llm.cached_tokens.clear();
                    if (is_stopped(gen_id)) return finish_early(0.0f);
                    set_last_error("Prefill decode failed (context may be full).");
                    LOGE("llama_decode prefill failed at offset %zu", i);
                    return finish_early(-1.0f);
                }
            }
            // pool_guard destructor restores batch pool before decode loop if switched
            g_llm.cached_tokens = prompt_tokens;
            n_past = static_cast<llama_pos>(prompt_tokens.size());
        }

        const auto t_prefill_done = std::chrono::steady_clock::now();
        const double prefill_secs = std::chrono::duration<double>(t_prefill_done - t_start).count();

        // --- Sampler chain (+ optional A5 Reasoning Budget) ---
        llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
        sparams.no_perf = true;
        llama_sampler* smpl = llama_sampler_chain_init(sparams);

        if (reasoning_budget > 0 && enable_thinking && g_llm.supports_thinking && !g_llm.last_thinking_end_tags.empty()) {
            std::vector<llama_tokens> start_seqs;
            std::vector<llama_tokens> end_seqs;
            auto tokenize_tag = [&](const std::string& tag) -> llama_tokens {
                llama_tokens toks;
                if (tag.empty()) return toks;
                const int32_t n = safe_tokenize_estimate(g_llm.vocab, tag);
                if (n > 0) {
                    toks.resize(static_cast<size_t>(n));
                    const int w = llama_tokenize(g_llm.vocab, tag.c_str(), static_cast<int32_t>(tag.size()), toks.data(), n, false, true);
                    if (w > 0) toks.resize(static_cast<size_t>(w));
                    else toks.clear();
                }
                return toks;
            };
            if (!g_llm.last_thinking_start_tag.empty()) {
                auto st = tokenize_tag(g_llm.last_thinking_start_tag);
                if (!st.empty()) start_seqs.push_back(std::move(st));
            }
            for (const auto& et : g_llm.last_thinking_end_tags) {
                auto toks = tokenize_tag(et);
                if (!toks.empty()) end_seqs.push_back(std::move(toks));
            }
            if (!end_seqs.empty()) {
                bool prompt_opened = false;
                {
                    std::lock_guard<std::mutex> mlk(g_llm.meta_mtx);
                    prompt_opened = g_llm.meta_last_prompt_opened_think;
                }
                llama_tokens forced = end_seqs.front();
                auto init_state = prompt_opened ? REASONING_BUDGET_COUNTING : REASONING_BUDGET_IDLE;
                llama_sampler* rb = common_reasoning_budget_init(
                    g_llm.vocab, start_seqs, end_seqs, forced, reasoning_budget, init_state
                );
                if (rb) {
                    llama_sampler_chain_add(smpl, rb);
                }
            }
        }

        if (repeat_penalty > 1.001f) {
            llama_sampler_chain_add(
                smpl,
                llama_sampler_init_penalties(
                    llama_vocab_n_tokens(g_llm.vocab),
                    64,
                    repeat_penalty,
                    0.0f,
                    0.0f
                )
            );
            const size_t start = prompt_tokens.size() > 64 ? prompt_tokens.size() - 64 : 0;
            for (size_t i = start; i < prompt_tokens.size(); ++i) {
                llama_sampler_accept(smpl, prompt_tokens[i]);
            }
        }
        if (temp > 0.0f) {
            if (top_k > 0) {
                llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k));
            }
            llama_sampler_chain_add(smpl, llama_sampler_init_min_p(0.05f, 1));
            if (top_p > 0.0f && top_p < 1.0f) {
                llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
            }
            llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
            llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
        } else {
            llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
        }

        std::vector<char> piece_buf(256);
        std::vector<uint8_t> jni_buf;
        jni_buf.reserve(256);
        std::string pending_stop_buf; // A4: Holdback buffer for stop strings
        size_t max_stop_len = 0;
        for (const auto& s : g_llm.last_additional_stops) {
            max_stop_len = std::max(max_stop_len, s.size());
        }
        int buffered_tokens = 0;
        auto last_flush = std::chrono::steady_clock::now();

        auto flush_jni = [&]() -> bool {
            if (jni_buf.empty()) return true;
            if (jni_buf.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
                jni_buf.clear();
                buffered_tokens = 0;
                return false;
            }
            jbyteArray arr = env->NewByteArray(static_cast<jsize>(jni_buf.size()));
            if (!arr) {
                if (env->ExceptionCheck()) env->ExceptionClear();
                jni_buf.clear();
                buffered_tokens = 0;
                return false;
            }
            env->SetByteArrayRegion(arr, 0, static_cast<jsize>(jni_buf.size()),
                                    reinterpret_cast<const jbyte*>(jni_buf.data()));
            env->CallVoidMethod(callback, on_token, arr);
            env->DeleteLocalRef(arr);
            jni_buf.clear();
            buffered_tokens = 0;
            last_flush = std::chrono::steady_clock::now();
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                return false;
            }
            return true;
        };

        auto push_bytes = [&](const char* data, size_t len, int generated_so_far) -> bool {
            if (len == 0) return true;
            jni_buf.insert(jni_buf.end(),
                           reinterpret_cast<const uint8_t*>(data),
                           reinterpret_cast<const uint8_t*>(data) + len);
            ++buffered_tokens;
            const auto now = std::chrono::steady_clock::now();
            const auto elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(now - last_flush).count();
            if (generated_so_far == 0 || buffered_tokens >= 4 || elapsed_ms >= 32 || jni_buf.size() >= 256) {
                return flush_jni();
            }
            return true;
        };

        int generated = 0;
        double ttft_ms = 0.0;
        const auto t0 = std::chrono::steady_clock::now();
        const int limit = std::clamp<int>(max_tokens, 1, std::max(1, g_llm.n_ctx - static_cast<int>(n_past) - 4));

        for (int step = 0; step < limit; ++step) {
            if (is_stopped(gen_id)) break;

            llama_token tok = llama_sampler_sample(smpl, g_llm.ctx, -1);
            if (llama_vocab_is_eog(g_llm.vocab, tok)) {
                if (generated == 0) {
                    LOGI("Immediate EOG token=%d at n_past=%d (used_vision=%d)",
                         static_cast<int>(tok), static_cast<int>(n_past), used_vision ? 1 : 0);
                }
                break;
            }

            if (generated == 0) {
                ttft_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t_start).count();
            }

            // A5: Preserve reasoning tags even if the model defines them as special tokens
            int32_t n_bytes = llama_token_to_piece(g_llm.vocab, tok, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, false);
            if (n_bytes < 0 && n_bytes != std::numeric_limits<int32_t>::min()) {
                piece_buf.resize(static_cast<size_t>(-n_bytes) + 1);
                n_bytes = llama_token_to_piece(g_llm.vocab, tok, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, false);
            }
            if (n_bytes == 0) {
                int32_t sp_bytes = llama_token_to_piece(g_llm.vocab, tok, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, true);
                if (sp_bytes < 0 && sp_bytes != std::numeric_limits<int32_t>::min()) {
                    piece_buf.resize(static_cast<size_t>(-sp_bytes) + 1);
                    sp_bytes = llama_token_to_piece(g_llm.vocab, tok, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, true);
                }
                if (sp_bytes > 0) {
                    std::string sp(piece_buf.data(), static_cast<size_t>(sp_bytes));
                    if (is_known_think_tag(sp, g_llm.last_thinking_start_tag, g_llm.last_thinking_end_tags)) {
                        n_bytes = sp_bytes;
                    }
                }
            }

            bool hit_stop = false;
            if (n_bytes > 0) {
                if (max_stop_len > 0) {
                    // A4: Hold back potential partial stop-string suffix so fragments never leak
                    pending_stop_buf.append(piece_buf.data(), static_cast<size_t>(n_bytes));
                    size_t earliest_stop = std::string::npos;
                    for (const auto& s : g_llm.last_additional_stops) {
                        if (s.empty()) continue;
                        size_t pos = pending_stop_buf.find(s);
                        if (pos != std::string::npos && pos < earliest_stop) {
                            earliest_stop = pos;
                        }
                    }
                    if (earliest_stop != std::string::npos) {
                        if (earliest_stop > 0) {
                            push_bytes(pending_stop_buf.data(), earliest_stop, generated);
                        }
                        pending_stop_buf.clear();
                        hit_stop = true;
                    } else {
                        const size_t hold = max_stop_len - 1;
                        if (pending_stop_buf.size() > hold) {
                            const size_t safe_len = utf8_safe_prefix_len(pending_stop_buf, pending_stop_buf.size() - hold);
                            if (safe_len > 0) {
                                if (!push_bytes(pending_stop_buf.data(), safe_len, generated)) break;
                                pending_stop_buf.erase(0, safe_len);
                            }
                        }
                    }
                } else {
                    if (!push_bytes(piece_buf.data(), static_cast<size_t>(n_bytes), generated)) break;
                }
            }
            if (hit_stop) break;

            ++generated;

            // Skip wasted final forward pass when the token budget is already reached
            if (step + 1 >= limit) break;

            if (decode_tokens_seq0(g_llm.ctx, &tok, 1) != 0) {
                if (is_stopped(gen_id)) break;
                set_last_error("llama_decode failed at step " + std::to_string(step));
                LOGE("llama_decode failed at step %d", step);
                if (generated <= 1) {
                    flush_jni();
                    llama_sampler_free(smpl);
                    return finish_early(-1.0f);
                }
                break;
            }
            if (!used_vision) {
                g_llm.cached_tokens.push_back(tok);
            }
        }

        // Flush any remaining held-back non-matching tail bytes
        if (!pending_stop_buf.empty()) {
            jni_buf.insert(jni_buf.end(),
                           reinterpret_cast<const uint8_t*>(pending_stop_buf.data()),
                           reinterpret_cast<const uint8_t*>(pending_stop_buf.data()) + pending_stop_buf.size());
            pending_stop_buf.clear();
        }
        flush_jni();
        llama_sampler_free(smpl);

        // D7: Save a turn-boundary checkpoint for hybrid/recurrent models
        if (!used_vision && g_llm.is_hybrid_or_recurrent && !is_stopped(gen_id) && !g_llm.cached_tokens.empty()) {
            save_checkpoint_locked(g_llm.cached_tokens);
        }

        const double decode_secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        const float decode_tps = (generated > 0 && decode_secs > 0.001) ? static_cast<float>(generated / decode_secs) : 0.0f;
        const float prefill_tps = (evaluated_prompt_tokens > 0 && prefill_secs > 0.001)
            ? static_cast<float>(evaluated_prompt_tokens / prefill_secs)
            : 0.0f;

        {
            std::lock_guard<std::mutex> mlk(g_llm.meta_mtx);
            g_llm.meta_last_metrics = LastMetrics{
                static_cast<float>(ttft_ms),
                prefill_tps,
                decode_tps,
                static_cast<float>(reused_tokens),
                static_cast<float>(used_vision ? (reused_tokens + evaluated_prompt_tokens) : prompt_tokens.size()),
                static_cast<float>(generated)
            };
        }

        LOGI("Bench: TTFT=%.0fms pp=%.1f tok/s (%zu eval, %zu reused) tg=%.1f tok/s (%d gen)",
             ttft_ms, prefill_tps, evaluated_prompt_tokens, reused_tokens, decode_tps, generated);

        return finish_early(decode_tps);
    } catch (const std::bad_alloc&) {
        g_llm.cached_tokens.clear();
        clear_vision_cache_locked();
        set_last_error("Out of memory during inference (try lowering Context Length or enabling Q8_0 KV).");
        LOGE("std::bad_alloc in nativeLlmGenerateUtf8");
        return finish_early(-1.0f);
    } catch (const std::exception& e) {
        g_llm.cached_tokens.clear();
        clear_vision_cache_locked();
        set_last_error(std::string("Native inference error: ") + e.what());
        LOGE("Exception in nativeLlmGenerateUtf8: %s", e.what());
        return finish_early(-1.0f);
    }
}

} // extern "C"
