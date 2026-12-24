#pragma once

#include <android/asset_manager.h>
#include <atomic>
#include <cstdint>
#include <string>

#include "net.h"

namespace topaz {

class RifeInterpolator {
public:
    static constexpr int kResultInterpolated = 0;
    static constexpr int kResultCancelled = 1;
    static constexpr int kResultSceneCut = 2;
    static constexpr int kResultError = -1;

    RifeInterpolator();
    ~RifeInterpolator();

    // Load RIFE NCNN model from Android assets (e.g. "models/rife-v4.6/flownet")
    bool init(AAssetManager* assetManager, const std::string& modelBasePath, int padMultiple = 32);

    // Release NCNN net and Vulkan resources
    void release();

    // Returns true if Vulkan GPU compute is active
    bool isUsingVulkan() const { return useVulkan_; }

    // Compute normalized Mean Absolute Difference (MAD) on a downsampled luminance grid (~64x36)
    static float computeDownsampledMad(
        const uint8_t* prevRgba,
        const uint8_t* currRgba,
        int width,
        int height
    );

    // Interpolate an intermediate RGBA8888 frame between prevRgba and currRgba at timestep in [0, 1].
    // If sceneCutThreshold is in (0, 1) and MAD > sceneCutThreshold, copies prevRgba to outMidRgba
    // and returns kResultSceneCut without running RIFE inference.
    // Returns: 0 = interpolated, 1 = cancelled, 2 = scene cut skipped, -1 = error
    int interpolateRgba(
        const uint8_t* prevRgba,
        const uint8_t* currRgba,
        uint8_t* outMidRgba,
        int width,
        int height,
        float timestep,
        float sceneCutThreshold,
        std::atomic<bool>& cancelFlag
    );

private:
    bool loadModelWithOptions(AAssetManager* assetManager, const std::string& modelBasePath, bool enableVulkan);

    ncnn::Net net_;
    bool initialized_ = false;
    bool useVulkan_ = false;
    int padMultiple_ = 32;
};

} // namespace topaz
