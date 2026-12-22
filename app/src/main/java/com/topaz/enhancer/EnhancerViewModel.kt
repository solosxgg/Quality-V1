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
    private var modelInitialized = false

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

            val initOk = withContext(Dispatchers.Default) {
                if (!modelInitialized) {
                    modelInitialized = upscaler.nativeInit(
                        context.assets,
                        "models/realesr-animevideov3-x4"
                    )
                }
                modelInitialized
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

            val outBitmap = Bitmap.createBitmap(
                inputBitmap.width * 4,
                inputBitmap.height * 4,
                Bitmap.Config.ARGB_8888
            )

            val resultCode = withContext(Dispatchers.Default) {
                upscaler.nativeUpscaleBitmap(inputBitmap, outBitmap) { pct ->
                    val current = _uiState.value
                    if (current is EnhancerUiState.Processing) {
                        _uiState.value = current.copy(
                            progress = pct,
                            elapsedMs = System.currentTimeMillis() - startTime
                        )
                    }
                }
            }

            timerJob.cancel()
            val totalMs = System.currentTimeMillis() - startTime

            when (resultCode) {
                NativeUpscaler.RESULT_SUCCESS -> {
                    _uiState.value = EnhancerUiState.Result(
                        beforeBitmap = inputBitmap,
                        afterBitmap = outBitmap,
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

    fun saveToGallery() {
        val current = _uiState.value as? EnhancerUiState.Result ?: return
        viewModelScope.launch {
            val savedPath = withContext(Dispatchers.IO) {
                saveBitmapToMediaStore(current.afterBitmap)
            }
            _uiState.value = current.copy(
                savedMessage = if (savedPath != null) "Saved to Gallery" else "Failed to save image"
            )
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
