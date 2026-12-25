#include "face_restore.h"

#include <algorithm>
#include <android/log.h>
#include <cmath>
#include <cstring>

#include "cpu.h"
#include "gpu.h"
#include "vulkan_utils.h"

#define TAG "TopazFaceRestore"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace topaz {

namespace {

inline uint8_t floatToByte(float v) {
    if (!std::isfinite(v)) {
        return 127;
    }
    const int iv = static_cast<int>(std::floor(v + 0.5f));
    return static_cast<uint8_t>(std::clamp(iv, 0, 255));
}

// Resamples a 3-channel planar NCNN Mat in [-1, 1] (RGB) into packed RGBA8888 at dstW x dstH.
void resampleRgbMatToRgba(
    const ncnn::Mat& mat,
    int dstW,
    int dstH,
    std::vector<uint8_t>& outRgba
) {
    const int srcW = mat.w;
    const int srcH = mat.h;
    outRgba.resize(static_cast<size_t>(dstW) * static_cast<size_t>(dstH) * 4);

    const ncnn::Mat chR = mat.channel(0);
    const ncnn::Mat chG = mat.channel(1);
    const ncnn::Mat chB = mat.channel(2);

    const float scaleX = static_cast<float>(srcW) / static_cast<float>(dstW);
    const float scaleY = static_cast<float>(srcH) / static_cast<float>(dstH);

    for (int y = 0; y < dstH; ++y) {
        const float fy = (static_cast<float>(y) + 0.5f) * scaleY - 0.5f;
        const int y0 = std::clamp(static_cast<int>(std::floor(fy)), 0, srcH - 1);
        const int y1 = std::min(y0 + 1, srcH - 1);
        const float wy = std::clamp(fy - static_cast<float>(y0), 0.0f, 1.0f);
        const float invWy = 1.0f - wy;

        const float* r0 = chR.row(y0);
        const float* r1 = chR.row(y1);
        const float* g0 = chG.row(y0);
        const float* g1 = chG.row(y1);
        const float* b0 = chB.row(y0);
        const float* b1 = chB.row(y1);

        uint8_t* dstRow = outRgba.data() + static_cast<size_t>(y) * dstW * 4;

        for (int x = 0; x < dstW; ++x) {
            const float fx = (static_cast<float>(x) + 0.5f) * scaleX - 0.5f;
            const int x0 = std::clamp(static_cast<int>(std::floor(fx)), 0, srcW - 1);
            const int x1 = std::min(x0 + 1, srcW - 1);
            const float wx = std::clamp(fx - static_cast<float>(x0), 0.0f, 1.0f);
            const float invWx = 1.0f - wx;

            const float w00 = invWx * invWy;
            const float w10 = wx * invWy;
            const float w01 = invWx * wy;
            const float w11 = wx * wy;

            const float rVal = r0[x0] * w00 + r0[x1] * w10 + r1[x0] * w01 + r1[x1] * w11;
            const float gVal = g0[x0] * w00 + g0[x1] * w10 + g1[x0] * w01 + g1[x1] * w11;
            const float bVal = b0[x0] * w00 + b0[x1] * w10 + b1[x0] * w01 + b1[x1] * w11;

            const size_t px = static_cast<size_t>(x) * 4;
            dstRow[px + 0] = floatToByte((rVal + 1.0f) * 127.5f);
            dstRow[px + 1] = floatToByte((gVal + 1.0f) * 127.5f);
            dstRow[px + 2] = floatToByte((bVal + 1.0f) * 127.5f);
            dstRow[px + 3] = 255;
        }
    }
}

} // namespace

FaceRestorer::FaceRestorer() = default;

FaceRestorer::~FaceRestorer() {
    release();
}

bool FaceRestorer::loadModelWithOptions(
    const std::string& paramPath,
    const std::string& binPath,
    bool enableVulkan
) {
    net_.clear();

    const int threads = std::max(1, ncnn::get_cpu_count() - 2);
    ncnn::set_omp_num_threads(threads);

    net_.opt.use_vulkan_compute = enableVulkan;
    net_.opt.use_fp16_packed = true;
    net_.opt.use_fp16_storage = true;
    // Keep FP32 arithmetic for StyleGAN2/GFPGAN modulated conv + rsqrt stability on mobile GPUs
    net_.opt.use_fp16_arithmetic = false;
    net_.opt.num_threads = threads;
    if (enableVulkan) {
        net_.set_vulkan_device(0);
        if (!net_.opt.use_vulkan_compute || ncnn::get_gpu_count() <= 0 || net_.vulkan_device() == nullptr) {
            net_.clear();
            return false;
        }
    }

    const int retParam = net_.load_param(paramPath.c_str());
    if (retParam != 0) {
        LOGE("Failed to load GFPGAN param: %s (err=%d)", paramPath.c_str(), retParam);
        net_.clear();
        return false;
    }

    const int retBin = net_.load_model(binPath.c_str());
    if (retBin != 0) {
        LOGE("Failed to load GFPGAN bin: %s (err=%d)", binPath.c_str(), retBin);
        net_.clear();
        return false;
    }

    return true;
}

