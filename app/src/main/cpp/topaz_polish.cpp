#include "topaz_polish.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace topaz {

namespace {

constexpr std::array<float, 256> buildByteToFloatLut() {
    std::array<float, 256> lut{};
    for (int i = 0; i < 256; ++i) {
        lut[i] = static_cast<float>(i) * (1.0f / 255.0f);
    }
    return lut;
}

constexpr std::array<float, 256> kByteToFloat = buildByteToFloatLut();

inline float clamp01(float v) {
    return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
}

inline float clampRange(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline uint8_t floatToByte(float v) {
    const int iv = static_cast<int>(v * 255.0f + 0.5f);
    return static_cast<uint8_t>(iv < 0 ? 0 : (iv > 255 ? 255 : iv));
}

inline uint32_t hashPixel(uint32_t x, uint32_t y) {
    uint32_t h = x * 374761393u + y * 668265263u + 1442695041u;
    h = (h ^ (h >> 13)) * 1274126177u;
    return h ^ (h >> 16);
}

inline float computeLumaFast(const uint8_t* px) {
    return 0.2126f * kByteToFloat[px[0]] +
           0.7152f * kByteToFloat[px[1]] +
           0.0722f * kByteToFloat[px[2]];
}

void computeLumaRow(const uint8_t* rgbaRow, float* lumaOut, int width) {
    for (int x = 0; x < width; ++x) {
        lumaOut[x] = computeLumaFast(rgbaRow + static_cast<size_t>(x) * 4);
    }
}

/**
 * Fast 3-row rolling edge-preserving bilateral denoise.
 * Precomputes row luminance once per row and eliminates boundary clamping in interior pixels.
 */
void runEdgePreservingDenoise(
    const uint8_t* src,
    uint8_t* dst,
    int width,
    int height,
    float denoiseStrength
) {
    const float d = clamp01(denoiseStrength);
    const float rangeSigma = 0.025f + 0.14f * d;
    const float invSigmaSq = 1.0f / (rangeSigma * rangeSigma);
    const float blend = clamp01(d * 1.15f);
    const size_t rowStride = static_cast<size_t>(width) * 4;

    std::vector<float> lumaRing(static_cast<size_t>(width) * 3);
    float* lumaRows[3] = {
        lumaRing.data(),
        lumaRing.data() + width,
        lumaRing.data() + static_cast<size_t>(width) * 2
    };

    computeLumaRow(src, lumaRows[0], width);
    computeLumaRow(src, lumaRows[1], width);
    if (height > 1) {
        computeLumaRow(src + rowStride, lumaRows[2], width);
    } else {
        std::memcpy(lumaRows[2], lumaRows[1], static_cast<size_t>(width) * sizeof(float));
    }

    auto bilatWeight = [invSigmaSq](float spatialW, float diff) -> float {
        const float d2 = diff * diff * invSigmaSq;
        return spatialW / (1.0f + d2 * d2);
    };

    for (int y = 0; y < height; ++y) {
        const int yPrev = (y > 0) ? (y - 1) : 0;
        const int yNext = (y + 1 < height) ? (y + 1) : (height - 1);

        const uint8_t* srcPrev = src + static_cast<size_t>(yPrev) * rowStride;
        const uint8_t* srcCurr = src + static_cast<size_t>(y) * rowStride;
        const uint8_t* srcNext = src + static_cast<size_t>(yNext) * rowStride;
        uint8_t* dstRow = dst + static_cast<size_t>(y) * rowStride;

        const float* lPrev = lumaRows[0];
        const float* lCurr = lumaRows[1];
        const float* lNext = lumaRows[2];

        auto filterPixel = [&](int x, int xl, int xr) {
            const size_t cIdx = static_cast<size_t>(x) * 4;
            const size_t lIdx = static_cast<size_t>(xl) * 4;
            const size_t rIdx = static_cast<size_t>(xr) * 4;
            const float cy = lCurr[x];

            const float w00 = bilatWeight(1.0f, lPrev[xl] - cy);
            const float w10 = bilatWeight(2.0f, lPrev[x]  - cy);
            const float w20 = bilatWeight(1.0f, lPrev[xr] - cy);
            const float w01 = bilatWeight(2.0f, lCurr[xl] - cy);
            const float w11 = 4.0f;
            const float w21 = bilatWeight(2.0f, lCurr[xr] - cy);
            const float w02 = bilatWeight(1.0f, lNext[xl] - cy);
            const float w12 = bilatWeight(2.0f, lNext[x]  - cy);
            const float w22 = bilatWeight(1.0f, lNext[xr] - cy);

            const float invW = 1.0f / (w00 + w10 + w20 + w01 + w11 + w21 + w02 + w12 + w22);

            for (int c = 0; c < 3; ++c) {
                const float sum =
                    kByteToFloat[srcPrev[lIdx + c]] * w00 +
                    kByteToFloat[srcPrev[cIdx + c]] * w10 +
                    kByteToFloat[srcPrev[rIdx + c]] * w20 +
                    kByteToFloat[srcCurr[lIdx + c]] * w01 +
                    kByteToFloat[srcCurr[cIdx + c]] * w11 +
                    kByteToFloat[srcCurr[rIdx + c]] * w21 +
                    kByteToFloat[srcNext[lIdx + c]] * w02 +
                    kByteToFloat[srcNext[cIdx + c]] * w12 +
                    kByteToFloat[srcNext[rIdx + c]] * w22;
                const float origC = kByteToFloat[srcCurr[cIdx + c]];
                const float filtC = sum * invW;
                dstRow[cIdx + c] = floatToByte(clamp01(origC + (filtC - origC) * blend));
            }
            dstRow[cIdx + 3] = srcCurr[cIdx + 3];
        };

        // Left border
        filterPixel(0, 0, width > 1 ? 1 : 0);

        // Interior fast path (no boundary checks)
        for (int x = 1; x < width - 1; ++x) {
            filterPixel(x, x - 1, x + 1);
        }

        // Right border
        if (width > 1) {
            filterPixel(width - 1, width - 2, width - 1);
        }

        // Advance rolling luma rows
        float* recycled = lumaRows[0];
        lumaRows[0] = lumaRows[1];
        lumaRows[1] = lumaRows[2];
        lumaRows[2] = recycled;
        if (y + 2 < height) {
            computeLumaRow(src + static_cast<size_t>(y + 2) * rowStride, lumaRows[2], width);
        } else {
            std::memcpy(lumaRows[2], lumaRows[1], static_cast<size_t>(width) * sizeof(float));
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

    const size_t rowStride = static_cast<size_t>(width) * 4;
    const size_t totalBytes = rowStride * static_cast<size_t>(height);

    // Keep heap usage minimal: when denoise is off, use a 3-row ring buffer (~width*12 bytes)
    // instead of duplicating the entire 4K RGBA frame.
    std::vector<uint8_t> denoisedBuf;
    std::vector<uint8_t> origCopyForMix;
    std::vector<uint8_t> ringStorage;
    uint8_t* ringRows[3] = {nullptr, nullptr, nullptr};

    if (doDenoise) {
        if (doOriginalMix && !hasExternalOrig) {
            origCopyForMix.assign(rgba, rgba + totalBytes);
        }
        denoisedBuf.resize(totalBytes);
        runEdgePreservingDenoise(rgba, denoisedBuf.data(), width, height, denoise);
    } else if (doDetailPass) {
        ringStorage.resize(rowStride * 3);
        ringRows[0] = ringStorage.data();
        ringRows[1] = ringStorage.data() + rowStride;
        ringRows[2] = ringStorage.data() + rowStride * 2;
        std::memcpy(ringRows[0], rgba, rowStride);
        std::memcpy(ringRows[1], rgba, rowStride);
        std::memcpy(ringRows[2], rgba + rowStride, rowStride);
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

    for (int y = 0; y < height; ++y) {
        int oy0 = 0;
        int oy1 = 0;
        float wy = 0.0f;
        float invWy = 1.0f;
        if (hasExternalOrig) {
            const float fy = clampRange((static_cast<float>(y) + 0.5f) * scaleY - 0.5f, 0.0f, maxOrigY);
            oy0 = static_cast<int>(fy);
            oy1 = std::min(oy0 + 1, origHeight - 1);
            wy = fy - static_cast<float>(oy0);
            invWy = 1.0f - wy;
        }

        const uint8_t* rowPrev = nullptr;
        const uint8_t* rowCurr = nullptr;
        const uint8_t* rowNext = nullptr;
        if (doDenoise) {
            const int yp = (y > 0) ? (y - 1) : 0;
            const int yn = (y + 1 < height) ? (y + 1) : (height - 1);
            rowPrev = denoisedBuf.data() + static_cast<size_t>(yp) * rowStride;
            rowCurr = denoisedBuf.data() + static_cast<size_t>(y) * rowStride;
            rowNext = denoisedBuf.data() + static_cast<size_t>(yn) * rowStride;
        } else if (doDetailPass) {
            rowPrev = ringRows[0];
            rowCurr = ringRows[1];
            rowNext = ringRows[2];
        } else {
            rowCurr = rgba + static_cast<size_t>(y) * rowStride;
        }

        uint8_t* dstRow = rgba + static_cast<size_t>(y) * rowStride;
        const uint8_t* internalOrigRow = doDenoise
            ? (origCopyForMix.empty() ? nullptr : origCopyForMix.data() + static_cast<size_t>(y) * rowStride)
            : rowCurr;

        const size_t origRow0Base = hasExternalOrig ? static_cast<size_t>(oy0) * origWidth * 4 : 0;
        const size_t origRow1Base = hasExternalOrig ? static_cast<size_t>(oy1) * origWidth * 4 : 0;

        for (int x = 0; x < width; ++x) {
            const size_t px = static_cast<size_t>(x) * 4;
            float rgb[3];

            if (doDetailPass) {
                const size_t pxL = (x > 0) ? (px - 4) : 0;
                const size_t pxR = (x + 1 < width) ? (px + 4) : px;

                for (int c = 0; c < 3; ++c) {
                    const float a = kByteToFloat[rowPrev[pxL + c]];
                    const float b = kByteToFloat[rowPrev[px  + c]];
                    const float g = kByteToFloat[rowPrev[pxR + c]];
                    const float d = kByteToFloat[rowCurr[pxL + c]];
                    const float e = kByteToFloat[rowCurr[px  + c]];
                    const float f = kByteToFloat[rowCurr[pxR + c]];
                    const float i = kByteToFloat[rowNext[pxL + c]];
                    const float h = kByteToFloat[rowNext[px  + c]];
                    const float k = kByteToFloat[rowNext[pxR + c]];

                    float mn = std::min(e, std::min(std::min(b, d), std::min(f, h)));
                    float mx = std::max(e, std::max(std::max(b, d), std::max(f, h)));
                    const float mn2 = std::min(mn, std::min(std::min(a, g), std::min(i, k)));
                    const float mx2 = std::max(mx, std::max(std::max(a, g), std::max(i, k)));
                    mn = 0.5f * (mn + mn2);
                    mx = 0.5f * (mx + mx2);

                    float val = e;
                    if (doSharpen) {
                        const float safeMx = mx > 1e-4f ? mx : 1e-4f;
                        const float ratio = clamp01(std::min(mn, 2.0f - mx) / safeMx);
                        const float amp = std::sqrt(ratio);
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
                    val = clampRange(val, mn - haloMargin, mx + haloMargin);
                    rgb[c] = clamp01(val);
                }
            } else {
                rgb[0] = kByteToFloat[rowCurr[px + 0]];
                rgb[1] = kByteToFloat[rowCurr[px + 1]];
                rgb[2] = kByteToFloat[rowCurr[px + 2]];
            }

            if (doOriginalMix) {
                if (hasExternalOrig) {
                    const size_t x0Off = static_cast<size_t>(origX0[x]) * 4;
                    const size_t x1Off = static_cast<size_t>(origX1[x]) * 4;
                    const float wx = origWx[x];
                    const float invWx = 1.0f - wx;

                    const float w00 = invWx * invWy;
                    const float w10 = wx * invWy;
                    const float w01 = invWx * wy;
                    const float w11 = wx * wy;

                    const size_t i00 = origRow0Base + x0Off;
                    const size_t i10 = origRow0Base + x1Off;
                    const size_t i01 = origRow1Base + x0Off;
                    const size_t i11 = origRow1Base + x1Off;

                    for (int c = 0; c < 3; ++c) {
                        const float origC = kByteToFloat[origRgba[i00 + c]] * w00 +
                                            kByteToFloat[origRgba[i10 + c]] * w10 +
                                            kByteToFloat[origRgba[i01 + c]] * w01 +
                                            kByteToFloat[origRgba[i11 + c]] * w11;
                        rgb[c] = clamp01(rgb[c] + (origC - rgb[c]) * originalMix);
                    }
                } else if (internalOrigRow != nullptr) {
                    for (int c = 0; c < 3; ++c) {
                        const float origC = kByteToFloat[internalOrigRow[px + c]];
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
                const float delta = ((u1 + u2) - 1.0f) * grainAmp * lumaWeight;

                rgb[0] = clamp01(rgb[0] + delta);
                rgb[1] = clamp01(rgb[1] + delta);
                rgb[2] = clamp01(rgb[2] + delta);
            }

            dstRow[px + 0] = floatToByte(rgb[0]);
            dstRow[px + 1] = floatToByte(rgb[1]);
            dstRow[px + 2] = floatToByte(rgb[2]);
            dstRow[px + 3] = rowCurr[px + 3];
        }

        // Advance rolling ring buffer when reading directly from rgba
        if (!doDenoise && doDetailPass) {
            uint8_t* recycled = ringRows[0];
            ringRows[0] = ringRows[1];
            ringRows[1] = ringRows[2];
            ringRows[2] = recycled;
            if (y + 2 < height) {
                std::memcpy(ringRows[2], rgba + static_cast<size_t>(y + 2) * rowStride, rowStride);
            } else {
                std::memcpy(ringRows[2], ringRows[1], rowStride);
            }
        }
    }
}

void downsample2xRgba(const uint8_t* srcRgba, int srcWidth, int srcHeight, uint8_t* dstRgba) {
    if (!srcRgba || !dstRgba || srcWidth < 2 || srcHeight < 2) {
        return;
    }
    const int dstWidth = srcWidth / 2;
    const int dstHeight = srcHeight / 2;
    const size_t srcStride = static_cast<size_t>(srcWidth) * 4;

    for (int y = 0; y < dstHeight; ++y) {
        const uint8_t* row0 = srcRgba + static_cast<size_t>(y * 2) * srcStride;
        const uint8_t* row1 = row0 + srcStride;
        uint8_t* dstRow = dstRgba + static_cast<size_t>(y) * dstWidth * 4;

        for (int x = 0; x < dstWidth; ++x) {
            const size_t sx = static_cast<size_t>(x) * 8;
            const size_t dx = static_cast<size_t>(x) * 4;

            for (int c = 0; c < 4; ++c) {
                const int sum = static_cast<int>(row0[sx + c]) +
                                static_cast<int>(row0[sx + 4 + c]) +
                                static_cast<int>(row1[sx + c]) +
                                static_cast<int>(row1[sx + 4 + c]);
                dstRow[dx + c] = static_cast<uint8_t>((sum + 2) >> 2);
            }
        }
    }
}

} // namespace topaz
