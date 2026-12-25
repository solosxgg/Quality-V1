package com.topaz.enhancer.face

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.topaz.enhancer.native.NativeFaceRestorer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class FaceRecoveryResult(
    val facesDetected: Int,
    val facesRestored: Int,
    val usedVulkan: Boolean
)

class FaceRecoveryPipeline {

    companion object {
        private const val TAG = "FaceRecoveryPipeline"
        private const val DETECTION_MAX_EDGE = 1280
        private const val VIDEO_DETECTION_MAX_EDGE = 960
        private const val CROP_EXPANSION_FACTOR = 1.30f
        private const val MIN_CROP_SIZE_PX = 16
        private const val FACE_ELLIPSE_RX_FACTOR = 0.80f
        private const val FACE_ELLIPSE_RY_FACTOR = 0.85f
        private const val FEATHER_INNER_RADIUS = 0.45f
        private const val FEATHER_OUTER_RADIUS = 1.00f

        // Serializes access to the native singleton GFPGAN instance between Photo and Video jobs.
        private val nativeRestorerMutex = Mutex()

        private data class CropQuad(val first: Int, val second: Int, val third: Int, val fourth: Int)

        private data class RotatedRgba(val rgba: ByteArray, val width: Int, val height: Int)

        private suspend fun detectBoxesFromRgba(
            detector: FaceDetector,
            frameRgba: ByteArray,
            fullW: Int,
            fullH: Int,
            rotationDegrees: Int
        ): List<RectF> {
            val longest = max(fullW, fullH)
            val detRatio = if (longest > VIDEO_DETECTION_MAX_EDGE) {
                VIDEO_DETECTION_MAX_EDGE.toFloat() / longest.toFloat()
            } else {
                1.0f
            }
            val detW = (fullW * detRatio).roundToInt().coerceAtLeast(1)
            val detH = (fullH * detRatio).roundToInt().coerceAtLeast(1)

            val detPixels = IntArray(detW * detH)
            val stepX = fullW.toFloat() / detW.toFloat()
            val stepY = fullH.toFloat() / detH.toFloat()

            for (dy in 0 until detH) {
                val sy = (dy * stepY).toInt().coerceIn(0, fullH - 1)
                val srcRow = sy * fullW
                val dstRow = dy * detW
                for (dx in 0 until detW) {
                    val sx = (dx * stepX).toInt().coerceIn(0, fullW - 1)
                    val base = (srcRow + sx) * 4
                    val r = frameRgba[base].toInt() and 0xFF
                    val g = frameRgba[base + 1].toInt() and 0xFF
                    val b = frameRgba[base + 2].toInt() and 0xFF
                    detPixels[dstRow + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }

            val rawDetBitmap = Bitmap.createBitmap(detPixels, detW, detH, Bitmap.Config.ARGB_8888)
            val normRot = ((rotationDegrees % 360) + 360) % 360
            val uprightBitmap: Bitmap
            if (normRot != 0) {
                val matrix = Matrix().apply { postRotate(normRot.toFloat()) }
                uprightBitmap = Bitmap.createBitmap(rawDetBitmap, 0, 0, detW, detH, matrix, true)
                rawDetBitmap.recycle()
            } else {
                uprightBitmap = rawDetBitmap
            }

            return try {
                val inputImage = InputImage.fromBitmap(uprightBitmap, 0)
                val faces: List<Face> = detector.process(inputImage).awaitTask()
                val uprightW = uprightBitmap.width.toFloat()
                val uprightH = uprightBitmap.height.toFloat()
                val fullUprightW = if (normRot == 90 || normRot == 270) fullH.toFloat() else fullW.toFloat()
                val fullUprightH = if (normRot == 90 || normRot == 270) fullW.toFloat() else fullH.toFloat()
                val scaleX = fullUprightW / uprightW
                val scaleY = fullUprightH / uprightH

                faces.mapNotNull { face ->
                    val b = face.boundingBox
                    val uprightRect = RectF(
                        (b.left * scaleX).coerceIn(0f, fullUprightW),
                        (b.top * scaleY).coerceIn(0f, fullUprightH),
                        (b.right * scaleX).coerceIn(0f, fullUprightW),
                        (b.bottom * scaleY).coerceIn(0f, fullUprightH)
                    )
                    val codedRect = mapUprightRectToCoded(uprightRect, fullW, fullH, normRot)
                    if (codedRect.width() >= 8f && codedRect.height() >= 8f) codedRect else null
                }.sortedBy { it.left }
            } finally {
                uprightBitmap.recycle()
            }
        }

        private fun mapUprightRectToCoded(
            upright: RectF,
            fullW: Int,
            fullH: Int,
            normRot: Int
        ): RectF {
            return when (normRot) {
                90 -> RectF(
                    upright.top.coerceIn(0f, fullW.toFloat()),
                    (fullH - upright.right).coerceIn(0f, fullH.toFloat()),
                    upright.bottom.coerceIn(0f, fullW.toFloat()),
                    (fullH - upright.left).coerceIn(0f, fullH.toFloat())
                )
                180 -> RectF(
                    (fullW - upright.right).coerceIn(0f, fullW.toFloat()),
                    (fullH - upright.bottom).coerceIn(0f, fullH.toFloat()),
                    (fullW - upright.left).coerceIn(0f, fullW.toFloat()),
                    (fullH - upright.top).coerceIn(0f, fullH.toFloat())
                )
                270 -> RectF(
                    (fullW - upright.bottom).coerceIn(0f, fullW.toFloat()),
                    upright.left.coerceIn(0f, fullH.toFloat()),
                    (fullW - upright.top).coerceIn(0f, fullW.toFloat()),
                    upright.right.coerceIn(0f, fullH.toFloat())
                )
                else -> upright
            }
        }

        private fun extractCropRgba(
            frameRgba: ByteArray,
            frameW: Int,
            x0: Int,
            y0: Int,
            cropW: Int,
            cropH: Int
        ): ByteArray {
            val out = ByteArray(cropW * cropH * 4)
            val rowBytes = cropW * 4
            for (y in 0 until cropH) {
                val srcOffset = ((y0 + y) * frameW + x0) * 4
                val dstOffset = y * rowBytes
                System.arraycopy(frameRgba, srcOffset, out, dstOffset, rowBytes)
            }
            return out
        }

        private fun rotateRgba(
            src: ByteArray,
            w: Int,
            h: Int,
            rotationDegrees: Int
        ): RotatedRgba {
            val rot = ((rotationDegrees % 360) + 360) % 360
            if (rot == 0) return RotatedRgba(src, w, h)

            return when (rot) {
                90 -> {
                    val outW = h
                    val outH = w
                    val out = ByteArray(outW * outH * 4)
                    for (y in 0 until h) {
                        val dstX = h - 1 - y
                        for (x in 0 until w) {
                            val srcIdx = (y * w + x) * 4
                            val dstIdx = (x * outW + dstX) * 4
                            out[dstIdx] = src[srcIdx]
                            out[dstIdx + 1] = src[srcIdx + 1]
                            out[dstIdx + 2] = src[srcIdx + 2]
                            out[dstIdx + 3] = src[srcIdx + 3]
                        }
                    }
                    RotatedRgba(out, outW, outH)
                }
                180 -> {
                    val out = ByteArray(w * h * 4)
                    for (y in 0 until h) {
                        val dstY = h - 1 - y
                        for (x in 0 until w) {
                            val dstX = w - 1 - x
                            val srcIdx = (y * w + x) * 4
                            val dstIdx = (dstY * w + dstX) * 4
                            out[dstIdx] = src[srcIdx]
                            out[dstIdx + 1] = src[srcIdx + 1]
                            out[dstIdx + 2] = src[srcIdx + 2]
                            out[dstIdx + 3] = src[srcIdx + 3]
                        }
                    }
                    RotatedRgba(out, w, h)
                }
                270 -> {
                    val outW = h
                    val outH = w
                    val out = ByteArray(outW * outH * 4)
                    for (y in 0 until h) {
                        val dstX = y
                        for (x in 0 until w) {
                            val dstY = w - 1 - x
                            val srcIdx = (y * w + x) * 4
                            val dstIdx = (dstY * outW + dstX) * 4
                            out[dstIdx] = src[srcIdx]
                            out[dstIdx + 1] = src[srcIdx + 1]
                            out[dstIdx + 2] = src[srcIdx + 2]
                            out[dstIdx + 3] = src[srcIdx + 3]
                        }
                    }
                    RotatedRgba(out, outW, outH)
                }
                else -> RotatedRgba(src, w, h)
            }
        }

        private fun expandAndClampCropRect(box: RectF, fullW: Int, fullH: Int): CropQuad? {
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
                return null
            }
            return CropQuad(x0, y0, cropW, cropH)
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
            cropX0: Int,
            cropY0: Int,
            width: Int,
            height: Int,
            faceBox: RectF,
            faceStrength: Float
        ) {
            // Restrict mask strictly inside the ML Kit face bounding box (0.80x horizontal, 0.85x vertical)
            // so GFPGAN pixels never bleed onto hair, headwear, or sky background.
            val faceCenterX = ((faceBox.left + faceBox.right) * 0.5f) - cropX0.toFloat()
            val faceCenterY = ((faceBox.top + faceBox.bottom) * 0.5f) - cropY0.toFloat()
            val rxOuter = (faceBox.width() * 0.5f * FACE_ELLIPSE_RX_FACTOR).coerceAtLeast(2.0f)
            val ryOuter = (faceBox.height() * 0.5f * FACE_ELLIPSE_RY_FACTOR).coerceAtLeast(2.0f)
            val invRx = 1.0f / rxOuter
            val invRy = 1.0f / ryOuter
            val featherSpan = FEATHER_OUTER_RADIUS - FEATHER_INNER_RADIUS
            val pi = Math.PI.toFloat()

            for (y in 0 until height) {
                val ny = (y - faceCenterY) * invRy
                val nySq = ny * ny
                val rowOffset = y * width

                for (x in 0 until width) {
                    val nx = (x - faceCenterX) * invRx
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

        private fun blendRgbaWithEllipticalFeather(
            frameRgba: ByteArray,
            frameW: Int,
            x0: Int,
            y0: Int,
            cropW: Int,
            cropH: Int,
            faceBox: RectF,
            normRot: Int,
            restoredRgba: ByteArray,
            faceStrength: Float
        ) {
            if (frameW <= 0 || cropW <= 0 || cropH <= 0) return
            val frameH = frameRgba.size / (frameW * 4)
            if (frameH <= 0) return
            val strength = faceStrength.coerceIn(0f, 1f)
            if (strength <= 0.001f) return

            val horizScale = if (normRot == 90 || normRot == 270) FACE_ELLIPSE_RY_FACTOR else FACE_ELLIPSE_RX_FACTOR
            val vertScale = if (normRot == 90 || normRot == 270) FACE_ELLIPSE_RX_FACTOR else FACE_ELLIPSE_RY_FACTOR
            val faceCenterX = ((faceBox.left + faceBox.right) * 0.5f) - x0.toFloat()
            val faceCenterY = ((faceBox.top + faceBox.bottom) * 0.5f) - y0.toFloat()
            val rxOuter = (faceBox.width() * 0.5f * horizScale).coerceAtLeast(2.0f)
            val ryOuter = (faceBox.height() * 0.5f * vertScale).coerceAtLeast(2.0f)
            val invRx = 1.0f / rxOuter
            val invRy = 1.0f / ryOuter
            val featherSpan = FEATHER_OUTER_RADIUS - FEATHER_INNER_RADIUS
            val pi = Math.PI.toFloat()

            for (y in 0 until cropH) {
                val fy = y0 + y
                if (fy < 0 || fy >= frameH) continue
                val ny = (y - faceCenterY) * invRy
                val nySq = ny * ny
                val frameRowStart = (fy * frameW + x0) * 4
                val cropRowStart = y * cropW * 4

                for (x in 0 until cropW) {
                    val fx = x0 + x
                    if (fx < 0 || fx >= frameW) continue
                    val nx = (x - faceCenterX) * invRx
                    val r = sqrt(nx * nx + nySq)
                    if (r >= FEATHER_OUTER_RADIUS) continue

                    val feather = if (r <= FEATHER_INNER_RADIUS) {
                        1.0f
                    } else {
                        val t = (r - FEATHER_INNER_RADIUS) / featherSpan
                        0.5f * (1.0f + cos(pi * t))
                    }

                    val alpha = (feather * strength).coerceIn(0f, 1f)
                    if (alpha <= 0.001f) continue

                    val fIdx = frameRowStart + x * 4
                    val cIdx = cropRowStart + x * 4
                    if (fIdx < 0 || fIdx + 2 >= frameRgba.size || cIdx + 2 >= restoredRgba.size) continue

                    val origR = frameRgba[fIdx].toInt() and 0xFF
                    val origG = frameRgba[fIdx + 1].toInt() and 0xFF
                    val origB = frameRgba[fIdx + 2].toInt() and 0xFF

                    val restR = restoredRgba[cIdx].toInt() and 0xFF
                    val restG = restoredRgba[cIdx + 1].toInt() and 0xFF
                    val restB = restoredRgba[cIdx + 2].toInt() and 0xFF

                    frameRgba[fIdx] = (origR + (restR - origR) * alpha).roundToInt().coerceIn(0, 255).toByte()
                    frameRgba[fIdx + 1] = (origG + (restG - origG) * alpha).roundToInt().coerceIn(0, 255).toByte()
                    frameRgba[fIdx + 2] = (origB + (restB - origB) * alpha).roundToInt().coerceIn(0, 255).toByte()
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

        nativeRestorerMutex.withLock {
            val restorer = NativeFaceRestorer()
            if (!restorer.initFromFile(paramPath, binPath)) {
                return@withLock FaceRecoveryResult(
                    facesDetected = faceBoxes.size,
                    facesRestored = 0,
                    usedVulkan = false
                )
            }

            var restoredCount = 0
            var usedVulkan = restorer.isUsingVulkan()

            try {
                val totalFaces = faceBoxes.size
                for ((index, box) in faceBoxes.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    onFaceProgress(index + 1, totalFaces)

                    val cropRect = expandAndClampCropRect(box, fullW, fullH) ?: continue
                    val x0 = cropRect.first
                    val y0 = cropRect.second
                    val cropW = cropRect.third
                    val cropH = cropRect.fourth

                    // Extract ARGB ints and pack explicitly as [R, G, B, A] bytes for native GFPGAN inference
                    val cropPixels = IntArray(cropW * cropH)
                    upscaledBitmap.getPixels(cropPixels, 0, cropW, x0, y0, cropW, cropH)

                    val cropRgba = ByteArray(cropW * cropH * 4)
                    for (i in cropPixels.indices) {
                        val argb = cropPixels[i]
                        val byteIdx = i * 4
                        cropRgba[byteIdx + 0] = ((argb shr 16) and 0xFF).toByte()
                        cropRgba[byteIdx + 1] = ((argb shr 8) and 0xFF).toByte()
                        cropRgba[byteIdx + 2] = (argb and 0xFF).toByte()
                        cropRgba[byteIdx + 3] = ((argb ushr 24) and 0xFF).toByte()
                    }

                    currentCoroutineContext().ensureActive()

                    // 3. Run GFPGAN 512x512 face restoration (includes YCbCr skin-tone color lock)
                    val restoredRgba = restorer.restoreFaceRgba(cropRgba, cropW, cropH) ?: continue
                    if (restoredRgba.size < cropW * cropH * 4) continue

                    currentCoroutineContext().ensureActive()

                    // 4. Blend restored face back with an inner-face elliptical feathered cosine mask
                    blendWithEllipticalFeather(
                        dstArgb = cropPixels,
                        restoredRgba = restoredRgba,
                        cropX0 = x0,
                        cropY0 = y0,
                        width = cropW,
                        height = cropH,
                        faceBox = box,
                        faceStrength = strength
                    )

                    upscaledBitmap.setPixels(cropPixels, 0, cropW, x0, y0, cropW, cropH)
                    restoredCount++
                }
                usedVulkan = restorer.isUsingVulkan()
            } finally {
                restorer.release()
            }

            FaceRecoveryResult(
                facesDetected = faceBoxes.size,
                facesRestored = restoredCount,
                usedVulkan = usedVulkan
            )
        }
    }

    /**
     * Reusable per-video session that keeps the GFPGAN model and ML Kit detector loaded once
     * for the duration of a video job and caches face boxes between detection intervals.
     */
    class VideoFaceSession internal constructor(
        private val restorer: NativeFaceRestorer,
        private val detector: FaceDetector,
        private val faceStrength: Float,
        private val rotationDegrees: Int,
        private val detectIntervalFrames: Int
    ) : AutoCloseable {

        private var cachedBoxes: List<RectF> = emptyList()
        private var frameCounter: Int = 0
        private var closed: Boolean = false

        val usedVulkan: Boolean = restorer.isUsingVulkan()

        suspend fun processFrameRgba(
            frameRgba: ByteArray,
            width: Int,
            height: Int,
            forceDetect: Boolean
        ): Int = withContext(Dispatchers.IO) {
            if (closed || faceStrength <= 0.001f || width <= 0 || height <= 0) {
                return@withContext 0
            }
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            currentCoroutineContext().ensureActive()

            val shouldDetect = forceDetect || (frameCounter % detectIntervalFrames == 0)
            frameCounter++

            try {
                if (shouldDetect) {
                    cachedBoxes = detectBoxesFromRgba(detector, frameRgba, width, height, rotationDegrees)
                }
                if (cachedBoxes.isEmpty()) {
                    return@withContext 0
                }

                var restoredCount = 0
                val normRot = ((rotationDegrees % 360) + 360) % 360
                val inverseRot = (360 - normRot) % 360

                for (box in cachedBoxes) {
                    currentCoroutineContext().ensureActive()

                    val clampedBox = RectF(
                        box.left.coerceIn(0f, width.toFloat()),
                        box.top.coerceIn(0f, height.toFloat()),
                        box.right.coerceIn(0f, width.toFloat()),
                        box.bottom.coerceIn(0f, height.toFloat())
                    )
                    val cropRect = expandAndClampCropRect(clampedBox, width, height) ?: continue
                    val x0 = cropRect.first
                    val y0 = cropRect.second
                    val cropW = cropRect.third
                    val cropH = cropRect.fourth

                    val cropRgba = extractCropRgba(frameRgba, width, x0, y0, cropW, cropH)
                    val (orientedCrop, rotW, rotH) = rotateRgba(cropRgba, cropW, cropH, normRot)

                    val restoredOriented = restorer.restoreFaceRgba(orientedCrop, rotW, rotH) ?: continue
                    if (restoredOriented.size < rotW * rotH * 4) continue

                    val (restoredCoded, outCropW, outCropH) = rotateRgba(restoredOriented, rotW, rotH, inverseRot)
                    if (outCropW != cropW || outCropH != cropH) continue

                    currentCoroutineContext().ensureActive()
                    blendRgbaWithEllipticalFeather(
                        frameRgba = frameRgba,
                        frameW = width,
                        x0 = x0,
                        y0 = y0,
                        cropW = cropW,
                        cropH = cropH,
                        faceBox = clampedBox,
                        normRot = normRot,
                        restoredRgba = restoredCoded,
                        faceStrength = faceStrength
                    )
                    restoredCount++
                }
                restoredCount
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Skipping video face restore on frame due to error", e)
                0
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                detector.close()
            } catch (_: Exception) {
            }
            try {
                restorer.release()
            } catch (_: Exception) {
            }
            if (nativeRestorerMutex.isLocked) {
                try {
                    nativeRestorerMutex.unlock()
                } catch (_: IllegalStateException) {
                }
            }
        }
    }

    suspend fun openVideoSession(
        paramPath: String,
        binPath: String,
        faceStrength: Float,
        rotationDegrees: Int,
        detectIntervalFrames: Int = 4
    ): VideoFaceSession? = withContext(Dispatchers.IO) {
        val strength = faceStrength.coerceIn(0f, 1f)
        if (strength <= 0.001f) return@withContext null

        nativeRestorerMutex.lock()
        val restorer = NativeFaceRestorer()
        if (!restorer.initFromFile(paramPath, binPath)) {
            nativeRestorerMutex.unlock()
            return@withContext null
        }

        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setMinFaceSize(0.06f)
            .build()
        val detector = FaceDetection.getClient(options)

        VideoFaceSession(
            restorer = restorer,
            detector = detector,
            faceStrength = strength,
            rotationDegrees = rotationDegrees,
            detectIntervalFrames = detectIntervalFrames.coerceAtLeast(1)
        )
    }
}
