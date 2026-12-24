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
import com.topaz.enhancer.VideoMetadata
import com.topaz.enhancer.native.NativeRife
import com.topaz.enhancer.native.NativeUpscaler
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class VideoPipelineResult(
    val status: Int,
    val outputFrames: Int = 0,
    val sceneCutsSkipped: Int = 0,
    val outputWidth: Int = 0,
    val outputHeight: Int = 0,
    val outputFps: Float = 0f
)

class VideoPipeline(private val context: Context) {

    companion object {
        private const val TAG = "VideoPipeline"
        private const val TIMEOUT_US = 10_000L
        private const val MAX_ENCODER_DEQUEUE_RETRIES = 200
    }

    fun extractMetadata(uri: Uri): VideoMetadata? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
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
            VideoMetadata(width, height, durationMs, fps, estimatedFrames)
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

    /**
     * Streaming frame-by-frame video enhancer supporting:
     * - Upscale Only (scale = 2 or 4, enableRife = false)
     * - Smooth 60fps Only (scale = 1, enableRife = true)
     * - Upscale + Smooth 60fps (scale = 2 or 4, enableRife = true; RIFE runs at original resolution first)
     */
    fun upscaleVideo(
        inputUri: Uri,
        outputFile: File,
        modelAssetPath: String,
        scale: Int,
        polishStrength: Float,
        enableRife: Boolean,
        sceneCutThreshold: Float,
        cancelFlag: AtomicBoolean,
        onProgress: (
            completedFrames: Int,
            totalFrames: Int,
            currentTileProgress: Int,
            isVulkan: Boolean,
            sceneCutsSkipped: Int
        ) -> Unit
    ): VideoPipelineResult {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        val metadata = extractMetadata(inputUri) ?: return VideoPipelineResult(-1)
        val totalOutFrames = if (enableRife) {
            max(1, metadata.estimatedFrames * 2 - 1)
        } else {
            max(1, metadata.estimatedFrames)
        }

        val needUpscaler = scale > 1
        val upscaler = NativeUpscaler()
        var upscalerInitialized = false
        var upscalerVulkan = false
        if (needUpscaler) {
            if (!upscaler.nativeInit(context.assets, modelAssetPath)) {
                Log.e(TAG, "Failed to initialize NativeUpscaler with $modelAssetPath")
                return VideoPipelineResult(-1)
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
                return VideoPipelineResult(-1)
            }
            rifeInitialized = true
            rifeVulkan = rife.nativeIsUsingVulkan()
        }

        val isVulkan = (needUpscaler && upscalerVulkan) || (enableRife && rifeVulkan)

        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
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
                return VideoPipelineResult(-1)
            }

            videoExtractor.selectTrack(videoTrackIndex)
            val inWidth = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val inHeight = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val outWidth = inWidth * scale
            val outHeight = inHeight * scale
            val inputFps = (readFrameRate(videoFormat) ?: metadata.fps).coerceAtLeast(1f)
            val outputFps = if (enableRife) inputFps * 2f else inputFps

