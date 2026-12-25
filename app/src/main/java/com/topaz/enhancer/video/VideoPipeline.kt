package com.topaz.enhancer.video

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import com.topaz.enhancer.BitrateTier
import com.topaz.enhancer.TopazParams
import com.topaz.enhancer.VideoCodecOption
import com.topaz.enhancer.VideoMetadata
import com.topaz.enhancer.face.FaceRecoveryPipeline
import com.topaz.enhancer.native.NativeRife
import com.topaz.enhancer.native.NativeUpscaler
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class VideoPipelineResult(
    val status: Int,
    val outputFrames: Int = 0,
    val sceneCutsSkipped: Int = 0,
    val outputWidth: Int = 0,
    val outputHeight: Int = 0,
    val outputFps: Float = 0f,
    val outputCodecLabel: String = "H.264",
    val statusNote: String? = null,
    val errorMessage: String? = null
)

class VideoPipeline(private val context: Context) {

    companion object {
        private const val TAG = "VideoPipeline"
        private const val TIMEOUT_US = 10_000L
        private const val MAX_ENCODER_DEQUEUE_RETRIES = 200
        private const val FACE_DETECT_INTERVAL_FRAMES = 4
    }

    fun extractMetadata(uri: Uri): VideoMetadata? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val codedWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val codedHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rawRot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val rotation = normalizeRotation(rawRot)
            val isSwapped = rotation == 90 || rotation == 270
            val displayWidth = if (isSwapped) codedHeight else codedWidth
            val displayHeight = if (isSwapped) codedWidth else codedHeight

            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
                ?: extractFpsFromExtractor(uri)
                ?: 30f
            val frameCountMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
            val estimatedFrames = if (frameCountMeta != null && frameCountMeta > 0) {
                frameCountMeta
            } else {
                val durationUs = durationMs * 1000L
                max(1, ((durationUs / 1_000_000.0) * fps).toInt())
            }
            VideoMetadata(
                width = displayWidth,
                height = displayHeight,
                durationMs = durationMs,
                fps = fps,
                estimatedFrames = estimatedFrames,
                codedWidth = codedWidth,
                codedHeight = codedHeight,
                rotation = rotation
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract video metadata", e)
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun normalizeRotation(degrees: Int): Int {
        val norm = ((degrees % 360) + 360) % 360
        return when {
            norm in 45..134 -> 90
            norm in 135..224 -> 180
            norm in 225..314 -> 270
            else -> 0
        }
    }

    private fun extractFpsFromExtractor(uri: Uri): Float? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    return readFrameRate(format)
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun readFrameRate(format: MediaFormat): Float? {
        if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) return null
        return try {
            format.getFloat(MediaFormat.KEY_FRAME_RATE)
        } catch (_: Exception) {
            try {
                format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun readIntSafe(format: MediaFormat, key: String, fallback: Int): Int {
        return try {
            if (format.containsKey(key)) format.getInteger(key) else fallback
        } catch (_: Exception) {
            fallback
        }
    }

    /**
     * Streaming frame-by-frame video enhancer supporting:
     * - Upscale Only (scale = 2 or 4, enableRife = false)
     * - Smooth 60fps Only (scale = 1, enableRife = true)
     * - Upscale + Smooth 60fps (scale = 2 or 4, enableRife = true; RIFE runs at original resolution first)
     * - Pro Export Codec (H.264 / H.265 with hardware capability checks & safe auto-downscale)
     * - Portrait rotation & YUV/RGBA color-space hardening (BT.709 / BT.601)
     * - Optional GFPGAN video face recovery
     * - Thermal cool-down pauses between frames
     */
    suspend fun upscaleVideo(
        inputUri: Uri,
        outputFile: File,
        modelAssetPath: String,
        scale: Int,
        topazParams: TopazParams = TopazParams(),
        enableRife: Boolean,
        sceneCutThreshold: Float,
        codecOption: VideoCodecOption = VideoCodecOption.H264,
        bitrateTier: BitrateTier = BitrateTier.HIGH,
        enableFaceRecovery: Boolean = false,
        faceStrength: Float = 0.70f,
        gfpganPaths: Pair<String, String>? = null,
        maxDurationUs: Long? = null,
        cancelFlag: AtomicBoolean,
        beforeFrameThermalCheck: (suspend (completedFrames: Int, totalFrames: Int) -> Unit)? = null,
        onStatusNote: ((String) -> Unit)? = null,
        onOutputInfo: ((String) -> Unit)? = null,
        onPreviewThumbnail: ((android.graphics.Bitmap) -> Unit)? = null,
        onProgress: (
            completedFrames: Int,
            totalFrames: Int,
            currentTileProgress: Int,
            isVulkan: Boolean,
            sceneCutsSkipped: Int,
            stageLabel: String
        ) -> Unit
    ): VideoPipelineResult {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        val metadata = extractMetadata(inputUri)
            ?: return VideoPipelineResult(-1, errorMessage = "Unable to read video metadata.")
        val sourceDurationUs = metadata.durationMs * 1000L
        val trimActive = maxDurationUs != null && maxDurationUs > 0L && (sourceDurationUs <= 0L || maxDurationUs < sourceDurationUs)
        val effectiveDurationUs = if (trimActive) maxDurationUs!! else sourceDurationUs
        val effectiveDurationMs = (effectiveDurationUs / 1000L).coerceAtLeast(1L)
        val estimatedInputFrames = if (trimActive) {
            max(1, ((effectiveDurationUs / 1_000_000.0) * metadata.fps).roundToInt())
        } else {
            max(1, metadata.estimatedFrames)
        }
        val totalOutFrames = if (enableRife) {
            max(1, estimatedInputFrames * 2 - 1)
        } else {
            estimatedInputFrames
        }

        val needUpscaler = scale > 1
        val upscaler = NativeUpscaler()
        var upscalerInitialized = false
        var upscalerVulkan = false
        if (needUpscaler) {
            if (!upscaler.nativeInit(context.assets, modelAssetPath)) {
                Log.e(TAG, "Failed to initialize NativeUpscaler with $modelAssetPath")
                return VideoPipelineResult(-1, errorMessage = "Failed to initialize AI upscaler model.")
            }
            upscalerInitialized = true
            upscalerVulkan = upscaler.nativeIsUsingVulkan()
        }

        val rife = if (enableRife) NativeRife() else null
        var rifeInitialized = false
        var rifeVulkan = false
        if (rife != null) {
            if (!rife.nativeInit(context.assets, NativeRife.DEFAULT_MODEL_PATH, NativeRife.DEFAULT_PAD_MULTIPLE)) {
                Log.e(TAG, "Failed to initialize NativeRife")
                if (upscalerInitialized) upscaler.nativeRelease()
                return VideoPipelineResult(-1, errorMessage = "Failed to initialize RIFE interpolation model.")
            }
            rifeInitialized = true
            rifeVulkan = rife.nativeIsUsingVulkan()
        }

        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var faceSession: FaceRecoveryPipeline.VideoFaceSession? = null

        var currentStage = "Setup"
        var outFrameCount = 0
        var sceneCutsSkipped = 0
        var outDisplayWidth = 0
        var outDisplayHeight = 0
        var effectiveOutputFps = metadata.fps
        var outputCodecLabel = codecOption.shortLabel
        var combinedNotice: String? = null

        try {
            currentStage = "Extractor"
            videoExtractor = MediaExtractor().apply { setDataSource(context, inputUri, null) }
            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null

            for (i in 0 until videoExtractor.trackCount) {
                val fmt = videoExtractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoTrackIndex == -1) {
                    videoTrackIndex = i
                    videoFormat = fmt
                } else if (mime.startsWith("audio/") && audioTrackIndex == -1) {
                    audioTrackIndex = i
                    audioFormat = fmt
                }
            }

            if (videoTrackIndex == -1 || videoFormat == null) {
                Log.e(TAG, "No video track found")
                return VideoPipelineResult(-1, errorMessage = "No video track found in selected file.")
            }

            videoExtractor.selectTrack(videoTrackIndex)

            // Coded video dimensions (visible crop if specified in track format)
            val codedW = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val codedH = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val trackCropLeft = readIntSafe(videoFormat, "crop-left", 0)
            val trackCropTop = readIntSafe(videoFormat, "crop-top", 0)
            val trackCropRight = readIntSafe(videoFormat, "crop-right", codedW - 1)
            val trackCropBottom = readIntSafe(videoFormat, "crop-bottom", codedH - 1)
            val inWidth = if (trackCropRight > trackCropLeft) (trackCropRight - trackCropLeft + 1) else codedW
            val inHeight = if (trackCropBottom > trackCropTop) (trackCropBottom - trackCropTop + 1) else codedH

            val trackRotation = readIntSafe(videoFormat, MediaFormat.KEY_ROTATION, metadata.rotation)
            val rotationDegrees = normalizeRotation(trackRotation)

            val inputFps = (readFrameRate(videoFormat) ?: metadata.fps).coerceAtLeast(1f)
            val requestedOutputFps = if (enableRife) inputFps * 2f else inputFps

            currentStage = "Encode setup"
            // Resolve Pro Export plan (codec capability, 16px alignment, VideoCapabilities limits, bitrate)
            val encoderPlan = VideoEncoderHelper.resolveEncoderPlan(
                codedWidth = inWidth,
                codedHeight = inHeight,
                rotation = rotationDegrees,
                scale = scale,
                fps = requestedOutputFps,
                durationMs = effectiveDurationMs,
                requestedCodec = codecOption,
                bitrateTier = bitrateTier
            )

            val outWidth = encoderPlan.outCodedWidth
            val outHeight = encoderPlan.outCodedHeight
            outDisplayWidth = encoderPlan.outDisplayWidth
            outDisplayHeight = encoderPlan.outDisplayHeight
            effectiveOutputFps = encoderPlan.outFps
            outputCodecLabel = encoderPlan.effectiveCodec.shortLabel
            val notices = listOfNotNull(
                encoderPlan.hevcFallbackNotice,
                encoderPlan.downscaleNotice,
                encoderPlan.fpsNotice
            )
            combinedNotice = if (notices.isNotEmpty()) notices.joinToString(" • ") else null
            if (combinedNotice != null) {
                onStatusNote?.invoke(combinedNotice)
            }

            // Initialize optional GFPGAN video face recovery session once for this video
            if (enableFaceRecovery && gfpganPaths != null && faceStrength > 0.001f) {
                currentStage = "Face restore setup"
                faceSession = FaceRecoveryPipeline().openVideoSession(
                    paramPath = gfpganPaths.first,
                    binPath = gfpganPaths.second,
                    faceStrength = faceStrength,
                    rotationDegrees = rotationDegrees,
                    detectIntervalFrames = FACE_DETECT_INTERVAL_FRAMES
                )
                if (faceSession == null) {
                    Log.w(TAG, "GFPGAN session failed to initialize; continuing without face recovery")
                }
            }

            val isVulkan = (needUpscaler && upscalerVulkan) ||
                (enableRife && rifeVulkan) ||
                (faceSession?.usedVulkan == true)

            val inResTag = formatCompactRes(metadata.width.coerceAtLeast(inWidth), metadata.height.coerceAtLeast(inHeight))
            val outResTag = formatCompactRes(outDisplayWidth, outDisplayHeight)
            val backendTag = if (isVulkan) "Vulkan FP16" else "CPU Mode"
            onOutputInfo?.invoke("$inResTag → $outResTag • $backendTag")

            currentStage = "Encode setup"
            // Configure Hardware Video Encoder (never set KEY_ROTATION here; MediaMuxer.setOrientationHint handles rotation)
            val outUseBt709 = max(outWidth, outHeight) >= 1280 || min(outWidth, outHeight) >= 720
            val encoderFormat = MediaFormat.createVideoFormat(
                encoderPlan.effectiveCodec.mimeType,
                outWidth,
                outHeight
            ).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, encoderPlan.colorFormat)
                setInteger(MediaFormat.KEY_BIT_RATE, encoderPlan.bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, encoderPlan.outFps.roundToInt().coerceAtLeast(1))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(
                    MediaFormat.KEY_COLOR_STANDARD,
                    if (outUseBt709) MediaFormat.COLOR_STANDARD_BT709 else MediaFormat.COLOR_STANDARD_BT601_NTSC
                )
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }

            encoder = if (encoderPlan.codecName != null) {
                try {
                    MediaCodec.createByCodecName(encoderPlan.codecName)
                } catch (_: Exception) {
                    MediaCodec.createEncoderByType(encoderPlan.effectiveCodec.mimeType)
                }
            } else {
                MediaCodec.createEncoderByType(encoderPlan.effectiveCodec.mimeType)
            }

            try {
                encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                // Retry without explicit SDR color tags if a vendor encoder rejects color metadata keys
                Log.w(TAG, "Encoder rejected color tags; retrying without color metadata", e)
                val fallbackFormat = MediaFormat.createVideoFormat(
                    encoderPlan.effectiveCodec.mimeType,
                    outWidth,
                    outHeight
                ).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, encoderPlan.colorFormat)
                    setInteger(MediaFormat.KEY_BIT_RATE, encoderPlan.bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, encoderPlan.outFps.roundToInt().coerceAtLeast(1))
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
                encoder.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            encoder.start()

            // Inspect encoder's resolved input format for ByteBuffer fallback
            val encInputFmt = try { encoder.inputFormat } catch (_: Exception) { null }
            val rawEncColorFormat = encInputFmt?.let {
                readIntSafe(it, MediaFormat.KEY_COLOR_FORMAT, encoderPlan.colorFormat)
            } ?: encoderPlan.colorFormat
            val encColorFormat = if (rawEncColorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) {
                encoderPlan.byteBufferColorFormat
            } else {
                rawEncColorFormat
            }
            val encStride = encInputFmt?.let {
                readIntSafe(it, MediaFormat.KEY_STRIDE, outWidth)
            }?.coerceAtLeast(outWidth) ?: outWidth
            val encSliceHeight = encInputFmt?.let {
                readIntSafe(it, MediaFormat.KEY_SLICE_HEIGHT, outHeight)
            }?.coerceAtLeast(outHeight) ?: outHeight

            currentStage = "Decode setup"
            // Configure Hardware Decoder
            val inMime = videoFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("Video track missing MIME type")
            videoFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            decoder = MediaCodec.createDecoderByType(inMime)
            decoder.configure(videoFormat, null, null, 0)
            decoder.start()

            // Track decoder output format (updated on INFO_OUTPUT_FORMAT_CHANGED)
            var decStride = codedW
            var decSliceHeight = codedH
            var decCropLeft = trackCropLeft
            var decCropTop = trackCropTop
            var decColorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            var decColorStandard = readIntSafe(videoFormat, MediaFormat.KEY_COLOR_STANDARD, -1)
            var decColorRange = readIntSafe(videoFormat, MediaFormat.KEY_COLOR_RANGE, -1)

            fun updateDecoderFormat(fmt: MediaFormat) {
                val fmtW = readIntSafe(fmt, MediaFormat.KEY_WIDTH, codedW)
                val fmtH = readIntSafe(fmt, MediaFormat.KEY_HEIGHT, codedH)
                decStride = readIntSafe(fmt, MediaFormat.KEY_STRIDE, fmtW).coerceAtLeast(fmtW)
                decSliceHeight = readIntSafe(fmt, MediaFormat.KEY_SLICE_HEIGHT, fmtH).coerceAtLeast(fmtH)
                decCropLeft = readIntSafe(fmt, "crop-left", trackCropLeft).coerceAtLeast(0)
                decCropTop = readIntSafe(fmt, "crop-top", trackCropTop).coerceAtLeast(0)
                decColorFormat = readIntSafe(fmt, MediaFormat.KEY_COLOR_FORMAT, decColorFormat)
                decColorStandard = readIntSafe(fmt, MediaFormat.KEY_COLOR_STANDARD, decColorStandard)
                decColorRange = readIntSafe(fmt, MediaFormat.KEY_COLOR_RANGE, decColorRange)
            }

            currentStage = "Muxer setup"
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotationDegrees != 0) {
                muxer.setOrientationHint(rotationDegrees)
            }
            var muxerVideoTrack = -1
            var muxerAudioTrack = -1

            if (audioTrackIndex != -1 && audioFormat != null) {
                audioExtractor = MediaExtractor().apply {
                    setDataSource(context, inputUri, null)
                    selectTrack(audioTrackIndex)
                }
            }

            // Pre-allocate reusable frame buffers to keep RAM bounded
            val upscaledW = inWidth * scale
            val upscaledH = inHeight * scale
            val needsResizeToEncoder = (upscaledW != outWidth || upscaledH != outHeight)

            val frameRgbaBytes = inWidth * inHeight * 4
            var prevRgba = if (enableRife) ByteArray(frameRgbaBytes) else ByteArray(0)
            var currRgba = ByteArray(frameRgbaBytes)
            val midRgba = if (enableRife) ByteArray(frameRgbaBytes) else ByteArray(0)
            val upscaledRgba = if (needsResizeToEncoder) ByteArray(upscaledW * upscaledH * 4) else ByteArray(0)
            val outRgba = ByteArray(outWidth * outHeight * 4)

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decoderDone = false
            var eosQueuedToEncoder = false
            var encoderDone = false
            var emptyEosDrainCycles = 0
            var hasPrevFrame = false
            var prevPtsUs = 0L
            var emittedThumbnail = false

            fun emitFirstFrameThumbnail(rgba: ByteArray) {
                if (emittedThumbnail || onPreviewThumbnail == null || inWidth <= 0 || inHeight <= 0) return
                emittedThumbnail = true
                try {
                    val targetMax = 384
                    val longest = max(inWidth, inHeight)
                    val ratio = if (longest > targetMax) targetMax.toFloat() / longest.toFloat() else 1f
                    val tw = (inWidth * ratio).roundToInt().coerceAtLeast(1)
                    val th = (inHeight * ratio).roundToInt().coerceAtLeast(1)
                    val pixels = IntArray(tw * th)
                    val stepX = inWidth.toFloat() / tw.toFloat()
                    val stepY = inHeight.toFloat() / th.toFloat()
                    for (dy in 0 until th) {
                        val sy = (dy * stepY).toInt().coerceIn(0, inHeight - 1)
                        val rowBase = sy * inWidth
                        val dstRow = dy * tw
                        for (dx in 0 until tw) {
                            val sx = (dx * stepX).toInt().coerceIn(0, inWidth - 1)
                            val bIdx = (rowBase + sx) * 4
                            val r = rgba[bIdx].toInt() and 0xFF
                            val g = rgba[bIdx + 1].toInt() and 0xFF
                            val b = rgba[bIdx + 2].toInt() and 0xFF
                            pixels[dstRow + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }
                    val bmp = android.graphics.Bitmap.createBitmap(pixels, tw, th, android.graphics.Bitmap.Config.ARGB_8888)
                    val finalBmp = if (rotationDegrees != 0) {
                        val m = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                        android.graphics.Bitmap.createBitmap(bmp, 0, 0, tw, th, m, true).also { bmp.recycle() }
                    } else {
                        bmp
                    }
                    onPreviewThumbnail(finalBmp)
                } catch (_: Exception) {
                }
            }

            fun drainEncoder() {
                currentStage = "Encode"
                while (true) {
                    val encOutIdx = encoder.dequeueOutputBuffer(encInfo, TIMEOUT_US)
                    if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                            if (audioFormat != null) {
                                muxerAudioTrack = muxer.addTrack(audioFormat)
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                    } else if (encOutIdx >= 0) {
                        val encodedData = encoder.getOutputBuffer(encOutIdx)
                        if (encodedData != null && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encInfo.size > 0 && muxerStarted) {
                            encodedData.position(encInfo.offset)
                            encodedData.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(muxerVideoTrack, encodedData, encInfo)
                        }
                        encoder.releaseOutputBuffer(encOutIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true
                            break
                        }
                    } else {
                        break
                    }
                }
            }

            suspend fun processAndEncodeFrame(rgba: ByteArray, ptsUs: Long, forceFaceDetect: Boolean): VideoPipelineResult? {
                currentCoroutineContext().ensureActive()
                if (cancelFlag.get()) {
                    return VideoPipelineResult(
                        status = 1,
                        outputFrames = outFrameCount,
                        sceneCutsSkipped = sceneCutsSkipped,
                        outputWidth = outDisplayWidth,
                        outputHeight = outDisplayHeight,
                        outputFps = effectiveOutputFps,
                        outputCodecLabel = outputCodecLabel,
                        statusNote = combinedNotice
                    )
                }

                // Pause cleanly between frames if device thermal threshold reached
                beforeFrameThermalCheck?.invoke(outFrameCount, max(outFrameCount + 1, totalOutFrames))
                if (cancelFlag.get()) {
                    return VideoPipelineResult(
                        status = 1,
                        outputFrames = outFrameCount,
                        sceneCutsSkipped = sceneCutsSkipped,
                        outputWidth = outDisplayWidth,
                        outputHeight = outDisplayHeight,
                        outputFps = effectiveOutputFps,
                        outputCodecLabel = outputCodecLabel,
                        statusNote = combinedNotice
                    )
                }

                val activeFaceSession = faceSession
                val effectiveParams = topazParams.clamped()
                val hasPolish = !effectiveParams.isNoOp()
                val deferPolish = hasPolish && (activeFaceSession != null || needsResizeToEncoder)
                val upscaleParams = if (deferPolish) TopazParams.NONE else effectiveParams

                currentStage = "Upscale"
                if (needUpscaler) {
                    val targetBuf = if (needsResizeToEncoder) upscaledRgba else outRgba
                    val frameDisplayIdx = outFrameCount + 1
                    val totalDisplay = max(frameDisplayIdx, totalOutFrames)
                    val res = upscaler.upscaleRgbaWithTiles(
                        inRgba = rgba,
                        width = inWidth,
                        height = inHeight,
                        outRgba = targetBuf,
                        params = upscaleParams,
                        scale = scale
                    ) { tilePct, completedTiles, totalTiles ->
                        val stage = if (completedTiles == 0) {
                            if (outFrameCount == 0) "Preparing Vulkan GPU..." else "Upscaling • Frame $frameDisplayIdx / $totalDisplay"
                        } else {
                            "Upscaling • Frame $frameDisplayIdx / $totalDisplay • Tile $completedTiles / $totalTiles"
                        }
                        onProgress(
                            outFrameCount,
                            totalDisplay,
                            tilePct,
                            isVulkan,
                            sceneCutsSkipped,
                            stage
                        )
                    }
                    if (res == NativeUpscaler.RESULT_CANCELLED) {
                        return VideoPipelineResult(
                            status = 1,
                            outputFrames = outFrameCount,
                            sceneCutsSkipped = sceneCutsSkipped,
                            outputWidth = outDisplayWidth,
                            outputHeight = outDisplayHeight,
                            outputFps = effectiveOutputFps,
                            outputCodecLabel = outputCodecLabel,
                            statusNote = combinedNotice
                        )
                    }
                    if (res != NativeUpscaler.RESULT_SUCCESS) {
                        val errMsg = "Upscale error: native AI upscaler failed (code $res) on frame ${outFrameCount + 1}."
                        Log.e(TAG, errMsg)
                        return VideoPipelineResult(
                            status = -1,
                            outputFrames = outFrameCount,
                            sceneCutsSkipped = sceneCutsSkipped,
                            outputWidth = outDisplayWidth,
                            outputHeight = outDisplayHeight,
                            outputFps = effectiveOutputFps,
                            outputCodecLabel = outputCodecLabel,
                            statusNote = combinedNotice,
                            errorMessage = errMsg
                        )
                    }
                    if (needsResizeToEncoder) {
                        resizeRgbaBilinear(upscaledRgba, upscaledW, upscaledH, outRgba, outWidth, outHeight)
                    }
                } else {
                    if (needsResizeToEncoder) {
                        resizeRgbaBilinear(rgba, inWidth, inHeight, outRgba, outWidth, outHeight)
                    } else {
                        System.arraycopy(rgba, 0, outRgba, 0, outRgba.size)
                    }
                    if (!deferPolish && hasPolish) {
                        upscaler.polishRgba(outRgba, outWidth, outHeight, effectiveParams, rgba, inWidth, inHeight)
                    }
                }

                if (cancelFlag.get()) {
                    return VideoPipelineResult(
                        status = 1,
                        outputFrames = outFrameCount,
                        sceneCutsSkipped = sceneCutsSkipped,
                        outputWidth = outDisplayWidth,
                        outputHeight = outDisplayHeight,
                        outputFps = effectiveOutputFps,
                        outputCodecLabel = outputCodecLabel,
                        statusNote = combinedNotice
                    )
                }

                if (activeFaceSession != null) {
                    currentStage = "Face restore"
                    onProgress(
                        outFrameCount,
                        max(outFrameCount + 1, totalOutFrames),
                        85,
                        isVulkan,
                        sceneCutsSkipped,
                        "Restoring Faces • Frame ${outFrameCount + 1} / ${max(outFrameCount + 1, totalOutFrames)}"
                    )
                    activeFaceSession.processFrameRgba(
                        frameRgba = outRgba,
                        width = outWidth,
                        height = outHeight,
                        forceDetect = forceFaceDetect
                    )
                }

                if (deferPolish && hasPolish) {
                    currentStage = "Upscale"
                    onProgress(
                        outFrameCount,
                        max(outFrameCount + 1, totalOutFrames),
                        95,
                        isVulkan,
                        sceneCutsSkipped,
                        "Applying Topaz Polish..."
                    )
                    upscaler.polishRgba(outRgba, outWidth, outHeight, effectiveParams, rgba, inWidth, inHeight)
                }

                if (cancelFlag.get()) {
                    return VideoPipelineResult(
                        status = 1,
                        outputFrames = outFrameCount,
                        sceneCutsSkipped = sceneCutsSkipped,
                        outputWidth = outDisplayWidth,
                        outputHeight = outDisplayHeight,
                        outputFps = effectiveOutputFps,
                        outputCodecLabel = outputCodecLabel,
                        statusNote = combinedNotice
                    )
                }

                currentStage = "Encode"
                var queued = false
                for (attempt in 0 until MAX_ENCODER_DEQUEUE_RETRIES) {
                    if (cancelFlag.get()) {
                        return VideoPipelineResult(
                            status = 1,
                            outputFrames = outFrameCount,
                            sceneCutsSkipped = sceneCutsSkipped,
                            outputWidth = outDisplayWidth,
                            outputHeight = outDisplayHeight,
                            outputFps = effectiveOutputFps,
                            outputCodecLabel = outputCodecLabel,
                            statusNote = combinedNotice
                        )
                    }
                    val encInIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (encInIdx >= 0) {
                        queueRgbaToEncoder(
                            encoder = encoder,
                            encInIdx = encInIdx,
                            rgba = outRgba,
                            width = outWidth,
                            height = outHeight,
                            ptsUs = ptsUs,
                            flags = 0,
                            encColorFormat = encColorFormat,
                            encStride = encStride,
                            encSliceHeight = encSliceHeight,
                            useBt709 = outUseBt709
                        )
                        queued = true
                        break
                    }
                    drainEncoder()
                }

                if (!queued) {
                    throw IllegalStateException("Timed out waiting for hardware encoder input buffer on frame ${outFrameCount + 1}")
                }

                drainEncoder()
                outFrameCount++
                onProgress(
                    outFrameCount,
                    max(outFrameCount, totalOutFrames),
                    0,
                    isVulkan,
                    sceneCutsSkipped,
                    if (enableRife) "Interpolating & Encoding • Frame $outFrameCount / ${max(outFrameCount, totalOutFrames)}"
                    else "Encoding • Frame $outFrameCount / ${max(outFrameCount, totalOutFrames)}"
                )
                return null
            }

            while (!encoderDone) {
                currentCoroutineContext().ensureActive()
                if (cancelFlag.get()) {
                    if (upscalerInitialized) upscaler.nativeCancel()
                    rife?.nativeCancel()
                    return VideoPipelineResult(
                        status = 1,
                        outputFrames = outFrameCount,
                        sceneCutsSkipped = sceneCutsSkipped,
                        outputWidth = outDisplayWidth,
                        outputHeight = outDisplayHeight,
                        outputFps = effectiveOutputFps,
                        outputCodecLabel = outputCodecLabel,
                        statusNote = combinedNotice
                    )
                }

                // 1. Feed compressed video packets to decoder
                if (!inputDone) {
                    currentStage = "Decode"
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)
                        if (buf == null) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                        } else {
                            val sampleSize = videoExtractor.readSampleData(buf, 0)
                            val pts = if (sampleSize >= 0) videoExtractor.sampleTime else 0L
                            val reachedTrimLimit = maxDurationUs != null && sampleSize >= 0 && pts >= maxDurationUs
                            if (sampleSize < 0 || reachedTrimLimit) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                videoExtractor.advance()
                            }
                        }
                    }
                }

