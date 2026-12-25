#include "rife_interpolator.h"

#include <algorithm>
#include <android/log.h>
#include <cmath>
#include <cstring>
#include <mutex>
#include <unordered_map>
#include <vector>

#include "command.h"
#include "cpu.h"
#include "gpu.h"
#include "layer.h"
#include "pipeline.h"
#include "vulkan_utils.h"

#define TAG "TopazRIFE"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace topaz {

namespace {

// GLSL compute shaders for custom "rife.Warp" layer (adapted from nihui/rife-ncnn-vulkan)
const char kWarpCompSrc[] =
"#version 450\n"
"#if NCNN_fp16_storage\n"
"#extension GL_EXT_shader_16bit_storage: require\n"
"#endif\n"
"#if NCNN_fp16_arithmetic\n"
"#extension GL_EXT_shader_explicit_arithmetic_types_float16: require\n"
"#endif\n"
"layout (binding = 0) readonly buffer image_blob { sfp image_blob_data[]; };\n"
"layout (binding = 1) readonly buffer flow_blob { sfp flow_blob_data[]; };\n"
"layout (binding = 2) writeonly buffer top_blob { sfp top_blob_data[]; };\n"
"layout (push_constant) uniform parameter\n"
"{\n"
"    int w;\n"
"    int h;\n"
"    int c;\n"
"    int cstep;\n"
"} p;\n"
"void main()\n"
"{\n"
"    int gx = int(gl_GlobalInvocationID.x);\n"
"    int gy = int(gl_GlobalInvocationID.y);\n"
"    int gz = int(gl_GlobalInvocationID.z);\n"
"    if (gx >= p.w || gy >= p.h || gz >= p.c)\n"
"        return;\n"
"    afp flow_x = buffer_ld1(flow_blob_data, gy * p.w + gx);\n"
"    afp flow_y = buffer_ld1(flow_blob_data, p.cstep + gy * p.w + gx);\n"
"    afp sample_x = afp(gx) + flow_x;\n"
"    afp sample_y = afp(gy) + flow_y;\n"
"    afp v;\n"
"    {\n"
"        int x0 = int(floor(sample_x));\n"
"        int y0 = int(floor(sample_y));\n"
"        int x1 = x0 + 1;\n"
"        int y1 = y0 + 1;\n"
"        x0 = clamp(x0, 0, p.w - 1);\n"
"        y0 = clamp(y0, 0, p.h - 1);\n"
"        x1 = clamp(x1, 0, p.w - 1);\n"
"        y1 = clamp(y1, 0, p.h - 1);\n"
"        afp alpha = sample_x - afp(x0);\n"
"        afp beta = sample_y - afp(y0);\n"
"        afp v0 = buffer_ld1(image_blob_data, gz * p.cstep + y0 * p.w + x0);\n"
"        afp v1 = buffer_ld1(image_blob_data, gz * p.cstep + y0 * p.w + x1);\n"
"        afp v2 = buffer_ld1(image_blob_data, gz * p.cstep + y1 * p.w + x0);\n"
"        afp v3 = buffer_ld1(image_blob_data, gz * p.cstep + y1 * p.w + x1);\n"
"        afp v4 = v0 * (afp(1.f) - alpha) + v1 * alpha;\n"
"        afp v5 = v2 * (afp(1.f) - alpha) + v3 * alpha;\n"
"        v = v4 * (afp(1.f) - beta) + v5 * beta;\n"
"    }\n"
"    const int gi = gz * p.cstep + gy * p.w + gx;\n"
"    buffer_st1(top_blob_data, gi, v);\n"
"}\n";

const char kWarpPack4CompSrc[] =
"#version 450\n"
"#if NCNN_fp16_storage\n"
"#extension GL_EXT_shader_16bit_storage: require\n"
"#endif\n"
"#if NCNN_fp16_arithmetic\n"
"#extension GL_EXT_shader_explicit_arithmetic_types_float16: require\n"
"#endif\n"
"layout (binding = 0) readonly buffer image_blob { sfpvec4 image_blob_data[]; };\n"
"layout (binding = 1) readonly buffer flow_blob { sfp flow_blob_data[]; };\n"
"layout (binding = 2) writeonly buffer top_blob { sfpvec4 top_blob_data[]; };\n"
"layout (push_constant) uniform parameter\n"
"{\n"
"    int w;\n"
"    int h;\n"
"    int c;\n"
"    int cstep;\n"
"} p;\n"
"void main()\n"
"{\n"
"    int gx = int(gl_GlobalInvocationID.x);\n"
"    int gy = int(gl_GlobalInvocationID.y);\n"
"    int gz = int(gl_GlobalInvocationID.z);\n"
"    if (gx >= p.w || gy >= p.h || gz >= p.c)\n"
"        return;\n"
"    afp flow_x = buffer_ld1(flow_blob_data, gy * p.w + gx);\n"
"    afp flow_y = buffer_ld1(flow_blob_data, p.cstep + gy * p.w + gx);\n"
"    afp sample_x = afp(gx) + flow_x;\n"
"    afp sample_y = afp(gy) + flow_y;\n"
"    afpvec4 v;\n"
"    {\n"
"        int x0 = int(floor(sample_x));\n"
"        int y0 = int(floor(sample_y));\n"
"        int x1 = x0 + 1;\n"
"        int y1 = y0 + 1;\n"
"        x0 = clamp(x0, 0, p.w - 1);\n"
"        y0 = clamp(y0, 0, p.h - 1);\n"
"        x1 = clamp(x1, 0, p.w - 1);\n"
"        y1 = clamp(y1, 0, p.h - 1);\n"
"        afp alpha = sample_x - afp(x0);\n"
"        afp beta = sample_y - afp(y0);\n"
"        afpvec4 v0 = buffer_ld4(image_blob_data, gz * p.cstep + y0 * p.w + x0);\n"
"        afpvec4 v1 = buffer_ld4(image_blob_data, gz * p.cstep + y0 * p.w + x1);\n"
"        afpvec4 v2 = buffer_ld4(image_blob_data, gz * p.cstep + y1 * p.w + x0);\n"
"        afpvec4 v3 = buffer_ld4(image_blob_data, gz * p.cstep + y1 * p.w + x1);\n"
"        afpvec4 v4 = v0 * (afp(1.f) - alpha) + v1 * alpha;\n"
"        afpvec4 v5 = v2 * (afp(1.f) - alpha) + v3 * alpha;\n"
"        v = v4 * (afp(1.f) - beta) + v5 * beta;\n"
"    }\n"
"    const int gi = gz * p.cstep + gy * p.w + gx;\n"
"    buffer_st4(top_blob_data, gi, v);\n"
"}\n";

class RifeWarpLayer final : public ncnn::Layer {
public:
    RifeWarpLayer() {
        support_vulkan = true;
    }

