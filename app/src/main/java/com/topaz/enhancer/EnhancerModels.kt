package com.topaz.enhancer

import android.graphics.Bitmap
import android.media.MediaFormat
import com.topaz.enhancer.native.NativeRife

data class TopazParams(
    val sharpen: Float = 0.65f,
    val recoverDetail: Float = 0.55f,
    val denoise: Float = 0.25f,
    val antiHalo: Float = 0.70f,
    val filmGrain: Float = 0.12f,
    val originalMix: Float = 0.15f
) {
    fun clamped(): TopazParams = TopazParams(
        sharpen = sharpen.coerceIn(0f, 1f),
        recoverDetail = recoverDetail.coerceIn(0f, 1f),
        denoise = denoise.coerceIn(0f, 1f),
        antiHalo = antiHalo.coerceIn(0f, 1f),
        filmGrain = filmGrain.coerceIn(0f, 0.5f),
        originalMix = originalMix.coerceIn(0f, 1f)
    )

    fun isNoOp(): Boolean {
        return sharpen <= 0.001f &&
            recoverDetail <= 0.001f &&
            denoise <= 0.001f &&
            filmGrain <= 0.001f &&
            originalMix <= 0.001f
    }

    companion object {
        val NONE = TopazParams(
            sharpen = 0f,
            recoverDetail = 0f,
            denoise = 0f,
            antiHalo = 0.70f,
            filmGrain = 0f,
            originalMix = 0f
        )

        fun fromLegacyStrength(strength: Float): TopazParams {
            val s = strength.coerceIn(0f, 1f)
            return TopazParams(
                sharpen = s,
                recoverDetail = (s * 0.65f).coerceIn(0f, 1f),
                denoise = 0f,
                antiHalo = 0.75f,
                filmGrain = 0f,
                originalMix = 0f
            )
        }
    }
}

object ModelAssets {
    const val MODEL_X4PLUS = "models/realesrgan-x4plus"
    const val MODEL_ANIME_V3 = "models/realesr-animevideov3-x4"

    fun displayNameFor(assetPath: String): String {
        return when (assetPath) {
            MODEL_ANIME_V3 -> "AnimeVideo v3"
            else -> "Real-ESRGAN x4plus"
        }
    }
}

enum class EnhancementPreset(
    val displayName: String,
    val subtitle: String,
    val description: String,
    val modelAssetPath: String,
    val defaultScale: Int,
    val defaultParams: TopazParams,
    val defaultFaceRecovery: Boolean = false,
    val defaultFaceStrength: Float = 0.75f
) {
    AUTOPILOT(
        displayName = "Autopilot",
        subtitle = "Auto",
        description = "Inspects resolution, noise, sharpness & faces to auto-configure settings",
        modelAssetPath = ModelAssets.MODEL_X4PLUS,
        defaultScale = 4,
        defaultParams = TopazParams(
            sharpen = 0.65f,
            recoverDetail = 0.55f,
            denoise = 0.25f,
            antiHalo = 0.70f,
            filmGrain = 0.12f,
            originalMix = 0.15f
        )
    ),
    PROTEUS(
        displayName = "Proteus",
        subtitle = "Fine Detail",
        description = "Real-ESRGAN x4plus • Balanced fine detail & natural micro-contrast",
        modelAssetPath = ModelAssets.MODEL_X4PLUS,
        defaultScale = 4,
        defaultParams = TopazParams(
            sharpen = 0.65f,
            recoverDetail = 0.55f,
            denoise = 0.25f,
            antiHalo = 0.70f,
            filmGrain = 0.12f,
            originalMix = 0.15f
        )
    ),
    IRIS(
        displayName = "Iris",
        subtitle = "Portrait & Face",
        description = "Real-ESRGAN x4plus + GFPGAN • Gentle sharpening & skin-safe grain",
        modelAssetPath = ModelAssets.MODEL_X4PLUS,
        defaultScale = 4,
        defaultParams = TopazParams(
            sharpen = 0.45f,
            recoverDetail = 0.40f,
            denoise = 0.35f,
            antiHalo = 0.80f,
            filmGrain = 0.15f,
            originalMix = 0.20f
        ),
        defaultFaceRecovery = true,
        defaultFaceStrength = 0.75f
    ),
    GAIA(
        displayName = "Gaia",
        subtitle = "Edit / Anime 4K",
        description = "AnimeVideo v3 • Crisp edges, strong anti-halo & clean shading",
        modelAssetPath = ModelAssets.MODEL_ANIME_V3,
        defaultScale = 4,
        defaultParams = TopazParams(
            sharpen = 0.75f,
            recoverDetail = 0.50f,
            denoise = 0.40f,
            antiHalo = 0.85f,
            filmGrain = 0.05f,
            originalMix = 0.10f
        )
    ),
    THEIA(
        displayName = "Theia",
        subtitle = "Fast 4K",
        description = "AnimeVideo v3 • High-speed 4K render with clean sharpening",
        modelAssetPath = ModelAssets.MODEL_ANIME_V3,
        defaultScale = 4,
        defaultParams = TopazParams(
            sharpen = 0.60f,
            recoverDetail = 0.45f,
            denoise = 0.20f,
            antiHalo = 0.65f,
            filmGrain = 0.10f,
            originalMix = 0.15f
        )
    )
}

