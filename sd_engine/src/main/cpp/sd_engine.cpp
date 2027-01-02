#include "sd_engine.h"
#include "stable-diffusion.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstring>
#include <mutex>
#include <string>

#ifdef __ANDROID__
#include <android/log.h>
#define AKHM_SD_LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "KHAN_SD", __VA_ARGS__)
#define AKHM_SD_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "KHAN_SD", __VA_ARGS__)
#else
#include <cstdio>
#define AKHM_SD_LOGI(...) do { std::fprintf(stderr, "[KHAN_SD I] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define AKHM_SD_LOGE(...) do { std::fprintf(stderr, "[KHAN_SD E] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace akhm {

struct SdEngine::Impl {
    mutable std::mutex mtx;
    mutable std::mutex meta_mtx;

    sd_ctx_t* ctx = nullptr;
    std::string arch = "unknown";
    double load_ms = 0.0;
    std::string error;
    std::atomic<bool> cancelled{false};

    void set_error(const std::string& e) {
        std::lock_guard<std::mutex> lk(meta_mtx);
        error = e;
    }

    void free_locked() {
        if (ctx) {
            sd_ctx_free(ctx);
            ctx = nullptr;
        }
        std::lock_guard<std::mutex> lk(meta_mtx);
        arch = "unknown";
        load_ms = 0.0;
    }
};

SdEngine::SdEngine() : impl_(new Impl()) {}
SdEngine::~SdEngine() {
    unload();
    delete impl_;
}

bool SdEngine::load(const SdLoadConfig& cfg) {
    std::lock_guard<std::mutex> lock(impl_->mtx);
    impl_->free_locked();
    impl_->set_error("");
    impl_->cancelled.store(false, std::memory_order_release);

    if (cfg.model_path.empty() && cfg.diffusion_model_path.empty()) {
        impl_->set_error("No image model file path specified.");
        return false;
    }

    const auto t0 = std::chrono::steady_clock::now();
    sd_ctx_opt_t* opt = sd_ctx_opt_create();
    if (!opt) {
        impl_->set_error("Failed to allocate diffusion context options.");
        return false;
    }

    auto set_str = [&](const char* k, const std::string& v) {
        if (!v.empty()) sd_opt_set_string(opt, k, v.c_str());
    };

    if (!cfg.model_path.empty()) {
        set_str("model_path", cfg.model_path);
    }
    if (!cfg.diffusion_model_path.empty()) {
        set_str("diffusion_model_path", cfg.diffusion_model_path);
    }
    set_str("vae_path", cfg.vae_path);
    set_str("taesd_path", cfg.taesd_path);
    set_str("clip_l_path", cfg.clip_l_path);
    set_str("clip_g_path", cfg.clip_g_path);
    set_str("t5xxl_path", cfg.t5xxl_path);
    set_str("llm_path", cfg.llm_path);

    sd_opt_set_int(opt, "n_threads", std::clamp(cfg.n_threads, 1, 8));
    sd_opt_set_bool(opt, "diffusion_conv_direct", cfg.conv_direct);
    sd_opt_set_bool(opt, "vae_conv_direct", cfg.conv_direct);
    sd_opt_set_bool(opt, "diffusion_flash_attn", cfg.diffusion_flash_attn);
    sd_opt_set_bool(opt, "enable_mmap", cfg.enable_mmap);
    if (cfg.max_ram_mb > 0) {
        std::string ram_str = std::to_string(cfg.max_ram_mb) + "MB";
        sd_opt_set_string(opt, "max_ram", ram_str.c_str());
    }

    sd_ctx_t* new_ctx = nullptr;
    sd_status_t st = sd_ctx_create(opt, &new_ctx);
    sd_opt_free(opt);

    if (st != SD_STATUS_OK || !new_ctx) {
        const char* lib_err = sd_get_last_error();
        impl_->set_error(lib_err && lib_err[0] ? std::string(lib_err) : "Failed to initialize diffusion engine.");
        return false;
    }

    if (!sd_ctx_supports_image_generation(new_ctx)) {
        const char* lib_err = sd_get_last_error();
        impl_->set_error(lib_err && lib_err[0] ? std::string(lib_err) : "Model is not a supported image generation model.");
        sd_ctx_free(new_ctx);
        return false;
    }

    st = sd_ctx_preload_models(new_ctx);
    if (st != SD_STATUS_OK) {
        const char* lib_err = sd_get_last_error();
        impl_->set_error(lib_err && lib_err[0] ? std::string(lib_err) : "Failed to load diffusion weights (corrupt or out of RAM).");
        sd_ctx_free(new_ctx);
        return false;
    }

    const char* ver = sd_get_model_version_name(new_ctx);
    const double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();

    impl_->ctx = new_ctx;
    {
        std::lock_guard<std::mutex> lk(impl_->meta_mtx);
        impl_->arch = (ver && ver[0]) ? std::string(ver) : "unknown";
        impl_->load_ms = ms;
    }
    AKHM_SD_LOGI("Loaded diffusion model arch=%s in %.0fms (threads=%d conv_direct=%d fa=%d)",
                 impl_->arch.c_str(), ms, cfg.n_threads, cfg.conv_direct ? 1 : 0, cfg.diffusion_flash_attn ? 1 : 0);
    return true;
}

