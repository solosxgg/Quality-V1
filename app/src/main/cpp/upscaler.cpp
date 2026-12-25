#include "upscaler.h"

#include <algorithm>
#include <android/log.h>
#include <chrono>
#include <cmath>
#include <cstring>
#include <thread>
#include <vector>

#include "cpu.h"
#include "gpu.h"
#include "vulkan_utils.h"

#define TAG "TopazUpscaler"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace topaz {

Upscaler::Upscaler() = default;

Upscaler::~Upscaler() {
    release();
}

bool Upscaler::init(AAssetManager* assetManager, const std::string& modelBasePath) {
    if (initialized_ && loadedModelKey_ == modelBasePath) {
        LOGI("Reusing cached NCNN model & Vulkan pipelines: %s (vulkan=%s)",
             modelBasePath.c_str(), isUsingVulkan() ? "YES" : "NO");
        return true;
    }

    release();

    if (!assetManager) {
        LOGE("AssetManager is null");
        return false;
    }

    const int gpuCount = ensureVulkanGpuInstance();
    const bool tryVulkan = (gpuCount > 0);
    LOGI("Detected Vulkan GPUs: %d. Attempting Vulkan: %s", gpuCount, tryVulkan ? "YES" : "NO (CPU fallback)");

    const int threads = std::max(1, ncnn::get_cpu_count() - 2);
    ncnn::set_omp_num_threads(threads);

    const std::string paramPath = modelBasePath + ".param";
    const std::string binPath = modelBasePath + ".bin";

    auto tryLoad = [&](bool enableVulkan, bool& outVulkanConfiguredBeforeLoad) -> bool {
        net_.clear();

        // Configure ALL NCNN options and Vulkan device STRICTLY BEFORE load_param / load_model
        net_.opt.use_vulkan_compute = enableVulkan;
        net_.opt.use_fp16_packed = true;
        net_.opt.use_fp16_storage = true;
        net_.opt.use_fp16_arithmetic = true;
        net_.opt.num_threads = threads;
        if (enableVulkan) {
            net_.set_vulkan_device(0);
        }

        outVulkanConfiguredBeforeLoad =
            enableVulkan &&
            net_.opt.use_vulkan_compute &&
            (ncnn::get_gpu_count() > 0) &&
            (net_.vulkan_device() != nullptr);

        const int retParam = net_.load_param(assetManager, paramPath.c_str());
        if (retParam != 0) {
            LOGE("Failed to load param: %s (err=%d, vulkan=%d)", paramPath.c_str(), retParam, enableVulkan ? 1 : 0);
            net_.clear();
            return false;
        }

        const int retBin = net_.load_model(assetManager, binPath.c_str());
        if (retBin != 0) {
            LOGE("Failed to load model bin: %s (err=%d, vulkan=%d)", binPath.c_str(), retBin, enableVulkan ? 1 : 0);
            net_.clear();
            return false;
        }
        return true;
    };

    bool vulkanConfiguredBeforeLoad = false;
    bool loaded = false;
    if (tryVulkan) {
        loaded = tryLoad(true, vulkanConfiguredBeforeLoad);
        if (!loaded) {
            LOGE("Vulkan load failed for %s; falling back to CPU mode", modelBasePath.c_str());
        }
    }
    if (!loaded) {
        loaded = tryLoad(false, vulkanConfiguredBeforeLoad);
    }
    if (!loaded) {
        return false;
    }

    loadedModelKey_ = modelBasePath;
    initialized_ = true;
    useVulkan_ = vulkanConfiguredBeforeLoad &&
                 (ncnn::get_gpu_count() > 0) &&
                 net_.opt.use_vulkan_compute &&
                 (net_.vulkan_device() != nullptr);

    LOGI("Model loaded & cached: %s (vulkan=%s, tile=%d, pad=%d, threads=%d)",
         modelBasePath.c_str(), useVulkan_ ? "YES" : "NO", recommendedTileSize(), recommendedPad(), threads);
    return true;
}

