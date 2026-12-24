#include <jni.h>
#include <android/log.h>
#include <fcntl.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <limits>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "ggml-cpu.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "AKHM", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AKHM", __VA_ARGS__)

namespace {

enum class ThinkingStyle {
    NONE = 0,
    THINK_TAG,      // <think> ... </think> (Qwen3/3.5, DeepSeek-R1, LFM-Thinking, Phi-4-reasoning)
    SMOLLM3,        // /think & /no_think in system prompt + <think> ... </think>
    GEMMA4,         // <|channel>thought ... <channel|>
    MAGISTRAL,      // [THINK] ... [/THINK]
    THOUGHT_TAG     // <thought> ... </thought> or <|begin_of_thought|> ... <|end_of_thought|>
};

struct ThinkingProfile {
    bool supported = false;
    ThinkingStyle style = ThinkingStyle::NONE;
    std::string style_name = "NONE";
    std::string open_tag;
    std::string close_tag;
    llama_token open_token = LLAMA_TOKEN_NULL;
    llama_token close_token = LLAMA_TOKEN_NULL;
};

struct LastMetrics {
    float ttft_ms = 0.0f;
    float prefill_tps = 0.0f;
    float decode_tps = 0.0f;
    float reused_tokens = 0.0f;
    float prompt_tokens = 0.0f;
    float gen_tokens = 0.0f;
};

static std::string jstr_to_std(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* p = env->GetStringUTFChars(s, nullptr);
    if (!p) return {};
    std::string out(p);
    env->ReleaseStringUTFChars(s, p);
    return out;
}

static std::string to_lower_ascii(std::string s) {
    for (char& c : s) {
        c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    }
    return s;
}

static std::string trim_right_ws(const std::string& s) {
    size_t end = s.size();
    while (end > 0 && std::isspace(static_cast<unsigned char>(s[end - 1]))) {
        --end;
    }
    return s.substr(0, end);
}

static bool ends_with_str(const std::string& s, const std::string& suffix) {
    return suffix.size() <= s.size() && s.compare(s.size() - suffix.size(), suffix.size(), suffix) == 0;
}

static std::string read_meta_str(const llama_model* model, const char* key) {
    if (!model || !key) return {};
    int32_t len = llama_model_meta_val_str(model, key, nullptr, 0);
    if (len <= 0) return {};
    std::string out(static_cast<size_t>(len) + 1, '\0');
    int32_t written = llama_model_meta_val_str(model, key, out.data(), out.size());
    if (written <= 0) return {};
    out.resize(static_cast<size_t>(written));
    return out;
}

static llama_token find_exact_vocab_token(const llama_vocab* vocab, const char* target) {
    if (!vocab || !target || target[0] == '\0') return LLAMA_TOKEN_NULL;
    const int32_t n_vocab = llama_vocab_n_tokens(vocab);
    for (int32_t i = 0; i < n_vocab; ++i) {
        const char* txt = llama_vocab_get_text(vocab, i);
        if (txt && std::strcmp(txt, target) == 0) {
            return i;
        }
    }
    return LLAMA_TOKEN_NULL;
}

static ThinkingProfile detect_thinking_profile(const llama_model* model, const llama_vocab* vocab, const char* chat_tmpl) {
    ThinkingProfile p;
    if (!model || !vocab) return p;

    const std::string tmpl = chat_tmpl ? std::string(chat_tmpl) : std::string();
    const std::string meta_name = to_lower_ascii(
        read_meta_str(model, "general.name") + " " +
        read_meta_str(model, "general.basename") + " " +
        read_meta_str(model, "general.finetune")
    );

    // Scan exact special delimiter tokens in vocab
    const llama_token tok_think_open   = find_exact_vocab_token(vocab, "<think>");
    const llama_token tok_think_close  = find_exact_vocab_token(vocab, "</think>");
    const llama_token tok_mag_open     = find_exact_vocab_token(vocab, "[THINK]");
    const llama_token tok_mag_close    = find_exact_vocab_token(vocab, "[/THINK]");
    const llama_token tok_gemma_open   = find_exact_vocab_token(vocab, "<|channel>thought");
    const llama_token tok_gemma_close  = find_exact_vocab_token(vocab, "<channel|>");
    const llama_token tok_thought_open = find_exact_vocab_token(vocab, "<thought>");
    const llama_token tok_thought_cls  = find_exact_vocab_token(vocab, "</thought>");
    const llama_token tok_bot_open     = find_exact_vocab_token(vocab, "<|begin_of_thought|>");
    const llama_token tok_bot_close    = find_exact_vocab_token(vocab, "<|end_of_thought|>");

    // 1. Gemma 4 thinking template markers
    if (tmpl.find("<|channel>thought") != std::string::npos ||
        tmpl.find("<|think|>") != std::string::npos) {
        p.supported = true;
        p.style = ThinkingStyle::GEMMA4;
        p.style_name = "GEMMA4";
        p.open_tag = "<|channel>thought";
        p.close_tag = "<channel|>";
        p.open_token = tok_gemma_open;
        p.close_token = tok_gemma_close;
        return p;
    }

    // 2. Magistral / Ministral 3 Reasoning markers
    if (tmpl.find("[THINK]") != std::string::npos ||
        (tok_mag_open != LLAMA_TOKEN_NULL && tok_mag_close != LLAMA_TOKEN_NULL &&
         meta_name.find("magistral") != std::string::npos)) {
        p.supported = true;
        p.style = ThinkingStyle::MAGISTRAL;
        p.style_name = "MAGISTRAL";
        p.open_tag = "[THINK]";
        p.close_tag = "[/THINK]";
        p.open_token = tok_mag_open;
        p.close_token = tok_mag_close;
        return p;
    }

    // 3. SmolLM3 (/no_think & /think system-prompt control)
    if (tmpl.find("/no_think") != std::string::npos ||
        meta_name.find("smollm3") != std::string::npos) {
        p.supported = true;
        p.style = ThinkingStyle::SMOLLM3;
        p.style_name = "SMOLLM3";
        p.open_tag = "<think>";
        p.close_tag = "</think>";
        p.open_token = tok_think_open;
        p.close_token = tok_think_close;
        return p;
    }

    // 4. <thought> / <|begin_of_thought|> reasoning fine-tunes
    if (tmpl.find("<|begin_of_thought|>") != std::string::npos) {
        p.supported = true;
        p.style = ThinkingStyle::THOUGHT_TAG;
        p.style_name = "THOUGHT_TAG";
        p.open_tag = "<|begin_of_thought|>";
        p.close_tag = "<|end_of_thought|>";
        p.open_token = tok_bot_open;
        p.close_token = tok_bot_close;
        return p;
    }
    if (tmpl.find("<thought>") != std::string::npos) {
        p.supported = true;
        p.style = ThinkingStyle::THOUGHT_TAG;
        p.style_name = "THOUGHT_TAG";
        p.open_tag = "<thought>";
        p.close_tag = "</thought>";
        p.open_token = tok_thought_open;
        p.close_token = tok_thought_cls;
        return p;
    }

    // 5. Standard <think> / </think> reasoning models (Qwen3/3.5, DeepSeek-R1, LFM-Thinking, Phi-4-reasoning)
    // Strict check: template explicitly uses enable_thinking / reasoning_content / <think> / </think>,
    // OR vocab has BOTH <think> & </think> AND model metadata explicitly marks a reasoning fine-tune.
    // Prevents false positives on non-thinking models (e.g. Qwen3-Coder, Qwen2.5, Llama-3.2, LFM3-VL-2B).
    const bool tmpl_has_think =
        tmpl.find("enable_thinking") != std::string::npos ||
        tmpl.find("reasoning_content") != std::string::npos ||
        tmpl.find("<think>") != std::string::npos ||
        tmpl.find("</think>") != std::string::npos;

    const bool name_is_reasoner =
        meta_name.find("-r1") != std::string::npos ||
        meta_name.find("r1-") != std::string::npos ||
        meta_name.find("r1_") != std::string::npos ||
        meta_name.find("thinking") != std::string::npos ||
        meta_name.find("reasoning") != std::string::npos ||
        meta_name.find("qwq") != std::string::npos ||
        meta_name.find("openthinker") != std::string::npos ||
        meta_name.find("sky-t1") != std::string::npos ||
        meta_name.find("marco-o1") != std::string::npos;

    const bool vocab_has_pair = (tok_think_open != LLAMA_TOKEN_NULL && tok_think_close != LLAMA_TOKEN_NULL);

    if (tmpl_has_think || (vocab_has_pair && name_is_reasoner)) {
        p.supported = true;
        p.style = ThinkingStyle::THINK_TAG;
        p.style_name = "THINK_TAG";
        p.open_tag = "<think>";
        p.close_tag = "</think>";
        p.open_token = tok_think_open;
        p.close_token = tok_think_close;
        return p;
    }

    return p;
}

static std::vector<int> detect_big_core_indices() {
    std::vector<std::pair<int, long long>> freqs;
    freqs.reserve(16);
    long long max_freq = 0;
    for (int cpu = 0; cpu < 16; ++cpu) {
        std::string path = "/sys/devices/system/cpu/cpu" + std::to_string(cpu) + "/cpufreq/cpuinfo_max_freq";
        std::ifstream f(path);
        long long khz = 0;
        if (f >> khz && khz > 0) {
            freqs.emplace_back(cpu, khz);
            if (khz > max_freq) max_freq = khz;
        }
    }
    std::vector<int> big;
    if (max_freq <= 0) return big;
    const long long threshold = (max_freq * 85LL) / 100LL;
    for (const auto& kv : freqs) {
        if (kv.second >= threshold && kv.first < GGML_MAX_N_THREADS) {
            big.push_back(kv.first);
        }
    }
    return big;
}

static void advise_gguf_readahead(const std::string& path) {
    int fd = ::open(path.c_str(), O_RDONLY);
    if (fd >= 0) {
        // Hint kernel for async sequential prefetch to cut cold load & first-token page-fault stalls
        ::posix_fadvise(fd, 0, 0, POSIX_FADV_WILLNEED);
        ::close(fd);
    }
}

struct LlmState {
    std::mutex mtx;
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    const char* chat_template = nullptr;
    mtmd_context* mtmd = nullptr;
    ggml_threadpool_t tp_gen = nullptr;
    ggml_threadpool_t tp_batch = nullptr;

