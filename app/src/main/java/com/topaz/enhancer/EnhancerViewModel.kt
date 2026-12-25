package com.topaz.enhancer

import android.app.Application
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.topaz.enhancer.face.FaceRecoveryPipeline
import com.topaz.enhancer.models.DownloadableModelState
import com.topaz.enhancer.models.ModelManager
import com.topaz.enhancer.native.NativeUpscaler
import com.topaz.enhancer.video.ResolvedEncoderPlan
import com.topaz.enhancer.video.VideoEncoderHelper
import com.topaz.enhancer.video.VideoJobStateHolder
import com.topaz.enhancer.video.VideoPipeline
import com.topaz.enhancer.video.VideoUpscaleService
import java.io.File
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface EnhancerUiState {
    data object Idle : EnhancerUiState
    data class Processing(
        val progress: Int,
        val isVulkan: Boolean,
        val elapsedMs: Long,
        val etaMs: Long = -1L,
        val completedTiles: Int = 0,
        val totalTiles: Int = 0,
        val secPerTile: Float = 0f,
        val stageLabel: String = "Preparing Vulkan GPU...",
        val outputInfoLabel: String = "",
        val previewThumbnail: Bitmap? = null
    ) : EnhancerUiState

    data class Result(
        val beforeBitmap: Bitmap,
        val afterBitmap: Bitmap,
        val fullResFilePath: String? = null,
        val isVulkan: Boolean,
        val elapsedMs: Long,
        val savedMessage: String? = null,
        val scaleUsed: Int = 4,
        val facesRestored: Int = 0,
        val autopilotBadge: String? = null,
        val resolutionNote: String? = null
    ) : EnhancerUiState

    data class Error(val message: String) : EnhancerUiState
}

class EnhancerViewModel(application: Application) : AndroidViewModel(application) {

    private val upscaler = NativeUpscaler()
    private val modelManager = ModelManager(application)
    private val faceRecoveryPipeline = FaceRecoveryPipeline()
    private val presetRepository = PresetRepository(application)

    private val _uiState = MutableStateFlow<EnhancerUiState>(EnhancerUiState.Idle)
    val uiState: StateFlow<EnhancerUiState> = _uiState.asStateFlow()

    val downloadableModels: StateFlow<List<DownloadableModelState>> = modelManager.models

    private val _showModelsSheet = MutableStateFlow(false)
    val showModelsSheet: StateFlow<Boolean> = _showModelsSheet.asStateFlow()

    private var upscaleJob: Job? = null
    private var videoAutopilotJob: Job? = null
    private var videoFramePreviewJob: Job? = null

    private val _photoSettings = MutableStateFlow(presetRepository.loadPhotoSettings())
    val photoSettings: StateFlow<PhotoStudioSettings> = _photoSettings.asStateFlow()

    private val _videoSettings = MutableStateFlow(presetRepository.loadVideoSettings())
    val videoSettings: StateFlow<VideoStudioSettings> = _videoSettings.asStateFlow()

    private val _customPresets = MutableStateFlow(presetRepository.loadCustomPresets())
    val customPresets: StateFlow<List<CustomPreset>> = _customPresets.asStateFlow()

    private val _photoAutopilotBadge = MutableStateFlow<String?>(
        if (_photoSettings.value.preset == EnhancementPreset.AUTOPILOT) {
            "Autopilot armed — photo will be analyzed automatically on selection"
        } else {
            null
        }
    )
    val photoAutopilotBadge: StateFlow<String?> = _photoAutopilotBadge.asStateFlow()

    private val _videoAutopilotBadge = MutableStateFlow<String?>(
        if (_videoSettings.value.preset == EnhancementPreset.AUTOPILOT) {
            "Autopilot armed — pick a video to auto-configure settings"
        } else {
            null
        }
    )
    val videoAutopilotBadge: StateFlow<String?> = _videoAutopilotBadge.asStateFlow()

    private val _isVideoAutopilotRunning = MutableStateFlow(false)
    val isVideoAutopilotRunning: StateFlow<Boolean> = _isVideoAutopilotRunning.asStateFlow()

    private val _studioNotice = MutableStateFlow<String?>(null)
    val studioNotice: StateFlow<String?> = _studioNotice.asStateFlow()

    private val _isHevcSupported = MutableStateFlow(true)
    val isHevcSupported: StateFlow<Boolean> = _isHevcSupported.asStateFlow()

    private val _hevcFallbackNotice = MutableStateFlow<String?>(null)
    val hevcFallbackNotice: StateFlow<String?> = _hevcFallbackNotice.asStateFlow()

    private val _selectedVideoUri = MutableStateFlow<Uri?>(null)
    val selectedVideoUri: StateFlow<Uri?> = _selectedVideoUri.asStateFlow()

    private val _selectedVideoName = MutableStateFlow<String?>(null)
    val selectedVideoName: StateFlow<String?> = _selectedVideoName.asStateFlow()

    private val _videoMetadata = MutableStateFlow<VideoMetadata?>(null)
    val videoMetadata: StateFlow<VideoMetadata?> = _videoMetadata.asStateFlow()

    private val _projectedExportPlan = MutableStateFlow<ResolvedEncoderPlan?>(null)
    val projectedExportPlan: StateFlow<ResolvedEncoderPlan?> = _projectedExportPlan.asStateFlow()

    private val _videoFramePreviewState = MutableStateFlow<VideoFramePreviewState>(VideoFramePreviewState.Idle)
    val videoFramePreviewState: StateFlow<VideoFramePreviewState> = _videoFramePreviewState.asStateFlow()

    private val _previewQueueItemId = MutableStateFlow<String?>(null)
    val previewQueueItemId: StateFlow<String?> = _previewQueueItemId.asStateFlow()

    val videoState: StateFlow<VideoUpscaleState> = VideoJobStateHolder.state
    val videoQueue: StateFlow<List<VideoQueueItem>> = VideoJobStateHolder.queue

    init {
        VideoJobStateHolder.init(application)
        viewModelScope.launch(Dispatchers.IO) {
            val hevcOk = VideoEncoderHelper.isHevcHardwareSupported()
            _isHevcSupported.value = hevcOk
            if (!hevcOk && _videoSettings.value.codec == VideoCodecOption.H265) {
                updateVideoSettings { it.copy(codec = VideoCodecOption.H264) }
                _hevcFallbackNotice.value = "HEVC hardware encoder unavailable on this device — fell back to H.264"
            }
        }
    }

    private fun updatePhotoSettings(transform: (PhotoStudioSettings) -> PhotoStudioSettings) {
        val next = transform(_photoSettings.value)
        _photoSettings.value = next
        presetRepository.savePhotoSettings(next)
    }

    private fun updateVideoSettings(transform: (VideoStudioSettings) -> VideoStudioSettings) {
        val next = transform(_videoSettings.value)
        _videoSettings.value = next
        presetRepository.saveVideoSettings(next)
    }

    fun clearStudioNotice() {
        _studioNotice.value = null
    }

    fun notifyPresetJsonCopied(presetName: String? = null) {
        val msg = if (presetName.isNullOrBlank()) {
            "Copied settings JSON to clipboard"
        } else {
            "Copied \"$presetName\" JSON to clipboard"
        }
        showTransientNotice(msg)
    }

    private fun showTransientNotice(message: String) {
        _studioNotice.value = message
    }

    // --- Photo Studio Actions ---

