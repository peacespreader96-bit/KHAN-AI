#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "AKHM", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AKHM", __VA_ARGS__)

static std::string jstr_to_std(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* p = env->GetStringUTFChars(s, nullptr);
    if (!p) return {};
    std::string out(p);
    env->ReleaseStringUTFChars(s, p);
    return out;
}

// ============================================================================
// PART 1: LLM + VISION ENGINE (compiled into libakhm_llm.so)
// ============================================================================
#ifdef AKHM_BUILD_LLM

#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

namespace {

struct LlmState {
    std::mutex mtx;
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    mtmd_context* mtmd = nullptr;

    int n_ctx = 4096;
    int n_threads = 2;
    int n_threads_batch = 4;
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
        llama_free(g_llm.ctx);
        g_llm.ctx = nullptr;
    }
    if (g_llm.model) {
        llama_model_free(g_llm.model);
        g_llm.model = nullptr;
    }
    g_llm.vocab = nullptr;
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
    jint n_gpu_layers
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

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = n_gpu_layers;
    mparams.load_mode = use_mmap ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;

    LOGI("Loading GGUF: %s (load_mode=%d, gpu_layers=%d)",
         model_path.c_str(), static_cast<int>(mparams.load_mode), n_gpu_layers);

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

    cparams.n_ctx = static_cast<uint32_t>(safe_ctx);
    // 1024 batch/ubatch prevents non-causal vision encoder (LFM3-VL, Qwen-VL) batch overflows
    cparams.n_batch = 1024;
    cparams.n_ubatch = 1024;
    // Pin token generation to big performance cores; use all cores for prompt prefill
    cparams.n_threads = gen_threads;
    cparams.n_threads_batch = batch_threads;

    if (kv_q8) {
        cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
        cparams.type_k = GGML_TYPE_Q8_0;
        cparams.type_v = GGML_TYPE_Q8_0;
    } else {
        cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
    }

    llama_context* ctx = llama_init_from_model(model, cparams);
    if (!ctx && kv_q8) {
        // Automatic fallback if hybrid architecture rejects Q8_0 KV cache
        LOGE("llama_init_from_model failed with KV Q8_0; retrying with F16 KV");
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

    mtmd_context* mctx = nullptr;
    if (!mmproj_path.empty()) {
        mtmd_context_params mp = mtmd_context_params_default();
        mp.use_gpu = (n_gpu_layers > 0);
        mp.n_threads = batch_threads;
        mp.flash_attn_type = cparams.flash_attn_type;
        mp.print_timings = false;
        mp.warmup = false;
        {
            const int n_ubatch = static_cast<int>(llama_n_ubatch(ctx));
            auto mem = mtmd_get_memory_usage(mmproj_path.c_str(), mp);
            if (mem.use_non_causal && mem.image_max_tokens > n_ubatch) {
                mp.image_max_tokens = n_ubatch;
                mp.image_min_tokens = std::min(mp.image_min_tokens, n_ubatch);
            }
        }
        mctx = mtmd_init_from_file(mmproj_path.c_str(), model, mp);
        if (!mctx) {
            g_llm.last_error = "Vision mmproj failed to initialize (incompatible with this GGUF).";
            LOGE("Warning: failed to load mmproj %s; continuing text-only", mmproj_path.c_str());
        } else {
            LOGI("Vision mmproj loaded successfully (threads=%d)", batch_threads);
        }
    }

    g_llm.model = model;
    g_llm.ctx = ctx;
    g_llm.vocab = llama_model_get_vocab(model);
    g_llm.mtmd = mctx;
    g_llm.n_ctx = safe_ctx;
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
    jboolean add_assistant
) {
    std::lock_guard<std::mutex> lock(g_llm.mtx);
    const jsize n = (jroles && jcontents) ? std::min(env->GetArrayLength(jroles), env->GetArrayLength(jcontents)) : 0;

    std::vector<std::string> roles;
    std::vector<std::string> contents;
    roles.reserve(n);
    contents.reserve(n);
    for (jsize i = 0; i < n; ++i) {
        auto r = static_cast<jstring>(env->GetObjectArrayElement(jroles, i));
        auto c = static_cast<jstring>(env->GetObjectArrayElement(jcontents, i));
        roles.push_back(jstr_to_std(env, r));
        contents.push_back(jstr_to_std(env, c));
        if (r) env->DeleteLocalRef(r);
        if (c) env->DeleteLocalRef(c);
    }

    if (g_llm.model && n > 0) {
        const char* tmpl = llama_model_chat_template(g_llm.model, nullptr);
        if (tmpl && tmpl[0] != '\0') {
            std::vector<llama_chat_message> msgs(n);
            for (jsize i = 0; i < n; ++i) {
                msgs[i].role = roles[i].c_str();
                msgs[i].content = contents[i].c_str();
            }
            int32_t needed = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), add_assistant, nullptr, 0);
            if (needed > 0) {
                std::string formatted(static_cast<size_t>(needed) + 1, '\0');
                int32_t written = llama_chat_apply_template(
                    tmpl, msgs.data(), msgs.size(), add_assistant, formatted.data(), static_cast<int32_t>(formatted.size())
                );
                if (written > 0) {
                    formatted.resize(static_cast<size_t>(written));
                    return env->NewStringUTF(formatted.c_str());
                }
            }
        }
    }

    std::string fb = fallback_chatml(roles, contents, add_assistant);
    return env->NewStringUTF(fb.c_str());
}

