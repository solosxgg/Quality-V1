package com.topaz.enhancer

import android.app.Application
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface EnhancerUiState {
    data object Idle : EnhancerUiState
    data class Processing(
        val progress: Int,
        val isVulkan: Boolean,
        val elapsedMs: Long,
        val stageLabel: String = "Upscaling photo..."
    ) : EnhancerUiState

    data class Result(
        val beforeBitmap: Bitmap,
        val afterBitmap: Bitmap,
        val fullResFilePath: String? = null,
        val isVulkan: Boolean,
        val elapsedMs: Long,
        val savedMessage: String? = null,
        val scaleUsed: Int = 4,
        val facesRestored: Int = 0
    ) : EnhancerUiState

    data class Error(val message: String) : EnhancerUiState
}

class EnhancerViewModel(application: Application) : AndroidViewModel(application) {

    private val upscaler = NativeUpscaler()
    private val modelManager = ModelManager(application)
    private val faceRecoveryPipeline = FaceRecoveryPipeline()

    private val _uiState = MutableStateFlow<EnhancerUiState>(EnhancerUiState.Idle)
    val uiState: StateFlow<EnhancerUiState> = _uiState.asStateFlow()

    val downloadableModels: StateFlow<List<DownloadableModelState>> = modelManager.models

    private val _showModelsSheet = MutableStateFlow(false)
    val showModelsSheet: StateFlow<Boolean> = _showModelsSheet.asStateFlow()

    private var upscaleJob: Job? = null
    private var currentModelPath: String? = null

    private val _selectedPreset = MutableStateFlow(EnhancementPreset.TOPAZ_CRISP)
    val selectedPreset: StateFlow<EnhancementPreset> = _selectedPreset.asStateFlow()

    private val _scale = MutableStateFlow(EnhancementPreset.TOPAZ_CRISP.defaultScale)
    val scale: StateFlow<Int> = _scale.asStateFlow()

    private val _videoScale = MutableStateFlow(EnhancementPreset.TOPAZ_CRISP.defaultScale)
    val videoScale: StateFlow<Int> = _videoScale.asStateFlow()

    private val _enableRife = MutableStateFlow(false)
    val enableRife: StateFlow<Boolean> = _enableRife.asStateFlow()

    private val _sceneCutGuard = MutableStateFlow(true)
    val sceneCutGuard: StateFlow<Boolean> = _sceneCutGuard.asStateFlow()

    private val _polishStrength = MutableStateFlow(EnhancementPreset.TOPAZ_CRISP.defaultPolishStrength)
    val polishStrength: StateFlow<Float> = _polishStrength.asStateFlow()

    private val _enableFaceRecovery = MutableStateFlow(false)
    val enableFaceRecovery: StateFlow<Boolean> = _enableFaceRecovery.asStateFlow()

    private val _faceStrength = MutableStateFlow(0.75f)
    val faceStrength: StateFlow<Float> = _faceStrength.asStateFlow()

    // Phase 6: Pro Export Settings, Video Face Recovery, Thermal Guard & Batch Queue
    private val _videoCodec = MutableStateFlow(VideoCodecOption.H264)
    val videoCodec: StateFlow<VideoCodecOption> = _videoCodec.asStateFlow()

    private val _isHevcSupported = MutableStateFlow(true)
    val isHevcSupported: StateFlow<Boolean> = _isHevcSupported.asStateFlow()

    private val _hevcFallbackNotice = MutableStateFlow<String?>(null)
    val hevcFallbackNotice: StateFlow<String?> = _hevcFallbackNotice.asStateFlow()

    private val _bitrateTier = MutableStateFlow(BitrateTier.HIGH)
    val bitrateTier: StateFlow<BitrateTier> = _bitrateTier.asStateFlow()

    private val _enableVideoFaceRecovery = MutableStateFlow(false)
    val enableVideoFaceRecovery: StateFlow<Boolean> = _enableVideoFaceRecovery.asStateFlow()