    int create_pipeline(const ncnn::Option& opt) override {
        if (!vkdev) {
            return 0;
        }

        const uint32_t cacheKey =
            (opt.use_fp16_packed ? 1u : 0u) |
            (opt.use_fp16_storage ? 2u : 0u) |
            (opt.use_fp16_arithmetic ? 4u : 0u) |
            (static_cast<uint32_t>(opt.vulkan_device_index & 0xFF) << 8);

        std::vector<uint32_t> spirvPack1;
        std::vector<uint32_t> spirvPack4;
        {
            static std::mutex cacheMutex;
            static std::unordered_map<uint32_t, std::vector<uint32_t>> pack1Cache;
            static std::unordered_map<uint32_t, std::vector<uint32_t>> pack4Cache;

            std::lock_guard<std::mutex> lock(cacheMutex);
            auto it1 = pack1Cache.find(cacheKey);
            if (it1 == pack1Cache.end()) {
                std::vector<uint32_t> compiled;
                if (ncnn::compile_spirv_module(
                        kWarpCompSrc,
                        static_cast<int>(sizeof(kWarpCompSrc) - 1),
                        opt,
                        compiled) != 0 || compiled.empty()) {
                    LOGE("Failed to compile warp pack1 shader");
                    return -100;
                }
                it1 = pack1Cache.emplace(cacheKey, std::move(compiled)).first;
            }
            spirvPack1 = it1->second;

            auto it4 = pack4Cache.find(cacheKey);
            if (it4 == pack4Cache.end()) {
                std::vector<uint32_t> compiled;
                if (ncnn::compile_spirv_module(
                        kWarpPack4CompSrc,
                        static_cast<int>(sizeof(kWarpPack4CompSrc) - 1),
                        opt,
                        compiled) != 0 || compiled.empty()) {
                    LOGE("Failed to compile warp pack4 shader");
                    return -100;
                }
                it4 = pack4Cache.emplace(cacheKey, std::move(compiled)).first;
            }
            spirvPack4 = it4->second;
        }

        std::vector<ncnn::vk_specialization_type> specializations;

        pipelineWarp_ = new ncnn::Pipeline(vkdev);
        pipelineWarp_->set_optimal_local_size_xyz();
        pipelineWarp_->create(spirvPack1.data(), spirvPack1.size() * sizeof(uint32_t), specializations);

        pipelineWarpPack4_ = new ncnn::Pipeline(vkdev);
        pipelineWarpPack4_->set_optimal_local_size_xyz();
        pipelineWarpPack4_->create(spirvPack4.data(), spirvPack4.size() * sizeof(uint32_t), specializations);

        return 0;
    }