JNIEXPORT jfloat JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmGenerate(
    JNIEnv* env, jobject /*thiz*/,
    jlong gen_id,
    jstring jprompt,
    jobjectArray jimage_paths,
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

    const bool used_vision = (!image_paths.empty() && g_llm.mtmd);
    // --- Vision multimodal prefill path via libmtmd ---
    if (used_vision) {
        llama_memory_clear(llama_get_memory(g_llm.ctx), true);
        g_llm.cached_tokens.clear();

        std::vector<mtmd_bitmap*> bitmaps;
        auto init_opt = mtmd_helper_init_opt_default();
        uint32_t first_w = 0, first_h = 0;
        for (const auto& img_path : image_paths) {
            auto w = mtmd_helper_bitmap_init_from_file(g_llm.mtmd, img_path.c_str(), false, init_opt);
            if (w.bitmap) {
                if (first_w == 0) {
                    first_w = mtmd_bitmap_get_nx(w.bitmap);
                    first_h = mtmd_bitmap_get_ny(w.bitmap);
                }
                bitmaps.push_back(w.bitmap);
            } else {
                LOGE("mtmd_helper_bitmap_init_from_file failed for %s", img_path.c_str());
            }
        }

        if (bitmaps.empty()) {
            g_llm.last_error = "Failed to decode attached image file into RGB bitmap.";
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
            // Insert before last user content block if possible, else prepend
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
            eval_rc = mtmd_helper_eval_chunks(g_llm.mtmd, g_llm.ctx, chunks, 0, 0, 1024, true, &n_past);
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
    } else {
        // --- Text-only prefill with KV cache prefix reuse ---
        // Strip any stray media markers if running text-only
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
            llama_memory_clear(mem, true);
        } else {
            llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common), -1);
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
        g_llm.cached_tokens = prompt_tokens;
        n_past = static_cast<llama_pos>(prompt_tokens.size());
    }

    // --- Sampler chain (penalties -> top_k -> top_p -> temp -> dist/greedy) ---
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler* smpl = llama_sampler_chain_init(sparams);

    if (repeat_penalty > 1.0f) {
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
    if (top_k > 0) {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k));
    }
    if (top_p > 0.0f && top_p < 1.0f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
    }
    if (temp > 0.0f) {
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
    const auto t0 = std::chrono::steady_clock::now();
    const int limit = std::clamp<int>(max_tokens, 1, std::max(1, g_llm.n_ctx - static_cast<int>(n_past) - 4));

    for (int step = 0; step < limit; ++step) {
        if (is_stopped(gen_id)) break;

        llama_token tok = llama_sampler_sample(smpl, g_llm.ctx, -1);
        if (llama_vocab_is_eog(g_llm.vocab, tok)) break;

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
            if (buffered_tokens >= 3 || elapsed_ms >= 28 || jni_buf.size() >= 192) {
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

    if (g_llm.unload_requested.load(std::memory_order_acquire)) {
        llm_free_locked();
    }

    const double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    return (generated > 0 && secs > 0.001) ? static_cast<jfloat>(generated / secs) : 0.0f;
}

} // extern "C"

#endif // AKHM_BUILD_LLM

// ============================================================================
// PART 2: STABLE DIFFUSION ENGINE (compiled into libakhm_sd.so)
// ============================================================================
#ifdef AKHM_BUILD_SD

#include "stable-diffusion.h"

namespace {

struct SdState {
    std::mutex mtx;
    sd_ctx_t* ctx = nullptr;
    std::atomic<sd_ctx_t*> cancel_ctx{nullptr};
    std::string loaded_model;
    std::string last_error;
};

SdState g_sd;
std::once_flag g_sd_log_once;

void sd_log_trampoline(enum sd_log_level_t level, const char* text, void* /*data*/) {
    if (!text) return;
    int prio = ANDROID_LOG_DEBUG;
    if (level == SD_LOG_INFO) prio = ANDROID_LOG_INFO;
    else if (level == SD_LOG_WARN) prio = ANDROID_LOG_WARN;
    else if (level == SD_LOG_ERROR) prio = ANDROID_LOG_ERROR;
    __android_log_print(prio, "AKHM_SD", "%s", text);
}

struct SdProgressBridge {
    JavaVM* vm = nullptr;
    jobject callback_global = nullptr;
    jmethodID on_progress = nullptr;
};

void sd_progress_trampoline(const sd_generation_progress_t* p, void* userdata) {
    if (!p || !userdata) return;
    auto* b = static_cast<SdProgressBridge*>(userdata);
    if (!b->vm || !b->callback_global || !b->on_progress) return;

    JNIEnv* env = nullptr;
    bool attached = false;
    jint res = b->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (res == JNI_EDETACHED) {
        if (b->vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return;
        attached = true;
    } else if (res != JNI_OK || !env) {
        return;
    }

    int step = static_cast<int>(p->completed);
    int total = static_cast<int>(p->total);
    env->CallVoidMethod(b->callback_global, b->on_progress, step, total);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    if (attached) {
        b->vm->DetachCurrentThread();
    }
}

struct ScopedProgressGuard {
    sd_ctx_t* ctx = nullptr;
    JNIEnv* env = nullptr;
    SdProgressBridge* bridge = nullptr;
    ~ScopedProgressGuard() {
        if (ctx) {
            sd_ctx_set_progress_callback(ctx, nullptr, nullptr, nullptr);
        }
        if (env && bridge && bridge->callback_global) {
            env->DeleteGlobalRef(bridge->callback_global);
            bridge->callback_global = nullptr;
        }
    }
};

void sd_free_locked() {
    g_sd.cancel_ctx.store(nullptr, std::memory_order_release);
    if (g_sd.ctx) {
        sd_ctx_set_progress_callback(g_sd.ctx, nullptr, nullptr, nullptr);
        sd_ctx_free(g_sd.ctx);
        g_sd.ctx = nullptr;
    }
    g_sd.loaded_model.clear();
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeSdLoad(
    JNIEnv* env, jobject /*thiz*/,
    jstring jmodel_path,
    jstring jvae_path,
    jstring jtaesd_path,
    jint n_threads,
    jboolean run_once
) {
    std::call_once(g_sd_log_once, []() {
        sd_set_log_callback(sd_log_trampoline, nullptr, false);
    });

    std::lock_guard<std::mutex> lock(g_sd.mtx);
    sd_free_locked();
    g_sd.last_error.clear();

    const std::string model_path = jstr_to_std(env, jmodel_path);
    const std::string vae_path = jstr_to_std(env, jvae_path);
    const std::string taesd_path = jstr_to_std(env, jtaesd_path);
    if (model_path.empty()) {
        g_sd.last_error = "Empty SD model path.";
        return JNI_FALSE;
    }

    sd_ctx_opt_t* opt = sd_ctx_opt_create();
    if (!opt) {
        g_sd.last_error = "sd_ctx_opt_create failed.";
        return JNI_FALSE;
    }

    sd_status_t st = sd_opt_set_string(opt, "model_path", model_path.c_str());
    if (st == SD_STATUS_OK) st = sd_opt_set_int(opt, "n_threads", std::clamp<int>(n_threads, 1, 8));
    if (st == SD_STATUS_OK) st = sd_opt_set_bool(opt, "run_once", run_once == JNI_TRUE);
    // Low-RAM Android guardrails (8 GB LMKD safe)
    if (st == SD_STATUS_OK) st = sd_opt_set_bool(opt, "enable_mmap", true);
    if (st == SD_STATUS_OK) st = sd_opt_set_bool(opt, "batched_cfg", false);
    if (st == SD_STATUS_OK) st = sd_opt_set_bool(opt, "disable_prefetch", true);
    if (st == SD_STATUS_OK) st = sd_opt_set_int(opt, "conditioning_cache_size", 0);
    if (st == SD_STATUS_OK) st = sd_opt_set_string(opt, "segmented_compute", "on");
    if (st == SD_STATUS_OK) st = sd_opt_set_string(opt, "max_ram", "1.5");
    if (st == SD_STATUS_OK && !vae_path.empty()) st = sd_opt_set_string(opt, "vae_path", vae_path.c_str());
    if (st == SD_STATUS_OK && !taesd_path.empty()) st = sd_opt_set_string(opt, "taesd_path", taesd_path.c_str());

    sd_ctx_t* ctx = nullptr;
    if (st == SD_STATUS_OK) {
        st = sd_ctx_create(opt, &ctx);
    }
    sd_opt_free(opt);

    if (st != SD_STATUS_OK || !ctx) {
        const char* err = sd_get_last_error();
        g_sd.last_error = (err && err[0]) ? err : ("sd_ctx_create failed (status=" + std::to_string(static_cast<int>(st)) + ")");
        LOGE("sd_ctx_create failed: %s", g_sd.last_error.c_str());
        return JNI_FALSE;
    }

    g_sd.ctx = ctx;
    g_sd.cancel_ctx.store(ctx, std::memory_order_release);
    g_sd.loaded_model = model_path;
    LOGI("Stable Diffusion context ready (mmap+lowRAM): %s", model_path.c_str());
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_akhm_app_AkhmNative_nativeSdUnload(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_sd.mtx);
    sd_free_locked();
}

JNIEXPORT jstring JNICALL
Java_com_akhm_app_AkhmNative_nativeSdLastError(JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_sd.mtx);
    if (!g_sd.last_error.empty()) {
        return env->NewStringUTF(g_sd.last_error.c_str());
    }
    const char* err = sd_get_last_error();
    return env->NewStringUTF(err ? err : "");
}

JNIEXPORT void JNICALL
Java_com_akhm_app_AkhmNative_nativeSdCancel(JNIEnv* /*env*/, jobject /*thiz*/) {
    sd_ctx_t* ctx = g_sd.cancel_ctx.load(std::memory_order_acquire);
    if (ctx) {
        sd_cancel_generation(ctx, SD_CANCEL_ALL);
    }
}

JNIEXPORT jbyteArray JNICALL
Java_com_akhm_app_AkhmNative_nativeSdGenerate(
    JNIEnv* env, jobject /*thiz*/,
    jstring jprompt,
    jstring jnegative_prompt,
    jint width,
    jint height,
    jint steps,
    jfloat cfg_scale,
    jlong seed,
    jstring jsampler_method,
    jstring jlora_path,
    jfloat lora_strength,
    jboolean vae_tiling,
    jobject callback
) {
    std::lock_guard<std::mutex> lock(g_sd.mtx);
    g_sd.last_error.clear();
    if (!g_sd.ctx) {
        g_sd.last_error = "SD context not loaded.";
        LOGE("nativeSdGenerate called before SD context loaded");
        return nullptr;
    }

    sd_cancel_generation(g_sd.ctx, SD_CANCEL_RESET);

    SdProgressBridge bridge{};
    ScopedProgressGuard progress_guard{g_sd.ctx, env, &bridge};
    if (callback) {
        JavaVM* vm = nullptr;
        if (env->GetJavaVM(&vm) == JNI_OK && vm) {
            bridge.vm = vm;
            bridge.callback_global = env->NewGlobalRef(callback);
            jclass cls = env->GetObjectClass(callback);
            if (cls) {
                bridge.on_progress = env->GetMethodID(cls, "onProgress", "(II)V");
                env->DeleteLocalRef(cls);
            }
            if (bridge.callback_global && bridge.on_progress) {
                sd_progress_options_t popts{};
                popts.console_progress = false;
                sd_ctx_set_progress_callback(g_sd.ctx, sd_progress_trampoline, &bridge, &popts);
            }
        }
    }

    const std::string prompt = jstr_to_std(env, jprompt);
    const std::string neg = jstr_to_std(env, jnegative_prompt);
    const std::string sampler = jstr_to_std(env, jsampler_method);
    const std::string lora_path = jstr_to_std(env, jlora_path);

    sd_img_gen_opt_t* opt = sd_img_gen_opt_create();
    if (!opt) {
        g_sd.last_error = "sd_img_gen_opt_create failed.";
        return nullptr;
    }

    const int safe_w = (std::clamp<int>(width, 256, 768) / 8) * 8;
    const int safe_h = (std::clamp<int>(height, 256, 768) / 8) * 8;

    sd_status_t st = sd_opt_set_string(opt, "prompt", prompt.c_str());
    if (st == SD_STATUS_OK && !neg.empty()) st = sd_opt_set_string(opt, "negative_prompt", neg.c_str());
    if (st == SD_STATUS_OK) st = sd_opt_set_int(opt, "width", safe_w);
    if (st == SD_STATUS_OK) st = sd_opt_set_int(opt, "height", safe_h);
    if (st == SD_STATUS_OK) st = sd_opt_set_int(opt, "sample.steps", std::clamp<int>(steps, 1, 50));
    if (st == SD_STATUS_OK) st = sd_opt_set_float(opt, "sample.guidance.txt_cfg", cfg_scale);
    if (st == SD_STATUS_OK) st = sd_opt_set_int(opt, "seed", static_cast<int64_t>(seed));
    if (st == SD_STATUS_OK && !sampler.empty()) st = sd_opt_set_string(opt, "sample.method", sampler.c_str());
    if (st == SD_STATUS_OK) st = sd_opt_set_bool(opt, "vae_tiling.enabled", vae_tiling == JNI_TRUE);
    if (st == SD_STATUS_OK && vae_tiling == JNI_TRUE) {
        st = sd_opt_set_int(opt, "vae_tiling.tile_size_w", 128);
        if (st == SD_STATUS_OK) st = sd_opt_set_int(opt, "vae_tiling.tile_size_h", 128);
        if (st == SD_STATUS_OK) st = sd_opt_set_float(opt, "vae_tiling.target_overlap", 0.25f);
    }
    if (st == SD_STATUS_OK && !lora_path.empty()) {
        sd_lora_t lora{};
        lora.is_high_noise = false;
        lora.multiplier = lora_strength;
        lora.path = lora_path.c_str();
        st = sd_opt_set_loras(opt, "loras", &lora, 1);
    }

    sd_result_t* res = nullptr;
    if (st == SD_STATUS_OK) {
        st = sd_generate_image(g_sd.ctx, opt, &res);
    }
    sd_opt_free(opt);

    jbyteArray out_rgb = nullptr;
    if (st == SD_STATUS_OK && res && sd_result_get_image_count(res) > 0) {
        const sd_tensor_t* img = sd_result_get_image(res, 0);
        if (img && sd_tensor_data(img) && sd_tensor_byte_size(img) > 0) {
            const size_t bytes = sd_tensor_byte_size(img);
            out_rgb = env->NewByteArray(static_cast<jsize>(bytes));
            if (out_rgb) {
                env->SetByteArrayRegion(out_rgb, 0, static_cast<jsize>(bytes),
                                        reinterpret_cast<const jbyte*>(sd_tensor_data(img)));
            }
        }
    } else {
        const char* err = sd_get_last_error();
        g_sd.last_error = (err && err[0]) ? err : ("sd_generate_image failed (status=" + std::to_string(static_cast<int>(st)) + ")");
        LOGE("sd_generate_image failed: %s", g_sd.last_error.c_str());
    }

    if (res) sd_result_free(res);
    return out_rgb;
}

} // extern "C"

#endif // AKHM_BUILD_SD