    fun selectPhotoPreset(preset: EnhancementPreset) {
        updatePhotoSettings {
            it.copy(
                preset = preset,
                modelAssetPath = preset.modelAssetPath,
                scale = preset.defaultScale,
                topazParams = preset.defaultParams,
                enableFaceRecovery = preset.defaultFaceRecovery,
                faceStrength = preset.defaultFaceStrength,
                activeCustomPresetId = null
            )
        }
        _photoAutopilotBadge.value = if (preset == EnhancementPreset.AUTOPILOT) {
            "Autopilot armed — photo will be analyzed automatically on selection"
        } else {
            null
        }
    }

    fun selectPhotoCustomPreset(custom: CustomPreset) {
        val safeScale = if (custom.scale == 1) 2 else custom.scale
        updatePhotoSettings {
            it.copy(
                preset = EnhancementPreset.THEIA,
                modelAssetPath = custom.modelAssetPath,
                scale = safeScale,
                topazParams = custom.topazParams.clamped(),
                enableFaceRecovery = custom.enableFaceRecovery,
                faceStrength = custom.faceStrength.coerceIn(0f, 1f),
                activeCustomPresetId = custom.id
            )
        }
        _photoAutopilotBadge.value = null
    }

    fun setPhotoModel(modelAssetPath: String) {
        updatePhotoSettings {
            it.copy(
                modelAssetPath = modelAssetPath,
                activeCustomPresetId = null
            )
        }
    }

    fun setPhotoMaxResolution(cap: PhotoResolutionCap) {
        updatePhotoSettings { it.copy(maxOutputResolution = cap) }
    }

    fun setPhotoScale(newScale: Int) {
        val safe = if (newScale == 2 || newScale == 4) newScale else 4
        updatePhotoSettings { it.copy(scale = safe) }
    }

    fun updatePhotoTopazParams(transform: (TopazParams) -> TopazParams) {
        updatePhotoSettings { it.copy(topazParams = transform(it.topazParams).clamped()) }
    }

    fun resetPhotoParamsToPreset() {
        val cur = _photoSettings.value
        val custom = cur.activeCustomPresetId?.let { id -> _customPresets.value.firstOrNull { it.id == id } }
        if (custom != null) {
            selectPhotoCustomPreset(custom)
        } else {
            selectPhotoPreset(cur.preset)
        }
        showTransientNotice("Reset Photo parameters to preset defaults")
    }

    fun setPhotoEnableFaceRecovery(enabled: Boolean) {
        if (enabled && !modelManager.isGfpganInstalled()) {
            updatePhotoSettings { it.copy(enableFaceRecovery = true) }
            _showModelsSheet.value = true
        } else {
            updatePhotoSettings { it.copy(enableFaceRecovery = enabled) }
        }
    }

    fun setPhotoFaceStrength(strength: Float) {
        updatePhotoSettings { it.copy(faceStrength = strength.coerceIn(0f, 1f)) }
    }

    fun copyPhotoSettingsToVideo() {
        val ps = _photoSettings.value
        updateVideoSettings { vs ->
            vs.copy(
                preset = ps.preset,
                modelAssetPath = ps.modelAssetPath,
                scale = ps.scale,
                topazParams = ps.topazParams,
                enableFaceRecovery = ps.enableFaceRecovery,
                faceStrength = ps.faceStrength,
                activeCustomPresetId = ps.activeCustomPresetId
            )
        }
        _videoAutopilotBadge.value = _photoAutopilotBadge.value
        recomputeProjectedExportPlan()
        showTransientNotice("Copied Photo settings to Video tab")
    }

    // --- Video Studio Actions ---

    fun selectVideoPreset(preset: EnhancementPreset) {
        if (preset == EnhancementPreset.AUTOPILOT) {
            updateVideoSettings {
                it.copy(
                    preset = EnhancementPreset.AUTOPILOT,
                    activeCustomPresetId = null
                )
            }
            val uri = _selectedVideoUri.value
            if (uri != null) {
                runVideoAutopilot(uri)
            } else {
                _videoAutopilotBadge.value = "Autopilot armed — pick a video to auto-configure settings"
            }
            return
        }

        videoAutopilotJob?.cancel()
        _isVideoAutopilotRunning.value = false
        _videoAutopilotBadge.value = null
        updateVideoSettings { vs ->
            val nextScale = if (vs.scale == 1 && vs.enableRife) 1 else preset.defaultScale
            vs.copy(
                preset = preset,
                modelAssetPath = preset.modelAssetPath,
                scale = nextScale,
                topazParams = preset.defaultParams,
                enableFaceRecovery = preset.defaultFaceRecovery,
                faceStrength = preset.defaultFaceStrength,
                activeCustomPresetId = null
            )
        }
        recomputeProjectedExportPlan()
    }

    fun selectVideoCustomPreset(custom: CustomPreset) {
        videoAutopilotJob?.cancel()
        _isVideoAutopilotRunning.value = false
        _videoAutopilotBadge.value = null

        val effectiveCodec = if (custom.codec == VideoCodecOption.H265 && !_isHevcSupported.value) {
            _hevcFallbackNotice.value = "HEVC hardware encoder unavailable on this device — fell back to H.264"
            VideoCodecOption.H264
        } else {
            _hevcFallbackNotice.value = null
            custom.codec
        }

        updateVideoSettings { vs ->
            vs.copy(
                preset = EnhancementPreset.THEIA,
                modelAssetPath = custom.modelAssetPath,
                scale = custom.scale,
                topazParams = custom.topazParams.clamped(),
                enableFaceRecovery = custom.enableFaceRecovery,
                faceStrength = custom.faceStrength.coerceIn(0f, 1f),
                enableRife = custom.enableRife,
                sceneCutGuard = custom.sceneCutGuard,
                rifeSceneCutSensitivity = custom.rifeSceneCutSensitivity.coerceIn(0.10f, 0.50f),
                codec = effectiveCodec,
                bitrateTier = custom.bitrateTier,
                activeCustomPresetId = custom.id
            )
        }
        recomputeProjectedExportPlan()
    }

    fun setVideoModel(modelAssetPath: String) {
        updateVideoSettings {
            it.copy(
                modelAssetPath = modelAssetPath,
                activeCustomPresetId = null
            )
        }
        recomputeProjectedExportPlan()
    }

    fun setVideoTrimDuration(trimDuration: VideoTrimDuration) {
        updateVideoSettings { it.copy(trimDuration = trimDuration) }
        recomputeProjectedExportPlan()
    }

    fun setVideoScale(newScale: Int) {
        val safe = if (newScale == 1 || newScale == 2 || newScale == 4) newScale else 4
        updateVideoSettings { it.copy(scale = safe) }
        recomputeProjectedExportPlan()
    }

    fun updateVideoTopazParams(transform: (TopazParams) -> TopazParams) {
        updateVideoSettings { it.copy(topazParams = transform(it.topazParams).clamped()) }
    }

    fun resetVideoParamsToPreset() {
        val cur = _videoSettings.value
        val custom = cur.activeCustomPresetId?.let { id -> _customPresets.value.firstOrNull { it.id == id } }
        if (custom != null) {
            selectVideoCustomPreset(custom)
        } else {
            selectVideoPreset(cur.preset)
        }
        showTransientNotice("Reset Video parameters to preset defaults")
    }

    fun setEnableRife(enabled: Boolean) {
        updateVideoSettings { it.copy(enableRife = enabled) }
        recomputeProjectedExportPlan()
    }

