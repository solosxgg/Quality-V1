#pragma once

#include <cstdint>

namespace topaz {

/**
 * Applies AMD FidelityFX CAS (Contrast Adaptive Sharpening) + subtle micro-contrast
 * + anti-halo clamping in-place on an RGBA8888 buffer.
 *
 * @param rgba     Pointer to RGBA8888 pixel buffer (width * height * 4 bytes)
 * @param width    Image width in pixels
 * @param height   Image height in pixels
 * @param strength Polish strength in [0.0f, 1.0f]
 */
void applyTopazPolish(uint8_t* rgba, int width, int height, float strength);

/**
 * Downsamples a 4x upscaled RGBA8888 buffer by 2x (to 2x of original size)
 * using a crisp 2x2 box filter.
 */
void downsample2xRgba(const uint8_t* srcRgba, int srcWidth, int srcHeight, uint8_t* dstRgba);

} // namespace topaz
