package com.topaz.enhancer.video

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import androidx.annotation.RequiresApi
import com.topaz.enhancer.BitrateTier
import com.topaz.enhancer.VideoCodecOption
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class ResolvedEncoderPlan(
    val requestedCodec: VideoCodecOption,
    val effectiveCodec: VideoCodecOption,
    val codecName: String?,
    val hevcFallbackNotice: String?,
    val outCodedWidth: Int,
    val outCodedHeight: Int,
    val outDisplayWidth: Int,
    val outDisplayHeight: Int,
    val outFps: Float,
    val bitrateBps: Int,
    val colorFormat: Int,
    val wasDownscaled: Boolean,
    val downscaleNotice: String?,
    val estimatedSizeBytes: Long
)

object VideoEncoderHelper {

    private const val MIN_TARGET_BITRATE_BPS = 2_000_000L
    private const val MAX_TARGET_BITRATE_BPS = 80_000_000L

    fun isHevcHardwareSupported(): Boolean {
        return findHardwareEncoder(VideoCodecOption.H265.mimeType) != null
    }

    fun findPreferredEncoder(mimeType: String): MediaCodecInfo? {
        return findHardwareEncoder(mimeType) ?: findAnyEncoder(mimeType)
    }

    private fun findHardwareEncoder(mimeType: String): MediaCodecInfo? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        return list.codecInfos.firstOrNull { info ->
            info.isEncoder &&
                info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) } &&
                isHardwareCodec(info)
        }
    }

    private fun findAnyEncoder(mimeType: String): MediaCodecInfo? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        return list.codecInfos.firstOrNull { info ->
            info.isEncoder &&
                info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
        }
    }

    private fun isHardwareCodec(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return Api29CodecHelper.isHardwareAccelerated(info)
        }
        val lower = info.name.lowercase()
        val isSoftware = lower.startsWith("omx.google.") ||
            lower.startsWith("c2.android.") ||
            lower.contains(".sw.") ||
            lower.contains("software")
        return !isSoftware
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private object Api29CodecHelper {
        fun isHardwareAccelerated(info: MediaCodecInfo): Boolean {
            return info.isHardwareAccelerated && !info.isSoftwareOnly
        }
    }

    fun resolveEncoderPlan(
        codedWidth: Int,
        codedHeight: Int,
        rotation: Int,
        scale: Int,
        fps: Float,
        durationMs: Long,
        requestedCodec: VideoCodecOption,
        bitrateTier: BitrateTier
    ): ResolvedEncoderPlan {
        val hevcEncoder = if (requestedCodec == VideoCodecOption.H265) {
            findHardwareEncoder(VideoCodecOption.H265.mimeType)
        } else {
            null
        }

        val effectiveCodec: VideoCodecOption
        val encoderInfo: MediaCodecInfo?
        val hevcFallbackNotice: String?

        if (requestedCodec == VideoCodecOption.H265 && hevcEncoder == null) {
            effectiveCodec = VideoCodecOption.H264
            encoderInfo = findPreferredEncoder(VideoCodecOption.H264.mimeType)
            hevcFallbackNotice = "HEVC hardware encoder unavailable on this device — using H.264"
        } else if (requestedCodec == VideoCodecOption.H265) {
            effectiveCodec = VideoCodecOption.H265
            encoderInfo = hevcEncoder
            hevcFallbackNotice = null
        } else {
            effectiveCodec = VideoCodecOption.H264
            encoderInfo = findPreferredEncoder(VideoCodecOption.H264.mimeType)
            hevcFallbackNotice = null
        }

        val safeFps = fps.coerceIn(1f, 240f)
        val desiredCodedW = makeEven((codedWidth * scale).coerceAtLeast(2))
        val desiredCodedH = makeEven((codedHeight * scale).coerceAtLeast(2))

        val codecCaps = try {
            encoderInfo?.getCapabilitiesForType(effectiveCodec.mimeType)
        } catch (_: Exception) {
            null
        }
        val videoCaps = codecCaps?.videoCapabilities
        val preferredColorFormat = selectPreferredColorFormat(codecCaps?.colorFormats)

        val (fitCodedW, fitCodedH) = fitDimensionsToEncoder(
            desiredW = desiredCodedW,
            desiredH = desiredCodedH,
            fps = safeFps,
            videoCaps = videoCaps
        )

        val wasDownscaled = fitCodedW != desiredCodedW || fitCodedH != desiredCodedH
        val isSwapped = rotation == 90 || rotation == 270
        val outDisplayW = if (isSwapped) fitCodedH else fitCodedW
        val outDisplayH = if (isSwapped) fitCodedW else fitCodedH
        val desiredDisplayW = if (isSwapped) desiredCodedH else desiredCodedW
        val desiredDisplayH = if (isSwapped) desiredCodedW else desiredCodedH

        val downscaleNotice = if (wasDownscaled) {
            "${scale}x output (${desiredDisplayW}×${desiredDisplayH}) exceeds hardware encoder limit; fitted to ${outDisplayW}×${outDisplayH}"
        } else {
            null
        }

        val bpp = bitrateTier.bppFor(effectiveCodec)
        val rawBitrate = (fitCodedW.toDouble() * fitCodedH.toDouble() * safeFps.toDouble() * bpp).toLong()
        var clampedBitrate = rawBitrate.coerceIn(MIN_TARGET_BITRATE_BPS, MAX_TARGET_BITRATE_BPS)

        val bitrateRange = videoCaps?.bitrateRange
        if (bitrateRange != null) {
            val lower = bitrateRange.lower.toLong().coerceAtLeast(100_000L)
            val upper = bitrateRange.upper.toLong().coerceAtLeast(lower)
            clampedBitrate = clampedBitrate.coerceIn(lower, upper)
        }

        val bitrateBps = clampedBitrate.coerceIn(100_000L, Int.MAX_VALUE.toLong()).toInt()
        val durationSec = (durationMs.coerceAtLeast(0L) / 1000.0)
        // Approximate video + ~128 kbps audio passthrough overhead
        val estimatedSizeBytes = ((bitrateBps.toDouble() + 128_000.0) / 8.0 * durationSec).toLong()

        return ResolvedEncoderPlan(
            requestedCodec = requestedCodec,
            effectiveCodec = effectiveCodec,
            codecName = encoderInfo?.name,
            hevcFallbackNotice = hevcFallbackNotice,
            outCodedWidth = fitCodedW,
            outCodedHeight = fitCodedH,
            outDisplayWidth = outDisplayW,
            outDisplayHeight = outDisplayH,
            outFps = safeFps,
            bitrateBps = bitrateBps,
            colorFormat = preferredColorFormat,
            wasDownscaled = wasDownscaled,
            downscaleNotice = downscaleNotice,
            estimatedSizeBytes = estimatedSizeBytes
        )
    }

    private fun selectPreferredColorFormat(formats: IntArray?): Int {
        if (formats == null || formats.isEmpty()) {
            return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        }
        if (formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)) {
            return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        }
        if (formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)) {
            return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        }
        if (formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)) {
            return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        }
        return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
    }

    private fun fitDimensionsToEncoder(
        desiredW: Int,
        desiredH: Int,
        fps: Float,
        videoCaps: MediaCodecInfo.VideoCapabilities?
    ): Pair<Int, Int> {
        if (videoCaps == null) {
            return desiredW to desiredH
        }

        val minW = makeEvenUp(videoCaps.supportedWidths.lower.coerceAtLeast(2))
        val maxW = makeEven(videoCaps.supportedWidths.upper.coerceAtLeast(minW))
        val minH = makeEvenUp(videoCaps.supportedHeights.lower.coerceAtLeast(2))
        val maxH = makeEven(videoCaps.supportedHeights.upper.coerceAtLeast(minH))

        val alignW = ensureEvenAlignment(videoCaps.widthAlignment)
        val alignH = ensureEvenAlignment(videoCaps.heightAlignment)

        var w = alignDown(desiredW, alignW).coerceIn(minW, maxW)
        var h = alignDown(desiredH, alignH).coerceIn(minH, maxH)

        // Initial aspect-preserving clamp against upper bounds
        if (desiredW > maxW || desiredH > maxH) {
            val scaleDown = min(maxW.toDouble() / desiredW.toDouble(), maxH.toDouble() / desiredH.toDouble())
            w = alignDown((desiredW * scaleDown).roundToInt(), alignW).coerceIn(minW, maxW)
            h = alignDown((desiredH * scaleDown).roundToInt(), alignH).coerceIn(minH, maxH)
        }

        // Iteratively shrink preserving aspect ratio if total macroblock/pixel count exceeds encoder limit
        var candidateScale = min(w.toDouble() / desiredW.toDouble(), h.toDouble() / desiredH.toDouble())
        var attempts = 0
        while (!isSizeSupportedSafe(videoCaps, w, h) && attempts < 36) {
            candidateScale *= 0.94
            val nextW = alignDown((desiredW * candidateScale).roundToInt(), alignW).coerceIn(minW, maxW)
            val nextH = alignDown((desiredH * candidateScale).roundToInt(), alignH).coerceIn(minH, maxH)
            if (nextW == w && nextH == h) {
                w = (w - alignW).coerceAtLeast(minW)
                h = (h - alignH).coerceAtLeast(minH)
            } else {
                w = nextW
                h = nextH
            }
            attempts++
        }

        // Also check size+rate capability if size is supported but high-fps+4K exceeds throughput
        if (isSizeSupportedSafe(videoCaps, w, h) && !areSizeAndRateSupportedSafe(videoCaps, w, h, fps.toDouble())) {
            var rateW = w
            var rateH = h
            var rateScale = candidateScale
            var rateAttempts = 0
            while (rateAttempts < 24 && !areSizeAndRateSupportedSafe(videoCaps, rateW, rateH, fps.toDouble())) {
                rateScale *= 0.92
                val nextW = alignDown((desiredW * rateScale).roundToInt(), alignW).coerceIn(minW, maxW)
                val nextH = alignDown((desiredH * rateScale).roundToInt(), alignH).coerceIn(minH, maxH)
                if (nextW <= minW || nextH <= minH) break
                rateW = nextW
                rateH = nextH
                rateAttempts++
            }
            if (isSizeSupportedSafe(videoCaps, rateW, rateH) && areSizeAndRateSupportedSafe(videoCaps, rateW, rateH, fps.toDouble())) {
                w = rateW
                h = rateH
            }
        }

        return makeEven(w) to makeEven(h)
    }

    private fun isSizeSupportedSafe(videoCaps: MediaCodecInfo.VideoCapabilities, w: Int, h: Int): Boolean {
        return try {
            videoCaps.isSizeSupported(w, h)
        } catch (_: Exception) {
            true
        }
    }

    private fun areSizeAndRateSupportedSafe(
        videoCaps: MediaCodecInfo.VideoCapabilities,
        w: Int,
        h: Int,
        fps: Double
    ): Boolean {
        return try {
            videoCaps.areSizeAndRateSupported(w, h, fps)
        } catch (_: Exception) {
            true
        }
    }

    private fun ensureEvenAlignment(alignment: Int): Int {
        val a = alignment.coerceAtLeast(2)
        return if (a % 2 == 0) a else a * 2
    }

    private fun alignDown(value: Int, alignment: Int): Int {
        val a = max(2, alignment)
        return ((value / a) * a).coerceAtLeast(2)
    }

    private fun makeEven(value: Int): Int {
        return (value and 1.inv()).coerceAtLeast(2)
    }

    private fun makeEvenUp(value: Int): Int {
        val v = value.coerceAtLeast(2)
        return if ((v and 1) == 0) v else v + 1
    }
}