    fun setSceneCutGuard(enabled: Boolean) {
        updateVideoSettings { it.copy(sceneCutGuard = enabled) }
    }

    fun setRifeSceneCutSensitivity(sensitivity: Float) {
        updateVideoSettings { it.copy(rifeSceneCutSensitivity = sensitivity.coerceIn(0.10f, 0.50f)) }
    }

    fun setVideoCodec(codec: VideoCodecOption) {
        if (codec == VideoCodecOption.H265 && !_isHevcSupported.value) {
            updateVideoSettings { it.copy(codec = VideoCodecOption.H264) }
            _hevcFallbackNotice.value = "HEVC hardware encoder unavailable on this device — fell back to H.264"
        } else {
            updateVideoSettings { it.copy(codec = codec) }
            _hevcFallbackNotice.value = null
        }
        recomputeProjectedExportPlan()
    }

    fun setBitrateTier(tier: BitrateTier) {
        updateVideoSettings { it.copy(bitrateTier = tier) }
        recomputeProjectedExportPlan()
    }

    fun setEnableVideoFaceRecovery(enabled: Boolean) {
        if (enabled && !modelManager.isGfpganInstalled()) {
            updateVideoSettings { it.copy(enableFaceRecovery = true) }
            _showModelsSheet.value = true
        } else {
            updateVideoSettings { it.copy(enableFaceRecovery = enabled) }
        }
    }

    fun setVideoFaceStrength(strength: Float) {
        updateVideoSettings { it.copy(faceStrength = strength.coerceIn(0f, 1f)) }
    }

    fun setThermalAutoPause(enabled: Boolean) {
        updateVideoSettings { it.copy(thermalAutoPause = enabled) }
    }

    fun copyVideoSettingsToPhoto() {
        val vs = _videoSettings.value
        val photoScale = if (vs.scale == 1) 2 else vs.scale
        updatePhotoSettings { ps ->
            ps.copy(
                preset = vs.preset,
                modelAssetPath = vs.modelAssetPath,
                scale = photoScale,
                topazParams = vs.topazParams,
                enableFaceRecovery = vs.enableFaceRecovery,
                faceStrength = vs.faceStrength,
                activeCustomPresetId = vs.activeCustomPresetId
            )
        }
        _photoAutopilotBadge.value = _videoAutopilotBadge.value
        showTransientNotice("Copied Video settings to Photo tab")
    }

    // --- Custom Preset Manager ---

    fun saveCustomPreset(name: String, fromVideoTab: Boolean): CustomPreset {
        val cleanName = name.trim().ifEmpty { "Custom Look ${_customPresets.value.size + 1}" }.take(36)
        val ps = _photoSettings.value
        val vs = _videoSettings.value
        val preset = CustomPreset(
            id = UUID.randomUUID().toString().substring(0, 8),
            name = cleanName,
            modelAssetPath = if (fromVideoTab) vs.modelAssetPath else ps.modelAssetPath,
            scale = if (fromVideoTab) vs.scale else ps.scale,
            topazParams = if (fromVideoTab) vs.topazParams else ps.topazParams,
            enableFaceRecovery = if (fromVideoTab) vs.enableFaceRecovery else ps.enableFaceRecovery,
            faceStrength = if (fromVideoTab) vs.faceStrength else ps.faceStrength,
            enableRife = vs.enableRife,
            sceneCutGuard = vs.sceneCutGuard,
            rifeSceneCutSensitivity = vs.rifeSceneCutSensitivity,
            codec = vs.codec,
            bitrateTier = vs.bitrateTier
        )
        val updated = listOf(preset) + _customPresets.value
        _customPresets.value = updated
        presetRepository.saveCustomPresets(updated)

        if (fromVideoTab) {
            updateVideoSettings { it.copy(activeCustomPresetId = preset.id) }
        } else {
            updatePhotoSettings { it.copy(activeCustomPresetId = preset.id) }
        }
        showTransientNotice("Saved preset \"$cleanName\"")
        return preset
    }

    fun deleteCustomPreset(id: String) {
        val updated = _customPresets.value.filterNot { it.id == id }
        _customPresets.value = updated
        presetRepository.saveCustomPresets(updated)
        if (_photoSettings.value.activeCustomPresetId == id) {
            updatePhotoSettings { it.copy(activeCustomPresetId = null) }
        }
        if (_videoSettings.value.activeCustomPresetId == id) {
            updateVideoSettings { it.copy(activeCustomPresetId = null) }
        }
        showTransientNotice("Preset deleted")
    }

    fun exportCurrentTabAsJson(fromVideoTab: Boolean, previewName: String = "Topaz Studio Preset"): String {
        val ps = _photoSettings.value
        val vs = _videoSettings.value
        val temp = CustomPreset(
            id = "share",
            name = previewName.trim().ifEmpty { "Topaz Studio Preset" },
            modelAssetPath = if (fromVideoTab) vs.modelAssetPath else ps.modelAssetPath,
            scale = if (fromVideoTab) vs.scale else ps.scale,
            topazParams = if (fromVideoTab) vs.topazParams else ps.topazParams,
            enableFaceRecovery = if (fromVideoTab) vs.enableFaceRecovery else ps.enableFaceRecovery,
            faceStrength = if (fromVideoTab) vs.faceStrength else ps.faceStrength,
            enableRife = vs.enableRife,
            sceneCutGuard = vs.sceneCutGuard,
            rifeSceneCutSensitivity = vs.rifeSceneCutSensitivity,
            codec = vs.codec,
            bitrateTier = vs.bitrateTier
        )
        return presetRepository.exportPresetToJson(temp)
    }

    fun exportCustomPresetAsJson(preset: CustomPreset): String {
        return presetRepository.exportPresetToJson(preset)
    }

    fun importPresetFromJson(rawJson: String, applyToVideoTab: Boolean): Result<CustomPreset> {
        val parsed = presetRepository.importPresetFromJson(rawJson)
        parsed.onSuccess { imported ->
            val updated = listOf(imported) + _customPresets.value
            _customPresets.value = updated
            presetRepository.saveCustomPresets(updated)
            if (applyToVideoTab) {
                selectVideoCustomPreset(imported)
            } else {
                selectPhotoCustomPreset(imported)
            }
            showTransientNotice("Imported preset \"${imported.name}\"")
        }
        return parsed
    }

    // --- Autopilot ---

    private fun runVideoAutopilot(uri: Uri) {
        videoAutopilotJob?.cancel()
        videoAutopilotJob = viewModelScope.launch {
            _isVideoAutopilotRunning.value = true
            _videoAutopilotBadge.value = "Autopilot analyzing sample frame..."
            val rec = try {
                AutopilotAnalyzer.analyzeVideo(getApplication<Application>(), uri, _videoMetadata.value)
            } finally {
                _isVideoAutopilotRunning.value = false
            }
            if (rec != null && _videoSettings.value.preset == EnhancementPreset.AUTOPILOT) {
                val sourceFps = _videoMetadata.value?.fps?.takeIf { it > 0f } ?: rec.detectedFps
                val keepSmoothMotionOff = sourceFps >= 55f
                updateVideoSettings { vs ->
                    vs.copy(
                        modelAssetPath = rec.modelAssetPath,
                        scale = rec.recommendedScale,
                        topazParams = rec.params,
                        enableFaceRecovery = rec.enableFaceRecovery,
                        faceStrength = rec.faceStrength,
                        enableRife = if (keepSmoothMotionOff) false else vs.enableRife,
                        activeCustomPresetId = null
                    )
                }
                _videoAutopilotBadge.value = if (keepSmoothMotionOff) {
                    "${rec.badgeText} • Native ${sourceFps.roundToInt()}fps kept"
                } else {
                    rec.badgeText
                }
                recomputeProjectedExportPlan()
            } else if (_videoSettings.value.preset == EnhancementPreset.AUTOPILOT) {
                _videoAutopilotBadge.value = "Autopilot fallback: Proteus (${_videoSettings.value.scale}x)"
            }
        }
    }

