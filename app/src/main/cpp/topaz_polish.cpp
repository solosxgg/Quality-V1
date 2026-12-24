#include "topaz_polish.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace topaz {

namespace {

inline float clamp01(float v) {
    return std::max(0.0f, std::min(1.0f, v));
}

inline float clampRange(float v, float lo, float hi) {
    return std::max(lo, std::min(hi, v));
}

inline uint8_t floatToByte(float v) {
    const int iv = static_cast<int>(v * 255.0f + 0.5f);
    return static_cast<uint8_t>(std::max(0, std::min(255, iv)));
}

inline uint32_t hashPixel(uint32_t x, uint32_t y) {
    uint32_t h = x * 374761393u + y * 668265263u + 1442695041u;
    h = (h ^ (h >> 13)) * 1274126177u;
    return h ^ (h >> 16);
}

inline float loadNorm(const uint8_t* buf, int width, int height, int x, int y, int c) {
    const int cx = std::max(0, std::min(width - 1, x));
    const int cy = std::max(0, std::min(height - 1, y));
    const size_t idx = (static_cast<size_t>(cy) * static_cast<size_t>(width) + static_cast<size_t>(cx)) * 4 + c;
    return static_cast<float>(buf[idx]) * (1.0f / 255.0f);
}

inline float computeLumaNorm(const uint8_t* px) {
    const float r = static_cast<float>(px[0]) * (1.0f / 255.0f);
    const float g = static_cast<float>(px[1]) * (1.0f / 255.0f);
    const float b = static_cast<float>(px[2]) * (1.0f / 255.0f);
    return 0.2126f * r + 0.7152f * g + 0.0722f * b;
}

void runEdgePreservingDenoise(
    const uint8_t* src,
    uint8_t* dst,
    int width,
    int height,
    float denoiseStrength
) {
    static constexpr float kSpatial[3][3] = {
        {1.0f, 2.0f, 1.0f},
        {2.0f, 4.0f, 2.0f},
        {1.0f, 2.0f, 1.0f}
    };

    const float d = clamp01(denoiseStrength);
    const float rangeSigma = 0.025f + 0.14f * d;
    const float invSigma = 1.0f / rangeSigma;
    const float blend = clamp01(d * 1.15f);

    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const size_t centerIdx = (static_cast<size_t>(y) * width + x) * 4;
            const float centerY = computeLumaNorm(src + centerIdx);

            float sumR = 0.0f;
            float sumG = 0.0f;
            float sumB = 0.0f;
            float sumW = 0.0f;

            for (int dy = -1; dy <= 1; ++dy) {
                const int ny = std::max(0, std::min(height - 1, y + dy));
                for (int dx = -1; dx <= 1; ++dx) {
                    const int nx = std::max(0, std::min(width - 1, x + dx));
                    const size_t nIdx = (static_cast<size_t>(ny) * width + nx) * 4;
                    const float nY = computeLumaNorm(src + nIdx);
                    const float diff = std::fabs(nY - centerY) * invSigma;
                    const float d2 = diff * diff;
                    const float w = kSpatial[dy + 1][dx + 1] / (1.0f + d2 * d2);

                    sumW += w;
                    sumR += static_cast<float>(src[nIdx + 0]) * w;
                    sumG += static_cast<float>(src[nIdx + 1]) * w;
                    sumB += static_cast<float>(src[nIdx + 2]) * w;
                }
            }

            const float invW = 1.0f / std::max(sumW, 1e-6f);
            const float inv255 = 1.0f / 255.0f;
            for (int c = 0; c < 3; ++c) {
                const float origC = static_cast<float>(src[centerIdx + c]) * inv255;
                const float filtC = (c == 0 ? sumR : (c == 1 ? sumG : sumB)) * invW * inv255;
                dst[centerIdx + c] = floatToByte(clamp01(origC + (filtC - origC) * blend));
            }
            dst[centerIdx + 3] = src[centerIdx + 3];
        }
    }
}

} // namespace