void SdEngine::unload() {
    cancel();
    std::lock_guard<std::mutex> lock(impl_->mtx);
    impl_->free_locked();
}

void SdEngine::cancel() {
    impl_->cancelled.store(true, std::memory_order_release);
    // sd_cancel_generation is thread-safe and stops between diffusion steps
    if (impl_->ctx) {
        sd_cancel_generation(impl_->ctx, SD_CANCEL_ALL);
    }
}

bool SdEngine::is_loaded() const {
    std::lock_guard<std::mutex> lk(impl_->meta_mtx);
    return impl_->ctx != nullptr;
}

std::string SdEngine::detected_architecture() const {
    std::lock_guard<std::mutex> lk(impl_->meta_mtx);
    return impl_->arch;
}

double SdEngine::load_time_ms() const {
    std::lock_guard<std::mutex> lk(impl_->meta_mtx);
    return impl_->load_ms;
}

std::string SdEngine::last_error() const {
    std::lock_guard<std::mutex> lk(impl_->meta_mtx);
    return impl_->error;
}

SdImageOutput SdEngine::generate(const SdGenConfig& cfg, const SdProgressFn& on_progress) {
    SdImageOutput out;
    std::lock_guard<std::mutex> lock(impl_->mtx);
    if (!impl_->ctx) {
        out.error = "No image model is loaded.";
        impl_->set_error(out.error);
        return out;
    }

    impl_->cancelled.store(false, std::memory_order_release);
    sd_cancel_generation(impl_->ctx, SD_CANCEL_RESET);

    struct ProgressState {
        const SdProgressFn* cb = nullptr;
        double sum_step_sec = 0.0;
        int step_count = 0;
    } pstate;
    pstate.cb = &on_progress;

    auto progress_trampoline = [](const sd_generation_progress_t* p, void* userdata) {
        if (!p || !userdata) return;
        auto* st = static_cast<ProgressState*>(userdata);
        if (p->stage && std::strcmp(p->stage, "sampling") == 0) {
            float sec = 0.0f;
            if (p->stage_data) {
                const auto* sp = static_cast<const sd_sampling_progress_t*>(p->stage_data);
                sec = sp->step_seconds;
                if (sec > 0.0f) {
                    st->sum_step_sec += static_cast<double>(sec);
                    st->step_count++;
                }
            }
            if (st->cb && *(st->cb)) {
                (*(st->cb))(static_cast<int>(p->completed), static_cast<int>(p->total), sec);
            }
        }
    };

    sd_progress_options_t popts{};
    popts.console_progress = false;
    popts.preview.mode = "none";
    sd_ctx_set_progress_callback(impl_->ctx, progress_trampoline, &pstate, &popts);

    sd_img_gen_opt_t* img_opt = sd_img_gen_opt_create();
    if (!img_opt) {
        out.error = "Failed to allocate image generation options.";
        impl_->set_error(out.error);
        return out;
    }

    const int w = std::clamp((cfg.width / 64) * 64, 256, 1024);
    const int h = std::clamp((cfg.height / 64) * 64, 256, 1024);
    const int steps = std::clamp(cfg.steps, 1, 50);

    sd_opt_set_string(img_opt, "prompt", cfg.prompt.c_str());
    if (!cfg.negative_prompt.empty()) {
        sd_opt_set_string(img_opt, "negative_prompt", cfg.negative_prompt.c_str());
    }
    sd_opt_set_int(img_opt, "width", w);
    sd_opt_set_int(img_opt, "height", h);
    sd_opt_set_int(img_opt, "sample.steps", steps);
    sd_opt_set_float(img_opt, "sample.guidance.txt_cfg", static_cast<double>(cfg.cfg_scale));
    if (!cfg.sampler.empty()) {
        sd_opt_set_string(img_opt, "sample.method", cfg.sampler.c_str());
    }
    sd_opt_set_int(img_opt, "seed", cfg.seed);
    sd_opt_set_bool(img_opt, "vae_tiling.enabled", (w >= 768 || h >= 768));

    const auto t0 = std::chrono::steady_clock::now();
    sd_result_t* res = nullptr;
    sd_status_t st = sd_generate_image(impl_->ctx, img_opt, &res);
    const double elapsed_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    sd_opt_free(img_opt);
    sd_ctx_set_progress_callback(impl_->ctx, nullptr, nullptr, nullptr);

    out.elapsed_ms = elapsed_ms;
    out.seconds_per_step = (pstate.step_count > 0)
        ? (pstate.sum_step_sec / static_cast<double>(pstate.step_count))
        : (steps > 0 ? (elapsed_ms / 1000.0) / static_cast<double>(steps) : 0.0);

    if (st == SD_STATUS_CANCELLED || impl_->cancelled.load(std::memory_order_acquire)) {
        if (res) sd_result_free(res);
        out.cancelled = true;
        out.error = "Image generation cancelled.";
        return out;
    }

    if (st != SD_STATUS_OK || !res || sd_result_get_image_count(res) == 0) {
        if (res) sd_result_free(res);
        const char* lib_err = sd_get_last_error();
        out.error = (lib_err && lib_err[0]) ? std::string(lib_err) : "Image generation failed.";
        impl_->set_error(out.error);
        return out;
    }

    const sd_tensor_t* img = sd_result_get_image(res, 0);
    if (!img || sd_tensor_rank(img) < 3) {
        sd_result_free(res);
        out.error = "Invalid image tensor returned by diffusion engine.";
        impl_->set_error(out.error);
        return out;
    }

    // stable-diffusion.cpp U8 [C, W, H] contiguous C first
    const int c = static_cast<int>(sd_tensor_dim(img, 0));
    const int out_w = static_cast<int>(sd_tensor_dim(img, 1));
    const int out_h = static_cast<int>(sd_tensor_dim(img, 2));
    const size_t nbytes = sd_tensor_byte_size(img);
    const void* raw = sd_tensor_data(img);

    if (!raw || nbytes < static_cast<size_t>(c) * static_cast<size_t>(out_w) * static_cast<size_t>(out_h)) {
        sd_result_free(res);
        out.error = "Empty image tensor buffer.";
        impl_->set_error(out.error);
        return out;
    }

    out.width = out_w;
    out.height = out_h;
    out.channels = c;
    out.rgb_bytes.resize(nbytes);
    std::memcpy(out.rgb_bytes.data(), raw, nbytes);
    out.ok = true;

    sd_result_free(res);
    return out;
}

} // namespace akhm