    private val _videoFaceStrength = MutableStateFlow(0.70f)
    val videoFaceStrength: StateFlow<Float> = _videoFaceStrength.asStateFlow()

    private val _thermalAutoPause = MutableStateFlow(true)
    val thermalAutoPause: StateFlow<Boolean> = _thermalAutoPause.asStateFlow()

    private val _selectedVideoUri = MutableStateFlow<Uri?>(null)
    val selectedVideoUri: StateFlow<Uri?> = _selectedVideoUri.asStateFlow()

    private val _selectedVideoName = MutableStateFlow<String?>(null)
    val selectedVideoName: StateFlow<String?> = _selectedVideoName.asStateFlow()

    private val _videoMetadata = MutableStateFlow<VideoMetadata?>(null)
    val videoMetadata: StateFlow<VideoMetadata?> = _videoMetadata.asStateFlow()

    private val _projectedExportPlan = MutableStateFlow<ResolvedEncoderPlan?>(null)
    val projectedExportPlan: StateFlow<ResolvedEncoderPlan?> = _projectedExportPlan.asStateFlow()

    private val _previewQueueItemId = MutableStateFlow<String?>(null)
    val previewQueueItemId: StateFlow<String?> = _previewQueueItemId.asStateFlow()

    val videoState: StateFlow<VideoUpscaleState> = VideoJobStateHolder.state
    val videoQueue: StateFlow<List<VideoQueueItem>> = VideoJobStateHolder.queue

    init {
        VideoJobStateHolder.init(application)
        viewModelScope.launch(Dispatchers.IO) {
            _isHevcSupported.value = VideoEncoderHelper.isHevcHardwareSupported()
        }
    }

    fun selectPreset(preset: EnhancementPreset) {
        _selectedPreset.value = preset
        _scale.value = preset.defaultScale
        if (_videoScale.value != 1) {
            _videoScale.value = preset.defaultScale
        }
        _polishStrength.value = preset.defaultPolishStrength
        recomputeProjectedExportPlan()
    }

    fun setScale(newScale: Int) {
        _scale.value = newScale
    }

    fun setVideoScale(newScale: Int) {
        _videoScale.value = newScale
        recomputeProjectedExportPlan()
    }

    fun setEnableRife(enabled: Boolean) {
        _enableRife.value = enabled
        recomputeProjectedExportPlan()
    }

    fun setSceneCutGuard(enabled: Boolean) {
        _sceneCutGuard.value = enabled
    }

    fun setPolishStrength(strength: Float) {
        _polishStrength.value = strength.coerceIn(0f, 1f)
    }

    fun setEnableFaceRecovery(enabled: Boolean) {
        if (enabled && !modelManager.isGfpganInstalled()) {
            _enableFaceRecovery.value = true
            _showModelsSheet.value = true
        } else {
            _enableFaceRecovery.value = enabled
        }
    }

    fun setFaceStrength(strength: Float) {
        _faceStrength.value = strength.coerceIn(0f, 1f)
    }

    fun setVideoCodec(codec: VideoCodecOption) {
        if (codec == VideoCodecOption.H265 && !_isHevcSupported.value) {
            _videoCodec.value = VideoCodecOption.H264
            _hevcFallbackNotice.value = "HEVC hardware encoder unavailable on this device — fell back to H.264"
        } else {
            _videoCodec.value = codec
            _hevcFallbackNotice.value = null
        }
        recomputeProjectedExportPlan()
    }

    fun setBitrateTier(tier: BitrateTier) {
        _bitrateTier.value = tier
        recomputeProjectedExportPlan()
    }

    fun setEnableVideoFaceRecovery(enabled: Boolean) {
        if (enabled && !modelManager.isGfpganInstalled()) {
            _enableVideoFaceRecovery.value = true
            _showModelsSheet.value = true
        } else {
            _enableVideoFaceRecovery.value = enabled
        }
    }

    fun setVideoFaceStrength(strength: Float) {
        _videoFaceStrength.value = strength.coerceIn(0f, 1f)
    }