data class CustomPreset(
    val id: String,
    val name: String,
    val modelAssetPath: String,
    val scale: Int,
    val topazParams: TopazParams,
    val enableFaceRecovery: Boolean,
    val faceStrength: Float,
    val enableRife: Boolean,
    val sceneCutGuard: Boolean,
    val rifeSceneCutSensitivity: Float,
    val codec: VideoCodecOption,
    val bitrateTier: BitrateTier,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class PhotoStudioSettings(
    val preset: EnhancementPreset = EnhancementPreset.PROTEUS,
    val modelAssetPath: String = EnhancementPreset.PROTEUS.modelAssetPath,
    val scale: Int = EnhancementPreset.PROTEUS.defaultScale,
    val topazParams: TopazParams = EnhancementPreset.PROTEUS.defaultParams,
    val enableFaceRecovery: Boolean = false,
    val faceStrength: Float = 0.75f,
    val activeCustomPresetId: String? = null
)

data class VideoStudioSettings(
    val preset: EnhancementPreset = EnhancementPreset.PROTEUS,
    val modelAssetPath: String = EnhancementPreset.PROTEUS.modelAssetPath,
    val scale: Int = EnhancementPreset.PROTEUS.defaultScale,
    val topazParams: TopazParams = EnhancementPreset.PROTEUS.defaultParams,
    val enableFaceRecovery: Boolean = false,
    val faceStrength: Float = 0.70f,
    val enableRife: Boolean = false,
    val sceneCutGuard: Boolean = true,
    val rifeSceneCutSensitivity: Float = NativeRife.DEFAULT_SCENE_CUT_THRESHOLD,
    val codec: VideoCodecOption = VideoCodecOption.H264,
    val bitrateTier: BitrateTier = BitrateTier.HIGH,
    val thermalAutoPause: Boolean = true,
    val activeCustomPresetId: String? = null
)

sealed interface VideoFramePreviewState {
    data object Idle : VideoFramePreviewState
    data class Loading(val stageLabel: String = "Extracting sample frame...") : VideoFramePreviewState
    data class Ready(
        val beforeBitmap: Bitmap,
        val afterBitmap: Bitmap,
        val framePositionMs: Long,
        val elapsedMs: Long,
        val scaleUsed: Int,
        val facesRestored: Int,
        val isVulkan: Boolean,
        val summaryLabel: String
    ) : VideoFramePreviewState
    data class Error(val message: String) : VideoFramePreviewState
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
    val topazParams: TopazParams = TopazParams(),
    val polishStrength: Float = topazParams.sharpen,
    val enableRife: Boolean,
    val sceneCutGuard: Boolean,
    val rifeSceneCutSensitivity: Float = NativeRife.DEFAULT_SCENE_CUT_THRESHOLD,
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
