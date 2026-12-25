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
    val byteBufferColorFormat: Int,
    val wasDownscaled: Boolean,
    val downscaleNotice: String?,
    val wasFpsCapped: Boolean,
    val fpsNotice: String?,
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
        val byteBufferColorFormat = selectByteBufferColorFormat(codecCaps?.colorFormats)

        val fitted = fitDimensionsAndRateToEncoder(
            desiredW = desiredCodedW,
            desiredH = desiredCodedH,
            requestedFps = safeFps,
            videoCaps = videoCaps
        )
        val fitCodedW = fitted.width
        val fitCodedH = fitted.height
        val effectiveFps = fitted.fps
        val alignW = fitted.alignW
        val alignH = fitted.alignH

        val wasDownscaled = fitCodedW != desiredCodedW || fitCodedH != desiredCodedH
        val isSwapped = rotation == 90 || rotation == 270
        val outDisplayW = if (isSwapped) fitCodedH else fitCodedW
        val outDisplayH = if (isSwapped) fitCodedW else fitCodedH
        val desiredDisplayW = if (isSwapped) desiredCodedH else desiredCodedW
        val desiredDisplayH = if (isSwapped) desiredCodedW else desiredCodedH

        val alignedDesiredW = alignDown(desiredCodedW, alignW)
        val alignedDesiredH = alignDown(desiredCodedH, alignH)
        val wasSignificantlyDownscaled = fitCodedW < alignedDesiredW || fitCodedH < alignedDesiredH

        val downscaleNotice = when {
            wasSignificantlyDownscaled ->
                "${scale}x output (${desiredDisplayW}×${desiredDisplayH}) exceeds hardware encoder limit; fitted to ${outDisplayW}×${outDisplayH}"
            wasDownscaled ->
                "Aligned ${desiredDisplayW}×${desiredDisplayH} → ${outDisplayW}×${outDisplayH} for hardware encoder compatibility"
            else -> null
        }

        val wasFpsCapped = effectiveFps < safeFps - 0.5f
        val fpsNotice = if (wasFpsCapped) {
            "${safeFps.roundToInt()}fps exceeds hardware encoder limit at ${outDisplayW}×${outDisplayH}; encoder paced at ${effectiveFps.roundToInt()}fps"
        } else {
            null
        }

        val bpp = bitrateTier.bppFor(effectiveCodec)
        val rawBitrate = (fitCodedW.toDouble() * fitCodedH.toDouble() * effectiveFps.toDouble() * bpp).toLong()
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
            outFps = effectiveFps,
            bitrateBps = bitrateBps,
            colorFormat = preferredColorFormat,
            byteBufferColorFormat = byteBufferColorFormat,
            wasDownscaled = wasDownscaled,
            downscaleNotice = downscaleNotice,
            wasFpsCapped = wasFpsCapped,
            fpsNotice = fpsNotice,
            estimatedSizeBytes = estimatedSizeBytes
        )
    }

    private fun selectByteBufferColorFormat(formats: IntArray?): Int {
        if (formats != null) {
            if (formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)) {
                return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
            }
            if (formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)) {
                return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
            }
        }
        return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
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

    private data class FittedEncoderSpec(
        val width: Int,
        val height: Int,
        val fps: Float,
        val alignW: Int,
        val alignH: Int
    )

    private fun fitDimensionsAndRateToEncoder(
        desiredW: Int,
        desiredH: Int,
        requestedFps: Float,
        videoCaps: MediaCodecInfo.VideoCapabilities?
    ): FittedEncoderSpec {
        if (videoCaps == null) {
            return FittedEncoderSpec(
                width = alignDown(desiredW, 16),
                height = alignDown(desiredH, 16),
                fps = requestedFps,
                alignW = 16,
                alignH = 16
            )
        }

        val alignW = resolveAlignment(videoCaps.widthAlignment)
        val alignH = resolveAlignment(videoCaps.heightAlignment)

        val minW = alignUp(videoCaps.supportedWidths.lower, alignW)
        val maxW = alignDown(videoCaps.supportedWidths.upper, alignW).coerceAtLeast(minW)
        val minH = alignUp(videoCaps.supportedHeights.lower, alignH)
        val maxH = alignDown(videoCaps.supportedHeights.upper, alignH).coerceAtLeast(minH)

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

        var effectiveFps = requestedFps
        if (isSizeSupportedSafe(videoCaps, w, h) && !areSizeAndRateSupportedSafe(videoCaps, w, h, effectiveFps.toDouble())) {
            // For high-FPS targets (>60fps, e.g. 60fps * 2 = 120fps), prefer capping FPS to the max
            // rate supported at the fitted resolution rather than aggressively shrinking resolution.
            if (effectiveFps > 60f) {
                val capped = findHighestSupportedFps(videoCaps, w, h, effectiveFps)
                if (capped != null) {
                    effectiveFps = capped
                }
            }

            // If still unsupported at (w, h, effectiveFps), try modest aspect-preserving downscale
            if (!areSizeAndRateSupportedSafe(videoCaps, w, h, effectiveFps.toDouble())) {
                var rateW = w
                var rateH = h
                var rateScale = candidateScale
                var rateAttempts = 0
                val minDownscaleW = max(minW, alignDown((w * 0.5f).roundToInt(), alignW))
                val minDownscaleH = max(minH, alignDown((h * 0.5f).roundToInt(), alignH))
                while (rateAttempts < 16 && !areSizeAndRateSupportedSafe(videoCaps, rateW, rateH, effectiveFps.toDouble())) {
                    rateScale *= 0.92
                    val nextW = alignDown((desiredW * rateScale).roundToInt(), alignW).coerceIn(minW, maxW)
                    val nextH = alignDown((desiredH * rateScale).roundToInt(), alignH).coerceIn(minH, maxH)
                    if (nextW < minDownscaleW || nextH < minDownscaleH) break
                    if (nextW == rateW && nextH == rateH) break
                    rateW = nextW
                    rateH = nextH
                    rateAttempts++
                }
                if (isSizeSupportedSafe(videoCaps, rateW, rateH) &&
                    areSizeAndRateSupportedSafe(videoCaps, rateW, rateH, effectiveFps.toDouble())
                ) {
                    w = rateW
                    h = rateH
                } else {
                    val fallbackFps = findHighestSupportedFps(videoCaps, w, h, effectiveFps)
                    if (fallbackFps != null) {
                        effectiveFps = fallbackFps
                    }
                }
            }
        }

        return FittedEncoderSpec(
            width = alignDown(w, alignW),
            height = alignDown(h, alignH),
            fps = effectiveFps,
            alignW = alignW,
            alignH = alignH
        )
    }

    private fun findHighestSupportedFps(
        videoCaps: MediaCodecInfo.VideoCapabilities,
        w: Int,
        h: Int,
        requestedFps: Float
    ): Float? {
        val candidates = mutableListOf<Float>()
        val range = try {
            videoCaps.getSupportedFrameRatesFor(w, h)
        } catch (_: Exception) {
            null
        }
        val globalUpper = try {
            videoCaps.supportedFrameRates?.upper?.toFloat()
        } catch (_: Exception) {
            null
        }

        range?.upper?.toFloat()?.let { upper ->
            val floored = kotlin.math.floor(upper.toDouble()).toFloat()
            if (floored >= 15f && floored < requestedFps) candidates += floored
        }
        globalUpper?.let { upper ->
            if (upper >= 15f && upper < requestedFps) candidates += upper
        }
        listOf(60f, 50f, 30f, 24f, 15f).forEach { tier ->
            if (tier < requestedFps) candidates += tier
        }

        return candidates
            .distinct()
            .sortedDescending()
            .firstOrNull { cand -> areSizeAndRateSupportedSafe(videoCaps, w, h, cand.toDouble()) }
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

    private fun resolveAlignment(capAlignment: Int): Int {
        val safeCap = capAlignment.coerceAtLeast(1)
        val g = gcd(safeCap, 16)
        return ((safeCap / g) * 16).coerceAtLeast(16)
    }

    private fun gcd(a: Int, b: Int): Int {
        var x = a
        var y = b
        while (y != 0) {
            val t = x % y
            x = y
            y = t
        }
        return max(1, x)
    }

    private fun alignDown(value: Int, alignment: Int): Int {
        val a = max(16, alignment)
        return ((value / a) * a).coerceAtLeast(a)
    }

    private fun alignUp(value: Int, alignment: Int): Int {
        val a = max(16, alignment)
        val safe = value.coerceAtLeast(a)
        val rem = safe % a
        return if (rem == 0) safe else safe + (a - rem)
    }

    private fun makeEven(value: Int): Int {
        return (value and 1.inv()).coerceAtLeast(2)
    }
}
