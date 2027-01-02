#include <jni.h>
#include <cstdint>
#include <string>

#include "sd_engine.h"

namespace {

akhm::SdEngine g_sd;

std::string jstr_to_std(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* p = env->GetStringUTFChars(s, nullptr);
    if (!p) return {};
    std::string out(p);
    env->ReleaseStringUTFChars(s, p);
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

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_akhm_sd_SdNative_nativeSdLoad(
    JNIEnv* env, jobject /*thiz*/,
    jstring jmodel_path,
    jstring jdiff_path,
    jstring jvae_path,
    jstring jtaesd_path,
    jstring jclip_l,
    jstring jclip_g,
    jstring jt5xxl,
    jstring jllm_path,
    jint n_threads,
    jboolean conv_direct,
    jboolean flash_attn,
    jboolean enable_mmap,
    jint max_ram_mb
) {
    akhm::SdLoadConfig cfg;
    cfg.model_path = jstr_to_std(env, jmodel_path);
    cfg.diffusion_model_path = jstr_to_std(env, jdiff_path);
    cfg.vae_path = jstr_to_std(env, jvae_path);
    cfg.taesd_path = jstr_to_std(env, jtaesd_path);
    cfg.clip_l_path = jstr_to_std(env, jclip_l);
    cfg.clip_g_path = jstr_to_std(env, jclip_g);
    cfg.t5xxl_path = jstr_to_std(env, jt5xxl);
    cfg.llm_path = jstr_to_std(env, jllm_path);
    cfg.n_threads = n_threads;
    cfg.conv_direct = (conv_direct == JNI_TRUE);
    cfg.diffusion_flash_attn = (flash_attn == JNI_TRUE);
    cfg.enable_mmap = (enable_mmap == JNI_TRUE);
    cfg.max_ram_mb = max_ram_mb;
    return g_sd.load(cfg) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_akhm_sd_SdNative_nativeSdUnload(JNIEnv* /*env*/, jobject /*thiz*/) {
    g_sd.unload();
}

JNIEXPORT void JNICALL
Java_com_akhm_sd_SdNative_nativeSdCancel(JNIEnv* /*env*/, jobject /*thiz*/) {
    g_sd.cancel();
}

JNIEXPORT jbyteArray JNICALL
Java_com_akhm_sd_SdNative_nativeSdArchUtf8(JNIEnv* env, jobject /*thiz*/) {
    return std_to_jbytes(env, g_sd.detected_architecture());
}

JNIEXPORT jdouble JNICALL
Java_com_akhm_sd_SdNative_nativeSdLoadTimeMs(JNIEnv* /*env*/, jobject /*thiz*/) {
    return g_sd.load_time_ms();
}

JNIEXPORT jbyteArray JNICALL
Java_com_akhm_sd_SdNative_nativeSdLastErrorUtf8(JNIEnv* env, jobject /*thiz*/) {
    return std_to_jbytes(env, g_sd.last_error());
}

JNIEXPORT jbyteArray JNICALL
Java_com_akhm_sd_SdNative_nativeSdGenerateRgb(
    JNIEnv* env, jobject /*thiz*/,
    jstring jprompt,
    jstring jneg_prompt,
    jint width,
    jint height,
    jint steps,
    jfloat cfg_scale,
    jstring jsampler,
    jlong seed,
    jintArray out_dims,
    jdoubleArray out_timings,
    jobject progress_cb
) {
    jmethodID on_prog = nullptr;
    if (progress_cb) {
        jclass cls = env->GetObjectClass(progress_cb);
        if (cls) {
            on_prog = env->GetMethodID(cls, "onProgress", "(IIF)V");
            env->DeleteLocalRef(cls);
        }
    }

    akhm::SdGenConfig cfg;
    cfg.prompt = jstr_to_std(env, jprompt);
    cfg.negative_prompt = jstr_to_std(env, jneg_prompt);
    cfg.width = width;
    cfg.height = height;
    cfg.steps = steps;
    cfg.cfg_scale = cfg_scale;
    cfg.sampler = jstr_to_std(env, jsampler);
    cfg.seed = static_cast<int64_t>(seed);

    auto res = g_sd.generate(cfg, [&](int step, int total, float sec) {
        if (progress_cb && on_prog) {
            env->CallVoidMethod(progress_cb, on_prog, step, total, sec);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    });

    if (out_dims && env->GetArrayLength(out_dims) >= 3) {
        jint dims[3] = {res.width, res.height, res.channels};
        env->SetIntArrayRegion(out_dims, 0, 3, dims);
    }
    if (out_timings && env->GetArrayLength(out_timings) >= 2) {
        jdouble t[2] = {res.elapsed_ms, res.seconds_per_step};
        env->SetDoubleArrayRegion(out_timings, 0, 2, t);
    }

    if (!res.ok || res.rgb_bytes.empty()) {
        return nullptr;
    }

    jbyteArray arr = env->NewByteArray(static_cast<jsize>(res.rgb_bytes.size()));
    if (!arr) return nullptr;
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(res.rgb_bytes.size()),
                            reinterpret_cast<const jbyte*>(res.rgb_bytes.data()));
    return arr;
}

} // extern "C"