            // Configure Hardware H.264 Encoder
            val encoderFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outWidth, outHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                val bitrate = (outWidth * outHeight * outputFps * 0.14f).toInt().coerceIn(4_000_000, 50_000_000)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, outputFps.roundToInt().coerceAtLeast(1))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            // Configure Hardware Decoder
            val inMime = videoFormat.getString(MediaFormat.KEY_MIME)!!
            videoFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            decoder = MediaCodec.createDecoderByType(inMime)
            decoder.configure(videoFormat, null, null, 0)
            decoder.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerVideoTrack = -1
            var muxerAudioTrack = -1

            if (audioTrackIndex != -1 && audioFormat != null) {
                audioExtractor = MediaExtractor().apply {
                    setDataSource(context, inputUri, null)
                    selectTrack(audioTrackIndex)
                }
            }

            // Pre-allocate reusable frame buffers to keep RAM bounded
            val frameRgbaBytes = inWidth * inHeight * 4
            var prevRgba = if (enableRife) ByteArray(frameRgbaBytes) else ByteArray(0)
            var currRgba = ByteArray(frameRgbaBytes)
            val midRgba = if (enableRife) ByteArray(frameRgbaBytes) else ByteArray(0)
            val outRgba = ByteArray(outWidth * outHeight * 4)
            val outYuv = ByteArray(outWidth * outHeight * 3 / 2)

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var outFrameCount = 0
            var sceneCutsSkipped = 0
            var hasPrevFrame = false
            var prevPtsUs = 0L

            fun drainEncoder() {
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
                        val encodedData = encoder.getOutputBuffer(encOutIdx)!!
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encInfo.size > 0 && muxerStarted) {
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

            fun processAndEncodeFrame(rgba: ByteArray, ptsUs: Long): Int {
                if (cancelFlag.get()) {
                    return 1
                }

                if (needUpscaler) {
                    val res = upscaler.nativeUpscaleRgba(
                        rgba,
                        inWidth,
                        inHeight,
                        outRgba,
                        polishStrength,
                        scale
                    ) { tilePct ->
                        onProgress(
                            outFrameCount,
                            max(outFrameCount + 1, totalOutFrames),
                            tilePct,
                            isVulkan,
                            sceneCutsSkipped
                        )
                    }
                    if (res != NativeUpscaler.RESULT_SUCCESS) {
                        return res
                    }
                } else {
                    System.arraycopy(rgba, 0, outRgba, 0, outRgba.size)
                    if (polishStrength > 0.001f) {
                        upscaler.nativePolishRgba(outRgba, outWidth, outHeight, polishStrength)
                    }
                }

                if (cancelFlag.get()) {
                    return 1
                }

                rgbaToNv12(outRgba, outYuv, outWidth, outHeight)

                var queued = false
                for (attempt in 0 until MAX_ENCODER_DEQUEUE_RETRIES) {
                    if (cancelFlag.get()) return 1
                    val encInIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (encInIdx >= 0) {
                        val encBuf = encoder.getInputBuffer(encInIdx)!!
                        encBuf.clear()
                        encBuf.put(outYuv, 0, min(encBuf.remaining(), outYuv.size))
                        encoder.queueInputBuffer(encInIdx, 0, outYuv.size, ptsUs, 0)
                        queued = true
                        break
                    }
                    drainEncoder()
                }

                if (!queued) {
                    Log.e(TAG, "Timed out waiting for encoder input buffer")
                    return -1
                }

                drainEncoder()
                outFrameCount++
                onProgress(
                    outFrameCount,
                    max(outFrameCount, totalOutFrames),
                    0,
                    isVulkan,
                    sceneCutsSkipped
                )
                return 0
            }

            while (!encoderDone) {
                if (cancelFlag.get()) {
                    if (upscalerInitialized) upscaler.nativeCancel()
                    rife?.nativeCancel()
                    return VideoPipelineResult(1, outFrameCount, sceneCutsSkipped, outWidth, outHeight, outputFps)
                }

                // 1. Feed compressed video packets to decoder
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = videoExtractor.readSampleData(buf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = videoExtractor.sampleTime
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                // 2. Drain decoded frame -> optional RIFE interpolation -> optional Real-ESRGAN + CAS -> encoder
                if (!decoderDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                    if (outIdx >= 0) {
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (decInfo.size > 0 && !cancelFlag.get()) {
                            val image = decoder.getOutputImage(outIdx)
                            if (image != null) {
                                yuv420ImageToRgba(image, currRgba, inWidth, inHeight)
                                image.close()
                            } else {
                                val buf = decoder.getOutputBuffer(outIdx)
                                if (buf != null) {
                                    yuv420BufferToRgba(buf, currRgba, inWidth, inHeight)
                                }
                            }
                            decoder.releaseOutputBuffer(outIdx, false)

                            val currPtsUs = decInfo.presentationTimeUs
                            if (!enableRife || rife == null) {
                                val status = processAndEncodeFrame(currRgba, currPtsUs)
                                if (status != 0) {
                                    return VideoPipelineResult(status, outFrameCount, sceneCutsSkipped, outWidth, outHeight, outputFps)
                                }
                            } else if (!hasPrevFrame) {
                                val status = processAndEncodeFrame(currRgba, currPtsUs)
                                if (status != 0) {
                                    return VideoPipelineResult(status, outFrameCount, sceneCutsSkipped, outWidth, outHeight, outputFps)
                                }
                                val tmp = prevRgba
                                prevRgba = currRgba
                                currRgba = tmp
                                prevPtsUs = currPtsUs
                                hasPrevFrame = true
                            } else {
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
                                        return VideoPipelineResult(1, outFrameCount, sceneCutsSkipped, outWidth, outHeight, outputFps)
                                    }
                                    NativeRife.RESULT_ERROR -> {
                                        return VideoPipelineResult(-1, outFrameCount, sceneCutsSkipped, outWidth, outHeight, outputFps)
                                    }
                                    NativeRife.RESULT_SCENE_CUT -> {
                                        sceneCutsSkipped++
                                    }
                                }

                                val midPtsUs = if (currPtsUs > prevPtsUs) {
                                    prevPtsUs + (currPtsUs - prevPtsUs) / 2L
                                } else {
                                    prevPtsUs
                                }

                                val midStatus = processAndEncodeFrame(midRgba, midPtsUs)
                                if (midStatus != 0) {
                                    return VideoPipelineResult(midStatus, outFrameCount, sceneCutsSkipped, outWidth, outHeight, outputFps)
                                }

                                val currStatus = processAndEncodeFrame(currRgba, currPtsUs)
                                if (currStatus != 0) {
                                    return VideoPipelineResult(currStatus, outFrameCount, sceneCutsSkipped, outWidth, outHeight, outputFps)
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
                                    break
                                }
                                drainEncoder()
                            }
                        }
                    }
                }

                // 3. Drain encoder -> MediaMuxer
                drainEncoder()
            }

            // 4. Passthrough original audio track verbatim (no re-encoding)
            if (muxerStarted && audioExtractor != null && muxerAudioTrack != -1 && !cancelFlag.get()) {
                val audioBuf = ByteBuffer.allocate(512 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                while (!cancelFlag.get()) {
                    audioBuf.clear()
                    val sampleSize = audioExtractor.readSampleData(audioBuf, 0)
                    if (sampleSize < 0) break
                    audioInfo.offset = 0
                    audioInfo.size = sampleSize
                    audioInfo.presentationTimeUs = audioExtractor.sampleTime
                    audioInfo.flags = audioExtractor.sampleFlags
                    muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                    audioExtractor.advance()
                }
            }

            return VideoPipelineResult(
                status = if (cancelFlag.get()) 1 else 0,
                outputFrames = outFrameCount,
                sceneCutsSkipped = sceneCutsSkipped,
                outputWidth = outWidth,
                outputHeight = outHeight,
                outputFps = outputFps
            )
        } catch (e: Exception) {
            Log.e(TAG, "Video enhancement failed", e)
            return VideoPipelineResult(-1)
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { videoExtractor?.release() } catch (_: Exception) {}
            try { audioExtractor?.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { if (upscalerInitialized) upscaler.nativeRelease() } catch (_: Exception) {}
            try { if (rifeInitialized) rife?.nativeRelease() } catch (_: Exception) {}
        }
    }

    private fun yuv420ImageToRgba(image: Image, outRgba: ByteArray, width: Int, height: Int) {
        val planes = image.planes
        val yBuf = planes[0].buffer
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer

        val yRowStride = planes[0].rowStride
        val yPixStride = planes[0].pixelStride
        val uRowStride = planes[1].rowStride
        val uPixStride = planes[1].pixelStride
        val vRowStride = planes[2].rowStride
        val vPixStride = planes[2].pixelStride

        for (y in 0 until height) {
            val yRowOffset = y * yRowStride
            val uvRow = y shr 1
            val uRowOffset = uvRow * uRowStride
            val vRowOffset = uvRow * vRowStride
            for (x in 0 until width) {
                val yVal = (yBuf.get(yRowOffset + x * yPixStride).toInt() and 0xFF)
                val uvCol = x shr 1
                val uVal = (uBuf.get(uRowOffset + uvCol * uPixStride).toInt() and 0xFF) - 128
                val vVal = (vBuf.get(vRowOffset + uvCol * vPixStride).toInt() and 0xFF) - 128

                val r = (yVal + (1.370705f * vVal)).toInt().coerceIn(0, 255)
                val g = (yVal - (0.337633f * uVal) - (0.698001f * vVal)).toInt().coerceIn(0, 255)
                val b = (yVal + (1.732446f * uVal)).toInt().coerceIn(0, 255)

                val idx = (y * width + x) * 4
                outRgba[idx] = r.toByte()
                outRgba[idx + 1] = g.toByte()
                outRgba[idx + 2] = b.toByte()
                outRgba[idx + 3] = 0xFF.toByte()
            }
        }
    }

    private fun yuv420BufferToRgba(buf: ByteBuffer, outRgba: ByteArray, width: Int, height: Int) {
        val frameSize = width * height
        for (y in 0 until height) {
            for (x in 0 until width) {
                val yVal = buf.get(y * width + x).toInt() and 0xFF
                val uvIndex = frameSize + (y shr 1) * width + (x and 1.inv())
                val uVal = (buf.get(uvIndex).toInt() and 0xFF) - 128
                val vVal = (buf.get(uvIndex + 1).toInt() and 0xFF) - 128

                val r = (yVal + (1.370705f * vVal)).toInt().coerceIn(0, 255)
                val g = (yVal - (0.337633f * uVal) - (0.698001f * vVal)).toInt().coerceIn(0, 255)
                val b = (yVal + (1.732446f * uVal)).toInt().coerceIn(0, 255)

                val idx = (y * width + x) * 4
                outRgba[idx] = r.toByte()
                outRgba[idx + 1] = g.toByte()
                outRgba[idx + 2] = b.toByte()
                outRgba[idx + 3] = 0xFF.toByte()
            }
        }
    }

    private fun rgbaToNv12(rgba: ByteArray, nv12: ByteArray, width: Int, height: Int) {
        val frameSize = width * height
        var yIdx = 0
        var uvIdx = frameSize

        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = (y * width + x) * 4
                val r = rgba[idx].toInt() and 0xFF
                val g = rgba[idx + 1].toInt() and 0xFF
                val b = rgba[idx + 2].toInt() and 0xFF

                val yVal = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                nv12[yIdx++] = yVal.coerceIn(0, 255).toByte()

                if ((y and 1) == 0 && (x and 1) == 0) {
                    val uVal = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val vVal = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    nv12[uvIdx++] = uVal.coerceIn(0, 255).toByte()
                    nv12[uvIdx++] = vVal.coerceIn(0, 255).toByte()
                }
            }
        }
    }
}
