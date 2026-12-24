package com.topaz.enhancer

import android.media.MediaFormat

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

enum class VideoCodecOption(
    val displayName: String,
    val shortLabel: String,
    val mimeType: String
) {
    H264(
        displayName = "H.264 (AVC)",
        shortLabel = "H.264",
        mimeType = MediaFormat.MIMETYPE_VIDEO_AVC
    ),
    H265(
        displayName = "H.265 (HEVC)",
        shortLabel = "H.265",
        mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC
    )
}

enum class BitrateTier(
    val displayName: String,
    val description: String,
    val avcBpp: Float,
    val hevcBpp: Float
) {
    STANDARD(
        displayName = "Standard",
        description = "Smaller files (~0.10 bpp H.264 / ~0.06 bpp HEVC)",
        avcBpp = 0.10f,
        hevcBpp = 0.06f
    ),
    HIGH(
        displayName = "High",
        description = "Balanced quality (~0.16 bpp H.264 / ~0.10 bpp HEVC)",
        avcBpp = 0.16f,
        hevcBpp = 0.10f
    ),
    MASTER_PRO(
        displayName = "Master Pro",
        description = "Maximum crispness (~0.24 bpp H.264 / ~0.15 bpp HEVC)",
        avcBpp = 0.24f,
        hevcBpp = 0.15f
    );

    fun bppFor(codec: VideoCodecOption): Float {
        return if (codec == VideoCodecOption.H265) hevcBpp else avcBpp
    }
}

data class VideoMetadata(
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val fps: Float,
    val estimatedFrames: Int,
    val codedWidth: Int = width,
    val codedHeight: Int = height,
    val rotation: Int = 0
)

enum class VideoJobStatus(val label: String) {
    PENDING("Pending"),
    RUNNING("Processing"),
    PAUSED_THERMAL("Cooling Down"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled")
}

data class VideoQueueItem(
    val id: String,
    val inputUriString: String,
    val fileName: String,
    val modelAssetPath: String,
    val presetName: String,
    val scale: Int,
    val polishStrength: Float,
    val enableRife: Boolean,
    val sceneCutGuard: Boolean,
    val enableFaceRecovery: Boolean,
    val faceStrength: Float,
    val codec: VideoCodecOption,
    val bitrateTier: BitrateTier,
    val thermalAutoPause: Boolean,
    val status: VideoJobStatus = VideoJobStatus.PENDING,
    val currentFrame: Int = 0,
    val totalFrames: Int = 0,
    val overallFraction: Float = 0f,
    val elapsedMs: Long = 0L,
    val etaMs: Long = -1L,
    val secPerFrame: Float = 0f,
    val isVulkan: Boolean = false,
    val sceneCutsSkipped: Int = 0,
    val batteryTempC: Float? = null,
    val statusNote: String? = null,
    val outputPath: String? = null,
    val savedGalleryUri: String? = null,
    val savedMessage: String? = null,
    val outputWidth: Int = 0,
    val outputHeight: Int = 0,
    val outputFps: Float = 0f,
    val outputCodecLabel: String? = null,
    val errorMessage: String? = null
)

sealed interface VideoUpscaleState {
    data object Idle : VideoUpscaleState
    data class Processing(
        val jobId: String = "",
        val fileName: String = "",
        val currentFrame: Int,
        val totalFrames: Int,
        val currentTileProgress: Int = 0,
        val overallFraction: Float = 0f,
        val elapsedMs: Long,
        val etaMs: Long,
        val secPerFrame: Float = 0f,
        val isVulkan: Boolean,
        val sceneCutsSkipped: Int = 0,
        val isThermalPaused: Boolean = false,
        val batteryTempC: Float? = null,
        val statusNote: String? = null
    ) : VideoUpscaleState

    data class Completed(
        val jobId: String = "",
        val outputPath: String,
        val totalFrames: Int,
        val elapsedMs: Long,
        val savedMessage: String? = null,
        val savedGalleryUri: String? = null,
        val sceneCutsSkipped: Int = 0,
        val rifeEnabled: Boolean = false,
        val outputWidth: Int = 0,
        val outputHeight: Int = 0,
        val outputFps: Float = 0f,
        val outputCodecLabel: String = "H.264",
        val statusNote: String? = null
    ) : VideoUpscaleState

    data class Cancelled(val message: String = "Video enhancement cancelled") : VideoUpscaleState
    data class Error(val message: String) : VideoUpscaleState
}