    ThinkingProfile thinking;
    bool last_prompt_opened_think = false;
    LastMetrics last_metrics;

    int n_ctx = 4096;
    int n_ubatch = 512;
    int n_threads = 2;
    int n_threads_batch = 6;
    std::vector<llama_token> cached_tokens;
    std::string last_error;

    std::atomic<int64_t> active_gen_id{0};
    std::atomic<int64_t> cancelled_gen_id{0};
    std::atomic<bool> unload_requested{false};
};

LlmState g_llm;
std::once_flag g_llama_backend_once;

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
    if (g_llm.model) {
        llama_model_free(g_llm.model);
        g_llm.model = nullptr;
    }
    g_llm.vocab = nullptr;
    g_llm.chat_template = nullptr;
    g_llm.thinking = ThinkingProfile{};
    g_llm.last_prompt_opened_think = false;
    g_llm.last_metrics = LastMetrics{};
    g_llm.cached_tokens.clear();
    g_llm.unload_requested.store(false, std::memory_order_release);
}

bool is_stopped(int64_t gen_id) {
    return g_llm.unload_requested.load(std::memory_order_acquire) ||
           g_llm.cancelled_gen_id.load(std::memory_order_acquire) >= gen_id;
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

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLoad(
    JNIEnv* env, jobject /*thiz*/,
    jstring jmodel_path,
    jstring jmmproj_path,
    jint n_ctx,
    jint n_threads,
    jint n_threads_batch,
    jboolean use_mmap,
    jboolean kv_q8,
    jint vision_max_tokens
) {
    std::call_once(g_llama_backend_once, []() { llama_backend_init(); });

    std::lock_guard<std::mutex> lock(g_llm.mtx);
    llm_free_locked();
    g_llm.last_error.clear();

    const std::string model_path = jstr_to_std(env, jmodel_path);
    const std::string mmproj_path = jstr_to_std(env, jmmproj_path);
    if (model_path.empty()) {
        g_llm.last_error = "Empty model path.";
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
        g_llm.last_error = "Failed to load GGUF weights (file may be corrupt or too large for RAM).";
        LOGE("llama_model_load_from_file failed");
        return JNI_FALSE;
    }

    llama_context_params cparams = llama_context_default_params();
    const int safe_ctx = std::clamp<int>(n_ctx, 512, 16384);
    const int gen_threads = std::clamp<int>(n_threads, 1, 8);
    const int batch_threads = std::clamp<int>(n_threads_batch, gen_threads, 8);
    const bool has_mmproj = !mmproj_path.empty();

    cparams.n_ctx = static_cast<uint32_t>(safe_ctx);
    // Vision needs 1024 ubatch for non-causal encoders (LFM3-VL/Qwen-VL);
    // Text-only uses 512/256 for tighter L2/L3 cache locality and smaller scratchpad/SWA RAM
    cparams.n_batch = has_mmproj ? 1024 : 512;
    cparams.n_ubatch = has_mmproj ? 1024 : 256;
    cparams.n_threads = gen_threads;
    cparams.n_threads_batch = batch_threads;
    cparams.offload_kqv = false;
    cparams.op_offload = false;
    cparams.no_perf = true;
    cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;

    if (kv_q8) {
        cparams.type_k = GGML_TYPE_Q8_0;
        cparams.type_v = GGML_TYPE_Q8_0;
    } else {
        cparams.type_k = GGML_TYPE_F16;
        cparams.type_v = GGML_TYPE_F16;
    }

    llama_context* ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        LOGE("llama_init_from_model failed (kv_q8=%d); retrying with AUTO flash_attn + F16 KV", kv_q8 ? 1 : 0);
        cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
        cparams.type_k = GGML_TYPE_F16;
        cparams.type_v = GGML_TYPE_F16;
        ctx = llama_init_from_model(model, cparams);
    }
    if (!ctx) {
        g_llm.last_error = "Failed to allocate context (try lowering Context Length).";
        LOGE("llama_init_from_model failed");
        llama_model_free(model);
        return JNI_FALSE;
    }

    // --- Dedicated big-core pinned decode threadpool + multi-core prefill threadpool ---
    const auto big_cores = detect_big_core_indices();
    ggml_threadpool_params tpp_gen = ggml_threadpool_params_default(gen_threads);
    tpp_gen.prio = GGML_SCHED_PRIO_HIGH;
    tpp_gen.poll = 50;
    if (!big_cores.empty() && static_cast<size_t>(gen_threads) <= big_cores.size()) {
        std::memset(tpp_gen.cpumask, 0, sizeof(tpp_gen.cpumask));
        for (int i = 0; i < gen_threads; ++i) {
            tpp_gen.cpumask[big_cores[static_cast<size_t>(i)]] = true;
        }
        tpp_gen.strict_cpu = true;
    }

    // Avoid 8-thread big+LITTLE barrier stalls & futex sleep (poll=0) on short chat prefills.
    // On 2+6 SoCs (Dimensity 900 / SD 732G), keep batch pool compact (max 4, HIGH prio, poll=50)
    // and dynamically route short prompts (<=64 tokens) directly onto the pinned big-core tp_gen.
    const int fast_batch_threads = std::min(batch_threads, std::max(gen_threads, 4));
    ggml_threadpool_params tpp_batch = ggml_threadpool_params_default(fast_batch_threads);
    tpp_batch.prio = GGML_SCHED_PRIO_HIGH;
    tpp_batch.poll = 50;
    tpp_batch.strict_cpu = false;

    ggml_threadpool_t tp_gen = ggml_threadpool_new(&tpp_gen);
    ggml_threadpool_t tp_batch = ggml_threadpool_new(&tpp_batch);
    if (tp_gen && tp_batch) {
        llama_attach_threadpool(ctx, tp_gen, tp_batch);
        LOGI("Attached threadpools: gen=%d (strict_big=%d, poll=50), batch=%d (poll=50), kv=%s",
             gen_threads, tpp_gen.strict_cpu ? 1 : 0, fast_batch_threads, kv_q8 ? "Q8_0" : "F16");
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
            g_llm.last_error = "Vision mmproj failed to initialize (incompatible with this GGUF).";
            LOGE("Warning: failed to load mmproj %s; continuing text-only", mmproj_path.c_str());
        } else {
            LOGI("Vision mmproj loaded (threads=%d, max_img_tokens=%d)", mp.n_threads, mp.image_max_tokens);
        }
    }

    const llama_vocab* vocab = llama_model_get_vocab(model);
    const char* chat_tmpl = llama_model_chat_template(model, nullptr);
    ThinkingProfile tp = detect_thinking_profile(model, vocab, chat_tmpl);
    LOGI("Thinking capability detected: supported=%d, style=%s, open_tok=%d, close_tok=%d",
         tp.supported ? 1 : 0, tp.style_name.c_str(), tp.open_token, tp.close_token);

    g_llm.model = model;
    g_llm.ctx = ctx;
    g_llm.vocab = vocab;
    g_llm.chat_template = chat_tmpl;
    g_llm.mtmd = mctx;
    g_llm.tp_gen = tp_gen;
    g_llm.tp_batch = tp_batch;
    g_llm.thinking = std::move(tp);
    g_llm.last_prompt_opened_think = false;
    g_llm.last_metrics = LastMetrics{};
    g_llm.n_ctx = safe_ctx;
    g_llm.n_ubatch = static_cast<int>(cparams.n_ubatch);
    g_llm.n_threads = gen_threads;
    g_llm.n_threads_batch = batch_threads;
    g_llm.cached_tokens.clear();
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
    LOGI("Trimmed KV cache under memory pressure");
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

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmHasVision(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_llm.mtx);
    return g_llm.mtmd != nullptr ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmSupportsThinking(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_llm.mtx);
    return g_llm.thinking.supported ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmThinkingStyle(JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_llm.mtx);
    return env->NewStringUTF(g_llm.thinking.style_name.c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLastPromptOpenedThink(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_llm.mtx);
    return g_llm.last_prompt_opened_think ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloatArray JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLastMetrics(JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_llm.mtx);
    jfloatArray arr = env->NewFloatArray(6);
    if (!arr) return nullptr;
    const jfloat vals[6] = {
        g_llm.last_metrics.ttft_ms,
        g_llm.last_metrics.prefill_tps,
        g_llm.last_metrics.decode_tps,
        g_llm.last_metrics.reused_tokens,
        g_llm.last_metrics.prompt_tokens,
        g_llm.last_metrics.gen_tokens
    };
    env->SetFloatArrayRegion(arr, 0, 6, vals);
    return arr;
}

