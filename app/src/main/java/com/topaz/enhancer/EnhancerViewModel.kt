package com.topaz.enhancer

import android.app.Application
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.topaz.enhancer.native.NativeUpscaler
import com.topaz.enhancer.video.VideoPipeline
import com.topaz.enhancer.video.VideoUpscaleService
import com.topaz.enhancer.video.VideoJobStateHolder
import java.io.File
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
        val elapsedMs: Long
    ) : EnhancerUiState

    data class Result(
        val beforeBitmap: Bitmap,
        val afterBitmap: Bitmap,
        val fullResFilePath: String? = null,
        val isVulkan: Boolean,
        val elapsedMs: Long,
        val savedMessage: String? = null
    ) : EnhancerUiState

    data class Error(val message: String) : EnhancerUiState
}

class EnhancerViewModel(application: Application) : AndroidViewModel(application) {

    private val upscaler = NativeUpscaler()
    private val _uiState = MutableStateFlow<EnhancerUiState>(EnhancerUiState.Idle)
    val uiState: StateFlow<EnhancerUiState> = _uiState.asStateFlow()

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

    private val _selectedVideoUri = MutableStateFlow<Uri?>(null)
    val selectedVideoUri: StateFlow<Uri?> = _selectedVideoUri.asStateFlow()

    private val _videoMetadata = MutableStateFlow<VideoMetadata?>(null)
    val videoMetadata: StateFlow<VideoMetadata?> = _videoMetadata.asStateFlow()

    val videoState: StateFlow<VideoUpscaleState> = VideoJobStateHolder.state

    fun selectPreset(preset: EnhancementPreset) {
        _selectedPreset.value = preset
        _scale.value = preset.defaultScale
        if (_videoScale.value != 1) {
            _videoScale.value = preset.defaultScale
        }
        _polishStrength.value = preset.defaultPolishStrength
    }

    fun setScale(newScale: Int) {
        _scale.value = newScale
    }

    fun setVideoScale(newScale: Int) {
        _videoScale.value = newScale
    }

    fun setEnableRife(enabled: Boolean) {
        _enableRife.value = enabled
    }

    fun setSceneCutGuard(enabled: Boolean) {
        _sceneCutGuard.value = enabled
    }

    fun setPolishStrength(strength: Float) {
        _polishStrength.value = strength.coerceIn(0f, 1f)
    }

    fun selectVideo(uri: Uri) {
        _selectedVideoUri.value = uri
        VideoJobStateHolder.update(VideoUpscaleState.Idle)
        viewModelScope.launch {
            val meta = withContext(Dispatchers.IO) {
                VideoPipeline(getApplication()).extractMetadata(uri)
            }
            _videoMetadata.value = meta
        }
    }

    fun startVideoEnhancement() {
        val uri = _selectedVideoUri.value ?: return
        val preset = _selectedPreset.value
        VideoUpscaleService.start(
            context = getApplication(),
            inputUri = uri,
            modelAssetPath = preset.modelAssetPath,
            scale = _videoScale.value,
            polishStrength = _polishStrength.value,
            enableRife = _enableRife.value,
            sceneCutGuard = _sceneCutGuard.value
        )
    }

    fun cancelVideoEnhancement() {
        VideoUpscaleService.cancel(getApplication())
    }

    fun saveVideoToGallery() {
        val current = videoState.value as? VideoUpscaleState.Completed ?: return
        viewModelScope.launch {
            val savedUri = withContext(Dispatchers.IO) {
                saveVideoFileToMediaStore(File(current.outputPath))
            }
            VideoJobStateHolder.update(
                current.copy(
                    savedMessage = if (savedUri != null) "Saved to Gallery (Movies/TopazAI)" else "Failed to save video"
                )
            )
        }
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
            _uiState.value = EnhancerUiState.Processing(progress = 0, isVulkan = false, elapsedMs = 0L)

            val context = getApplication<Application>()

            val inputBitmap = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val decoded = BitmapFactory.decodeStream(stream)
                    if (decoded != null && decoded.config != Bitmap.Config.ARGB_8888) {
                        decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
                    } else {
                        decoded
                    }
                }
            }

            if (inputBitmap == null) {
                _uiState.value = EnhancerUiState.Error("Failed to decode selected image.")
                return@launch
            }

            val modelPath = _selectedPreset.value.modelAssetPath
            val initOk = withContext(Dispatchers.Default) {
                if (currentModelPath != modelPath) {
                    upscaler.nativeRelease()
                    val ok = upscaler.nativeInit(context.assets, modelPath)
                    currentModelPath = if (ok) modelPath else null
                }
                currentModelPath == modelPath
            }

            if (!initOk) {
                _uiState.value = EnhancerUiState.Error(
                    "Failed to load AI model. Run scripts/setup_deps.sh to download NCNN & model files."
                )
                return@launch
            }

            val isVulkan = upscaler.nativeIsUsingVulkan()
            _uiState.value = EnhancerUiState.Processing(
                progress = 0,
                isVulkan = isVulkan,
                elapsedMs = System.currentTimeMillis() - startTime
            )

            val timerJob = launch {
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
            val outBitmap = Bitmap.createBitmap(
                inputBitmap.width * targetScale,
                inputBitmap.height * targetScale,
                Bitmap.Config.ARGB_8888
            )

            var lastProgressEmitMs = 0L
            val resultCode = withContext(Dispatchers.Default) {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                upscaler.nativeUpscaleBitmap(inputBitmap, outBitmap, polish, targetScale) { pct ->
                    val now = System.currentTimeMillis()
                    if (now - lastProgressEmitMs >= 200L || pct >= 100) {
                        lastProgressEmitMs = now
                        val current = _uiState.value
                        if (current is EnhancerUiState.Processing) {
                            _uiState.value = current.copy(
                                progress = pct,
                                elapsedMs = now - startTime
                            )
                        }
                    }
                }
            }

            timerJob.cancel()
            val totalMs = System.currentTimeMillis() - startTime

            when (resultCode) {
                NativeUpscaler.RESULT_SUCCESS -> {
                    val (previewBefore, previewAfter, fullResPath) = withContext(Dispatchers.IO) {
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
                    _uiState.value = EnhancerUiState.Result(
                        beforeBitmap = previewBefore,
                        afterBitmap = previewAfter,
                        fullResFilePath = fullResPath,
                        isVulkan = isVulkan,
                        elapsedMs = totalMs
                    )
                }
                NativeUpscaler.RESULT_CANCELLED -> {
                    outBitmap.recycle()
                    inputBitmap.recycle()
                    _uiState.value = EnhancerUiState.Idle
                }
                else -> {
                    outBitmap.recycle()
                    inputBitmap.recycle()
                    _uiState.value = EnhancerUiState.Error("Upscaling failed (native error $resultCode).")
                }
            }
        }
    }

    fun cancelProcessing() {
        upscaler.nativeCancel()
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