    fun setThermalAutoPause(enabled: Boolean) {
        _thermalAutoPause.value = enabled
    }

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

    fun selectVideo(uri: Uri) {
        takeReadPermissionSafe(uri)
        _selectedVideoUri.value = uri
        if (videoState.value !is VideoUpscaleState.Processing) {
            VideoJobStateHolder.update(VideoUpscaleState.Idle)
        }
        viewModelScope.launch {
            val (meta, displayName) = withContext(Dispatchers.IO) {
                val m = VideoPipeline(getApplication()).extractMetadata(uri)
                val name = resolveDisplayName(uri)
                m to name
            }
            _videoMetadata.value = meta
            _selectedVideoName.value = displayName
            recomputeProjectedExportPlan()
        }
    }

    private fun recomputeProjectedExportPlan() {
        val meta = _videoMetadata.value ?: run {
            _projectedExportPlan.value = null
            return
        }
        val scale = _videoScale.value
        val outFps = if (_enableRife.value) meta.fps * 2f else meta.fps
        val codec = _videoCodec.value
        val tier = _bitrateTier.value

        viewModelScope.launch(Dispatchers.IO) {
            val plan = VideoEncoderHelper.resolveEncoderPlan(
                codedWidth = meta.codedWidth.coerceAtLeast(2),
                codedHeight = meta.codedHeight.coerceAtLeast(2),
                rotation = meta.rotation,
                scale = scale,
                fps = outFps,
                durationMs = meta.durationMs,
                requestedCodec = codec,
                bitrateTier = tier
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
            // Also show the first video in metadata preview if none selected yet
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
        val preset = _selectedPreset.value
        val name = resolveDisplayName(uri) ?: fallbackName
        val effectiveCodec = if (_videoCodec.value == VideoCodecOption.H265 && !_isHevcSupported.value) {
            VideoCodecOption.H264
        } else {
            _videoCodec.value
        }
        return VideoQueueItem(
            id = UUID.randomUUID().toString().substring(0, 8),
            inputUriString = uri.toString(),
            fileName = name,
            modelAssetPath = preset.modelAssetPath,
            presetName = preset.displayName,
            scale = _videoScale.value,
            polishStrength = _polishStrength.value,
            enableRife = _enableRife.value,
            sceneCutGuard = _sceneCutGuard.value,
            enableFaceRecovery = _enableVideoFaceRecovery.value,
            faceStrength = _videoFaceStrength.value,
            codec = effectiveCodec,
            bitrateTier = _bitrateTier.value,
            thermalAutoPause = _thermalAutoPause.value
        )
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

    fun processImage(uri: Uri) {
        upscaleJob?.cancel()
        upscaleJob = viewModelScope.launch {
            val startTime = System.currentTimeMillis()
            _uiState.value = EnhancerUiState.Processing(
                progress = 0,
                isVulkan = false,
                elapsedMs = 0L,
                stageLabel = "Upscaling photo..."
            )

            val context = getApplication<Application>()
            var cleanupInputBitmap: Bitmap? = null
            var cleanupOutBitmap: Bitmap? = null
            var timerJob: Job? = null

            try {
                val decodedInput = withContext(Dispatchers.IO) {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val decoded = BitmapFactory.decodeStream(stream)
                        if (decoded != null && decoded.config != Bitmap.Config.ARGB_8888) {
                            decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
                        } else {
                            decoded
                        }
                    }
                }

                if (decodedInput == null) {
                    _uiState.value = EnhancerUiState.Error("Failed to decode selected image.")
                    return@launch
                }

                val inputBitmap: Bitmap = decodedInput
                cleanupInputBitmap = inputBitmap

                val modelPath = _selectedPreset.value.modelAssetPath
                val initOk = withContext(Dispatchers.IO) {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    if (currentModelPath != modelPath) {
                        upscaler.nativeRelease()
                        val ok = upscaler.nativeInit(context.assets, modelPath)
                        currentModelPath = if (ok) modelPath else null
                    }
                    currentModelPath == modelPath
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
                val gfpganPaths = if (_enableFaceRecovery.value) modelManager.getGfpganModelPaths() else null
                val runFaceRecovery = gfpganPaths != null

                _uiState.value = EnhancerUiState.Processing(
                    progress = 0,
                    isVulkan = isVulkan,
                    elapsedMs = System.currentTimeMillis() - startTime,
                    stageLabel = "Upscaling photo..."
                )

                timerJob = launch {
                    while (isActive) {
                        delay(200)
                        val current = _uiState.value
                        if (current is EnhancerUiState.Processing) {
                            _uiState.value = current.copy(
                                elapsedMs = System.currentTimeMillis() - startTime
                            )
                        }
                    }
                }

                val targetScale = _scale.value
                val polish = _polishStrength.value
                val faceStrength = _faceStrength.value

                val outBitmap: Bitmap = Bitmap.createBitmap(
                    inputBitmap.width * targetScale,
                    inputBitmap.height * targetScale,
                    Bitmap.Config.ARGB_8888
                )
                cleanupOutBitmap = outBitmap

                val upscaleWeight = if (runFaceRecovery) 0.70f else 1.0f
                val upscalePolish = if (runFaceRecovery) 0f else polish
                var lastProgressEmitMs = 0L

                val resultCode = withContext(Dispatchers.IO) {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    upscaler.nativeUpscaleBitmap(inputBitmap, outBitmap, upscalePolish, targetScale) { pct ->
                        val now = System.currentTimeMillis()
                        if (now - lastProgressEmitMs >= 200L || pct >= 100) {
                            lastProgressEmitMs = now
                            val weightedPct = (pct * upscaleWeight).toInt().coerceIn(0, 100)
                            val current = _uiState.value
                            if (current is EnhancerUiState.Processing) {
                                _uiState.value = current.copy(
                                    progress = weightedPct,
                                    elapsedMs = now - startTime,
                                    stageLabel = "Upscaling photo..."
                                )
                            }
                        }
                    }
                }

                if (resultCode == NativeUpscaler.RESULT_CANCELLED) {
                    timerJob.cancel()
                    outBitmap.recycle()
                    inputBitmap.recycle()
                    cleanupOutBitmap = null
                    cleanupInputBitmap = null
                    _uiState.value = EnhancerUiState.Idle
                    return@launch
                }
                if (resultCode != NativeUpscaler.RESULT_SUCCESS) {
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
                    _uiState.value = EnhancerUiState.Processing(
                        progress = 72,
                        isVulkan = isVulkan,
                        elapsedMs = System.currentTimeMillis() - startTime,
                        stageLabel = "Detecting faces..."
                    )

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
                            _uiState.value = EnhancerUiState.Processing(
                                progress = pct,
                                isVulkan = isVulkan,
                                elapsedMs = System.currentTimeMillis() - startTime,
                                stageLabel = "Restoring face $faceIdx / $totalFaces..."
                            )
                        }
                    }
                    facesRestoredCount = faceResult.facesRestored

                    if (polish > 0.001f) {
                        _uiState.value = EnhancerUiState.Processing(
                            progress = 96,
                            isVulkan = isVulkan,
                            elapsedMs = System.currentTimeMillis() - startTime,
                            stageLabel = "Applying Topaz polish..."
                        )
                        withContext(Dispatchers.IO) {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                            upscaler.nativePolishBitmap(outBitmap, polish)
                        }
                    }
                }

                timerJob.cancel()
                val totalMs = System.currentTimeMillis() - startTime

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

                // Ownership transferred to Result previews
                cleanupInputBitmap = null
                cleanupOutBitmap = null

                _uiState.value = EnhancerUiState.Result(
                    beforeBitmap = previewBefore,
                    afterBitmap = previewAfter,
                    fullResFilePath = fullResPath,
                    isVulkan = isVulkan,
                    elapsedMs = totalMs,
                    scaleUsed = targetScale,
                    facesRestored = facesRestoredCount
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

    override fun onCleared() {
        super.onCleared()
        upscaler.nativeRelease()
    }
}
