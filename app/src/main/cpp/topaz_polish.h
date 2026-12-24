#pragma once

#include <cstdint>

namespace topaz {

/**
 * Granular Topaz-style post-processing parameters applied to RGBA8888 frames.
 */
struct TopazParams {
    float sharpen = 0.0f;       // 0.0f..1.0f: AMD FidelityFX CAS edge sharpening
    float recoverDetail = 0.0f; // 0.0f..1.0f: Local micro-contrast S-curve & fine texture
    float denoise = 0.0f;       // 0.0f..1.0f: Edge-preserving bilateral pre-blend smoothing
    float antiHalo = 0.70f;     // 0.0f..1.0f: Neighborhood min/max overshoot clamping
    float filmGrain = 0.0f;     // 0.0f..0.5f: Deterministic luminance-weighted organic film grain
    float originalMix = 0.0f;   // 0.0f..1.0f: Blend clean resized original frame back into output

    bool isNoOp() const {
        return sharpen <= 0.001f &&
               recoverDetail <= 0.001f &&
               denoise <= 0.001f &&
               filmGrain <= 0.001f &&
               originalMix <= 0.001f;
    }
};

/**
 * Applies granular Topaz-style post-processing in-place on an RGBA8888 buffer:
 *  1. Optional edge-preserving bilateral pre-denoise
 *  2. AMD FidelityFX CAS sharpening with anti-halo neighborhood envelope clamping
 *  3. Local micro-contrast S-curve & fine texture recovery
 *  4. Optional clean bilinear original frame mix (from origRgba if supplied, else pre-polish buffer)
 *  5. Deterministic luminance-weighted organic film grain
 */
void applyTopazPolish(
    uint8_t* rgba,
    int width,
    int height,
    const TopazParams& params,
    const uint8_t* origRgba = nullptr,
    int origWidth = 0,
    int origHeight = 0
);

/**
 * Overloaded helper preserving single-strength defaults.
 */
inline void applyTopazPolish(uint8_t* rgba, int width, int height, float strength) {
    TopazParams p;
    p.sharpen = strength;
    p.recoverDetail = strength * 0.65f;
    p.denoise = 0.0f;
    p.antiHalo = 0.75f;
    p.filmGrain = 0.0f;
    p.originalMix = 0.0f;
    applyTopazPolish(rgba, width, height, p);
}

/**
 * Downsamples a 4x upscaled RGBA8888 buffer by 2x (to 2x of original size)
 * using a crisp 2x2 box filter.
 */
void downsample2xRgba(const uint8_t* srcRgba, int srcWidth, int srcHeight, uint8_t* dstRgba);

} // namespace topaz