bool FaceRestorer::initFromFile(const std::string& paramPath, const std::string& binPath) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (initialized_) {
        net_.clear();
        initialized_ = false;
    }
    useVulkan_ = false;

    if (paramPath.empty() || binPath.empty()) {
        LOGE("Empty GFPGAN model path");
        return false;
    }

    paramPath_ = paramPath;
    binPath_ = binPath;

    const int gpuCount = ensureVulkanGpuInstance();
    const bool hasGpu = (gpuCount > 0);

    if (hasGpu && loadModelWithOptions(paramPath_, binPath_, true)) {
        useVulkan_ = net_.opt.use_vulkan_compute && (ncnn::get_gpu_count() > 0) && (net_.vulkan_device() != nullptr);
        initialized_ = true;
        LOGI("GFPGAN loaded with Vulkan=%s: %s", useVulkan_ ? "YES" : "NO", paramPath_.c_str());
        return true;
    }

    if (hasGpu) {
        LOGE("GFPGAN Vulkan load failed; falling back to CPU");
    }

    if (loadModelWithOptions(paramPath_, binPath_, false)) {
        useVulkan_ = false;
        initialized_ = true;
        LOGI("GFPGAN loaded with CPU fallback: %s", paramPath_.c_str());
        return true;
    }

    LOGE("Failed to load GFPGAN model from %s", paramPath_.c_str());
    return false;
}

bool FaceRestorer::isUsingVulkan() const {
    return initialized_ &&
           useVulkan_ &&
           net_.opt.use_vulkan_compute &&
           (ncnn::get_gpu_count() > 0) &&
           (net_.vulkan_device() != nullptr);
}

void FaceRestorer::release() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (initialized_) {
        net_.clear();
        initialized_ = false;
    }
    useVulkan_ = false;
    paramPath_.clear();
    binPath_.clear();
}

bool FaceRestorer::restoreFaceRgba(
    const uint8_t* cropRgba,
    int width,
    int height,
    std::vector<uint8_t>& outRgba
) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!initialized_ || !cropRgba || width <= 0 || height <= 0) {
        return false;
    }

    const float meanVals[3] = {127.5f, 127.5f, 127.5f};
    const float normVals[3] = {1.0f / 127.5f, 1.0f / 127.5f, 1.0f / 127.5f};

    auto runInference = [&](ncnn::Mat& outMat) -> bool {
        ncnn::Mat inMat = ncnn::Mat::from_pixels_resize(
            cropRgba,
            ncnn::Mat::PIXEL_RGBA2RGB,
            width,
            height,
            kModelSize,
            kModelSize
        );
        if (inMat.empty()) {
            LOGE("Failed to create 512x512 input mat from %dx%d crop", width, height);
            return false;
        }
        inMat.substract_mean_normalize(meanVals, normVals);

        ncnn::Extractor ex = net_.create_extractor();
        ex.set_light_mode(true);
        ex.input("in0", inMat);

        const int exRet = ex.extract("out0", outMat);
        if (exRet != 0 || outMat.empty() || outMat.c < 3 || outMat.w <= 0 || outMat.h <= 0) {
            LOGE("GFPGAN extract out0 failed: ret=%d, empty=%d", exRet, outMat.empty() ? 1 : 0);
            return false;
        }
        const float sampleCenter = outMat.channel(0).row(outMat.h / 2)[outMat.w / 2];
        if (!std::isfinite(sampleCenter)) {
            LOGE("GFPGAN output contained non-finite values; rejecting run");
            return false;
        }
        return true;
    };

    ncnn::Mat outMat;
    if (!runInference(outMat)) {
        if (useVulkan_ && !paramPath_.empty() && !binPath_.empty()) {
            LOGE("GFPGAN Vulkan inference failed; reloading on CPU fallback");
            if (loadModelWithOptions(paramPath_, binPath_, false)) {
                useVulkan_ = false;
                if (!runInference(outMat)) {
                    return false;
                }
            } else {
                return false;
            }
        } else {
            return false;
        }
    }

    resampleRgbMatToRgba(outMat, width, height, outRgba);
    return true;
}

} // namespace topaz