    int destroy_pipeline(const ncnn::Option& /*opt*/) override {
        delete pipelineWarp_;
        pipelineWarp_ = nullptr;

        delete pipelineWarpPack4_;
        pipelineWarpPack4_ = nullptr;

        return 0;
    }

    int forward(
        const std::vector<ncnn::Mat>& bottom_blobs,
        std::vector<ncnn::Mat>& top_blobs,
        const ncnn::Option& /*opt*/
    ) const override {
        const ncnn::Mat& imageBlob = bottom_blobs[0];
        const ncnn::Mat& flowBlob = bottom_blobs[1];

        const int w = imageBlob.w;
        const int h = imageBlob.h;
        const int channels = imageBlob.c;

        ncnn::Mat& topBlob = top_blobs[0];
        topBlob.create(w, h, channels);
        if (topBlob.empty()) {
            return -100;
        }

        const float* fxBase = flowBlob.channel(0);
        const float* fyBase = flowBlob.channel(1);

        for (int q = 0; q < channels; ++q) {
            float* outPtr = topBlob.channel(q);
            const ncnn::Mat image = imageBlob.channel(q);
            const float* fxPtr = fxBase;
            const float* fyPtr = fyBase;

            for (int y = 0; y < h; ++y) {
                for (int x = 0; x < w; ++x) {
                    const float sampleX = static_cast<float>(x) + *fxPtr++;
                    const float sampleY = static_cast<float>(y) + *fyPtr++;

                    int x0 = static_cast<int>(std::floor(sampleX));
                    int y0 = static_cast<int>(std::floor(sampleY));
                    int x1 = x0 + 1;
                    int y1 = y0 + 1;

                    const float alpha = sampleX - static_cast<float>(x0);
                    const float beta = sampleY - static_cast<float>(y0);

                    x0 = std::clamp(x0, 0, w - 1);
                    y0 = std::clamp(y0, 0, h - 1);
                    x1 = std::clamp(x1, 0, w - 1);
                    y1 = std::clamp(y1, 0, h - 1);

                    const float v0 = image.row(y0)[x0];
                    const float v1 = image.row(y0)[x1];
                    const float v2 = image.row(y1)[x0];
                    const float v3 = image.row(y1)[x1];

                    const float v4 = v0 * (1.0f - alpha) + v1 * alpha;
                    const float v5 = v2 * (1.0f - alpha) + v3 * alpha;

                    *outPtr++ = v4 * (1.0f - beta) + v5 * beta;
                }
            }
        }

        return 0;
    }