                // 2. Drain decoded frame -> optional RIFE interpolation -> optional Real-ESRGAN + GFPGAN + CAS -> encoder
                if (!decoderDone) {
                    currentStage = "Decode"
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        updateDecoderFormat(decoder.outputFormat)
                    } else if (outIdx >= 0) {
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (decInfo.size > 0 && !cancelFlag.get()) {
                            val decUseBt709 = when (decColorStandard) {
                                MediaFormat.COLOR_STANDARD_BT709 -> true
                                MediaFormat.COLOR_STANDARD_BT601_NTSC,
                                MediaFormat.COLOR_STANDARD_BT601_PAL -> false
                                else -> max(inWidth, inHeight) >= 1280 || inHeight >= 720
                            }
                            val decFullRange = decColorRange == MediaFormat.COLOR_RANGE_FULL

                            var image: Image? = null
                            var decodeCopyOk = false
                            try {
                                image = try {
                                    decoder.getOutputImage(outIdx)
                                } catch (_: Exception) {
                                    null
                                }
                                if (image != null) {
                                    yuv420ImageToRgba(
                                        image = image,
                                        outRgba = currRgba,
                                        width = inWidth,
                                        height = inHeight,
                                        useBt709 = decUseBt709,
                                        fullRange = decFullRange
                                    )
                                } else {
                                    val buf = decoder.getOutputBuffer(outIdx)
                                    if (buf != null) {
                                        yuv420BufferToRgba(
                                            buf = buf,
                                            offset = decInfo.offset,
                                            outRgba = currRgba,
                                            width = inWidth,
                                            height = inHeight,
                                            stride = decStride,
                                            sliceHeight = decSliceHeight,
                                            cropLeft = decCropLeft,
                                            cropTop = decCropTop,
                                            colorFormat = decColorFormat,
                                            useBt709 = decUseBt709,
                                            fullRange = decFullRange
                                        )
                                    }
                                }
                                decodeCopyOk = true
                            } finally {
                                runCatching { image?.close() }
                                if (decodeCopyOk) {
                                    decoder.releaseOutputBuffer(outIdx, false)
                                } else {
                                    runCatching { decoder.releaseOutputBuffer(outIdx, false) }
                                }
                            }

                            val currPtsUs = decInfo.presentationTimeUs
                            val beyondTrim = maxDurationUs != null && currPtsUs >= maxDurationUs && outFrameCount > 0
                            if (!beyondTrim) {
                                emitFirstFrameThumbnail(currRgba)
                            }
                            if (beyondTrim) {
                                // Skip decoded tail frames past trim boundary
                            } else if (!enableRife || rife == null) {
                                processAndEncodeFrame(currRgba, currPtsUs, forceFaceDetect = (outFrameCount == 0))?.let {
                                    return it
                                }
                            } else if (!hasPrevFrame) {
                                processAndEncodeFrame(currRgba, currPtsUs, forceFaceDetect = true)?.let {
                                    return it
                                }
                                val tmp = prevRgba
                                prevRgba = currRgba
                                currRgba = tmp
                                prevPtsUs = currPtsUs
                                hasPrevFrame = true
                            } else {
                                currentStage = "Interpolate"
                                val rifeRes = rife.nativeInterpolateRgba(
                                    prevRgba,
                                    currRgba,
                                    midRgba,
                                    inWidth,
                                    inHeight,
                                    0.5f,
                                    sceneCutThreshold
                                )
                                when (rifeRes) {
                                    NativeRife.RESULT_CANCELLED -> {
                                        return VideoPipelineResult(
                                            status = 1,
                                            outputFrames = outFrameCount,
                                            sceneCutsSkipped = sceneCutsSkipped,
                                            outputWidth = outDisplayWidth,
                                            outputHeight = outDisplayHeight,
                                            outputFps = effectiveOutputFps,
                                            outputCodecLabel = outputCodecLabel,
                                            statusNote = combinedNotice
                                        )
                                    }
                                    NativeRife.RESULT_ERROR -> {
                                        val errMsg = "Interpolate error: RIFE frame interpolation failed on frame ${outFrameCount + 1}."
                                        Log.e(TAG, errMsg)
                                        return VideoPipelineResult(
                                            status = -1,
                                            outputFrames = outFrameCount,
                                            sceneCutsSkipped = sceneCutsSkipped,
                                            outputWidth = outDisplayWidth,
                                            outputHeight = outDisplayHeight,
                                            outputFps = effectiveOutputFps,
                                            outputCodecLabel = outputCodecLabel,
                                            statusNote = combinedNotice,
                                            errorMessage = errMsg
                                        )
                                    }
                                    NativeRife.RESULT_SCENE_CUT -> {
                                        sceneCutsSkipped++
                                    }
                                }

                                val wasSceneCut = (rifeRes == NativeRife.RESULT_SCENE_CUT)
                                val midPtsUs = if (currPtsUs > prevPtsUs) {
                                    prevPtsUs + (currPtsUs - prevPtsUs) / 2L
                                } else {
                                    prevPtsUs
                                }

                                processAndEncodeFrame(midRgba, midPtsUs, forceFaceDetect = false)?.let {
                                    return it
                                }

                                processAndEncodeFrame(currRgba, currPtsUs, forceFaceDetect = wasSceneCut)?.let {
                                    return it
                                }

                                val tmp = prevRgba
                                prevRgba = currRgba
                                currRgba = tmp
                                prevPtsUs = currPtsUs
                            }
                        } else {
                            decoder.releaseOutputBuffer(outIdx, false)
                        }

                        if (isEos) {
                            decoderDone = true
                            currentStage = "Encode"
                            for (attempt in 0 until MAX_ENCODER_DEQUEUE_RETRIES) {
                                val encInIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                                if (encInIdx >= 0) {
                                    encoder.queueInputBuffer(
                                        encInIdx,
                                        0,
                                        0,
                                        0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    eosQueuedToEncoder = true
                                    break
                                }
                                drainEncoder()
                            }
                        }
                    }
                } else if (!eosQueuedToEncoder) {
                    currentStage = "Encode"
                    val encInIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (encInIdx >= 0) {
                        encoder.queueInputBuffer(
                            encInIdx,
                            0,
                            0,
                            0L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        eosQueuedToEncoder = true
                    }
                }

                // 3. Drain encoder -> MediaMuxer
                drainEncoder()
                if (decoderDone && !encoderDone) {
                    emptyEosDrainCycles++
                    if (emptyEosDrainCycles > 1000) {
                        throw IllegalStateException("Timed out waiting for hardware encoder EOS after $outFrameCount frames")
                    }
                }
            }

