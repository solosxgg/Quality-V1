#pragma once

#include <android/asset_manager.h>
#include <atomic>
#include <cstdint>
#include <functional>
#include <string>

#include "net.h"
#include "topaz_polish.h"

namespace topaz {

class Upscaler {
public:
    Upscaler();
    ~Upscaler();

    // Load model from Android assets (e.g. "models/realesr-animevideov3-x4").
    // Keeps the active ncnn::Net and Vulkan pipelines cached when modelBasePath is unchanged.
    bool init(AAssetManager* assetManager, const std::string& modelBasePath);

    // Release NCNN net and Vulkan resources
    void release();

    // Returns true ONLY if Vulkan GPU compute was verified active before loading and GPU is present
    bool isUsingVulkan() const;

    // Returns adaptive tile size / pad tuned for the currently loaded model
    int recommendedTileSize() const;
    int recommendedPad() const;

    // Tiled 4x upscaling on RGBA8888 buffers.
    // outRgba must be pre-allocated with size (width * 4) * (height * 4) * 4 bytes.
    // onProgress receives (percent, completedTiles, totalTiles).
    // Returns: 0 = success, 1 = cancelled, -1 = error
    int upscaleRgba(
        const uint8_t* inRgba,
        int width,
        int height,
        uint8_t* outRgba,
        int tileSize,
        int pad,
        const std::function<void(int, int, int)>& onProgress,
        std::atomic<bool>& cancelFlag
    );

    // Scaled 1x/2x/4x upscaling + TopazParams polish on RGBA8888 buffers.
    // outRgba must be pre-allocated with size (width * scale) * (height * scale) * 4 bytes.
    // onProgress receives (percent, completedTiles, totalTiles).
    // Returns: 0 = success, 1 = cancelled, -1 = error
    int upscaleScaledRgba(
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
    );

private:
    ncnn::Net net_;
    bool initialized_ = false;
    bool useVulkan_ = false;
    std::string loadedModelKey_;
    static constexpr int kScale = 4;
};

} // namespace topaz