bool Upscaler::isUsingVulkan() const {
    return initialized_ &&
           useVulkan_ &&
           net_.opt.use_vulkan_compute &&
           (ncnn::get_gpu_count() > 0) &&
           (net_.vulkan_device() != nullptr);
}

void Upscaler::release() {
    if (initialized_) {
        net_.clear();
        initialized_ = false;
    }
    loadedModelKey_.clear();
    useVulkan_ = false;
}

int Upscaler::recommendedTileSize() const {
    if (loadedModelKey_.find("x4plus") != std::string::npos) {
        return 128;
    }
    // Larger 384x384 tiles on Vulkan GPU cut a 1080p photo to ~15 tiles for compact v3 models
    return isUsingVulkan() ? 384 : 256;
}

int Upscaler::recommendedPad() const {
    if (loadedModelKey_.find("x4plus") != std::string::npos) {
        return 12;
    }
    return 16;
}

int Upscaler::upscaleRgba(
    const uint8_t* inRgba,
    int width,
    int height,
    uint8_t* outRgba,
    int tileSize,
    int pad,
    const std::function<void(int, int, int)>& onProgress,
    std::atomic<bool>& cancelFlag
) {
    if (!initialized_ || !inRgba || !outRgba || width <= 0 || height <= 0) {
        return -1;
    }

    const int effTileSize = (tileSize > 0) ? tileSize : recommendedTileSize();
    const int effPad = (pad >= 0) ? pad : recommendedPad();

    const int outWidth = width * kScale;

    const int tilesX = (width + effTileSize - 1) / effTileSize;
    const int tilesY = (height + effTileSize - 1) / effTileSize;
    const int totalTiles = tilesX * tilesY;
    int completedTiles = 0;

    const float normVals[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
    const float denormVals[3] = {255.0f, 255.0f, 255.0f};

    std::vector<uint8_t> tileRgb;
    std::vector<uint8_t> outTileRgb;

    if (onProgress) {
        onProgress(0, 0, totalTiles);
    }

    for (int ty = 0; ty < tilesY; ++ty) {
        for (int tx = 0; tx < tilesX; ++tx) {
            if (cancelFlag.load(std::memory_order_relaxed)) {
                LOGI("Upscaling cancelled at tile %d/%d", completedTiles, totalTiles);
                return 1;
            }

            // Valid region in input image
            const int x0 = tx * effTileSize;
            const int y0 = ty * effTileSize;
            const int x1 = std::min(x0 + effTileSize, width);
            const int y1 = std::min(y0 + effTileSize, height);

            // Padded region in input image
            const int px0 = std::max(x0 - effPad, 0);
            const int py0 = std::max(y0 - effPad, 0);
            const int px1 = std::min(x1 + effPad, width);
            const int py1 = std::min(y1 + effPad, height);

            const int pWidth = px1 - px0;
            const int pHeight = py1 - py0;

            // Extract RGB (drop alpha for NCNN inference)
            tileRgb.resize(static_cast<size_t>(pWidth) * pHeight * 3);
            for (int row = 0; row < pHeight; ++row) {
                const uint8_t* srcRow = inRgba + (static_cast<size_t>(py0 + row) * width + px0) * 4;
                uint8_t* dstRow = tileRgb.data() + static_cast<size_t>(row) * pWidth * 3;
                for (int col = 0; col < pWidth; ++col) {
                    dstRow[col * 3 + 0] = srcRow[col * 4 + 0];
                    dstRow[col * 3 + 1] = srcRow[col * 4 + 1];
                    dstRow[col * 3 + 2] = srcRow[col * 4 + 2];
                }
            }

            ncnn::Mat inMat = ncnn::Mat::from_pixels(tileRgb.data(), ncnn::Mat::PIXEL_RGB, pWidth, pHeight);
            inMat.substract_mean_normalize(nullptr, normVals);

            ncnn::Extractor ex = net_.create_extractor();
            ex.set_light_mode(true);
            ex.input("data", inMat);

            ncnn::Mat outMat;
            int exRet = ex.extract("output", outMat);
            if (exRet != 0 || outMat.empty()) {
                LOGE("NCNN extract failed at tile (%d, %d), err=%d", tx, ty, exRet);
                return -1;
            }

            outMat.substract_mean_normalize(nullptr, denormVals);

            const int outTileW = pWidth * kScale;
            const int outTileH = pHeight * kScale;
            outTileRgb.resize(static_cast<size_t>(outTileW) * outTileH * 3);
            outMat.to_pixels(outTileRgb.data(), ncnn::Mat::PIXEL_RGB);

            // Crop away the padding overlap and write into final RGBA buffer
            const int cropLeft = (x0 - px0) * kScale;
            const int cropTop = (y0 - py0) * kScale;
            const int validOutW = (x1 - x0) * kScale;
            const int validOutH = (y1 - y0) * kScale;
            const int dstStartX = x0 * kScale;
            const int dstStartY = y0 * kScale;

            for (int row = 0; row < validOutH; ++row) {
                const uint8_t* srcRow = outTileRgb.data() + (static_cast<size_t>(cropTop + row) * outTileW + cropLeft) * 3;
                uint8_t* dstRow = outRgba + (static_cast<size_t>(dstStartY + row) * outWidth + dstStartX) * 4;
                for (int col = 0; col < validOutW; ++col) {
                    dstRow[col * 4 + 0] = srcRow[col * 3 + 0];
                    dstRow[col * 4 + 1] = srcRow[col * 3 + 1];
                    dstRow[col * 4 + 2] = srcRow[col * 3 + 2];
                    dstRow[col * 4 + 3] = 255;
                }
            }

            ++completedTiles;
            if (onProgress) {
                const int pct = (completedTiles * 100) / totalTiles;
                onProgress(pct, completedTiles, totalTiles);
            }

            // Brief GPU/CPU yield between tiles so RenderThread & SurfaceFlinger stay responsive
            if (completedTiles < totalTiles) {
                std::this_thread::sleep_for(std::chrono::milliseconds(2));
            }
        }
    }

    return 0;
}

int Upscaler::upscaleScaledRgba(
    const uint8_t* inRgba,
    int width,
    int height,
    uint8_t* outRgba,
    int scale,
    const TopazParams& params,
    int tileSize,
    int pad,
    const std::function<void(int, int, int)>& onProgress,
    std::atomic<bool>& cancelFlag
) {
    if (!inRgba || !outRgba || width <= 0 || height <= 0) {
        return -1;
    }

    if (scale == 1) {
        const size_t bytes = static_cast<size_t>(width) * static_cast<size_t>(height) * 4;
        std::memcpy(outRgba, inRgba, bytes);
        if (!params.isNoOp()) {
            applyTopazPolish(outRgba, width, height, params, inRgba, width, height);
        }
        if (onProgress) {
            onProgress(100, 1, 1);
        }
        return 0;
    }

    if (!initialized_) {
        LOGE("Upscaler not initialized");
        return -1;
    }

    if (scale == 2) {
        const int tmpW = width * kScale;
        const int tmpH = height * kScale;
        std::vector<uint8_t> tmp4x(static_cast<size_t>(tmpW) * static_cast<size_t>(tmpH) * 4);
        const int res = upscaleRgba(
            inRgba,
            width,
            height,
            tmp4x.data(),
            tileSize,
            pad,
            onProgress,
            cancelFlag
        );
        if (res == 0) {
            downsample2xRgba(tmp4x.data(), tmpW, tmpH, outRgba);
            if (!params.isNoOp()) {
                applyTopazPolish(outRgba, width * 2, height * 2, params, inRgba, width, height);
            }
        }
        return res;
    }

    const int res = upscaleRgba(
        inRgba,
        width,
        height,
        outRgba,
        tileSize,
        pad,
        onProgress,
        cancelFlag
    );
    if (res == 0 && !params.isNoOp()) {
        applyTopazPolish(outRgba, width * kScale, height * kScale, params, inRgba, width, height);
    }
    return res;
}

} // namespace topaz