            // 4. Passthrough original audio track verbatim (no re-encoding, trimmed if maxDurationUs set)
            if (muxerStarted && audioExtractor != null && muxerAudioTrack != -1 && !cancelFlag.get()) {
                currentStage = "Muxer audio"
                val audioBuf = ByteBuffer.allocate(512 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                while (!cancelFlag.get()) {
                    audioBuf.clear()
                    val sampleSize = audioExtractor.readSampleData(audioBuf, 0)
                    if (sampleSize < 0) break
                    val audioPtsUs = audioExtractor.sampleTime
                    if (maxDurationUs != null && audioPtsUs >= maxDurationUs) {
                        break
                    }
                    audioInfo.offset = 0
                    audioInfo.size = sampleSize
                    audioInfo.presentationTimeUs = audioPtsUs
                    audioInfo.flags = audioExtractor.sampleFlags
                    muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                    audioExtractor.advance()
                }
            }

            return VideoPipelineResult(
                status = if (cancelFlag.get()) 1 else 0,
                outputFrames = outFrameCount,
                sceneCutsSkipped = sceneCutsSkipped,
                outputWidth = outDisplayWidth,
                outputHeight = outDisplayHeight,
                outputFps = effectiveOutputFps,
                outputCodecLabel = outputCodecLabel,
                statusNote = combinedNotice
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            val diagnosticMessage = "$currentStage error: $detail"
            Log.e(TAG, "Video enhancement failed at stage [$currentStage] (frame=$outFrameCount): $detail", e)
            return VideoPipelineResult(
                status = -1,
                outputFrames = outFrameCount,
                sceneCutsSkipped = sceneCutsSkipped,
                outputWidth = outDisplayWidth,
                outputHeight = outDisplayHeight,
                outputFps = effectiveOutputFps,
                outputCodecLabel = outputCodecLabel,
                statusNote = combinedNotice,
                errorMessage = diagnosticMessage
            )
        } finally {
            try { faceSession?.close() } catch (_: Exception) {}
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { videoExtractor?.release() } catch (_: Exception) {}
            try { audioExtractor?.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            // Keep NativeUpscaler NCNN/Vulkan pipeline cached across video & photo runs
            try { if (rifeInitialized) rife?.nativeRelease() } catch (_: Exception) {}
        }
    }

    private fun formatCompactRes(width: Int, height: Int): String {
        val shortEdge = min(width, height)
        val longEdge = max(width, height)
        return when {
            shortEdge >= 2160 || longEdge >= 3840 -> "4K"
            shortEdge >= 1440 || longEdge >= 2560 -> "1440p"
            shortEdge >= 1080 || longEdge >= 1920 -> "1080p"
            shortEdge >= 720 || longEdge >= 1280 -> "720p"
            shortEdge > 0 -> "${shortEdge}p"
            else -> "${width}x${height}"
        }
    }

    private fun resizeRgbaBilinear(
        src: ByteArray,
        srcW: Int,
        srcH: Int,
        dst: ByteArray,
        dstW: Int,
        dstH: Int
    ) {
        if (srcW == dstW && srcH == dstH) {
            System.arraycopy(src, 0, dst, 0, min(src.size, dst.size))
            return
        }
        val scaleX = srcW.toFloat() / dstW.toFloat()
        val scaleY = srcH.toFloat() / dstH.toFloat()

        for (y in 0 until dstH) {
            val fy = ((y + 0.5f) * scaleY - 0.5f).coerceIn(0f, (srcH - 1).toFloat())
            val y0 = fy.toInt().coerceIn(0, srcH - 1)
            val y1 = min(y0 + 1, srcH - 1)
            val wy = fy - y0
            val invWy = 1f - wy

            val row0 = y0 * srcW
            val row1 = y1 * srcW
            val dstRow = y * dstW

            for (x in 0 until dstW) {
                val fx = ((x + 0.5f) * scaleX - 0.5f).coerceIn(0f, (srcW - 1).toFloat())
                val x0 = fx.toInt().coerceIn(0, srcW - 1)
                val x1 = min(x0 + 1, srcW - 1)
                val wx = fx - x0
                val invWx = 1f - wx

                val w00 = invWx * invWy
                val w10 = wx * invWy
                val w01 = invWx * wy
                val w11 = wx * wy

                val i00 = (row0 + x0) * 4
                val i10 = (row0 + x1) * 4
                val i01 = (row1 + x0) * 4
                val i11 = (row1 + x1) * 4

                val r = ((src[i00].toInt() and 0xFF) * w00 +
                    (src[i10].toInt() and 0xFF) * w10 +
                    (src[i01].toInt() and 0xFF) * w01 +
                    (src[i11].toInt() and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val g = ((src[i00 + 1].toInt() and 0xFF) * w00 +
                    (src[i10 + 1].toInt() and 0xFF) * w10 +
                    (src[i01 + 1].toInt() and 0xFF) * w01 +
                    (src[i11 + 1].toInt() and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val b = ((src[i00 + 2].toInt() and 0xFF) * w00 +
                    (src[i10 + 2].toInt() and 0xFF) * w10 +
                    (src[i01 + 2].toInt() and 0xFF) * w01 +
                    (src[i11 + 2].toInt() and 0xFF) * w11).roundToInt().coerceIn(0, 255)

                val outIdx = (dstRow + x) * 4
                dst[outIdx] = r.toByte()
                dst[outIdx + 1] = g.toByte()
                dst[outIdx + 2] = b.toByte()
                dst[outIdx + 3] = 0xFF.toByte()
            }
        }
    }

    private fun yuv420ImageToRgba(
        image: Image,
        outRgba: ByteArray,
        width: Int,
        height: Int,
        useBt709: Boolean,
        fullRange: Boolean
    ) {
        val planes = image.planes
        if (planes.size < 3) return
        val yBuf = planes[0].buffer
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer

        val yRowStride = planes[0].rowStride
        val yPixStride = planes[0].pixelStride
        val uRowStride = planes[1].rowStride
        val uPixStride = planes[1].pixelStride
        val vRowStride = planes[2].rowStride
        val vPixStride = planes[2].pixelStride

        val crop = image.cropRect
        val cropLeft = crop.left.coerceIn(0, max(0, image.width - 1))
        val cropTop = crop.top.coerceIn(0, max(0, image.height - 1))
        val copyW = min(width, (crop.width().takeIf { it > 0 } ?: image.width)).coerceAtMost(image.width - cropLeft)
        val copyH = min(height, (crop.height().takeIf { it > 0 } ?: image.height)).coerceAtMost(image.height - cropTop)

        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()
        if (yLimit <= 0 || uLimit <= 0 || vLimit <= 0) return

        for (y in 0 until copyH) {
            val srcY = cropTop + y
            val yRowOffset = srcY * yRowStride
            val uvRow = srcY shr 1
            val uRowOffset = uvRow * uRowStride
            val vRowOffset = uvRow * vRowStride
            val outRowOffset = y * width * 4

            for (x in 0 until copyW) {
                val srcX = cropLeft + x
                val yIdx = (yRowOffset + srcX * yPixStride).coerceIn(0, yLimit - 1)
                val yRaw = yBuf.get(yIdx).toInt() and 0xFF

                val uvCol = srcX shr 1
                val uIdx = (uRowOffset + uvCol * uPixStride).coerceIn(0, uLimit - 1)
                val vIdx = (vRowOffset + uvCol * vPixStride).coerceIn(0, vLimit - 1)
                val uRaw = (uBuf.get(uIdx).toInt() and 0xFF) - 128
                val vRaw = (vBuf.get(vIdx).toInt() and 0xFF) - 128

                writeRgbFromYuv(
                    yRaw = yRaw,
                    uSigned = uRaw,
                    vSigned = vRaw,
                    useBt709 = useBt709,
                    fullRange = fullRange,
                    outRgba = outRgba,
                    outIdx = outRowOffset + x * 4
                )
            }
        }
    }

    private fun yuv420BufferToRgba(
        buf: ByteBuffer,
        offset: Int,
        outRgba: ByteArray,
        width: Int,
        height: Int,
        stride: Int,
        sliceHeight: Int,
        cropLeft: Int,
        cropTop: Int,
        colorFormat: Int,
        useBt709: Boolean,
        fullRange: Boolean
    ) {
        val safeStride = stride.coerceAtLeast(width)
        val safeSliceH = sliceHeight.coerceAtLeast(height)
        val yPlaneSize = safeStride * safeSliceH
        val bufLimit = buf.limit()
        val isPlanar = colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar ||
            colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420PackedPlanar
        val chromaStride = (safeStride + 1) shr 1
        val chromaHeight = (safeSliceH + 1) shr 1
        val uPlaneSize = chromaStride * chromaHeight

        for (y in 0 until height) {
            val srcY = cropTop + y
            val yRowOffset = offset + srcY * safeStride
            val uvRow = srcY shr 1
            val outRowOffset = y * width * 4

            for (x in 0 until width) {
                val srcX = cropLeft + x
                val yIdx = (yRowOffset + srcX).coerceIn(0, bufLimit - 1)
                val yRaw = buf.get(yIdx).toInt() and 0xFF

                val uvCol = srcX shr 1
                val uRaw: Int
                val vRaw: Int
                if (isPlanar) {
                    val uIdx = (offset + yPlaneSize + uvRow * chromaStride + uvCol).coerceIn(0, bufLimit - 1)
                    val vIdx = (offset + yPlaneSize + uPlaneSize + uvRow * chromaStride + uvCol).coerceIn(0, bufLimit - 1)
                    uRaw = (buf.get(uIdx).toInt() and 0xFF) - 128
                    vRaw = (buf.get(vIdx).toInt() and 0xFF) - 128
                } else {
                    // Semi-planar NV12 (interleaved U, V)
                    val uvIdx = (offset + yPlaneSize + uvRow * safeStride + uvCol * 2).coerceIn(0, bufLimit - 2)
                    uRaw = (buf.get(uvIdx).toInt() and 0xFF) - 128
                    vRaw = (buf.get(uvIdx + 1).toInt() and 0xFF) - 128
                }

                writeRgbFromYuv(
                    yRaw = yRaw,
                    uSigned = uRaw,
                    vSigned = vRaw,
                    useBt709 = useBt709,
                    fullRange = fullRange,
                    outRgba = outRgba,
                    outIdx = outRowOffset + x * 4
                )
            }
        }
    }

    private fun writeRgbFromYuv(
        yRaw: Int,
        uSigned: Int,
        vSigned: Int,
        useBt709: Boolean,
        fullRange: Boolean,
        outRgba: ByteArray,
        outIdx: Int
    ) {
        val r: Int
        val g: Int
        val b: Int
        if (fullRange) {
            if (useBt709) {
                r = (yRaw + ((403 * vSigned + 128) shr 8)).coerceIn(0, 255)
                g = (yRaw - ((48 * uSigned + 120 * vSigned - 128) shr 8)).coerceIn(0, 255)
                b = (yRaw + ((475 * uSigned + 128) shr 8)).coerceIn(0, 255)
            } else {
                r = (yRaw + ((359 * vSigned + 128) shr 8)).coerceIn(0, 255)
                g = (yRaw - ((88 * uSigned + 183 * vSigned - 128) shr 8)).coerceIn(0, 255)
                b = (yRaw + ((454 * uSigned + 128) shr 8)).coerceIn(0, 255)
            }
        } else {
            val yAdj = (yRaw - 16).coerceAtLeast(0)
            val c = 298 * yAdj
            if (useBt709) {
                // ITU-R BT.709 limited range -> full range RGB
                r = ((c + 459 * vSigned + 128) shr 8).coerceIn(0, 255)
                g = ((c - 55 * uSigned - 136 * vSigned + 128) shr 8).coerceIn(0, 255)
                b = ((c + 541 * uSigned + 128) shr 8).coerceIn(0, 255)
            } else {
                // ITU-R BT.601 limited range -> full range RGB
                r = ((c + 409 * vSigned + 128) shr 8).coerceIn(0, 255)
                g = ((c - 100 * uSigned - 208 * vSigned + 128) shr 8).coerceIn(0, 255)
                b = ((c + 516 * uSigned + 128) shr 8).coerceIn(0, 255)
            }
        }

        outRgba[outIdx] = r.toByte()
        outRgba[outIdx + 1] = g.toByte()
        outRgba[outIdx + 2] = b.toByte()
        outRgba[outIdx + 3] = 0xFF.toByte()
    }

    private fun queueRgbaToEncoder(
        encoder: MediaCodec,
        encInIdx: Int,
        rgba: ByteArray,
        width: Int,
        height: Int,
        ptsUs: Long,
        flags: Int,
        encColorFormat: Int,
        encStride: Int,
        encSliceHeight: Int,
        useBt709: Boolean
    ) {
        val inImage = try {
            encoder.getInputImage(encInIdx)
        } catch (_: Exception) {
            null
        }

        if (inImage != null) {
            var queued = false
            try {
                val bufferSize = writeRgbaToYuvImage(rgba, inImage, width, height, useBt709)
                // Never read or close inImage after queueInputBuffer; MediaCodec closes/invalidates it.
                encoder.queueInputBuffer(encInIdx, 0, bufferSize, ptsUs, flags)
                queued = true
            } catch (t: Throwable) {
                if (!queued) {
                    runCatching { inImage.close() }
                }
                throw t
            }
            return
        }

        val inputBuf = encoder.getInputBuffer(encInIdx)
            ?: throw IllegalStateException("Encoder returned neither Image nor ByteBuffer for input index $encInIdx")
        val bytesWritten = writeRgbaToYuvBuffer(
            rgba = rgba,
            dstBuf = inputBuf,
            width = width,
            height = height,
            colorFormat = encColorFormat,
            stride = encStride,
            sliceHeight = encSliceHeight,
            useBt709 = useBt709
        )
        encoder.queueInputBuffer(encInIdx, 0, bytesWritten, ptsUs, flags)
    }

    private fun writeRgbaToYuvImage(
        rgba: ByteArray,
        image: Image,
        width: Int,
        height: Int,
        useBt709: Boolean
    ): Int {
        val planes = image.planes
        if (planes.size < 3) {
            throw IllegalStateException("Encoder input Image has ${planes.size} planes; expected 3")
        }
        val yBuf = planes[0].buffer
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer

        val yRowStride = planes[0].rowStride
        val yPixStride = planes[0].pixelStride
        val uRowStride = planes[1].rowStride
        val uPixStride = planes[1].pixelStride
        val vRowStride = planes[2].rowStride
        val vPixStride = planes[2].pixelStride

        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        for (y in 0 until height) {
            val yRowOffset = y * yRowStride
            val srcRow = y * width
            val isEvenY = (y and 1) == 0
            val uvRow = y shr 1
            val uRowOffset = uvRow * uRowStride
            val vRowOffset = uvRow * vRowStride

            for (x in 0 until width) {
                val idx = (srcRow + x) * 4
                val r = rgba[idx].toInt() and 0xFF
                val g = rgba[idx + 1].toInt() and 0xFF
                val b = rgba[idx + 2].toInt() and 0xFF

                val yVal = computeLuma(r, g, b, useBt709)
                val yPos = yRowOffset + x * yPixStride
                if (yPos < yLimit) {
                    yBuf.put(yPos, yVal.toByte())
                }

                if (isEvenY && (x and 1) == 0) {
                    val x1 = min(x + 1, width - 1)
                    val y1 = min(y + 1, height - 1)
                    val i01 = (y * width + x1) * 4
                    val i10 = (y1 * width + x) * 4
                    val i11 = (y1 * width + x1) * 4

                    val avgR = (r + (rgba[i01].toInt() and 0xFF) + (rgba[i10].toInt() and 0xFF) + (rgba[i11].toInt() and 0xFF) + 2) shr 2
                    val avgG = (g + (rgba[i01 + 1].toInt() and 0xFF) + (rgba[i10 + 1].toInt() and 0xFF) + (rgba[i11 + 1].toInt() and 0xFF) + 2) shr 2
                    val avgB = (b + (rgba[i01 + 2].toInt() and 0xFF) + (rgba[i10 + 2].toInt() and 0xFF) + (rgba[i11 + 2].toInt() and 0xFF) + 2) shr 2

                    val uVal = computeCb(avgR, avgG, avgB, useBt709)
                    val vVal = computeCr(avgR, avgG, avgB, useBt709)

                    val uvCol = x shr 1
                    val uPos = uRowOffset + uvCol * uPixStride
                    val vPos = vRowOffset + uvCol * vPixStride
                    if (uPos < uLimit) uBuf.put(uPos, uVal.toByte())
                    if (vPos < vLimit) vBuf.put(vPos, vVal.toByte())
                }
            }
        }

        return if (yLimit > yRowStride * height + yRowStride) {
            yLimit
        } else if (uPixStride == 1 && vPixStride == 1) {
            yLimit + uLimit + vLimit
        } else {
            val uvSpan = max(uLimit, vLimit)
            val alignedUvSpan = if ((uvSpan and 1) == 1) uvSpan + 1 else uvSpan
            yLimit + alignedUvSpan
        }
    }

    private fun writeRgbaToYuvBuffer(
        rgba: ByteArray,
        dstBuf: ByteBuffer,
        width: Int,
        height: Int,
        colorFormat: Int,
        stride: Int,
        sliceHeight: Int,
        useBt709: Boolean
    ): Int {
        dstBuf.clear()
        val safeStride = stride.coerceAtLeast(width)
        val safeSliceH = sliceHeight.coerceAtLeast(height)
        val yPlaneSize = safeStride * safeSliceH
        val isPlanar = colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar ||
            colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420PackedPlanar
        val chromaStride = (safeStride + 1) shr 1
        val chromaHeight = (safeSliceH + 1) shr 1
        val uPlaneSize = chromaStride * chromaHeight
        val bufLimit = dstBuf.limit()

        for (y in 0 until height) {
            val yRowOffset = y * safeStride
            val srcRow = y * width
            val isEvenY = (y and 1) == 0
            val uvRow = y shr 1

            for (x in 0 until width) {
                val idx = (srcRow + x) * 4
                val r = rgba[idx].toInt() and 0xFF
                val g = rgba[idx + 1].toInt() and 0xFF
                val b = rgba[idx + 2].toInt() and 0xFF

                val yPos = yRowOffset + x
                if (yPos < bufLimit) {
                    dstBuf.put(yPos, computeLuma(r, g, b, useBt709).toByte())
                }

                if (isEvenY && (x and 1) == 0) {
                    val x1 = min(x + 1, width - 1)
                    val y1 = min(y + 1, height - 1)
                    val i01 = (y * width + x1) * 4
                    val i10 = (y1 * width + x) * 4
                    val i11 = (y1 * width + x1) * 4

                    val avgR = (r + (rgba[i01].toInt() and 0xFF) + (rgba[i10].toInt() and 0xFF) + (rgba[i11].toInt() and 0xFF) + 2) shr 2
                    val avgG = (g + (rgba[i01 + 1].toInt() and 0xFF) + (rgba[i10 + 1].toInt() and 0xFF) + (rgba[i11 + 1].toInt() and 0xFF) + 2) shr 2
                    val avgB = (b + (rgba[i01 + 2].toInt() and 0xFF) + (rgba[i10 + 2].toInt() and 0xFF) + (rgba[i11 + 2].toInt() and 0xFF) + 2) shr 2

                    val uVal = computeCb(avgR, avgG, avgB, useBt709).toByte()
                    val vVal = computeCr(avgR, avgG, avgB, useBt709).toByte()
                    val uvCol = x shr 1

                    if (isPlanar) {
                        val uPos = yPlaneSize + uvRow * chromaStride + uvCol
                        val vPos = yPlaneSize + uPlaneSize + uvRow * chromaStride + uvCol
                        if (uPos < bufLimit) dstBuf.put(uPos, uVal)
                        if (vPos < bufLimit) dstBuf.put(vPos, vVal)
                    } else {
                        val uvPos = yPlaneSize + uvRow * safeStride + uvCol * 2
                        if (uvPos + 1 < bufLimit) {
                            dstBuf.put(uvPos, uVal)
                            dstBuf.put(uvPos + 1, vVal)
                        }
                    }
                }
            }
        }

        val totalWritten = if (isPlanar) {
            yPlaneSize + uPlaneSize * 2
        } else {
            yPlaneSize + safeStride * chromaHeight
        }
        return min(totalWritten, bufLimit)
    }

    private fun computeLuma(r: Int, g: Int, b: Int, useBt709: Boolean): Int {
        val y = if (useBt709) {
            ((47 * r + 157 * g + 16 * b + 128) shr 8) + 16
        } else {
            ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
        }
        return y.coerceIn(0, 255)
    }

    private fun computeCb(r: Int, g: Int, b: Int, useBt709: Boolean): Int {
        val cb = if (useBt709) {
            ((-26 * r - 86 * g + 112 * b + 128) shr 8) + 128
        } else {
            ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
        }
        return cb.coerceIn(0, 255)
    }

    private fun computeCr(r: Int, g: Int, b: Int, useBt709: Boolean): Int {
        val cr = if (useBt709) {
            ((112 * r - 102 * g - 10 * b + 128) shr 8) + 128
        } else {
            ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
        }
        return cr.coerceIn(0, 255)
    }
}