void applyTopazPolish(
    uint8_t* rgba,
    int width,
    int height,
    const TopazParams& params,
    const uint8_t* origRgba,
    int origWidth,
    int origHeight
) {
    if (!rgba || width < 3 || height < 3 || params.isNoOp()) {
        return;
    }

    const float sharpen = clamp01(params.sharpen);
    const float recoverDetail = clamp01(params.recoverDetail);
    const float denoise = clamp01(params.denoise);
    const float antiHalo = clamp01(params.antiHalo);
    const float filmGrain = clampRange(params.filmGrain, 0.0f, 0.5f);
    const float originalMix = clamp01(params.originalMix);

    const bool doDenoise = denoise > 0.001f;
    const bool doSharpen = sharpen > 0.001f;
    const bool doRecover = recoverDetail > 0.001f;
    const bool doDetailPass = doSharpen || doRecover;
    const bool doOriginalMix = originalMix > 0.001f;
    const bool doGrain = filmGrain > 0.001f;
    const bool hasExternalOrig = doOriginalMix && origRgba != nullptr && origWidth > 0 && origHeight > 0;

    const size_t totalBytes = static_cast<size_t>(width) * static_cast<size_t>(height) * 4;
    std::vector<uint8_t> src(rgba, rgba + totalBytes);
    std::vector<uint8_t> denoisedBuf;
    const uint8_t* workBuf = src.data();

    if (doDenoise) {
        denoisedBuf.resize(totalBytes);
        runEdgePreservingDenoise(src.data(), denoisedBuf.data(), width, height, denoise);
        workBuf = denoisedBuf.data();
    }

    // FidelityFX CAS peak sharpness: -1 / lerp(8.0, 5.0, sharpen)
    const float peak = -1.0f / (8.0f - 3.0f * sharpen);
    const float casBlend = clamp01(sharpen * 5.0f);
    const float textureBoost = 0.40f * recoverDetail;
    const float microContrast = 0.16f * recoverDetail;
    const float haloMargin = (1.0f - antiHalo) * 0.10f;
    const float grainAmp = filmGrain * 0.20f;

    // Precompute horizontal bilinear coordinates when blending resized original frame
    std::vector<int> origX0;
    std::vector<int> origX1;
    std::vector<float> origWx;
    if (hasExternalOrig) {
        origX0.resize(static_cast<size_t>(width));
        origX1.resize(static_cast<size_t>(width));
        origWx.resize(static_cast<size_t>(width));
        const float scaleX = static_cast<float>(origWidth) / static_cast<float>(width);
        const float maxOrigX = static_cast<float>(origWidth - 1);
        for (int x = 0; x < width; ++x) {
            const float fx = clampRange((static_cast<float>(x) + 0.5f) * scaleX - 0.5f, 0.0f, maxOrigX);
            const int x0 = static_cast<int>(fx);
            origX0[x] = x0;
            origX1[x] = std::min(x0 + 1, origWidth - 1);
            origWx[x] = fx - static_cast<float>(x0);
        }
    }

    const float scaleY = hasExternalOrig ? (static_cast<float>(origHeight) / static_cast<float>(height)) : 1.0f;
    const float maxOrigY = hasExternalOrig ? static_cast<float>(origHeight - 1) : 0.0f;
    const float inv255 = 1.0f / 255.0f;

    for (int y = 0; y < height; ++y) {
        int oy0 = 0;
        int oy1 = 0;
        float wy = 0.0f;
        float invWy = 1.0f;
        const size_t origRow0Offset = hasExternalOrig ? static_cast<size_t>(oy0) : 0;
        (void)origRow0Offset;
        if (hasExternalOrig) {
            const float fy = clampRange((static_cast<float>(y) + 0.5f) * scaleY - 0.5f, 0.0f, maxOrigY);
            oy0 = static_cast<int>(fy);
            oy1 = std::min(oy0 + 1, origHeight - 1);
            wy = fy - static_cast<float>(oy0);
            invWy = 1.0f - wy;
        }

        const bool interiorY = (y > 0 && y < height - 1);

        for (int x = 0; x < width; ++x) {
            const size_t outIdx = (static_cast<size_t>(y) * width + x) * 4;
            float rgb[3];

            if (doDetailPass) {
                const bool interior = interiorY && (x > 0 && x < width - 1);
                for (int c = 0; c < 3; ++c) {
                    float a, b, g, d, e, f, i, h, k;
                    if (interior) {
                        const size_t rowPrev = (static_cast<size_t>(y - 1) * width + x) * 4 + c;
                        const size_t rowCurr = (static_cast<size_t>(y) * width + x) * 4 + c;
                        const size_t rowNext = (static_cast<size_t>(y + 1) * width + x) * 4 + c;
                        a = static_cast<float>(workBuf[rowPrev - 4]) * inv255;
                        b = static_cast<float>(workBuf[rowPrev]) * inv255;
                        g = static_cast<float>(workBuf[rowPrev + 4]) * inv255;
                        d = static_cast<float>(workBuf[rowCurr - 4]) * inv255;
                        e = static_cast<float>(workBuf[rowCurr]) * inv255;
                        f = static_cast<float>(workBuf[rowCurr + 4]) * inv255;
                        i = static_cast<float>(workBuf[rowNext - 4]) * inv255;
                        h = static_cast<float>(workBuf[rowNext]) * inv255;
                        k = static_cast<float>(workBuf[rowNext + 4]) * inv255;
                    } else {
                        a = loadNorm(workBuf, width, height, x - 1, y - 1, c);
                        b = loadNorm(workBuf, width, height, x,     y - 1, c);
                        g = loadNorm(workBuf, width, height, x + 1, y - 1, c);
                        d = loadNorm(workBuf, width, height, x - 1, y,     c);
                        e = loadNorm(workBuf, width, height, x,     y,     c);
                        f = loadNorm(workBuf, width, height, x + 1, y,     c);
                        i = loadNorm(workBuf, width, height, x - 1, y + 1, c);
                        h = loadNorm(workBuf, width, height, x,     y + 1, c);
                        k = loadNorm(workBuf, width, height, x + 1, y + 1, c);
                    }

                    float mn = std::min({b, d, e, f, h});
                    float mx = std::max({b, d, e, f, h});
                    const float mn2 = std::min({mn, a, g, i, k});
                    const float mx2 = std::max({mx, a, g, i, k});
                    mn = 0.5f * (mn + mn2);
                    mx = 0.5f * (mx + mx2);

                    float val = e;
                    if (doSharpen) {
                        const float safeMx = std::max(mx, 1e-4f);
                        const float amp = std::sqrt(clamp01(std::min(mn, 2.0f - mx) / safeMx));
                        const float w = amp * peak;
                        const float rcpWeight = 1.0f / (1.0f + 4.0f * w);
                        const float casVal = (e + w * (b + d + f + h)) * rcpWeight;
                        val = e + (casVal - e) * casBlend;
                    }

                    if (doRecover) {
                        const float localMean = (4.0f * e + 2.0f * (b + d + f + h) + (a + g + i + k)) * (1.0f / 16.0f);
                        val += (e - localMean) * textureBoost;
                        const float centered = val - 0.5f;
                        val = 0.5f + centered * (1.0f + microContrast * (1.0f - 4.0f * centered * centered));
                    }

                    // Neighborhood min/max overshoot clamping (Anti-Halo)
                    val = std::max(mn - haloMargin, std::min(mx + haloMargin, val));
                    rgb[c] = clamp01(val);
                }
            } else {
                rgb[0] = static_cast<float>(workBuf[outIdx + 0]) * inv255;
                rgb[1] = static_cast<float>(workBuf[outIdx + 1]) * inv255;
                rgb[2] = static_cast<float>(workBuf[outIdx + 2]) * inv255;
            }

            if (doOriginalMix) {
                if (hasExternalOrig) {
                    const int ox0 = origX0[x];
                    const int ox1 = origX1[x];
                    const float wx = origWx[x];
                    const float invWx = 1.0f - wx;

                    const float w00 = invWx * invWy;
                    const float w10 = wx * invWy;
                    const float w01 = invWx * wy;
                    const float w11 = wx * wy;

                    const size_t i00 = (static_cast<size_t>(oy0) * origWidth + ox0) * 4;
                    const size_t i10 = (static_cast<size_t>(oy0) * origWidth + ox1) * 4;
                    const size_t i01 = (static_cast<size_t>(oy1) * origWidth + ox0) * 4;
                    const size_t i11 = (static_cast<size_t>(oy1) * origWidth + ox1) * 4;

                    for (int c = 0; c < 3; ++c) {
                        const float origC = (static_cast<float>(origRgba[i00 + c]) * w00 +
                                             static_cast<float>(origRgba[i10 + c]) * w10 +
                                             static_cast<float>(origRgba[i01 + c]) * w01 +
                                             static_cast<float>(origRgba[i11 + c]) * w11) * inv255;
                        rgb[c] = clamp01(rgb[c] + (origC - rgb[c]) * originalMix);
                    }
                } else {
                    for (int c = 0; c < 3; ++c) {
                        const float origC = static_cast<float>(src[outIdx + c]) * inv255;
                        rgb[c] = clamp01(rgb[c] + (origC - rgb[c]) * originalMix);
                    }
                }
            }

            if (doGrain) {
                const float luma = 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2];
                const float lumaWeight = 0.25f + 0.75f * (4.0f * luma * (1.0f - luma));
                const uint32_t h = hashPixel(static_cast<uint32_t>(x), static_cast<uint32_t>(y));
                const float u1 = static_cast<float>(h & 0xFFFFu) * (1.0f / 65535.0f);
                const float u2 = static_cast<float>((h >> 16) & 0xFFFFu) * (1.0f / 65535.0f);
                const float triNoise = (u1 + u2) - 1.0f;
                const float delta = triNoise * grainAmp * lumaWeight;

                rgb[0] = clamp01(rgb[0] + delta);
                rgb[1] = clamp01(rgb[1] + delta);
                rgb[2] = clamp01(rgb[2] + delta);
            }

            rgba[outIdx + 0] = floatToByte(rgb[0]);
            rgba[outIdx + 1] = floatToByte(rgb[1]);
            rgba[outIdx + 2] = floatToByte(rgb[2]);
            rgba[outIdx + 3] = src[outIdx + 3];
        }
    }
}

