#pragma once

#include <android/log.h>
#include <mutex>

#include "gpu.h"
#include "platform.h"

#if !NCNN_VULKAN
#error "NCNN_VULKAN must be enabled (NCNN_VULKAN=1) when building topaz_upscaler"
#endif

namespace topaz {

// Initializes NCNN's global Vulkan instance exactly once per process.
// Without calling ncnn::create_gpu_instance(), ncnn::get_gpu_count() returns 0
// and NCNN silently runs every model on CPU.
inline int ensureVulkanGpuInstance() {
    static std::once_flag onceFlag;
    static int instanceInitRet = -1;
    std::call_once(onceFlag, []() {
        instanceInitRet = ncnn::create_gpu_instance();
        const int gpuCount = (instanceInitRet == 0) ? ncnn::get_gpu_count() : 0;
        __android_log_print(
            ANDROID_LOG_INFO,
            "TopazVulkan",
            "ncnn::create_gpu_instance()=%d, gpu_count=%d",
            instanceInitRet,
            gpuCount
        );
    });
    return (instanceInitRet == 0) ? ncnn::get_gpu_count() : 0;
}

} // namespace topaz
