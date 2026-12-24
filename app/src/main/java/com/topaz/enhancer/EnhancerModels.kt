package com.topaz.enhancer

enum class EnhancementPreset(
    val displayName: String,
    val description: String,
    val modelAssetPath: String,
    val defaultScale: Int,
    val defaultPolishStrength: Float
) {
    TOPAZ_CRISP(
        displayName = "Topaz Crisp",
        description = "4x upscale + strong CAS sharpening + micro-contrast",
        modelAssetPath = "models/realesrgan-x4plus",
        defaultScale = 4,
        defaultPolishStrength = 0.85f
    ),
    NATURAL_DETAIL(
        displayName = "Natural Detail",
        description = "Balanced upscale + subtle CAS polish",
        modelAssetPath = "models/realesrgan-x4plus",
        defaultScale = 2,
        defaultPolishStrength = 0.35f
    ),
    ANIME_4K(
        displayName = "Edit / Anime 4K",
        description = "Fast realesr-animevideov3 + crisp edges",
        modelAssetPath = "models/realesr-animevideov3-x4",
        defaultScale = 4,
        defaultPolishStrength = 0.70f
    )
}

data class VideoMetadata(
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val fps: Float,
    val estimatedFrames: Int
)

sealed interface VideoUpscaleState {
    data object Idle : VideoUpscaleState
    data class Processing(
        val currentFrame: Int,
        val totalFrames: Int,
        val currentTileProgress: Int = 0,
        val overallFraction: Float = 0f,
        val elapsedMs: Long,
        val etaMs: Long,
        val secPerFrame: Float = 0f,
        val isVulkan: Boolean,
        val sceneCutsSkipped: Int = 0
    ) : VideoUpscaleState

    data class Completed(
        val outputPath: String,
        val totalFrames: Int,
        val elapsedMs: Long,
        val savedMessage: String? = null,
        val sceneCutsSkipped: Int = 0,
        val rifeEnabled: Boolean = false,
        val outputWidth: Int = 0,
        val outputHeight: Int = 0,
        val outputFps: Float = 0f
    ) : VideoUpscaleState

    data class Cancelled(val message: String = "Video enhancement cancelled") : VideoUpscaleState
    data class Error(val message: String) : VideoUpscaleState
}
