#include "face_restore.h"

#include <algorithm>
#include <android/log.h>
#include <cmath>
#include <cstring>
#include <limits>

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

inline void rgbToYCbCr(uint8_t r, uint8_t g, uint8_t b, float& y, float& cb, float& cr) {
    const float rf = static_cast<float>(r);
    const float gf = static_cast<float>(g);
    const float bf = static_cast<float>(b);
    y  =  0.299f * rf + 0.587f * gf + 0.114f * bf;
    cb = -0.168736f * rf - 0.331264f * gf + 0.500f * bf + 128.0f;
    cr =  0.500f * rf - 0.418688f * gf - 0.081312f * bf + 128.0f;
}

inline void yCbCrToRgb(float y, float cb, float cr, uint8_t& r, uint8_t& g, uint8_t& b) {
    const float cbShift = cb - 128.0f;
    const float crShift = cr - 128.0f;
    r = floatToByte(y + 1.402f * crShift);
    g = floatToByte(y - 0.344136f * cbShift - 0.714136f * crShift);
    b = floatToByte(y + 1.772f * cbShift);
}

// Validates that GFPGAN output contains no NaN/Inf/exploded values and records min/max range.
bool validateAndMeasureOutput(const ncnn::Mat& outMat, float& outMinVal, float& outMaxVal) {
    if (outMat.empty() || outMat.c < 3 || outMat.w <= 0 || outMat.h <= 0) {
        return false;
    }

    float minVal = std::numeric_limits<float>::infinity();
    float maxVal = -std::numeric_limits<float>::infinity();

    for (int c = 0; c < 3; ++c) {
        const ncnn::Mat ch = outMat.channel(c);
        for (int y = 0; y < outMat.h; ++y) {
            const float* row = ch.row(y);
            for (int x = 0; x < outMat.w; ++x) {
                const float v = row[x];
                if (std::isnan(v) || std::isinf(v) || std::abs(v) > 50.0f) {
                    LOGE("GFPGAN output corrupted at c=%d (%d,%d) val=%f; rejecting run", c, x, y, v);
                    return false;
                }
                if (v < minVal) minVal = v;
                if (v > maxVal) maxVal = v;
            }
        }
    }

    outMinVal = minVal;
    outMaxVal = maxVal;
    return true;
}

// Resamples a 3-channel planar NCNN Mat (RGB) into packed RGBA8888 at dstW x dstH,
// auto-detecting [0, 1] vs [-1, 1] output range.
void resampleRgbMatToRgba(
    const ncnn::Mat& mat,
    int dstW,
    int dstH,
    float minVal,
    float maxVal,
    std::vector<uint8_t>& outRgba
) {
    const int srcW = mat.w;
    const int srcH = mat.h;
    outRgba.resize(static_cast<size_t>(dstW) * static_cast<size_t>(dstH) * 4);

    // Map channel(0)->R, channel(1)->G, channel(2)->B (explicit RGB order, never BGR).
    const ncnn::Mat chR = mat.channel(0);
    const ncnn::Mat chG = mat.channel(1);
    const ncnn::Mat chB = mat.channel(2);

    // Auto-detect output scale: [0.0, 1.2] without negatives -> v * 255; [-1.5, 1.5] (tanh) -> (v + 1) * 127.5
    const bool isZeroToOne = (minVal >= 0.0f && maxVal <= 1.2f);
    const float scale = isZeroToOne ? 255.0f : 127.5f;
    const float offset = isZeroToOne ? 0.0f : 127.5f;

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
            dstRow[px + 0] = floatToByte(rVal * scale + offset);
            dstRow[px + 1] = floatToByte(gVal * scale + offset);
            dstRow[px + 2] = floatToByte(bVal * scale + offset);
            dstRow[px + 3] = 255;
        }
    }
}

