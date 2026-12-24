package com.topaz.enhancer.face

import android.graphics.Bitmap
import android.graphics.RectF
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.topaz.enhancer.native.NativeFaceRestorer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

data class FaceRecoveryResult(
    val facesDetected: Int,
    val facesRestored: Int,
    val usedVulkan: Boolean
)

class FaceRecoveryPipeline {

    companion object {
        private const val DETECTION_MAX_EDGE = 1280
        private const val CROP_EXPANSION_FACTOR = 1.7f
        private const val MIN_CROP_SIZE_PX = 16
        private const val FEATHER_INNER_RADIUS = 0.55f
        private const val FEATHER_OUTER_RADIUS = 0.96f
    }

    suspend fun restoreFaces(
        upscaledBitmap: Bitmap,
        paramPath: String,
        binPath: String,
        faceStrength: Float,
        onFaceProgress: (faceIndex: Int, totalFaces: Int) -> Unit
    ): FaceRecoveryResult = withContext(Dispatchers.IO) {
        val strength = faceStrength.coerceIn(0f, 1f)
        if (strength <= 0.001f) {
            return@withContext FaceRecoveryResult(facesDetected = 0, facesRestored = 0, usedVulkan = false)
        }

        val fullW = upscaledBitmap.width
        val fullH = upscaledBitmap.height

        // 1. Detect faces on a fast downsampled copy and map boxes back to full upscaled coordinates
        val faceBoxes = detectFaceBoxes(upscaledBitmap, fullW, fullH)
        if (faceBoxes.isEmpty()) {
            return@withContext FaceRecoveryResult(facesDetected = 0, facesRestored = 0, usedVulkan = false)
        }

        currentCoroutineContext().ensureActive()

        val restorer = NativeFaceRestorer()
        if (!restorer.initFromFile(paramPath, binPath)) {
            return@withContext FaceRecoveryResult(
                facesDetected = faceBoxes.size,
                facesRestored = 0,
                usedVulkan = false
            )
        }

        var restoredCount = 0
        val usedVulkan = restorer.isUsingVulkan()

        try {
            val totalFaces = faceBoxes.size
            for ((index, box) in faceBoxes.withIndex()) {
                currentCoroutineContext().ensureActive()
                onFaceProgress(index + 1, totalFaces)

                // 2. Expand bounding box into a ~1.7x square crop around face center, clamped to bounds
                val cx = (box.left + box.right) * 0.5f
                val cy = (box.top + box.bottom) * 0.5f
                val side = (max(box.width(), box.height()) * CROP_EXPANSION_FACTOR)
                    .roundToInt()
                    .coerceAtLeast(MIN_CROP_SIZE_PX)
                val half = side * 0.5f

                val x0 = (cx - half).roundToInt().coerceIn(0, fullW)
                val y0 = (cy - half).roundToInt().coerceIn(0, fullH)
                val x1 = (cx + half).roundToInt().coerceIn(0, fullW)
                val y1 = (cy + half).roundToInt().coerceIn(0, fullH)

                val cropW = x1 - x0
                val cropH = y1 - y0
                if (cropW < MIN_CROP_SIZE_PX || cropH < MIN_CROP_SIZE_PX) {
                    continue
                }

                // Extract ARGB ints and pack into RGBA bytes for native GFPGAN inference
                val cropPixels = IntArray(cropW * cropH)
                upscaledBitmap.getPixels(cropPixels, 0, cropW, x0, y0, cropW, cropH)

                val cropRgba = ByteArray(cropW * cropH * 4)
                for (i in cropPixels.indices) {
                    val argb = cropPixels[i]
                    val byteIdx = i * 4
                    cropRgba[byteIdx + 0] = ((argb ushr 16) and 0xFF).toByte()
                    cropRgba[byteIdx + 1] = ((argb ushr 8) and 0xFF).toByte()
                    cropRgba[byteIdx + 2] = (argb and 0xFF).toByte()
                    cropRgba[byteIdx + 3] = ((argb ushr 24) and 0xFF).toByte()
                }

                currentCoroutineContext().ensureActive()

                // 3. Run GFPGAN 512x512 face restoration
                val restoredRgba = restorer.restoreFaceRgba(cropRgba, cropW, cropH) ?: continue
                if (restoredRgba.size < cropW * cropH * 4) continue

                currentCoroutineContext().ensureActive()

                // 4. Blend restored face back with a smooth elliptical feathered cosine mask
                blendWithEllipticalFeather(
                    dstArgb = cropPixels,
                    restoredRgba = restoredRgba,
                    width = cropW,
                    height = cropH,
                    faceStrength = strength
                )

                upscaledBitmap.setPixels(cropPixels, 0, cropW, x0, y0, cropW, cropH)
                restoredCount++
            }
        } finally {
            restorer.release()
        }

        FaceRecoveryResult(
            facesDetected = faceBoxes.size,
            facesRestored = restoredCount,
            usedVulkan = usedVulkan
        )
    }

