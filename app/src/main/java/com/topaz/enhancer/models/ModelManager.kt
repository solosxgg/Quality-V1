package com.topaz.enhancer.models

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ModelDownloadStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    INSTALLED,
    ERROR
}

data class BuiltInModelInfo(
    val name: String,
    val subtitle: String,
    val sizeLabel: String
)

data class DownloadableModelSpec(
    val id: String,
    val displayName: String,
    val description: String,
    val paramFileName: String,
    val binFileName: String,
    val paramUrl: String,
    val binUrl: String,
    val expectedParamBytes: Long,
    val expectedBinBytes: Long
) {
    val expectedTotalBytes: Long get() = expectedParamBytes + expectedBinBytes
}

data class DownloadableModelState(
    val spec: DownloadableModelSpec,
    val status: ModelDownloadStatus,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = spec.expectedTotalBytes,
    val installedSizeBytes: Long = 0L,
    val errorMessage: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

class ModelManager(context: Context) {

    companion object {
        const val GFPGAN_MODEL_ID = "gfpgan_v1_4"

        val BUILT_IN_MODELS = listOf(
            BuiltInModelInfo(
                name = "Real-ESRGAN General v3",
                subtitle = "Fast Photo 4K compact upscaler (NCNN-Vulkan, ~2.4 MB)",
                sizeLabel = "Bundled"
            ),
            BuiltInModelInfo(
                name = "Real-ESRGAN AnimeVideo v3",
                subtitle = "Fast 2x/4x anime & edit upscaler (NCNN-Vulkan)",
                sizeLabel = "Bundled"
            ),
            BuiltInModelInfo(
                name = "Real-ESRGAN x4plus (Slow)",
                subtitle = "Opt-in heavy 64 MB model (2–5 min on mobile)",
                sizeLabel = "Bundled"
            ),
            BuiltInModelInfo(
                name = "RIFE v4.6 Flownet",
                subtitle = "Video frame interpolation (NCNN-Vulkan)",
                sizeLabel = "Bundled"
            )
        )

        val DOWNLOADABLE_SPECS = listOf(
            DownloadableModelSpec(
                id = GFPGAN_MODEL_ID,
                displayName = "GFPGAN v1.4 Face Recovery",
                description = "Offline neural face restoration (512×512 NCNN-Vulkan)",
                paramFileName = "gfpganv1_clean_model.ncnn.param",
                binFileName = "gfpganv1_clean_model.ncnn.bin",
                paramUrl = "https://github.com/XdpAreKid/GFPGAN-ncnn/releases/download/gfpgan_v1.4/gfpganv1_clean_model.ncnn.param",
                binUrl = "https://github.com/XdpAreKid/GFPGAN-ncnn/releases/download/gfpgan_v1.4/gfpganv1_clean_model.ncnn.bin",
                expectedParamBytes = 49_525L,
                expectedBinBytes = 340_153_376L
            )
        )
    }

    private val modelsDir = File(context.applicationContext.filesDir, "models").apply {
        if (!exists()) mkdirs()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val _models = MutableStateFlow<List<DownloadableModelState>>(emptyList())
    val models: StateFlow<List<DownloadableModelState>> = _models.asStateFlow()

    init {
        refreshStatus()
    }

    fun refreshStatus() {
        _models.value = DOWNLOADABLE_SPECS.map { spec ->
            val current = _models.value.firstOrNull { it.spec.id == spec.id }
            if (current != null && activeJobs[spec.id]?.isActive == true) {
                current
            } else {
                buildDiskState(spec)
            }
        }
    }

    private fun buildDiskState(spec: DownloadableModelSpec): DownloadableModelState {
        val paramFile = File(modelsDir, spec.paramFileName)
        val binFile = File(modelsDir, spec.binFileName)
        val isInstalled = paramFile.exists() && paramFile.length() > 0L &&
            binFile.exists() && binFile.length() > 1_000_000L
        val installedBytes = if (isInstalled) paramFile.length() + binFile.length() else 0L
        return DownloadableModelState(
            spec = spec,
            status = if (isInstalled) ModelDownloadStatus.INSTALLED else ModelDownloadStatus.NOT_INSTALLED,
            downloadedBytes = installedBytes,
            totalBytes = if (installedBytes > 0L) installedBytes else spec.expectedTotalBytes,
            installedSizeBytes = installedBytes,
            errorMessage = null
        )
    }

    fun isGfpganInstalled(): Boolean = getGfpganModelPaths() != null

    fun getGfpganModelPaths(): Pair<String, String>? {
        val spec = DOWNLOADABLE_SPECS.first { it.id == GFPGAN_MODEL_ID }
        val paramFile = File(modelsDir, spec.paramFileName)
        val binFile = File(modelsDir, spec.binFileName)
        if (!paramFile.exists() || paramFile.length() <= 0L) return null
        if (!binFile.exists() || binFile.length() <= 1_000_000L) return null
        return paramFile.absolutePath to binFile.absolutePath
    }

    fun downloadModel(modelId: String) {
        val spec = DOWNLOADABLE_SPECS.firstOrNull { it.id == modelId } ?: return
        if (activeJobs[modelId]?.isActive == true) return

        val job = scope.launch {
            if (!modelsDir.exists()) modelsDir.mkdirs()

            val paramTarget = File(modelsDir, spec.paramFileName)
            val binTarget = File(modelsDir, spec.binFileName)
            val paramTmp = File(modelsDir, "${spec.paramFileName}.tmp")
            val binTmp = File(modelsDir, "${spec.binFileName}.tmp")

            var totalBytes = spec.expectedTotalBytes
            updateState(
                DownloadableModelState(
                    spec = spec,
                    status = ModelDownloadStatus.DOWNLOADING,
                    downloadedBytes = 0L,
                    totalBytes = totalBytes
                )
            )

            try {
                paramTmp.delete()
                binTmp.delete()

                val paramSize = downloadFileToTmp(
                    url = spec.paramUrl,
                    tmpFile = paramTmp,
                    onBytesProgress = { downloaded, contentLen ->
                        val knownParam = if (contentLen > 0L) contentLen else spec.expectedParamBytes
                        totalBytes = knownParam + spec.expectedBinBytes
                        updateDownloadProgress(spec, downloaded, totalBytes)
                    }
                )

                var lastBinReportMs = 0L
                val binSize = downloadFileToTmp(
                    url = spec.binUrl,
                    tmpFile = binTmp,
                    onBytesProgress = { downloaded, contentLen ->
                        val knownBin = if (contentLen > 0L) contentLen else spec.expectedBinBytes
                        totalBytes = paramSize + knownBin
                        val now = System.currentTimeMillis()
                        if (now - lastBinReportMs >= 100L || downloaded >= knownBin) {
                            lastBinReportMs = now
                            updateDownloadProgress(spec, paramSize + downloaded, totalBytes)
                        }
                    }
                )

                // Atomically commit both files only after both downloads succeed completely
                if (paramTarget.exists()) paramTarget.delete()
                if (binTarget.exists()) binTarget.delete()

                if (!paramTmp.renameTo(paramTarget)) {
                    paramTmp.copyTo(paramTarget, overwrite = true)
                    paramTmp.delete()
                }
                if (!binTmp.renameTo(binTarget)) {
                    binTmp.copyTo(binTarget, overwrite = true)
                    binTmp.delete()
                }

                val installedBytes = paramSize + binSize
                updateState(
                    DownloadableModelState(
                        spec = spec,
                        status = ModelDownloadStatus.INSTALLED,
                        downloadedBytes = installedBytes,
                        totalBytes = installedBytes,
                        installedSizeBytes = installedBytes
                    )
                )
            } catch (_: CancellationException) {
                paramTmp.delete()
                binTmp.delete()
                updateState(buildDiskState(spec))
            } catch (e: Exception) {
                paramTmp.delete()
                binTmp.delete()
                updateState(
                    DownloadableModelState(
                        spec = spec,
                        status = ModelDownloadStatus.ERROR,
                        downloadedBytes = 0L,
                        totalBytes = spec.expectedTotalBytes,
                        errorMessage = e.message ?: "Download failed"
                    )
                )
            } finally {
                activeJobs.remove(modelId)
            }
        }

        activeJobs[modelId] = job
    }

    fun cancelDownload(modelId: String) {
        activeJobs.remove(modelId)?.cancel()
        val spec = DOWNLOADABLE_SPECS.firstOrNull { it.id == modelId } ?: return
        File(modelsDir, "${spec.paramFileName}.tmp").delete()
        File(modelsDir, "${spec.binFileName}.tmp").delete()
        updateState(buildDiskState(spec))
    }

    fun deleteModel(modelId: String) {
        activeJobs.remove(modelId)?.cancel()
        val spec = DOWNLOADABLE_SPECS.firstOrNull { it.id == modelId } ?: return
        File(modelsDir, spec.paramFileName).delete()
        File(modelsDir, spec.binFileName).delete()
        File(modelsDir, "${spec.paramFileName}.tmp").delete()
        File(modelsDir, "${spec.binFileName}.tmp").delete()
        updateState(buildDiskState(spec))
    }

    private fun updateDownloadProgress(
        spec: DownloadableModelSpec,
        downloadedBytes: Long,
        totalBytes: Long
    ) {
        updateState(
            DownloadableModelState(
                spec = spec,
                status = ModelDownloadStatus.DOWNLOADING,
                downloadedBytes = downloadedBytes,
                totalBytes = totalBytes.coerceAtLeast(downloadedBytes)
            )
        )
    }

    private fun updateState(updated: DownloadableModelState) {
        _models.value = _models.value.map { existing ->
            if (existing.spec.id == updated.spec.id) updated else existing
        }
    }

    private suspend fun downloadFileToTmp(
        url: String,
        tmpFile: File,
        onBytesProgress: (downloaded: Long, contentLength: Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        val conn = openConnectionFollowingRedirects(url)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code while downloading ${tmpFile.name}")
            }

            val contentLength = conn.contentLengthLong
            var downloaded = 0L
            val buffer = ByteArray(64 * 1024)

            conn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        onBytesProgress(downloaded, contentLength)
                    }
                    output.fd.sync()
                }
            }

            if (contentLength > 0L && downloaded != contentLength) {
                throw IOException("Incomplete download ($downloaded / $contentLength bytes)")
            }
            if (downloaded <= 0L) {
                throw IOException("Downloaded file is empty")
            }
            downloaded
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnectionFollowingRedirects(startUrl: String): HttpURLConnection {
        var currentUrl = startUrl
        repeat(8) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 30_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "TopazAIEnhancer/1.0")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect without Location header (HTTP $code)")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Too many redirects while downloading model")
    }
}