JNIEXPORT jstring JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLastError(JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_llm.mtx);
    return env->NewStringUTF(g_llm.last_error.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmFormatChat(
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
    roles.reserve(static_cast<size_t>(n) + 1);
    contents.reserve(static_cast<size_t>(n) + 1);
    for (jsize i = 0; i < n; ++i) {
        auto r = static_cast<jstring>(env->GetObjectArrayElement(jroles, i));
        auto c = static_cast<jstring>(env->GetObjectArrayElement(jcontents, i));
        roles.push_back(jstr_to_std(env, r));
        contents.push_back(jstr_to_std(env, c));
        if (r) env->DeleteLocalRef(r);
        if (c) env->DeleteLocalRef(c);
    }

    // SmolLM3 controls reasoning via /think or /no_think in the system message
    if (g_llm.thinking.supported && g_llm.thinking.style == ThinkingStyle::SMOLLM3) {
        const std::string directive = enable_thinking ? "/think" : "/no_think";
        if (!roles.empty() && roles[0] == "system") {
            if (contents[0].find("/think") == std::string::npos &&
                contents[0].find("/no_think") == std::string::npos) {
                contents[0] = directive + "\n" + contents[0];
            }
        } else {
            roles.insert(roles.begin(), "system");
            contents.insert(contents.begin(), directive);
        }
    }

    std::string formatted;
    bool ok_tmpl = false;
    if (g_llm.model && !roles.empty() && g_llm.chat_template && g_llm.chat_template[0] != '\0') {
        std::vector<llama_chat_message> msgs(roles.size());
        for (size_t i = 0; i < roles.size(); ++i) {
            msgs[i].role = roles[i].c_str();
            msgs[i].content = contents[i].c_str();
        }
        int32_t needed = llama_chat_apply_template(g_llm.chat_template, msgs.data(), msgs.size(), add_assistant, nullptr, 0);
        if (needed > 0) {
            formatted.assign(static_cast<size_t>(needed) + 1, '\0');
            int32_t written = llama_chat_apply_template(
                g_llm.chat_template, msgs.data(), msgs.size(), add_assistant,
                formatted.data(), static_cast<int32_t>(formatted.size())
            );
            if (written > 0) {
                formatted.resize(static_cast<size_t>(written));
                ok_tmpl = true;
            }
        }
    }
    if (!ok_tmpl) {
        formatted = fallback_chatml(roles, contents, add_assistant);
    }

    // Synchronize prompt suffix with detected model ThinkingProfile + user ON/OFF toggle
    g_llm.last_prompt_opened_think = false;
    if (add_assistant && g_llm.thinking.supported && !g_llm.thinking.open_tag.empty()) {
        const std::string trimmed = trim_right_ws(formatted);
        const bool already_opened = ends_with_str(trimmed, g_llm.thinking.open_tag);
        if (enable_thinking) {
            if (!already_opened) {
                formatted += g_llm.thinking.open_tag + "\n";
            }
            g_llm.last_prompt_opened_think = true;
        } else {
            // Prefill an empty reasoning block so Qwen3/DeepSeek-R1/Gemma4/LFM3/Magistral skip thinking immediately
            if (already_opened) {
                formatted += "\n" + g_llm.thinking.close_tag + "\n\n";
            } else {
                formatted += g_llm.thinking.open_tag + "\n\n" + g_llm.thinking.close_tag + "\n\n";
            }
            g_llm.last_prompt_opened_think = false;
        }
    }

    return env->NewStringUTF(formatted.c_str());
}

JNIEXPORT jfloat JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmGenerate(
    JNIEnv* env, jobject /*thiz*/,
    jlong gen_id,
    jstring jprompt,
    jobjectArray jimage_paths,
    jobjectArray jimage_rgbs,
    jintArray jimage_widths,
    jintArray jimage_heights,
    jboolean enable_thinking,
    jint max_tokens,
    jfloat temp,
    jfloat top_p,
    jint top_k,
    jfloat repeat_penalty,
    jobject callback
) {
    if (!callback) return -1.0f;

    std::lock_guard<std::mutex> lock(g_llm.mtx);
    g_llm.last_error.clear();

    if (!g_llm.model || !g_llm.ctx || !g_llm.vocab) {
        g_llm.last_error = "No GGUF model is loaded.";
        LOGE("nativeLlmGenerate called before model loaded");
        return -1.0f;
    }

    g_llm.active_gen_id.store(static_cast<int64_t>(gen_id), std::memory_order_release);
    if (is_stopped(gen_id)) return 0.0f;

    jclass cb_cls = env->GetObjectClass(callback);
    if (!cb_cls) return -1.0f;
    jmethodID on_token = env->GetMethodID(cb_cls, "onTokenUtf8", "([B)V");
    env->DeleteLocalRef(cb_cls);
    if (!on_token) {
        g_llm.last_error = "Internal JNI callback mismatch.";
        LOGE("Missing callback method onTokenUtf8([B)V");
        return -1.0f;
    }

    const auto t_start = std::chrono::steady_clock::now();
    std::string prompt = jstr_to_std(env, jprompt);
    std::vector<std::string> image_paths;
    if (jimage_paths) {
        jsize img_n = env->GetArrayLength(jimage_paths);
        for (jsize i = 0; i < img_n; ++i) {
            auto s = static_cast<jstring>(env->GetObjectArrayElement(jimage_paths, i));
            std::string p = jstr_to_std(env, s);
            if (s) env->DeleteLocalRef(s);
            if (!p.empty()) image_paths.push_back(std::move(p));
        }
    }

    llama_pos n_past = 0;
    std::vector<llama_token> prompt_tokens;
    size_t reused_tokens = 0;
    size_t evaluated_prompt_tokens = 0;

    const bool used_vision = (!image_paths.empty() && g_llm.mtmd);
    // --- Vision multimodal prefill path via libmtmd (zero-copy DirectByteBuffer RGB fast-path) ---
    if (used_vision) {
        llama_memory_clear(llama_get_memory(g_llm.ctx), true);
        g_llm.cached_tokens.clear();

        std::vector<mtmd_bitmap*> bitmaps;
        auto init_opt = mtmd_helper_init_opt_default();
        uint32_t first_w = 0, first_h = 0;

        jsize rgb_count = jimage_rgbs ? env->GetArrayLength(jimage_rgbs) : 0;
        std::vector<jint> widths(static_cast<size_t>(rgb_count), 0);
        std::vector<jint> heights(static_cast<size_t>(rgb_count), 0);
        if (rgb_count > 0 && jimage_widths && jimage_heights) {
            jsize wn = std::min(rgb_count, env->GetArrayLength(jimage_widths));
            jsize hn = std::min(rgb_count, env->GetArrayLength(jimage_heights));
            if (wn > 0) env->GetIntArrayRegion(jimage_widths, 0, wn, widths.data());
            if (hn > 0) env->GetIntArrayRegion(jimage_heights, 0, hn, heights.data());
        }

        for (size_t idx = 0; idx < image_paths.size(); ++idx) {
            mtmd_bitmap* bmp = nullptr;
            if (static_cast<jsize>(idx) < rgb_count && jimage_rgbs) {
                jobject buf_obj = env->GetObjectArrayElement(jimage_rgbs, static_cast<jsize>(idx));
                if (buf_obj) {
                    const uint32_t w = widths[idx] > 0 ? static_cast<uint32_t>(widths[idx]) : 0;
                    const uint32_t h = heights[idx] > 0 ? static_cast<uint32_t>(heights[idx]) : 0;
                    void* ptr = env->GetDirectBufferAddress(buf_obj);
                    jlong cap = env->GetDirectBufferCapacity(buf_obj);
                    const jlong needed_bytes = static_cast<jlong>(w) * static_cast<jlong>(h) * 3LL;
                    if (ptr && w > 0 && h > 0 && cap >= needed_bytes) {
                        bmp = mtmd_bitmap_init(w, h, static_cast<const unsigned char*>(ptr));
                    }
                    env->DeleteLocalRef(buf_obj);
                }
            }
            // Fallback to file decode when regenerating older turns from disk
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
            g_llm.last_error = "Failed to decode attached image into RGB bitmap.";
            return -1.0f;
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
            size_t insert_pos = prompt.rfind("user\n");
            if (insert_pos != std::string::npos) {
                prompt.insert(insert_pos + 5, injected);
            } else {
                prompt = injected + prompt;
            }
            marker_count = count_substring(prompt, marker);
        }

        mtmd_input_text inp{};
        inp.text = prompt.c_str();
        inp.text_len = prompt.size();
        inp.add_special = true;
        inp.parse_special = true;

        mtmd_input_chunks* chunks = mtmd_input_chunks_init();
        int32_t tok_rc = mtmd_tokenize(g_llm.mtmd, chunks, &inp, bitmaps.data(), bitmaps.size());
        int32_t eval_rc = -1;
        if (tok_rc == 0) {
            eval_rc = mtmd_helper_eval_chunks(g_llm.mtmd, g_llm.ctx, chunks, 0, 0, g_llm.n_ubatch, true, &n_past);
        }
        mtmd_input_chunks_free(chunks);
        for (auto* b : bitmaps) mtmd_bitmap_free(b);

        if (tok_rc != 0) {
            g_llm.last_error = "Vision tokenize failed (rc=" + std::to_string(tok_rc) +
                               ", markers=" + std::to_string(marker_count) +
                               ", bitmaps=" + std::to_string(bitmaps.size()) +
                               ", img=" + std::to_string(first_w) + "x" + std::to_string(first_h) + ").";
            LOGE("%s", g_llm.last_error.c_str());
            return -1.0f;
        }
        if (eval_rc != 0) {
            g_llm.last_error = "Vision eval failed (rc=" + std::to_string(eval_rc) +
                               ", n_ctx=" + std::to_string(g_llm.n_ctx) +
                               "). Try turning OFF KV Cache Q8_0 in Models and reloading.";
            LOGE("%s", g_llm.last_error.c_str());
            return -1.0f;
        }
        evaluated_prompt_tokens = static_cast<size_t>(std::max<llama_pos>(0, n_past));
    } else {
        // --- Text-only prefill with hardened KV cache prefix reuse ---
        const std::string marker = mtmd_default_marker();
        if (prompt.find(marker) != std::string::npos) {
            prompt = erase_all_substring(prompt, marker);
        }

        const int n_est = -llama_tokenize(g_llm.vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), nullptr, 0, true, true);
        if (n_est <= 0) {
            g_llm.last_error = "Prompt tokenization failed.";
            return -1.0f;
        }

        prompt_tokens.resize(static_cast<size_t>(n_est));
        const int n_tok = llama_tokenize(g_llm.vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                                         prompt_tokens.data(), static_cast<int32_t>(prompt_tokens.size()), true, true);
        if (n_tok <= 0) {
            g_llm.last_error = "Prompt tokenization returned empty tokens.";
            return -1.0f;
        }
        prompt_tokens.resize(static_cast<size_t>(n_tok));

        const int max_prompt = std::max(128, g_llm.n_ctx - 128);
        if (static_cast<int>(prompt_tokens.size()) > max_prompt) {
            const size_t keep_head = std::min<size_t>(64, prompt_tokens.size() / 4);
            const size_t keep_tail = static_cast<size_t>(max_prompt) - keep_head;
            std::vector<llama_token> trimmed;
            trimmed.reserve(static_cast<size_t>(max_prompt));
            trimmed.insert(trimmed.end(), prompt_tokens.begin(), prompt_tokens.begin() + keep_head);
            trimmed.insert(trimmed.end(), prompt_tokens.end() - keep_tail, prompt_tokens.end());
            prompt_tokens.swap(trimmed);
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
            llama_memory_clear(mem, false);
        } else {
            // Check return value! Hybrid/recurrent/SWA models may reject partial seq_rm.
            if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common), -1)) {
                LOGI("KV partial seq_rm rejected by model architecture; falling back to full clear");
                llama_memory_clear(mem, false);
                common = 0;
            }
        }
        reused_tokens = common;
        evaluated_prompt_tokens = prompt_tokens.size() - common;

        // Route short chat prefills (<=64 new tokens) onto the already-warm big-core tp_gen pool
        // to eliminate A55 straggler stalls & threadpool wake latency on tiny prompts.
        const bool use_gen_pool_for_prefill = (evaluated_prompt_tokens <= 64 && g_llm.tp_gen != nullptr);
        if (use_gen_pool_for_prefill) {
            llama_attach_threadpool(g_llm.ctx, g_llm.tp_gen, g_llm.tp_gen);
        } else if (g_llm.tp_gen && g_llm.tp_batch) {
            llama_attach_threadpool(g_llm.ctx, g_llm.tp_gen, g_llm.tp_batch);
        }

        const int n_batch = 512;
        for (size_t i = common; i < prompt_tokens.size(); i += n_batch) {
            if (is_stopped(gen_id)) return 0.0f;
            const int chunk = static_cast<int>(std::min<size_t>(n_batch, prompt_tokens.size() - i));
            llama_batch batch = llama_batch_get_one(prompt_tokens.data() + i, chunk);
            if (llama_decode(g_llm.ctx, batch) != 0) {
                g_llm.last_error = "Prefill decode failed (context may be full).";
                LOGE("llama_decode prefill failed at offset %zu", i);
                g_llm.cached_tokens.clear();
                return -1.0f;
            }
        }
        if (use_gen_pool_for_prefill && g_llm.tp_gen && g_llm.tp_batch) {
            llama_attach_threadpool(g_llm.ctx, g_llm.tp_gen, g_llm.tp_batch);
        }
        g_llm.cached_tokens = prompt_tokens;
        n_past = static_cast<llama_pos>(prompt_tokens.size());
    }

    const auto t_prefill_done = std::chrono::steady_clock::now();
    const double prefill_secs = std::chrono::duration<double>(t_prefill_done - t_start).count();

    // --- Fast sampler chain with hard Thinking-OFF logit guard + min_p pruning ---
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler* smpl = llama_sampler_chain_init(sparams);

    // Hard backend guarantee: when model supports Thinking and user toggled Think OFF,
    // ban the opening thinking token so the model cannot slip back into reasoning mode.
    if (g_llm.thinking.supported && !enable_thinking && g_llm.thinking.open_token != LLAMA_TOKEN_NULL) {
        const llama_logit_bias ban_open = { g_llm.thinking.open_token, -std::numeric_limits<float>::infinity() };
        llama_sampler_chain_add(smpl, llama_sampler_init_logit_bias(llama_vocab_n_tokens(g_llm.vocab), 1, &ban_open));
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
    int buffered_tokens = 0;
    auto last_flush = std::chrono::steady_clock::now();

    auto flush_jni = [&]() -> bool {
        if (jni_buf.empty()) return true;
        jbyteArray arr = env->NewByteArray(static_cast<jsize>(jni_buf.size()));
        if (!arr) {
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

    int generated = 0;
    double ttft_ms = 0.0;
    const auto t0 = std::chrono::steady_clock::now();
    const int limit = std::clamp<int>(max_tokens, 1, std::max(1, g_llm.n_ctx - static_cast<int>(n_past) - 4));

    for (int step = 0; step < limit; ++step) {
        if (is_stopped(gen_id)) break;

        llama_token tok = llama_sampler_sample(smpl, g_llm.ctx, -1);
        if (llama_vocab_is_eog(g_llm.vocab, tok)) break;

        if (generated == 0) {
            ttft_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t_start).count();
        }

        int32_t n_bytes = llama_token_to_piece(g_llm.vocab, tok, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, false);
        if (n_bytes < 0) {
            piece_buf.resize(static_cast<size_t>(-n_bytes) + 1);
            n_bytes = llama_token_to_piece(g_llm.vocab, tok, piece_buf.data(), static_cast<int32_t>(piece_buf.size()), 0, false);
        }

        if (n_bytes > 0) {
            jni_buf.insert(jni_buf.end(),
                           reinterpret_cast<const uint8_t*>(piece_buf.data()),
                           reinterpret_cast<const uint8_t*>(piece_buf.data()) + n_bytes);
            ++buffered_tokens;
            const auto now = std::chrono::steady_clock::now();
            const auto elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(now - last_flush).count();
            // Flush immediately on very first token for instant perceived TTFT, then batch for zero JNI overhead
            if (generated == 0 || buffered_tokens >= 4 || elapsed_ms >= 32 || jni_buf.size() >= 256) {
                if (!flush_jni()) break;
            }
        }

        llama_batch next_batch = llama_batch_get_one(&tok, 1);
        if (llama_decode(g_llm.ctx, next_batch) != 0) {
            g_llm.last_error = "llama_decode failed at step " + std::to_string(step);
            LOGE("%s", g_llm.last_error.c_str());
            if (generated == 0) {
                flush_jni();
                llama_sampler_free(smpl);
                return -1.0f;
            }
            break;
        }
        if (!used_vision) {
            g_llm.cached_tokens.push_back(tok);
        }
        ++generated;
    }

    flush_jni();
    llama_sampler_free(smpl);

    const double decode_secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    const float decode_tps = (generated > 0 && decode_secs > 0.001) ? static_cast<float>(generated / decode_secs) : 0.0f;
    const float prefill_tps = (evaluated_prompt_tokens > 0 && prefill_secs > 0.001)
        ? static_cast<float>(evaluated_prompt_tokens / prefill_secs)
        : 0.0f;

    g_llm.last_metrics = LastMetrics{
        static_cast<float>(ttft_ms),
        prefill_tps,
        decode_tps,
        static_cast<float>(reused_tokens),
        static_cast<float>(used_vision ? evaluated_prompt_tokens : prompt_tokens.size()),
        static_cast<float>(generated)
    };

    LOGI("Bench: TTFT=%.0fms pp=%.1f tok/s (%zu eval, %zu reused) tg=%.1f tok/s (%d gen)",
         ttft_ms, prefill_tps, evaluated_prompt_tokens, reused_tokens, decode_tps, generated);

    if (g_llm.unload_requested.load(std::memory_order_acquire)) {
        llm_free_locked();
    }

    return decode_tps;
}

} // extern "C"