    int forward(
        const std::vector<ncnn::VkMat>& bottom_blobs,
        std::vector<ncnn::VkMat>& top_blobs,
        ncnn::VkCompute& cmd,
        const ncnn::Option& opt
    ) const override {
        const ncnn::VkMat& imageBlob = bottom_blobs[0];
        const ncnn::VkMat& flowBlob = bottom_blobs[1];

        const int w = imageBlob.w;
        const int h = imageBlob.h;
        const int channels = imageBlob.c;
        const size_t elemsize = imageBlob.elemsize;
        const int elempack = imageBlob.elempack;

        ncnn::VkMat& topBlob = top_blobs[0];
        topBlob.create(w, h, channels, elemsize, elempack, opt.blob_vkallocator);
        if (topBlob.empty()) {
            return -100;
        }

        std::vector<ncnn::VkMat> bindings(3);
        bindings[0] = imageBlob;
        bindings[1] = flowBlob;
        bindings[2] = topBlob;

        std::vector<ncnn::vk_constant_type> constants(4);
        constants[0].i = topBlob.w;
        constants[1].i = topBlob.h;
        constants[2].i = topBlob.c;
        constants[3].i = topBlob.cstep;

        if (elempack == 4 && pipelineWarpPack4_) {
            cmd.record_pipeline(pipelineWarpPack4_, bindings, constants, topBlob);
        } else if (pipelineWarp_) {
            cmd.record_pipeline(pipelineWarp_, bindings, constants, topBlob);
        } else {
            return -100;
        }

        return 0;
    }

private:
    ncnn::Pipeline* pipelineWarp_ = nullptr;
    ncnn::Pipeline* pipelineWarpPack4_ = nullptr;
};

ncnn::Layer* RifeWarpLayerCreator(void* /*userdata*/) {
    return new RifeWarpLayer();
}

void RifeWarpLayerDestroyer(ncnn::Layer* layer, void* /*userdata*/) {
    delete layer;
}

inline uint8_t floatToByte(float v) {
    const int iv = static_cast<int>(std::floor(v + 0.5f));
    return static_cast<uint8_t>(std::clamp(iv, 0, 255));
}

void fillNormalizedRgbMat(
    const uint8_t* rgba,
    int width,
    int height,
    int wPadded,
    int hPadded,
    ncnn::Mat& outMat
) {
    outMat.create(wPadded, hPadded, 3);
    float* rDst = outMat.channel(0);
    float* gDst = outMat.channel(1);
    float* bDst = outMat.channel(2);

    constexpr float kNorm = 1.0f / 255.0f;
    const size_t padStride = static_cast<size_t>(wPadded);

    for (int y = 0; y < height; ++y) {
        const uint8_t* srcRow = rgba + static_cast<size_t>(y) * width * 4;
        float* rRow = rDst + static_cast<size_t>(y) * padStride;
        float* gRow = gDst + static_cast<size_t>(y) * padStride;
        float* bRow = bDst + static_cast<size_t>(y) * padStride;

        for (int x = 0; x < width; ++x) {
            const size_t px = static_cast<size_t>(x) * 4;
            rRow[x] = static_cast<float>(srcRow[px + 0]) * kNorm;
            gRow[x] = static_cast<float>(srcRow[px + 1]) * kNorm;
            bRow[x] = static_cast<float>(srcRow[px + 2]) * kNorm;
        }
        for (int x = width; x < wPadded; ++x) {
            rRow[x] = 0.0f;
            gRow[x] = 0.0f;
            bRow[x] = 0.0f;
        }
    }

    for (int y = height; y < hPadded; ++y) {
        float* rRow = rDst + static_cast<size_t>(y) * padStride;
        float* gRow = gDst + static_cast<size_t>(y) * padStride;
        float* bRow = bDst + static_cast<size_t>(y) * padStride;
        std::fill(rRow, rRow + wPadded, 0.0f);
        std::fill(gRow, gRow + wPadded, 0.0f);
        std::fill(bRow, bRow + wPadded, 0.0f);
    }
}

} // namespace

RifeInterpolator::RifeInterpolator() = default;

RifeInterpolator::~RifeInterpolator() {
    release();
}