void downsample2xRgba(const uint8_t* srcRgba, int srcWidth, int srcHeight, uint8_t* dstRgba) {
    if (!srcRgba || !dstRgba || srcWidth < 2 || srcHeight < 2) {
        return;
    }
    const int dstWidth = srcWidth / 2;
    const int dstHeight = srcHeight / 2;

    for (int y = 0; y < dstHeight; ++y) {
        const int sy = y * 2;
        for (int x = 0; x < dstWidth; ++x) {
            const int sx = x * 2;
            const size_t i00 = (static_cast<size_t>(sy) * srcWidth + sx) * 4;
            const size_t i10 = i00 + 4;
            const size_t i01 = i00 + static_cast<size_t>(srcWidth) * 4;
            const size_t i11 = i01 + 4;
            const size_t outIdx = (static_cast<size_t>(y) * dstWidth + x) * 4;

            for (int c = 0; c < 4; ++c) {
                const int sum = static_cast<int>(srcRgba[i00 + c]) +
                                static_cast<int>(srcRgba[i10 + c]) +
                                static_cast<int>(srcRgba[i01 + c]) +
                                static_cast<int>(srcRgba[i11 + c]);
                dstRgba[outIdx + c] = static_cast<uint8_t>((sum + 2) >> 2);
            }
        }
    }
}

} // namespace topaz
