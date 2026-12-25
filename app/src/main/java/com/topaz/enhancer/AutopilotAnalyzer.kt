package com.topaz.enhancer

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

data class AutopilotRecommendation(
    val recommendedMode: EnhancementPreset,
    val modelAssetPath: String,
    val recommendedScale: Int,
    val params: TopazParams,
    val enableFaceRecovery: Boolean,
    val faceStrength: Float,
    val facesDetected: Int,
    val badgeText: String,
    val detectedFps: Float = 0f
)

object AutopilotAnalyzer {

    private const val STATS_MAX_EDGE = 280
    private const val FACE_MAX_EDGE = 640
    private const val LOW_RES_FACE_WIDTH_PX = 160f

    suspend fun analyzeVideo(
        context: Context,
        uri: Uri,
        metadata: VideoMetadata?
    ): AutopilotRecommendation? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        var frame: Bitmap? = null
        try {
            retriever.setDataSource(context, uri)
            val durationMs = metadata?.durationMs
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?: 0L
            val targetUs = if (durationMs > 500L) durationMs * 200L else 0L
            frame = retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            val safeFrame = frame ?: return@withContext null
            val origW = metadata?.width?.takeIf { it > 0 } ?: safeFrame.width
            val origH = metadata?.height?.takeIf { it > 0 } ?: safeFrame.height
            val detectedFps = metadata?.fps?.takeIf { it > 0f }
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
                ?: 0f
            analyzeBitmapInternal(
                bitmap = safeFrame,
                origWidth = origW,
                origHeight = origH,
                isVideo = true
            ).copy(detectedFps = detectedFps)
        } catch (_: Exception) {
            null
        } finally {
            try {
                frame?.recycle()
            } catch (_: Exception) {
            }
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    suspend fun analyzeBitmap(
        bitmap: Bitmap,
        isVideo: Boolean = false
    ): AutopilotRecommendation = withContext(Dispatchers.IO) {
        analyzeBitmapInternal(
            bitmap = bitmap,
            origWidth = bitmap.width,
            origHeight = bitmap.height,
            isVideo = isVideo
        )
    }

    private suspend fun analyzeBitmapInternal(
        bitmap: Bitmap,
        origWidth: Int,
        origHeight: Int,
        isVideo: Boolean
    ): AutopilotRecommendation {
        val statsBitmap = downsampleForAnalysis(bitmap, STATS_MAX_EDGE)
        val metrics = try {
            computeImageMetrics(statsBitmap)
        } finally {
            if (statsBitmap !== bitmap) statsBitmap.recycle()
        }

        val faceWidthsOrig = detectFaceWidthsOrigFast(bitmap, origWidth)
        val faceCount = faceWidthsOrig.size
        val hasLowResFace = faceWidthsOrig.any { it < LOW_RES_FACE_WIDTH_PX }

        val shortEdge = min(origWidth, origHeight)
        val longEdge = max(origWidth, origHeight)
        val isLowRes = shortEdge <= 540 || longEdge <= 960
        val isAlready4k = shortEdge >= 2000 || longEdge >= 3600
        val isHdOrHigher = shortEdge >= 1000 || longEdge >= 1800

        val isNoisy = metrics.noiseLevel >= 9.5f
        val isSoft = metrics.laplacianMean < 8.5f
        val isVerySharpFlat = metrics.flatFraction >= 0.58f && metrics.laplacianMean >= 12.0f && !isNoisy

        val targetMode: EnhancementPreset = when {
            faceCount > 0 -> EnhancementPreset.IRIS
            isVerySharpFlat -> EnhancementPreset.GAIA
            isVideo && isHdOrHigher -> EnhancementPreset.THEIA
            else -> EnhancementPreset.PROTEUS
        }

        // Autopilot ALWAYS uses a Fast Compact GPU model (~2.4 MB), never slow 64 MB x4plus
        val fastModelPath = if (targetMode == EnhancementPreset.GAIA) {
            ModelAssets.MODEL_ANIME_V3
        } else {
            ModelAssets.MODEL_GENERAL_V3
        }

        val recScale = when {
            isVideo && isAlready4k -> 1
            isHdOrHigher -> 2
            else -> 4
        }

        val base = targetMode.defaultParams
        val denoiseAdj = when {
            metrics.noiseLevel >= 14f -> 0.25f
            metrics.noiseLevel >= 9.5f -> 0.12f
            metrics.noiseLevel < 4.0f -> -0.10f
            else -> 0f
        }
        val sharpenAdj = when {
            isSoft && !isNoisy -> 0.10f
            isNoisy -> -0.08f
            else -> 0f
        }
        val detailAdj = if (isSoft && !isNoisy) 0.08f else 0f

        val tunedParams = TopazParams(
            sharpen = (base.sharpen + sharpenAdj).coerceIn(0.20f, 0.90f),
            recoverDetail = (base.recoverDetail + detailAdj).coerceIn(0.15f, 0.85f),
            denoise = (base.denoise + denoiseAdj).coerceIn(0.05f, 0.80f),
            antiHalo = base.antiHalo,
            filmGrain = base.filmGrain,
            originalMix = if (isLowRes) (base.originalMix - 0.05f).coerceAtLeast(0.05f) else base.originalMix
        )

        // Only auto-enable GFPGAN when a detected face is actually small/low-res (< 160px wide)
        val enableFaces = hasLowResFace
        val faceStrength = if (enableFaces) {
            if (isLowRes) 0.80f else 0.72f
        } else {
            0.75f
        }

        val findings = mutableListOf<String>()
        when {
            isLowRes -> findings += "Low-res"
            isAlready4k -> findings += "4K"
            isHdOrHigher -> findings += "HD"
        }
        if (isNoisy) findings += "Noisy" else if (isSoft) findings += "Soft"
        if (faceCount > 0) {
            findings += if (hasLowResFace) {
                if (faceCount == 1) "Low-res face" else "$faceCount faces (GFPGAN)"
            } else {
                "HD Portrait"
            }
        }
        if (findings.isEmpty()) findings += "Clean detail"

        val modeLabel = when (targetMode) {
            EnhancementPreset.IRIS -> "Iris Fast"
            EnhancementPreset.GAIA -> "Gaia Anime/Edit"
            EnhancementPreset.THEIA -> "Theia Fast 4K"
            else -> "Proteus Fast"
        }

        return AutopilotRecommendation(
            recommendedMode = targetMode,
            modelAssetPath = fastModelPath,
            recommendedScale = recScale,
            params = tunedParams,
            enableFaceRecovery = enableFaces,
            faceStrength = faceStrength,
            facesDetected = faceCount,
            badgeText = "Autopilot: ${findings.joinToString(" + ")} → $modeLabel (${recScale}x)"
        )
    }

    private data class ImageMetrics(
        val laplacianMean: Float,
        val noiseLevel: Float,
        val flatFraction: Float
    )

    private fun computeImageMetrics(bitmap: Bitmap): ImageMetrics {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 4 || h < 4) return ImageMetrics(10f, 5f, 0.2f)

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val luma = FloatArray(w * h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            luma[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
        }

        var lapSum = 0.0
        var flatCount = 0
        var flatNoiseSum = 0.0
        var totalSamples = 0

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                val c = luma[idx]
                val l = luma[idx - 1]
                val r = luma[idx + 1]
                val u = luma[idx - w]
                val d = luma[idx + w]

                val lap = abs(4f * c - l - r - u - d)
                lapSum += lap
                totalSamples++

                val grad = max(abs(r - l), abs(d - u))
                if (grad < 8.0f) {
                    val localAvg = (l + r + u + d) * 0.25f
                    flatNoiseSum += abs(c - localAvg)
                    flatCount++
                }
            }
        }