bool RifeInterpolator::loadModelWithOptions(
    AAssetManager* assetManager,
    const std::string& modelBasePath,
    bool enableVulkan
) {
    net_.clear();

    const int threads = std::max(1, ncnn::get_cpu_count() - 2);
    ncnn::set_omp_num_threads(threads);

    net_.opt.use_vulkan_compute = enableVulkan;
    net_.opt.use_fp16_packed = true;
    net_.opt.use_fp16_storage = true;
    net_.opt.use_fp16_arithmetic = true;
    net_.opt.num_threads = threads;
    if (enableVulkan) {
        net_.set_vulkan_device(0);
        if (!net_.opt.use_vulkan_compute || ncnn::get_gpu_count() <= 0 || net_.vulkan_device() == nullptr) {
            net_.clear();
            return false;
        }
    }

    net_.register_custom_layer("rife.Warp", RifeWarpLayerCreator, RifeWarpLayerDestroyer);

    auto tryLoad = [&](const std::string& base) -> bool {
        const std::string paramPath = base + ".param";
        const std::string binPath = base + ".bin";
        if (net_.load_param(assetManager, paramPath.c_str()) != 0) {
            return false;
        }
        if (net_.load_model(assetManager, binPath.c_str()) != 0) {
            return false;
        }
        return true;
    };

    if (!tryLoad(modelBasePath)) {
        net_.clear();
        net_.register_custom_layer("rife.Warp", RifeWarpLayerCreator, RifeWarpLayerDestroyer);
        if (!tryLoad(modelBasePath + "/flownet")) {
            net_.clear();
            return false;
        }
    }

    return true;
}

bool RifeInterpolator::init(
    AAssetManager* assetManager,
    const std::string& modelBasePath,
    int padMultiple
) {
    release();

    if (!assetManager) {
        LOGE("AssetManager is null");
        return false;
    }

    padMultiple_ = std::max(1, padMultiple);
    const int gpuCount = ensureVulkanGpuInstance();
    const bool hasGpu = (gpuCount > 0);

    if (hasGpu && loadModelWithOptions(assetManager, modelBasePath, true)) {
        useVulkan_ = net_.opt.use_vulkan_compute && (ncnn::get_gpu_count() > 0) && (net_.vulkan_device() != nullptr);
        initialized_ = true;
        LOGI("RIFE model loaded with Vulkan GPU=%s: %s (pad=%d)", useVulkan_ ? "YES" : "NO", modelBasePath.c_str(), padMultiple_);
        return true;
    }

    if (hasGpu) {
        LOGE("RIFE Vulkan load failed; falling back to CPU");
    }

    if (loadModelWithOptions(assetManager, modelBasePath, false)) {
        useVulkan_ = false;
        initialized_ = true;
        LOGI("RIFE model loaded with CPU fallback: %s (pad=%d)", modelBasePath.c_str(), padMultiple_);
        return true;
    }

    LOGE("Failed to load RIFE model: %s", modelBasePath.c_str());
    return false;
}

bool RifeInterpolator::isUsingVulkan() const {
    return initialized_ &&
           useVulkan_ &&
           net_.opt.use_vulkan_compute &&
           (ncnn::get_gpu_count() > 0) &&
           (net_.vulkan_device() != nullptr);
}

void RifeInterpolator::release() {
    if (initialized_) {
        net_.clear();
        initialized_ = false;
    }
    useVulkan_ = false;
}

float RifeInterpolator::computeDownsampledMad(
    const uint8_t* prevRgba,
    const uint8_t* currRgba,
    int width,
    int height
) {
    if (!prevRgba || !currRgba || width <= 0 || height <= 0) {
        return 0.0f;
    }

    constexpr int kGridW = 64;
    constexpr int kGridH = 36;
    const int sampleW = std::min(width, kGridW);
    const int sampleH = std::min(height, kGridH);

    uint64_t diffSum = 0;
    for (int gy = 0; gy < sampleH; ++gy) {
        const int y = (gy * height) / sampleH;
        const uint8_t* prevRow = prevRgba + static_cast<size_t>(y) * width * 4;
        const uint8_t* currRow = currRgba + static_cast<size_t>(y) * width * 4;

        for (int gx = 0; gx < sampleW; ++gx) {
            const int x = (gx * width) / sampleW;
            const size_t px = static_cast<size_t>(x) * 4;

            const int prevY = (77 * prevRow[px] + 150 * prevRow[px + 1] + 29 * prevRow[px + 2]) >> 8;
            const int currY = (77 * currRow[px] + 150 * currRow[px + 1] + 29 * currRow[px + 2]) >> 8;
            diffSum += static_cast<uint64_t>(std::abs(prevY - currY));
        }
    }

    const float denom = 255.0f * static_cast<float>(sampleW * sampleH);
    return static_cast<float>(diffSum) / denom;
}

