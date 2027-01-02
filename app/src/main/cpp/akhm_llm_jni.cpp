#include <jni.h>
#include <cstdint>
#include <string>
#include <vector>

#include "llm_engine.h"

namespace {

akhm::LlmEngine g_engine;

std::string jbytes_to_std(JNIEnv* env, jbyteArray arr) {
    if (!arr) return {};
    const jsize len = env->GetArrayLength(arr);
    if (len <= 0) return {};
    std::string out(static_cast<size_t>(len), '\0');
    env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte*>(out.data()));
    return out;
}

jbyteArray std_to_jbytes(JNIEnv* env, const std::string& s) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(s.size()));
    if (!arr) return nullptr;
    if (!s.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(s.size()),
                                reinterpret_cast<const jbyte*>(s.data()));
    }
    return arr;
}

std::string jstr_to_std(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* p = env->GetStringUTFChars(s, nullptr);
    if (!p) return {};
    std::string out(p);
    env->ReleaseStringUTFChars(s, p);
    return out;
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
    jint n_batch,
    jint n_ubatch,
    jint poll_level,
    jboolean pin_gen_cluster,
    jboolean pin_batch_cluster,
    jboolean batch_allow_little,
    jint vision_max_tokens
) {
    akhm::LlmLoadConfig cfg;
    cfg.model_path = jstr_to_std(env, jmodel_path);
    cfg.mmproj_path = jstr_to_std(env, jmmproj_path);
    cfg.n_ctx = n_ctx;
    cfg.n_threads = n_threads;
    cfg.n_threads_batch = n_threads_batch;
    cfg.use_mmap = (use_mmap == JNI_TRUE);
    cfg.n_batch = n_batch;
    cfg.n_ubatch = n_ubatch;
    cfg.poll_level = poll_level;
    cfg.pin_gen_cluster = (pin_gen_cluster == JNI_TRUE);
    cfg.pin_batch_cluster = (pin_batch_cluster == JNI_TRUE);
    cfg.batch_allow_little_cores = (batch_allow_little == JNI_TRUE);
    cfg.vision_max_tokens = vision_max_tokens;
    return g_engine.load(cfg) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmUnload(JNIEnv* /*env*/, jobject /*thiz*/) {
    g_engine.unload();
}

JNIEXPORT void JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmTrimCache(JNIEnv* /*env*/, jobject /*thiz*/) {
    g_engine.trim_cache();
}

JNIEXPORT void JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmStop(JNIEnv* /*env*/, jobject /*thiz*/, jlong gen_id) {
    g_engine.request_stop(static_cast<int64_t>(gen_id));
}

JNIEXPORT void JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmCancelLoad(JNIEnv* /*env*/, jobject /*thiz*/) {
    g_engine.request_load_cancel();
}

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmUpdateTuning(
    JNIEnv* /*env*/, jobject /*thiz*/,
    jint n_threads,
    jint n_threads_batch,
    jint poll_level,
    jboolean pin_gen_cluster,
    jboolean pin_batch_cluster,
    jboolean batch_allow_little
) {
    return g_engine.update_runtime_tuning(
        n_threads, n_threads_batch, poll_level,
        pin_gen_cluster == JNI_TRUE, pin_batch_cluster == JNI_TRUE, batch_allow_little == JNI_TRUE
    ) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmPredecodeSystemUtf8(JNIEnv* env, jobject /*thiz*/, jbyteArray jprompt) {
    return g_engine.predecode_system_prompt(jbytes_to_std(env, jprompt)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmSaveChatState(
    JNIEnv* env, jobject /*thiz*/, jstring jfile_path, jstring jfingerprint
) {
    return g_engine.save_chat_state(jstr_to_std(env, jfile_path), jstr_to_std(env, jfingerprint)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLoadChatState(
    JNIEnv* env, jobject /*thiz*/, jstring jfile_path, jstring jfingerprint
) {
    return g_engine.load_chat_state(jstr_to_std(env, jfile_path), jstr_to_std(env, jfingerprint)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmModelInfoJsonUtf8(JNIEnv* env, jobject /*thiz*/) {
    const auto info = g_engine.get_model_info();
    auto esc = [](const std::string& s) {
        std::string r;
        for (char c : s) {
            if (c == '"' || c == '\\') r.push_back('\\');
            r.push_back(c);
        }
        return r;
    };
    std::string json = "{";
    json += "\"loaded\":" + std::string(info.loaded ? "true" : "false") + ",";
    json += "\"architecture\":\"" + esc(info.architecture) + "\",";
    json += "\"modelCtxLimit\":" + std::to_string(info.model_ctx_limit) + ",";
    json += "\"activeCtx\":" + std::to_string(info.active_ctx) + ",";
    json += "\"hasChatTemplate\":" + std::string(info.has_chat_template ? "true" : "false") + ",";
    json += "\"usedChatmlFallback\":" + std::string(info.used_chatml_fallback ? "true" : "false") + ",";
    json += "\"supportsThinking\":" + std::string(info.supports_thinking ? "true" : "false") + ",";
    json += "\"thinkingStyle\":\"" + esc(info.thinking_style) + "\",";
    json += "\"memoryType\":\"" + esc(info.memory_type) + "\",";
    json += "\"canPartialRm\":" + std::string(info.can_partial_rm ? "true" : "false") + ",";
    json += "\"canShift\":" + std::string(info.can_shift ? "true" : "false") + ",";
    json += "\"hasVision\":" + std::string(info.has_vision ? "true" : "false") + ",";
    json += "\"visionMaxImageEdge\":" + std::to_string(info.vision_max_image_edge) + ",";
    json += "\"loadTimeMs\":" + std::to_string(info.load_time_ms) + ",";
    json += "\"libraryVersion\":\"" + esc(akhm::LlmEngine::library_version_tag()) + "\"";
    json += "}";
    return std_to_jbytes(env, json);
}

JNIEXPORT jboolean JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLastPromptOpenedThink(JNIEnv* /*env*/, jobject /*thiz*/) {
    return g_engine.last_prompt_opened_think() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloatArray JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLastMetrics(JNIEnv* env, jobject /*thiz*/) {
    const auto m = g_engine.get_last_metrics();
    jfloatArray arr = env->NewFloatArray(9);
    if (!arr) return nullptr;
    const jfloat vals[9] = {
        m.ttft_ms, m.prefill_tps, m.decode_tps,
        static_cast<jfloat>(m.reused_tokens),
        static_cast<jfloat>(m.prompt_tokens),
        static_cast<jfloat>(m.gen_tokens),
        static_cast<jfloat>(m.spec_drafted),
        static_cast<jfloat>(m.spec_accepted),
        m.load_time_ms
    };
    env->SetFloatArrayRegion(arr, 0, 9, vals);
    return arr;
}

JNIEXPORT jbyteArray JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmLastErrorUtf8(JNIEnv* env, jobject /*thiz*/) {
    return std_to_jbytes(env, g_engine.get_last_error());
}

JNIEXPORT jint JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmCountTokensUtf8(JNIEnv* env, jobject /*thiz*/, jbyteArray jtext) {
    return g_engine.count_tokens(jbytes_to_std(env, jtext));
}

JNIEXPORT jbyteArray JNICALL
Java_com_akhm_app_AkhmNative_nativeLlmFormatChatUtf8(
    JNIEnv* env, jobject /*thiz*/,
    jobjectArray jroles,
    jobjectArray jcontents,
    jboolean add_assistant,
    jboolean enable_thinking
) {
    const jsize n = (jroles && jcontents) ? std::min(env->GetArrayLength(jroles), env->GetArrayLength(jcontents)) : 0;
    std::vector<std::string> roles, contents;
    roles.reserve(static_cast<size_t>(n));
    contents.reserve(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        auto r = static_cast<jbyteArray>(env->GetObjectArrayElement(jroles, i));
        auto c = static_cast<jbyteArray>(env->GetObjectArrayElement(jcontents, i));
        roles.push_back(jbytes_to_std(env, r));
        contents.push_back(jbytes_to_std(env, c));
        if (r) env->DeleteLocalRef(r);
        if (c) env->DeleteLocalRef(c);
    }
    const std::string formatted = g_engine.format_chat(
        roles, contents, add_assistant == JNI_TRUE, enable_thinking == JNI_TRUE
    );
    return std_to_jbytes(env, formatted);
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
    jboolean enable_spec_ngram,
    jint system_keep_tokens,
    jobject callback
) {
    if (!callback) return -1.0f;
    jclass cb_cls = env->GetObjectClass(callback);
    if (!cb_cls) return -1.0f;
    jmethodID on_token = env->GetMethodID(cb_cls, "onTokenUtf8", "([B)V");
    env->DeleteLocalRef(cb_cls);
    if (!on_token) return -1.0f;

    akhm::LlmGenConfig cfg;
    cfg.gen_id = static_cast<int64_t>(gen_id);
    cfg.prompt_utf8 = jbytes_to_std(env, jprompt_utf8);
    cfg.enable_thinking = (enable_thinking == JNI_TRUE);
    cfg.reasoning_budget = reasoning_budget;
    cfg.max_tokens = max_tokens;
    cfg.temp = temp;
    cfg.top_p = top_p;
    cfg.top_k = top_k;
    cfg.repeat_penalty = repeat_penalty;
    cfg.enable_speculative_ngram = (enable_spec_ngram == JNI_TRUE);
    cfg.system_keep_tokens = system_keep_tokens;

    if (jimage_paths) {
        jsize img_n = env->GetArrayLength(jimage_paths);
        for (jsize i = 0; i < img_n; ++i) {
            auto s = static_cast<jstring>(env->GetObjectArrayElement(jimage_paths, i));
            std::string p = jstr_to_std(env, s);
            if (s) env->DeleteLocalRef(s);
            if (!p.empty()) cfg.image_paths.push_back(std::move(p));
        }
    }

    jsize rgb_count = jimage_rgbs ? env->GetArrayLength(jimage_rgbs) : 0;
    std::vector<jobject> pinned_bufs;
    if (rgb_count > 0 && jimage_widths && jimage_heights) {
        std::vector<jint> widths(static_cast<size_t>(rgb_count), 0);
        std::vector<jint> heights(static_cast<size_t>(rgb_count), 0);
        jsize wn = std::min(rgb_count, env->GetArrayLength(jimage_widths));
        jsize hn = std::min(rgb_count, env->GetArrayLength(jimage_heights));
        if (wn > 0) env->GetIntArrayRegion(jimage_widths, 0, wn, widths.data());
        if (hn > 0) env->GetIntArrayRegion(jimage_heights, 0, hn, heights.data());

        for (jsize i = 0; i < rgb_count; ++i) {
            jobject buf_obj = env->GetObjectArrayElement(jimage_rgbs, i);
            const uint8_t* ptr = nullptr;
            int w = 0, h = 0;
            if (buf_obj) {
                w = widths[static_cast<size_t>(i)];
                h = heights[static_cast<size_t>(i)];
                void* raw = env->GetDirectBufferAddress(buf_obj);
                jlong cap = env->GetDirectBufferCapacity(buf_obj);
                if (raw && w > 0 && h > 0 && cap >= static_cast<jlong>(w) * static_cast<jlong>(h) * 3LL) {
                    ptr = static_cast<const uint8_t*>(raw);
                    pinned_bufs.push_back(buf_obj);
                } else {
                    env->DeleteLocalRef(buf_obj);
                }
            }
            cfg.image_rgb_ptrs.push_back(ptr);
            cfg.image_widths.push_back(w);
            cfg.image_heights.push_back(h);
        }
    }

    float tps = g_engine.generate(cfg, [&](const uint8_t* data, size_t len) -> bool {
        jbyteArray arr = env->NewByteArray(static_cast<jsize>(len));
        if (!arr) return false;
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte*>(data));
        env->CallVoidMethod(callback, on_token, arr);
        env->DeleteLocalRef(arr);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        return true;
    });

    for (jobject b : pinned_bufs) env->DeleteLocalRef(b);
    return tps;
}

} // extern "C"