    private suspend fun detectFaceBoxes(
        sourceBitmap: Bitmap,
        fullW: Int,
        fullH: Int
    ): List<RectF> {
        val longest = max(fullW, fullH)
        val detBitmap: Bitmap
        val createdScaled: Boolean
        if (longest > DETECTION_MAX_EDGE) {
            val ratio = DETECTION_MAX_EDGE.toFloat() / longest.toFloat()
            val detW = (fullW * ratio).roundToInt().coerceAtLeast(1)
            val detH = (fullH * ratio).roundToInt().coerceAtLeast(1)
            detBitmap = Bitmap.createScaledBitmap(sourceBitmap, detW, detH, true)
            createdScaled = true
        } else {
            detBitmap = sourceBitmap
            createdScaled = false
        }

        val scaleX = fullW.toFloat() / detBitmap.width.toFloat()
        val scaleY = fullH.toFloat() / detBitmap.height.toFloat()

        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setMinFaceSize(0.05f)
            .build()
        val detector = FaceDetection.getClient(options)

        return try {
            val inputImage = InputImage.fromBitmap(detBitmap, 0)
            val faces: List<Face> = detector.process(inputImage).awaitTask()
            faces.mapNotNull { face ->
                val b = face.boundingBox
                val mapped = RectF(
                    (b.left * scaleX).coerceIn(0f, fullW.toFloat()),
                    (b.top * scaleY).coerceIn(0f, fullH.toFloat()),
                    (b.right * scaleX).coerceIn(0f, fullW.toFloat()),
                    (b.bottom * scaleY).coerceIn(0f, fullH.toFloat())
                )
                if (mapped.width() >= 8f && mapped.height() >= 8f) mapped else null
            }.sortedBy { it.left }
        } finally {
            detector.close()
            if (createdScaled) {
                detBitmap.recycle()
            }
        }
    }

    private fun blendWithEllipticalFeather(
        dstArgb: IntArray,
        restoredRgba: ByteArray,
        width: Int,
        height: Int,
        faceStrength: Float
    ) {
        val invHalfW = 2.0f / width.toFloat()
        val invHalfH = 2.0f / height.toFloat()
        val centerX = (width - 1) * 0.5f
        val centerY = (height - 1) * 0.5f
        val featherSpan = FEATHER_OUTER_RADIUS - FEATHER_INNER_RADIUS
        val pi = Math.PI.toFloat()

        for (y in 0 until height) {
            val ny = (y - centerY) * invHalfH
            val nySq = ny * ny
            val rowOffset = y * width

            for (x in 0 until width) {
                val nx = (x - centerX) * invHalfW
                val r = sqrt(nx * nx + nySq)

                if (r >= FEATHER_OUTER_RADIUS) {
                    continue
                }

                val feather = if (r <= FEATHER_INNER_RADIUS) {
                    1.0f
                } else {
                    val t = (r - FEATHER_INNER_RADIUS) / featherSpan
                    0.5f * (1.0f + cos(pi * t))
                }

                val alpha = (feather * faceStrength).coerceIn(0f, 1f)
                if (alpha <= 0.001f) continue

                val idx = rowOffset + x
                val byteIdx = idx * 4

                val orig = dstArgb[idx]
                val origA = (orig ushr 24) and 0xFF
                val origR = (orig ushr 16) and 0xFF
                val origG = (orig ushr 8) and 0xFF
                val origB = orig and 0xFF

                val restR = restoredRgba[byteIdx + 0].toInt() and 0xFF
                val restG = restoredRgba[byteIdx + 1].toInt() and 0xFF
                val restB = restoredRgba[byteIdx + 2].toInt() and 0xFF

                val outR = (origR + (restR - origR) * alpha).roundToInt().coerceIn(0, 255)
                val outG = (origG + (restG - origG) * alpha).roundToInt().coerceIn(0, 255)
                val outB = (origB + (restB - origB) * alpha).roundToInt().coerceIn(0, 255)

                dstArgb[idx] = (origA shl 24) or (outR shl 16) or (outG shl 8) or outB
            }
        }
    }

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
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
