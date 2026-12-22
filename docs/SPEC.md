# Project: Topaz-Style Offline AI Photo & Video Enhancer (Android)

## Tech Stack
- UI: Kotlin, Jetpack Compose (Material 3 Dark Theme), Coroutines.
- Native AI Engine: C++17/20 via Android NDK + CMake + JNI.
- Inference: Tencent `ncnn-android-vulkan-shared` (arm64-v8a) using Vulkan GPU with automatic CPU fallback.
- Video Pipeline (Later Phases): Android `MediaExtractor` + Hardware `MediaCodec` + `MediaMuxer` (preserve original audio untouched).
- Post-Processing (Later Phases): OpenGL ES 3.00 shader (CAS sharpening + subtle micro-contrast).

## Rules (Strict)
1. Mandatory Tiling: Split photos into 256x256 tiles with 16px overlap before NCNN inference so high-res photos never crash with OutOfMemoryError and have zero grid seams.
2. Enable FP16 + Vulkan compute (`use_vulkan_compute`, `use_fp16_packed`, `use_fp16_storage`, `use_fp16_arithmetic`).
3. Streaming Video: Never dump all video frames as PNGs to disk; process frame-by-frame.

## Phases
- Phase 1 (DO NOW): Android project setup + NCNN-Vulkan JNI + tiled `realesr-general-x4v3` 4x photo upscaling + Compose Before/After split slider + Save to Gallery.
- Phase 2: HQ photo model (`realesrgan-x4plus`) + GLES3 Topaz polish pass + Presets.
- Phase 3: Offline 4K Video upscaling pipeline with Foreground Service & audio passthrough.
- Phase 4: 60fps RIFE frame interpolation with scene-cut detection.
- Phase 5: GFPGAN Face Recovery + on-demand model downloader.
