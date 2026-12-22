#include "topaz_polish.h"

#include <algorithm>
#include <cmath>
#include <vector>

namespace topaz {

namespace {

inline float clamp01(float v) {
    return std::max(0.0f, std::min(1.0f, v));
}

inline uint8_t floatToByte(float v) {
    int iv = static_cast<int>(v * 255.0f + 0.5f);
    return static_cast<uint8_t>(std::max(0, std::min(255, iv)));
}

} // namespace

void applyTopazPolish(uint8_t* rgba, int width, int height, float strength) {
    if (!rgba || width < 3 || height < 3 || strength <= 0.001f) {
        return;
    }

    const float s = clamp01(strength);
    // FidelityFX CAS peak sharpness: -1 / lerp(8.0, 5.0, s)
    const float peak = -1.0f / (8.0f - 3.0f * s);
    // Subtle micro-contrast boost (0.0 to 0.14)
    const float microContrast = 0.14f * s;

    const size_t totalBytes = static_cast<size_t>(width) * static_cast<size_t>(height) * 4;
    std::vector<uint8_t> src(rgba, rgba + totalBytes);

    auto loadChannel = [&](int x, int y, int c) -> float {
        const size_t idx = (static_cast<size_t>(y) * width + x) * 4 + c;
        return static_cast<float>(src[idx]) * (1.0f / 255.0f);
    };

    for (int y = 1; y < height - 1; ++y) {
        for (int x = 1; x < width - 1; ++x) {
            const size_t outIdx = (static_cast<size_t>(y) * width + x) * 4;

            for (int c = 0; c < 3; ++c) {
                // 3x3 cross + center
                const float e = loadChannel(x, y, c);
                const float b = loadChannel(x, y - 1, c);
                const float d = loadChannel(x - 1, y, c);
                const float f = loadChannel(x + 1, y, c);
                const float h = loadChannel(x, y + 1, c);

                // 4 corners for anti-halo min/max envelope
                const float a = loadChannel(x - 1, y - 1, c);
                const float g = loadChannel(x + 1, y - 1, c);
                const float i = loadChannel(x - 1, y + 1, c);
                const float k = loadChannel(x + 1, y + 1, c);

                float mn = std::min({b, d, e, f, h});
                float mx = std::max({b, d, e, f, h});

                // Soften min/max with 3x3 corners (FidelityFX CAS)
                const float mn2 = std::min({mn, a, g, i, k});
                const float mx2 = std::max({mx, a, g, i, k});
                mn = 0.5f * (mn + mn2);
                mx = 0.5f * (mx + mx2);

                // Adaptive amplification based on local contrast headroom
                const float safeMx = std::max(mx, 1e-4f);
                const float amp = std::sqrt(clamp01(std::min(mn, 2.0f - mx) / safeMx));
                const float w = amp * peak;

                const float rcpWeight = 1.0f / (1.0f + 4.0f * w);
                float sharpened = (e + w * (b + d + f + h)) * rcpWeight;

                // Anti-halo clamping within local neighborhood envelope
                const float haloMargin = 0.02f * s;
                sharpened = std::max(mn - haloMargin, std::min(mx + haloMargin, sharpened));

                // Subtle micro-contrast S-curve around mid-gray
                if (microContrast > 0.001f) {
                    const float centered = sharpened - 0.5f;
                    const float sCurve = 0.5f + centered * (1.0f + microContrast * (1.0f - 4.0f * centered * centered));
                    sharpened = clamp01(sCurve);
                } else {
                    sharpened = clamp01(sharpened);
                }

                rgba[outIdx + c] = floatToByte(sharpened);
            }
            // Preserve alpha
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