// Preserves original skin tone via YCbCr chroma preservation (85% original Cb/Cr + 15% matched GFPGAN Cb/Cr)
// and mean brightness alignment while keeping 100% of GFPGAN's sharp luminance detail.
void applyYCbCrColorLock(
    const uint8_t* origRgba,
    int width,
    int height,
    std::vector<uint8_t>& restoredRgba
) {
    const size_t pixelCount = static_cast<size_t>(width) * static_cast<size_t>(height);
    if (pixelCount == 0 || !origRgba || restoredRgba.size() < pixelCount * 4) {
        return;
    }

    double sumOrigY = 0.0, sumOrigCb = 0.0, sumOrigCb2 = 0.0, sumOrigCr = 0.0, sumOrigCr2 = 0.0;
    double sumRestY = 0.0, sumRestCb = 0.0, sumRestCb2 = 0.0, sumRestCr = 0.0, sumRestCr2 = 0.0;

    for (size_t i = 0; i < pixelCount; ++i) {
        const size_t px = i * 4;
        float oy, ocb, ocr;
        float ry, rcb, rcr;
        rgbToYCbCr(origRgba[px + 0], origRgba[px + 1], origRgba[px + 2], oy, ocb, ocr);
        rgbToYCbCr(restoredRgba[px + 0], restoredRgba[px + 1], restoredRgba[px + 2], ry, rcb, rcr);

        sumOrigY += oy;
        sumOrigCb += ocb;
        sumOrigCb2 += static_cast<double>(ocb) * ocb;
        sumOrigCr += ocr;
        sumOrigCr2 += static_cast<double>(ocr) * ocr;

        sumRestY += ry;
        sumRestCb += rcb;
        sumRestCb2 += static_cast<double>(rcb) * rcb;
        sumRestCr += rcr;
        sumRestCr2 += static_cast<double>(rcr) * rcr;
    }

    const double invN = 1.0 / static_cast<double>(pixelCount);
    const float meanOrigY  = static_cast<float>(sumOrigY * invN);
    const float meanOrigCb = static_cast<float>(sumOrigCb * invN);
    const float meanOrigCr = static_cast<float>(sumOrigCr * invN);

    const float meanRestY  = static_cast<float>(sumRestY * invN);
    const float meanRestCb = static_cast<float>(sumRestCb * invN);
    const float meanRestCr = static_cast<float>(sumRestCr * invN);

    const float stdOrigCb = std::sqrt(static_cast<float>(std::max(0.0, sumOrigCb2 * invN - static_cast<double>(meanOrigCb) * meanOrigCb)));
    const float stdOrigCr = std::sqrt(static_cast<float>(std::max(0.0, sumOrigCr2 * invN - static_cast<double>(meanOrigCr) * meanOrigCr)));
    const float stdRestCb = std::sqrt(static_cast<float>(std::max(0.0, sumRestCb2 * invN - static_cast<double>(meanRestCb) * meanRestCb)));
    const float stdRestCr = std::sqrt(static_cast<float>(std::max(0.0, sumRestCr2 * invN - static_cast<double>(meanRestCr) * meanRestCr)));

    const float deltaMeanY = std::clamp(meanOrigY - meanRestY, -40.0f, 40.0f);
    const float scaleCb = (stdRestCb > 1e-3f) ? std::clamp(stdOrigCb / stdRestCb, 0.5f, 1.5f) : 1.0f;
    const float scaleCr = (stdRestCr > 1e-3f) ? std::clamp(stdOrigCr / stdRestCr, 0.5f, 1.5f) : 1.0f;

    for (size_t i = 0; i < pixelCount; ++i) {
        const size_t px = i * 4;
        float oy, ocb, ocr;
        float ry, rcb, rcr;
        rgbToYCbCr(origRgba[px + 0], origRgba[px + 1], origRgba[px + 2], oy, ocb, ocr);
        rgbToYCbCr(restoredRgba[px + 0], restoredRgba[px + 1], restoredRgba[px + 2], ry, rcb, rcr);

        const float yFinal = std::clamp(ry + deltaMeanY, 0.0f, 255.0f);
        const float cbRestMatched = meanOrigCb + (rcb - meanRestCb) * scaleCb;
        const float crRestMatched = meanOrigCr + (rcr - meanRestCr) * scaleCr;
        const float cbFinal = std::clamp(0.85f * ocb + 0.15f * cbRestMatched, 0.0f, 255.0f);
        const float crFinal = std::clamp(0.85f * ocr + 0.15f * crRestMatched, 0.0f, 255.0f);

        uint8_t rOut, gOut, bOut;
        yCbCrToRgb(yFinal, cbFinal, crFinal, rOut, gOut, bOut);
        restoredRgba[px + 0] = rOut;
        restoredRgba[px + 1] = gOut;
        restoredRgba[px + 2] = bOut;
        restoredRgba[px + 3] = origRgba[px + 3];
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
    // Force full FP32 on GFPGAN ONLY: StyleGAN2 modulated conv / rsqrt overflows FP16 on mobile Vulkan GPUs.
    net_.opt.use_fp16_packed = false;
    net_.opt.use_fp16_storage = false;
    net_.opt.use_fp16_arithmetic = false;
    net_.opt.use_bf16_storage = false;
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

    auto runInference = [&](ncnn::Mat& outMat, float& minVal, float& maxVal) -> bool {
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
        return validateAndMeasureOutput(outMat, minVal, maxVal);
    };

    ncnn::Mat outMat;
    float minVal = -1.0f;
    float maxVal = 1.0f;
    if (!runInference(outMat, minVal, maxVal)) {
        if (useVulkan_ && !paramPath_.empty() && !binPath_.empty()) {
            LOGE("GFPGAN Vulkan inference corrupted or failed; reloading on CPU FP32 fallback");
            if (loadModelWithOptions(paramPath_, binPath_, false)) {
                useVulkan_ = false;
                if (!runInference(outMat, minVal, maxVal)) {
                    return false;
                }
            } else {
                return false;
            }
        } else {
            return false;
        }
    }

    resampleRgbMatToRgba(outMat, width, height, minVal, maxVal, outRgba);
    applyYCbCrColorLock(cropRgba, width, height, outRgba);
    return true;
}

} // namespace topaz
