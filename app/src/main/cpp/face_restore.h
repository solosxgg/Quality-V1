#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#include "net.h"

namespace topaz {

class FaceRestorer {
public:
    FaceRestorer();
    ~FaceRestorer();

    // Load GFPGAN NCNN model directly from filesystem paths (e.g. filesDir/models/)
    bool initFromFile(const std::string& paramPath, const std::string& binPath);

    // Release NCNN net and Vulkan resources
    void release();

    // Returns true if Vulkan GPU compute is active
    bool isUsingVulkan() const { return useVulkan_; }

    // Restores an RGBA8888 face crop (resizes to 512x512, runs GFPGAN, resizes back to width x height)
    bool restoreFaceRgba(
        const uint8_t* cropRgba,
        int width,
        int height,
        std::vector<uint8_t>& outRgba
    );

private:
    bool loadModelWithOptions(const std::string& paramPath, const std::string& binPath, bool enableVulkan);

    ncnn::Net net_;
    std::mutex mutex_;
    std::string paramPath_;
    std::string binPath_;
    bool initialized_ = false;
    bool useVulkan_ = false;
    static constexpr int kModelSize = 512;
};

} // namespace topaz
