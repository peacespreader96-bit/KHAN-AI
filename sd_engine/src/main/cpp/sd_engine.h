#pragma once

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

namespace akhm {

struct SdLoadConfig {
    std::string model_path;
    std::string diffusion_model_path;
    std::string vae_path;
    std::string taesd_path;
    std::string clip_l_path;
    std::string clip_g_path;
    std::string t5xxl_path;
    std::string llm_path;
    int n_threads = 4;
    bool conv_direct = true;
    bool diffusion_flash_attn = true;
    bool enable_mmap = true;
    int max_ram_mb = 0; // 0 = auto
};

struct SdGenConfig {
    std::string prompt;
    std::string negative_prompt;
    int width = 512;
    int height = 512;
    int steps = 20;
    float cfg_scale = 7.0f;
    std::string sampler = "euler_a";
    int64_t seed = -1;
};

struct SdImageOutput {
    bool ok = false;
    bool cancelled = false;
    int width = 0;
    int height = 0;
    int channels = 0;
    std::vector<uint8_t> rgb_bytes;
    double elapsed_ms = 0.0;
    double seconds_per_step = 0.0;
    std::string error;
};

using SdProgressFn = std::function<void(int step, int total_steps, float step_seconds)>;

class SdEngine {
public:
    SdEngine();
    ~SdEngine();

    bool load(const SdLoadConfig& cfg);
    void unload();
    void cancel();
    bool is_loaded() const;
    std::string detected_architecture() const;
    double load_time_ms() const;
    std::string last_error() const;

    SdImageOutput generate(const SdGenConfig& cfg, const SdProgressFn& on_progress);

private:
    struct Impl;
    Impl* impl_;
};

} // namespace akhm