int RifeInterpolator::interpolateRgba(
    const uint8_t* prevRgba,
    const uint8_t* currRgba,
    uint8_t* outMidRgba,
    int width,
    int height,
    float timestep,
    float sceneCutThreshold,
    std::atomic<bool>& cancelFlag
) {
    if (!initialized_ || !prevRgba || !currRgba || !outMidRgba || width <= 0 || height <= 0) {
        return kResultError;
    }

    if (cancelFlag.load(std::memory_order_relaxed)) {
        return kResultCancelled;
    }

    const size_t frameBytes = static_cast<size_t>(width) * static_cast<size_t>(height) * 4;
    if (timestep <= 0.0f) {
        std::memcpy(outMidRgba, prevRgba, frameBytes);
        return kResultInterpolated;
    }
    if (timestep >= 1.0f) {
        std::memcpy(outMidRgba, currRgba, frameBytes);
        return kResultInterpolated;
    }

    // Scene-cut detection via downsampled luminance MAD
    if (sceneCutThreshold > 0.0f && sceneCutThreshold < 1.0f) {
        const float mad = computeDownsampledMad(prevRgba, currRgba, width, height);
        if (mad > sceneCutThreshold) {
            std::memcpy(outMidRgba, prevRgba, frameBytes);
            return kResultSceneCut;
        }
    }

    if (cancelFlag.load(std::memory_order_relaxed)) {
        return kResultCancelled;
    }

    const int wPadded = ((width + padMultiple_ - 1) / padMultiple_) * padMultiple_;
    const int hPadded = ((height + padMultiple_ - 1) / padMultiple_) * padMultiple_;

    ncnn::Mat in0;
    ncnn::Mat in1;
    fillNormalizedRgbMat(prevRgba, width, height, wPadded, hPadded, in0);
    fillNormalizedRgbMat(currRgba, width, height, wPadded, hPadded, in1);

    ncnn::Mat in2(wPadded, hPadded, 1);
    in2.fill(timestep);

    ncnn::Extractor ex = net_.create_extractor();
    ex.input("in0", in0);
    ex.input("in1", in1);
    ex.input("in2", in2);

    ncnn::Mat out0;
    const int exRet = ex.extract("out0", out0);
    if (exRet != 0 || out0.empty() || out0.c < 3 || out0.w < width || out0.h < height) {
        LOGE("RIFE extract out0 failed: ret=%d, empty=%d", exRet, out0.empty() ? 1 : 0);
        return kResultError;
    }

    if (cancelFlag.load(std::memory_order_relaxed)) {
        return kResultCancelled;
    }

    const ncnn::Mat outR = out0.channel(0);
    const ncnn::Mat outG = out0.channel(1);
    const ncnn::Mat outB = out0.channel(2);

    for (int y = 0; y < height; ++y) {
        const float* rRow = outR.row(y);
        const float* gRow = outG.row(y);
        const float* bRow = outB.row(y);
        uint8_t* dstRow = outMidRgba + static_cast<size_t>(y) * width * 4;

        for (int x = 0; x < width; ++x) {
            const size_t px = static_cast<size_t>(x) * 4;
            dstRow[px + 0] = floatToByte(rRow[x] * 255.0f);
            dstRow[px + 1] = floatToByte(gRow[x] * 255.0f);
            dstRow[px + 2] = floatToByte(bRow[x] * 255.0f);
            dstRow[px + 3] = 255;
        }
    }

    return kResultInterpolated;
}

} // namespace topaz