        val count = max(1, totalSamples)
        val lapMean = (lapSum / count).toFloat()
        val flatFrac = flatCount.toFloat() / count.toFloat()
        val noise = if (flatCount > 16) (flatNoiseSum / flatCount).toFloat() * 1.6f else lapMean * 0.35f
        return ImageMetrics(laplacianMean = lapMean, noiseLevel = noise, flatFraction = flatFrac)
    }

    private suspend fun detectFaceWidthsOrigFast(sourceBitmap: Bitmap, origWidth: Int): List<Float> {
        val detBitmap = downsampleForAnalysis(sourceBitmap, FACE_MAX_EDGE)
        val scaleToOrig = if (detBitmap.width > 0) {
            origWidth.coerceAtLeast(1).toFloat() / detBitmap.width.toFloat()
        } else {
            1f
        }
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setMinFaceSize(0.05f)
            .build()
        val detector = FaceDetection.getClient(options)
        return try {
            val inputImage = InputImage.fromBitmap(detBitmap, 0)
            val faces: List<Face> = detector.process(inputImage).awaitTaskFast()
            faces.map { it.boundingBox.width() * scaleToOrig }
        } catch (_: Exception) {
            emptyList()
        } finally {
            detector.close()
            if (detBitmap !== sourceBitmap) {
                detBitmap.recycle()
            }
        }
    }

    private fun downsampleForAnalysis(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = max(w, h)
        if (longest <= maxEdge) return bitmap
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val nw = (w * ratio).roundToInt().coerceAtLeast(1)
        val nh = (h * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, nw, nh, true)
    }

    private suspend fun <T> Task<T>.awaitTaskFast(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { exc ->
            if (cont.isActive) cont.resumeWithException(exc)
        }
        addOnCanceledListener {
            cont.cancel()
        }
    }
}