    // --- 1-Frame Live Video Preview ---

    fun previewVideoFrame() {
        val uri = _selectedVideoUri.value ?: return
        if (videoState.value is VideoUpscaleState.Processing) {
            _videoFramePreviewState.value = VideoFramePreviewState.Error(
                "Pause or wait for the active video render before running 1-Frame Preview."
            )
            return
        }

        videoFramePreviewJob?.cancel()
        videoFramePreviewJob = viewModelScope.launch {
            val startTime = System.currentTimeMillis()
            _videoFramePreviewState.value = VideoFramePreviewState.Loading("Extracting representative video frame...")
            val context = getApplication<Application>()
            val settings = _videoSettings.value

            var extractedFrame: Bitmap? = null
            var croppedInput: Bitmap? = null
            var outBitmap: Bitmap? = null

            try {
                val (rawFrame, framePosMs) = withContext(Dispatchers.IO) {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, uri)
                        val durationMs = _videoMetadata.value?.durationMs
                            ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                            ?: 0L
                        val targetMs = if (durationMs > 500L) (durationMs * 0.20).toLong() else 0L
                        val bmp = retriever.getFrameAtTime(targetMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        val argb = if (bmp != null && bmp.config != Bitmap.Config.ARGB_8888) {
                            try {
                                bmp.copy(Bitmap.Config.ARGB_8888, false)
                            } finally {
                                if (!bmp.isRecycled) bmp.recycle()
                            }
                        } else {
                            bmp
                        }
                        argb to targetMs
                    } finally {
                        try {
                            retriever.release()
                        } catch (_: Exception) {
                        }
                    }
                }

                if (rawFrame == null) {
                    _videoFramePreviewState.value = VideoFramePreviewState.Error("Failed to extract a video frame for preview.")
                    return@launch
                }
                extractedFrame = rawFrame

                val targetScale = settings.scale
                val maxPreviewOutEdge = 3840
                val maxAllowedInEdge = max(128, maxPreviewOutEdge / targetScale)
                val (inputForPreview, wasCropped) = if (rawFrame.width > maxAllowedInEdge || rawFrame.height > maxAllowedInEdge) {
                    val cropW = min(rawFrame.width, maxAllowedInEdge)
                    val cropH = min(rawFrame.height, maxAllowedInEdge)
                    val x0 = ((rawFrame.width - cropW) / 2).coerceAtLeast(0)
                    val y0 = ((rawFrame.height - cropH) / 2).coerceAtLeast(0)
                    Bitmap.createBitmap(rawFrame, x0, y0, cropW, cropH) to true
                } else {
                    rawFrame to false
                }
                if (inputForPreview !== rawFrame) {
                    croppedInput = inputForPreview
                }

                if (targetScale > 1) {
                    _videoFramePreviewState.value = VideoFramePreviewState.Loading("Preparing ${ModelAssets.shortNameFor(settings.modelAssetPath)} GPU...")
                    val initOk = withContext(Dispatchers.IO) {
                        upscaler.nativeInit(context.assets, settings.modelAssetPath)
                    }
                    if (!initOk) {
                        _videoFramePreviewState.value = VideoFramePreviewState.Error("Failed to load AI model for preview.")
                        return@launch
                    }
                }

                val isVulkan = if (targetScale > 1) upscaler.nativeIsUsingVulkan() else false
                val gfpganPaths = if (settings.enableFaceRecovery) modelManager.getGfpganModelPaths() else null
                val runFaces = gfpganPaths != null && settings.faceStrength > 0.001f

                val resultBitmap = Bitmap.createBitmap(
                    inputForPreview.width * targetScale,
                    inputForPreview.height * targetScale,
                    Bitmap.Config.ARGB_8888
                )
                outBitmap = resultBitmap

                _videoFramePreviewState.value = VideoFramePreviewState.Loading(
                    if (targetScale > 1) "Enhancing preview frame (${targetScale}x)..." else "Applying Topaz Studio parameters..."
                )

                val upscaleParams = if (runFaces) TopazParams.NONE else settings.topazParams.clamped()
                val resCode = withContext(Dispatchers.IO) {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    upscaler.upscaleBitmap(
                        inputBitmap = inputForPreview,
                        outputBitmap = resultBitmap,
                        params = upscaleParams,
                        scale = targetScale
                    )
                }

                if (resCode == NativeUpscaler.RESULT_CANCELLED) {
                    _videoFramePreviewState.value = VideoFramePreviewState.Idle
                    return@launch
                }
                if (resCode != NativeUpscaler.RESULT_SUCCESS) {
                    _videoFramePreviewState.value = VideoFramePreviewState.Error("Preview enhancement failed (error $resCode).")
                    return@launch
                }

                var facesRestored = 0
                if (runFaces && gfpganPaths != null) {
                    _videoFramePreviewState.value = VideoFramePreviewState.Loading("Restoring faces (GFPGAN)...")
                    val faceRes = withContext(Dispatchers.IO) {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                        faceRecoveryPipeline.restoreFaces(
                            upscaledBitmap = resultBitmap,
                            paramPath = gfpganPaths.first,
                            binPath = gfpganPaths.second,
                            faceStrength = settings.faceStrength
                        ) { _, _ -> }
                    }
                    facesRestored = faceRes.facesRestored

                    if (!settings.topazParams.isNoOp()) {
                        _videoFramePreviewState.value = VideoFramePreviewState.Loading("Applying Topaz Studio polish...")
                        withContext(Dispatchers.IO) {
                            upscaler.polishBitmap(resultBitmap, settings.topazParams.clamped(), inputForPreview)
                        }
                    }
                }

                val elapsedMs = System.currentTimeMillis() - startTime
                val (beforePreview, afterPreview) = withContext(Dispatchers.IO) {
                    val bPrev = downsampleForPreview(inputForPreview, 2048)
                    val aPrev = try {
                        downsampleForPreview(resultBitmap, 2048)
                    } catch (t: Throwable) {
                        if (bPrev !== inputForPreview && !bPrev.isRecycled) bPrev.recycle()
                        throw t
                    }
                    bPrev to aPrev
                }

                if (beforePreview !== rawFrame && !rawFrame.isRecycled) rawFrame.recycle()
                if (croppedInput != null && beforePreview !== croppedInput && !croppedInput.isRecycled) croppedInput.recycle()
                if (afterPreview !== resultBitmap && !resultBitmap.isRecycled) resultBitmap.recycle()
                extractedFrame = null
                croppedInput = null
                outBitmap = null

                val modeTag = settings.activeCustomPresetId?.let { cid ->
                    _customPresets.value.firstOrNull { it.id == cid }?.name
                } ?: settings.preset.displayName
                val cropNote = if (wasCropped) " • Center crop" else ""
                val summary = "${ModelAssets.displayNameFor(settings.modelAssetPath)} • $modeTag (${targetScale}x)$cropNote"

                _videoFramePreviewState.value = VideoFramePreviewState.Ready(
                    beforeBitmap = beforePreview,
                    afterBitmap = afterPreview,
                    framePositionMs = framePosMs,
                    elapsedMs = elapsedMs,
                    scaleUsed = targetScale,
                    facesRestored = facesRestored,
                    isVulkan = isVulkan,
                    summaryLabel = summary
                )
            } catch (_: CancellationException) {
                extractedFrame?.takeIf { !it.isRecycled }?.recycle()
                croppedInput?.takeIf { !it.isRecycled }?.recycle()
                outBitmap?.takeIf { !it.isRecycled }?.recycle()
                _videoFramePreviewState.value = VideoFramePreviewState.Idle
            } catch (e: Exception) {
                extractedFrame?.takeIf { !it.isRecycled }?.recycle()
                croppedInput?.takeIf { !it.isRecycled }?.recycle()
                outBitmap?.takeIf { !it.isRecycled }?.recycle()
                _videoFramePreviewState.value = VideoFramePreviewState.Error(
                    e.message ?: "Failed to generate 1-frame preview."
                )
            }
        }
    }

    fun dismissVideoFramePreview() {
        upscaler.nativeCancel()
        videoFramePreviewJob?.cancel()
        videoFramePreviewJob = null
        _videoFramePreviewState.value = VideoFramePreviewState.Idle
    }

    // --- Models Sheet ---

    fun openModelsSheet() {
        modelManager.refreshStatus()
        _showModelsSheet.value = true
    }

    fun dismissModelsSheet() {
        _showModelsSheet.value = false
    }

    fun downloadModel(modelId: String) {
        modelManager.downloadModel(modelId)
    }

    fun cancelModelDownload(modelId: String) {
        modelManager.cancelDownload(modelId)
    }

    fun deleteModel(modelId: String) {
        modelManager.deleteModel(modelId)
    }

    // --- Video Selection & Batch Queue ---

    fun selectVideo(uri: Uri) {
        takeReadPermissionSafe(uri)
        _selectedVideoUri.value = uri
        if (videoState.value !is VideoUpscaleState.Processing) {
            VideoJobStateHolder.update(VideoUpscaleState.Idle)
        }
        viewModelScope.launch {
            val (meta, displayName) = withContext(Dispatchers.IO) {
                val m = VideoPipeline(getApplication<Application>()).extractMetadata(uri)
                val name = resolveDisplayName(uri)
                m to name
            }
            _videoMetadata.value = meta
            _selectedVideoName.value = displayName
            recomputeProjectedExportPlan()
            if (_videoSettings.value.preset == EnhancementPreset.AUTOPILOT) {
                runVideoAutopilot(uri)
            }
        }
    }

    private fun recomputeProjectedExportPlan() {
        val meta = _videoMetadata.value ?: run {
            _projectedExportPlan.value = null
            return
        }
        val vs = _videoSettings.value
        val outFps = if (vs.enableRife) meta.fps * 2f else meta.fps
        val trimMs = vs.trimDuration.maxDurationUs?.let { it / 1000L }
        val effectiveDurationMs = if (trimMs != null && trimMs > 0L && (meta.durationMs <= 0L || trimMs < meta.durationMs)) {
            trimMs
        } else {
            meta.durationMs
        }

        viewModelScope.launch(Dispatchers.IO) {
            val plan = VideoEncoderHelper.resolveEncoderPlan(
                codedWidth = meta.codedWidth.coerceAtLeast(2),
                codedHeight = meta.codedHeight.coerceAtLeast(2),
                rotation = meta.rotation,
                scale = vs.scale,
                fps = outFps,
                durationMs = effectiveDurationMs,
                requestedCodec = vs.codec,
                bitrateTier = vs.bitrateTier
            )
            _projectedExportPlan.value = plan
        }
    }

    fun enqueueVideos(uris: List<Uri>, startImmediately: Boolean = false) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                uris.mapIndexed { idx, uri ->
                    takeReadPermissionSafe(uri)
                    buildQueueItem(uri, fallbackName = "Video_${idx + 1}.mp4")
                }
            }
            VideoJobStateHolder.enqueue(items)
            if (_selectedVideoUri.value == null && uris.isNotEmpty()) {
                selectVideo(uris.first())
            }
            if (startImmediately || videoState.value is VideoUpscaleState.Processing) {
                VideoUpscaleService.startQueue(getApplication())
            }
        }
    }

    fun addSelectedVideoToQueue() {
        val uri = _selectedVideoUri.value ?: return
        enqueueVideos(listOf(uri), startImmediately = false)
    }

    fun startVideoEnhancement() {
        val selected = _selectedVideoUri.value
        val hasPending = VideoJobStateHolder.hasPendingJobs()
        if (selected != null && !hasPending) {
            enqueueVideos(listOf(selected), startImmediately = true)
        } else if (hasPending) {
            VideoUpscaleService.startQueue(getApplication())
        }
    }

    fun startVideoQueue() {
        if (VideoJobStateHolder.hasPendingJobs()) {
            VideoUpscaleService.startQueue(getApplication())
        }
    }

    fun removeQueueItem(id: String) {
        VideoJobStateHolder.removeItem(id)
    }

    fun clearCompletedQueue() {
        VideoJobStateHolder.clearFinished()
    }

    fun retryQueueItem(id: String) {
        VideoJobStateHolder.retryItem(id)
        VideoUpscaleService.startQueue(getApplication())
    }

    fun openQueuePreview(item: VideoQueueItem) {
        _previewQueueItemId.value = item.id
    }

    fun closeQueuePreview() {
        _previewQueueItemId.value = null
    }

    fun cancelVideoEnhancement() {
        VideoUpscaleService.cancel(getApplication())
    }

    fun resumeThermalPause() {
        VideoUpscaleService.resumeThermalPause(getApplication())
    }

    fun saveVideoToGallery() {
        val current = videoState.value as? VideoUpscaleState.Completed ?: return
        viewModelScope.launch {
            val savedUri = withContext(Dispatchers.IO) {
                saveVideoFileToMediaStore(File(current.outputPath))
            }
            val msg = if (savedUri != null) "Saved to Gallery (Movies/TopazAI)" else "Failed to save video"
            VideoJobStateHolder.update(
                current.copy(
                    savedMessage = msg,
                    savedGalleryUri = savedUri?.toString()
                )
            )
            if (current.jobId.isNotBlank()) {
                VideoJobStateHolder.updateItem(current.jobId) {
                    it.copy(
                        savedGalleryUri = savedUri?.toString() ?: it.savedGalleryUri,
                        savedMessage = msg
                    )
                }
            }
        }
    }

    fun saveQueueItemToGallery(id: String) {
        val item = videoQueue.value.firstOrNull { it.id == id } ?: return
        val path = item.outputPath ?: return
        viewModelScope.launch {
            val savedUri = withContext(Dispatchers.IO) {
                saveVideoFileToMediaStore(File(path))
            }
            val msg = if (savedUri != null) "Saved to Gallery (Movies/TopazAI)" else "Failed to save video"
            VideoJobStateHolder.updateItem(id) {
                it.copy(
                    savedGalleryUri = savedUri?.toString() ?: it.savedGalleryUri,
                    savedMessage = msg
                )
            }
            val currentCompleted = videoState.value as? VideoUpscaleState.Completed
            if (currentCompleted != null && currentCompleted.jobId == id) {
                VideoJobStateHolder.update(
                    currentCompleted.copy(
                        savedMessage = msg,
                        savedGalleryUri = savedUri?.toString() ?: currentCompleted.savedGalleryUri
                    )
                )
            }
        }
    }

    private fun buildQueueItem(uri: Uri, fallbackName: String): VideoQueueItem {
        val vs = _videoSettings.value
        val name = resolveDisplayName(uri) ?: fallbackName
        val effectiveCodec = if (vs.codec == VideoCodecOption.H265 && !_isHevcSupported.value) {
            VideoCodecOption.H264
        } else {
            vs.codec
        }
        val presetLabel = vs.activeCustomPresetId?.let { cid ->
            _customPresets.value.firstOrNull { it.id == cid }?.name
        } ?: vs.preset.displayName

        val meta = _videoMetadata.value
        val plan = _projectedExportPlan.value
        val outputInfo = if (meta != null) {
            val outW = plan?.outDisplayWidth ?: (meta.width * vs.scale)
            val outH = plan?.outDisplayHeight ?: (meta.height * vs.scale)
            "${formatCompactResolution(meta.width, meta.height)} → ${formatCompactResolution(outW, outH)} • ${vs.trimDuration.shortLabel}"
        } else {
            "${vs.scale}x • ${vs.trimDuration.shortLabel}"
        }

        return VideoQueueItem(
            id = UUID.randomUUID().toString().substring(0, 8),
            inputUriString = uri.toString(),
            fileName = name,
            modelAssetPath = vs.modelAssetPath,
            presetName = presetLabel,
            scale = vs.scale,
            topazParams = vs.topazParams.clamped(),
            polishStrength = vs.topazParams.sharpen,
            enableRife = vs.enableRife,
            sceneCutGuard = vs.sceneCutGuard,
            rifeSceneCutSensitivity = vs.rifeSceneCutSensitivity,
            enableFaceRecovery = vs.enableFaceRecovery,
            faceStrength = vs.faceStrength,
            codec = effectiveCodec,
            bitrateTier = vs.bitrateTier,
            thermalAutoPause = vs.thermalAutoPause,
            maxDurationUs = vs.trimDuration.maxDurationUs,
            trimLabel = vs.trimDuration.shortLabel,
            outputInfoLabel = outputInfo
        )
    }

    private fun formatCompactResolution(w: Int, h: Int): String {
        val shortEdge = min(w, h)
        val longEdge = max(w, h)
        return when {
            shortEdge >= 2160 || longEdge >= 3840 -> "4K"
            shortEdge >= 1440 || longEdge >= 2560 -> "1440p"
            shortEdge >= 1080 || longEdge >= 1920 -> "1080p"
            shortEdge >= 720 || longEdge >= 1280 -> "720p"
            shortEdge > 0 -> "${shortEdge}p"
            else -> "${w}x${h}"
        }
    }

    private fun takeReadPermissionSafe(uri: Uri) {
        try {
            getApplication<Application>().contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return try {
            val resolver = getApplication<Application>().contentResolver
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) {
                    cursor.getString(idx)
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        } ?: uri.lastPathSegment
    }

    private fun saveVideoFileToMediaStore(file: File): Uri? {
        if (!file.exists()) return null
        val resolver = getApplication<Application>().contentResolver
        val filename = "TopazAI_${System.currentTimeMillis()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, filename)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/TopazAI")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    // --- Photo Processing ---

    fun processImage(uri: Uri) {
        if (videoState.value is VideoUpscaleState.Processing) {
            _uiState.value = EnhancerUiState.Error(
                "A background video render is running. Wait for it to finish or cancel it before upscaling a photo."
            )
            return
        }

        upscaleJob?.cancel()
        upscaleJob = viewModelScope.launch {
            val startTime = System.currentTimeMillis()
            _uiState.value = EnhancerUiState.Processing(
                progress = 0,
                isVulkan = false,
                elapsedMs = 0L,
                stageLabel = "Decoding photo..."
            )

            val context = getApplication<Application>()
            var cleanupInputBitmap: Bitmap? = null
            var cleanupOutBitmap: Bitmap? = null
            var timerJob: Job? = null

            try {
                val initialSettings = _photoSettings.value
                val (decodedInput, rawSourceWidth, rawSourceHeight) = withContext(Dispatchers.IO) {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    decodePhotoSmart(context, uri, initialSettings)
                }

                if (decodedInput == null) {
                    _uiState.value = EnhancerUiState.Error("Failed to decode selected image.")
                    return@launch
                }

                var inputBitmap: Bitmap = decodedInput
                cleanupInputBitmap = inputBitmap

                // Lightweight thumbnail kept independent of inputBitmap lifecycle for live scanning preview
                val previewThumb = withContext(Dispatchers.IO) {
                    createThumbnailCopy(inputBitmap, 480)
                }

                _uiState.update { cur ->
                    if (cur is EnhancerUiState.Processing) {
                        cur.copy(previewThumbnail = previewThumb)
                    } else {
                        cur
                    }
                }

                var activeSettings = _photoSettings.value
                var appliedAutopilotBadge: String? = null

                if (activeSettings.preset == EnhancementPreset.AUTOPILOT) {
                    _uiState.update { cur ->
                        if (cur is EnhancerUiState.Processing) {
                            cur.copy(
                                progress = 3,
                                elapsedMs = System.currentTimeMillis() - startTime,
                                stageLabel = "Autopilot analyzing photo..."
                            )
                        } else {
                            cur
                        }
                    }
                    val rec = AutopilotAnalyzer.analyzeBitmap(inputBitmap, isVideo = false)
                    val autoScale = if (rec.recommendedScale == 1) 2 else rec.recommendedScale
                    updatePhotoSettings { ps ->
                        ps.copy(
                            modelAssetPath = rec.modelAssetPath,
                            scale = autoScale,
                            topazParams = rec.params,
                            enableFaceRecovery = rec.enableFaceRecovery,
                            faceStrength = rec.faceStrength,
                            activeCustomPresetId = null
                        )
                    }
                    activeSettings = _photoSettings.value
                    appliedAutopilotBadge = rec.badgeText
                    _photoAutopilotBadge.value = rec.badgeText
                }

                val targetScale = activeSettings.scale
                val resCapPx = activeSettings.maxOutputResolution.maxEdgePx
                var resolutionNote: String? = null
                if (resCapPx > 0) {
                    val curLongEdge = max(inputBitmap.width, inputBitmap.height)
                    // NEVER shrink an HD photo (<= 2048px) below its original resolution before upscaling.
                    // Only pre-downscale huge camera photos (> 2048px) to prevent OOM.
                    if (curLongEdge > 2048) {
                        val maxInputEdge = (resCapPx.toFloat() / targetScale.toFloat()).toInt().coerceAtLeast(1080)
                        if (curLongEdge > maxInputEdge) {
                            val preScaled = withContext(Dispatchers.IO) {
                                downsampleToExactEdge(inputBitmap, maxInputEdge)
                            }
                            if (preScaled !== inputBitmap) {
                                inputBitmap.recycle()
                                inputBitmap = preScaled
                                cleanupInputBitmap = inputBitmap
                            }
                            resolutionNote = "Smart ${activeSettings.maxOutputResolution.shortLabel} pre-fit (${rawSourceWidth}×${rawSourceHeight} → ${inputBitmap.width}×${inputBitmap.height} in)"
                        }
                    }
                } else if (rawSourceWidth > inputBitmap.width || rawSourceHeight > inputBitmap.height) {
                    resolutionNote = "Smart ${activeSettings.maxOutputResolution.shortLabel} cap (${rawSourceWidth}×${rawSourceHeight} → ${inputBitmap.width * targetScale}×${inputBitmap.height * targetScale})"
                }

                val outW = inputBitmap.width * targetScale
                val outH = inputBitmap.height * targetScale
                val modelPath = activeSettings.modelAssetPath

                _uiState.update { cur ->
                    if (cur is EnhancerUiState.Processing) {
                        cur.copy(
                            progress = 4,
                            elapsedMs = System.currentTimeMillis() - startTime,
                            stageLabel = "Preparing Vulkan GPU...",
                            outputInfoLabel = "${rawSourceWidth}×${rawSourceHeight} → ${outW}×${outH} • ${ModelAssets.shortNameFor(modelPath)}"
                        )
                    } else {
                        cur
                    }
                }

                val initOk = withContext(Dispatchers.IO) {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    upscaler.nativeInit(context.assets, modelPath)
                }

                if (!initOk) {
                    inputBitmap.recycle()
                    cleanupInputBitmap = null
                    _uiState.value = EnhancerUiState.Error(
                        "Failed to load AI model. Run scripts/setup_deps.sh to download NCNN & model files."
                    )
                    return@launch
                }

                val isVulkan = upscaler.nativeIsUsingVulkan()
                val gfpganPaths = if (activeSettings.enableFaceRecovery) modelManager.getGfpganModelPaths() else null
                val runFaceRecovery = gfpganPaths != null && activeSettings.faceStrength > 0.001f
                val backendTag = if (isVulkan) "Vulkan FP16" else "CPU Mode"
                val outInfo = "${formatCompactResolution(rawSourceWidth, rawSourceHeight)} → ${formatCompactResolution(outW, outH)} • $backendTag"

                _uiState.update { cur ->
                    if (cur is EnhancerUiState.Processing) {
                        cur.copy(
                            progress = 5,
                            isVulkan = isVulkan,
                            elapsedMs = System.currentTimeMillis() - startTime,
                            stageLabel = if (isVulkan) "Preparing Vulkan GPU..." else "CPU Mode — Preparing...",
                            outputInfoLabel = outInfo
                        )
                    } else {
                        cur
                    }
                }

                timerJob = launch {
                    while (isActive) {
                        delay(1000)
                        val elapsed = System.currentTimeMillis() - startTime
                        _uiState.update { current ->
                            if (current is EnhancerUiState.Processing) {
                                current.copy(elapsedMs = elapsed)
                            } else {
                                current
                            }
                        }
                    }
                }

                val topazParams = activeSettings.topazParams.clamped()
                val faceStrength = activeSettings.faceStrength

                var outBitmap: Bitmap = Bitmap.createBitmap(
                    outW,
                    outH,
                    Bitmap.Config.ARGB_8888
                )
                cleanupOutBitmap = outBitmap

                val upscaleWeight = if (runFaceRecovery) 0.70f else 1.0f
                val upscaleParams = if (runFaceRecovery) TopazParams.NONE else topazParams
                var lastProgressEmitMs = 0L
                var lastTileCount = 0
                var lastTileTimeMs = System.currentTimeMillis()
                val recentTileSec = ArrayDeque<Double>(6)

                val resultCode = withContext(Dispatchers.IO) {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    upscaler.upscaleBitmapWithTiles(inputBitmap, outBitmap, upscaleParams, targetScale) { pct, completedTiles, totalTiles ->
                        val now = System.currentTimeMillis()
                        if (completedTiles > lastTileCount) {
                            val deltaTiles = completedTiles - lastTileCount
                            val dtSec = ((now - lastTileTimeMs).coerceAtLeast(1L) / 1000.0) / deltaTiles
                            lastTileTimeMs = now
                            lastTileCount = completedTiles
                            if (recentTileSec.size >= 6) recentTileSec.removeFirst()
                            recentTileSec.addLast(dtSec)
                        }

                        if (now - lastProgressEmitMs >= 160L || completedTiles == totalTiles || completedTiles == 0) {
                            lastProgressEmitMs = now
                            val weightedPct = (pct * upscaleWeight).toInt().coerceIn(0, 100)
                            val avgSecPerTile = if (recentTileSec.isNotEmpty()) recentTileSec.average() else 0.0
                            val remainingTiles = (totalTiles - completedTiles).coerceAtLeast(0)
                            val etaMs = if (completedTiles >= 1 && avgSecPerTile > 0.0) {
                                (avgSecPerTile * remainingTiles * 1000.0).toLong()
                            } else {
                                -1L
                            }
                            val stage = if (completedTiles == 0) {
                                if (isVulkan) "Preparing Vulkan GPU..." else "CPU Mode — Preparing..."
                            } else {
                                "Upscaling • Tile $completedTiles / $totalTiles"
                            }
                            _uiState.update { current ->
                                if (current is EnhancerUiState.Processing) {
                                    current.copy(
                                        progress = weightedPct,
                                        elapsedMs = now - startTime,
                                        etaMs = etaMs,
                                        completedTiles = completedTiles,
                                        totalTiles = totalTiles,
                                        secPerTile = avgSecPerTile.toFloat(),
                                        stageLabel = stage
                                    )
                                } else {
                                    current
                                }
                            }
                        }
                    }
                }

                if (resultCode == NativeUpscaler.RESULT_CANCELLED) {
                    if (resCapPx > 0 && max(outBitmap.width, outBitmap.height) > resCapPx) {
                    val cappedOut = withContext(Dispatchers.IO) {
                        downsampleToExactEdge(outBitmap, resCapPx)
                    }
                    if (cappedOut !== outBitmap) {
                        outBitmap.recycle()
                        outBitmap = cappedOut
                        cleanupOutBitmap = outBitmap
                    }
                    resolutionNote = "${activeSettings.maxOutputResolution.shortLabel} output cap (${rawSourceWidth}×${rawSourceHeight} → ${outBitmap.width}×${outBitmap.height})"
                }

                timerJob.cancel()
                    outBitmap.recycle()
                    inputBitmap.recycle()
                    cleanupOutBitmap = null
                    cleanupInputBitmap = null
                    _uiState.value = EnhancerUiState.Idle
                    return@launch
                }
                if (resultCode != NativeUpscaler.RESULT_SUCCESS) {
                    if (resCapPx > 0 && max(outBitmap.width, outBitmap.height) > resCapPx) {
                    val cappedOut = withContext(Dispatchers.IO) {
                        downsampleToExactEdge(outBitmap, resCapPx)
                    }
                    if (cappedOut !== outBitmap) {
                        outBitmap.recycle()
                        outBitmap = cappedOut
                        cleanupOutBitmap = outBitmap
                    }
                    resolutionNote = "${activeSettings.maxOutputResolution.shortLabel} output cap (${rawSourceWidth}×${rawSourceHeight} → ${outBitmap.width}×${outBitmap.height})"
                }

                timerJob.cancel()
                    outBitmap.recycle()
                    inputBitmap.recycle()
                    cleanupOutBitmap = null
                    cleanupInputBitmap = null
                    _uiState.value = EnhancerUiState.Error("Upscaling failed (native error $resultCode).")
                    return@launch
                }

                var facesRestoredCount = 0
                if (runFaceRecovery && gfpganPaths != null) {
                    _uiState.update { current ->
                        if (current is EnhancerUiState.Processing) {
                            current.copy(
                                progress = 72,
                                etaMs = -1L,
                                elapsedMs = System.currentTimeMillis() - startTime,
                                stageLabel = "Restoring Faces..."
                            )
                        } else {
                            current
                        }
                    }

                    val faceResult = withContext(Dispatchers.IO) {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                        faceRecoveryPipeline.restoreFaces(
                            upscaledBitmap = outBitmap,
                            paramPath = gfpganPaths.first,
                            binPath = gfpganPaths.second,
                            faceStrength = faceStrength
                        ) { faceIdx, totalFaces ->
                            val faceFrac = if (totalFaces > 0) faceIdx.toFloat() / totalFaces.toFloat() else 1f
                            val pct = (72 + (faceFrac * 22f).toInt()).coerceIn(72, 94)
                            _uiState.update { current ->
                                if (current is EnhancerUiState.Processing) {
                                    current.copy(
                                        progress = pct,
                                        elapsedMs = System.currentTimeMillis() - startTime,
                                        stageLabel = "Restoring Faces • $faceIdx / $totalFaces"
                                    )
                                } else {
                                    current
                                }
                            }
                        }
                    }
                    facesRestoredCount = faceResult.facesRestored

                    if (!topazParams.isNoOp()) {
                        _uiState.update { current ->
                            if (current is EnhancerUiState.Processing) {
                                current.copy(
                                    progress = 96,
                                    elapsedMs = System.currentTimeMillis() - startTime,
                                    stageLabel = "Applying Topaz Polish..."
                                )
                            } else {
                                current
                            }
                        }
                        withContext(Dispatchers.IO) {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                            upscaler.polishBitmap(outBitmap, topazParams, inputBitmap)
                        }
                    }
                }

                if (resCapPx > 0 && max(outBitmap.width, outBitmap.height) > resCapPx) {
                    val cappedOut = withContext(Dispatchers.IO) {
                        downsampleToExactEdge(outBitmap, resCapPx)
                    }
                    if (cappedOut !== outBitmap) {
                        outBitmap.recycle()
                        outBitmap = cappedOut
                        cleanupOutBitmap = outBitmap
                    }
                    resolutionNote = "${activeSettings.maxOutputResolution.shortLabel} output cap (${rawSourceWidth}×${rawSourceHeight} → ${outBitmap.width}×${outBitmap.height})"
                }

                timerJob.cancel()
                val totalMs = System.currentTimeMillis() - startTime

                _uiState.update { current ->
                    if (current is EnhancerUiState.Processing) {
                        current.copy(
                            progress = 99,
                            elapsedMs = totalMs,
                            etaMs = 0L,
                            stageLabel = "Finalizing output..."
                        )
                    } else {
                        current
                    }
                }

                val (previewBefore, previewAfter, fullResPath) = withContext(Dispatchers.IO) {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    val tempFile = File(context.cacheDir, "topaz_fullres_${System.currentTimeMillis()}.png")
                    tempFile.outputStream().use { out ->
                        outBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    val beforePreview = downsampleForPreview(inputBitmap, 2048)
                    val afterPreview = downsampleForPreview(outBitmap, 2048)
                    if (beforePreview !== inputBitmap) inputBitmap.recycle()
                    if (afterPreview !== outBitmap) outBitmap.recycle()
                    Triple(beforePreview, afterPreview, tempFile.absolutePath)
                }

                cleanupInputBitmap = null
                cleanupOutBitmap = null

                _uiState.value = EnhancerUiState.Result(
                    beforeBitmap = previewBefore,
                    afterBitmap = previewAfter,
                    fullResFilePath = fullResPath,
                    isVulkan = isVulkan,
                    elapsedMs = totalMs,
                    scaleUsed = targetScale,
                    facesRestored = facesRestoredCount,
                    autopilotBadge = appliedAutopilotBadge,
                    resolutionNote = resolutionNote
                )
            } catch (_: CancellationException) {
                timerJob?.cancel()
                cleanupOutBitmap?.takeIf { !it.isRecycled }?.recycle()
                cleanupInputBitmap?.takeIf { !it.isRecycled }?.recycle()
                _uiState.value = EnhancerUiState.Idle
            } catch (e: Exception) {
                timerJob?.cancel()
                cleanupOutBitmap?.takeIf { !it.isRecycled }?.recycle()
                cleanupInputBitmap?.takeIf { !it.isRecycled }?.recycle()
                _uiState.value = EnhancerUiState.Error(e.message ?: "Unexpected photo processing error.")
            }
        }
    }

    private fun decodePhotoSmart(
        context: Application,
        uri: Uri,
        settings: PhotoStudioSettings
    ): Triple<Bitmap?, Int, Int> {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        }
        val rawW = boundsOpts.outWidth.coerceAtLeast(0)
        val rawH = boundsOpts.outHeight.coerceAtLeast(0)

        val decodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            val capPx = settings.maxOutputResolution.maxEdgePx
            val longEdge = max(rawW, rawH)
            // Only sub-sample huge camera photos (> 2048px); never shrink HD photos below original resolution
            if (capPx > 0 && longEdge > 2048) {
                val targetInEdge = max(
                    2048,
                    (capPx.toFloat() / settings.scale.coerceAtLeast(1).toFloat()).toInt().coerceAtLeast(1080)
                )
                var sample = 1
                while (longEdge / (sample * 2) >= targetInEdge) {
                    sample *= 2
                }
                inSampleSize = sample
            }
        }

        val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return Triple(null, rawW, rawH)

        val argb = if (decoded.config != Bitmap.Config.ARGB_8888) {
            decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
        } else {
            decoded
        }
        val finalRawW = if (rawW > 0) rawW else argb.width
        val finalRawH = if (rawH > 0) rawH else argb.height
        return Triple(argb, finalRawW, finalRawH)
    }

    private fun downsampleToExactEdge(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = max(w, h)
        if (longest <= maxEdge) return bitmap
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val newW = (w * ratio).toInt().coerceAtLeast(1)
        val newH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }

    private fun createThumbnailCopy(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = max(w, h)
        if (longest <= maxEdge) {
            return bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val newW = (w * ratio).toInt().coerceAtLeast(1)
        val newH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }

    fun cancelProcessing() {
        upscaler.nativeCancel()
        upscaleJob?.cancel()
    }

    fun resetToIdle() {
        _uiState.value = EnhancerUiState.Idle
    }

    private fun downsampleForPreview(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = maxOf(w, h)
        if (longest <= maxEdge) return bitmap
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val newW = (w * ratio).toInt().coerceAtLeast(1)
        val newH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }

    fun saveToGallery() {
        val current = _uiState.value as? EnhancerUiState.Result ?: return
        viewModelScope.launch {
            val savedPath = withContext(Dispatchers.IO) {
                val fullResFile = current.fullResFilePath?.let { File(it) }?.takeIf { it.exists() }
                if (fullResFile != null) {
                    saveImageFileToMediaStore(fullResFile)
                } else {
                    saveBitmapToMediaStore(current.afterBitmap)
                }
            }
            _uiState.value = current.copy(
                savedMessage = if (savedPath != null) "Saved to Gallery" else "Failed to save image"
            )
        }
    }

    private fun saveImageFileToMediaStore(file: File): Uri? {
        val resolver = getApplication<Application>().contentResolver
        val filename = "TopazAI_${System.currentTimeMillis()}.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/TopazAI")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    private fun saveBitmapToMediaStore(bitmap: Bitmap): Uri? {
        val resolver = getApplication<Application>().contentResolver
        val filename = "TopazAI_${System.currentTimeMillis()}.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/TopazAI")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }
}
